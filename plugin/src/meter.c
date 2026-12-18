/*
 * FakeMeter — FIT METER protocol state machine (virtual IR pedometer).
 *
 * Derived from an earlier prototype, with three differences:
 *   1) every SD access goes through fm_io (FSA), not fopen (the game process
 *      filters devoptab);
 *   2) pairing writes (0x80/0x82/0x83/0x84/0x85) are persisted instead of dropped;
 *   3) sync reads (0x00/0x01/0x02..0x06) are generated from meter_data.txt, which
 *      the phone app uploads over FTP.
 */
#include <coreinit/time.h>
#include <coreinit/thread.h>
#include <coreinit/title.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#include "meter.h"
#include "fm_config.h"
#include "fm_io.h"
#include "fm_overlay.h"
#include "fm_capture.h"

#define MAGIC              0xA5
#define IRCU_WAIT_ACK      0xF0
#define IRCU_WAIT_ACK_FIN  0xF1
#define IRCU_ACK           0xF2
#define IRCU_ACK_FINAL     0xF3
#define IRCU_SEND          0xF4
#define IRCU_RETRANSMIT    0xF5

#define CMD_IDENT          0x00
#define CMD_TIME           0x01
#define CMD_METS           0x02
#define CMD_ALT            0x03
#define CMD_TAG            0x04
#define CMD_KCAL           0x05
#define CMD_STEPS          0x06

#define CMD_SET_IDENT      0x80
#define CMD_SET_TIME       0x81
#define CMD_SET_LOCALIZE   0x82
#define CMD_SET_MII        0x83
#define CMD_SET_MIIINFO    0x84
#define CMD_SET_PERSONAL   0x85
#define CMD_UNPAIR         0xF0

#define MAX_CHUNK          0x1FD
#define MAX_READ           10080   /* 7x1440 minutes; the console usually asks for 875..2900 bytes */
#define MAX_FILE           300000
#define LOG_1DAY           120
#define LOG_1MIN           10080
#define MIN_DAYS           7
#define MIN_SLOTS          (MIN_DAYS * 1440)

#define SCRAMBLE           0xAA

/* A real sync is not line-rate: the game asks for 875..2900 bytes (three minute streams
 * plus 120 bytes of day values take 5..8 s). Aim for ~1.5 s per minute stream and derive
 * the chunk gap from the requested size:
 *   6 chunks (2900 B) -> 250 ms, 20 chunks (10080 B) -> 75 ms, both below the 500 ms
 *   inter-chunk timeout. Short syncs stay responsive, a 7-day sync does not flash past. */
#define IR_STREAM_TARGET_MS 1500
#define IR_CHUNK_DELAY_MIN_MS 35
#define IR_CHUNK_DELAY_MAX_MS 300

/* The 1.5 s "detected" delay must happen BEFORE the CONNECT reply.
 * Capture shows CONNECT timeout=1000 and IRCUConnect waits 1000 ms for the first RECV.
 * The old code slept after 0x00, so the host waited 1.5 s for a reply and every sync
 * reported a timeout. */
#define SYNC_PRE_DELAY_MS  1500

/* Do not answer when there is nothing new: poll the SD once per second, back off to
 * 5 s after 10 tries, so a user who uploads while the game is still on the sync screen
 * is still picked up. If the game stops asking for 10 s the user re-entered the screen
 * and the allowance resets to 1 s x 10. */
#define POLL_FAST_MS        1000
#define POLL_FAST_MAX       10
#define POLL_SLOW_MS        5000
#define POLL_RESET_GAP_MS   10000
/* Session model (v0.9.4 rev3, physical-meter fidelity): a real Fit Meter only talks when
 * the user presses its button and places it on the GamePad IR port -- and such a session
 * ALWAYS carries data (the meter samples continuously between syncs). Our button-press
 * equivalent is the phone upload, so without new data the plugin is completely silent:
 * the game sees "no meter" and its settings delivery (0x85 PersonalData = metabolism +
 * calorie goal, queued in EVERY receive-type session, RPX-verified) naturally waits for
 * the first sync after the next upload. The v0.9.4 courtesy-session compromise (answer
 * without data so the goal could arrive) is retired: it forced fabricated 0-fills for
 * days the phone had not exported yet, which no real meter would ever report. */

/* How long a silent session keeps its on-screen hint.
 * The game reads the GamePad every frame, main.c forwards that to meter_idle_tick();
 * after IDLE_CLEAR_MS without a CONNECT the user has left the sync screen (or gave up),
 * which is exactly how a real meter behaves. We then erase the hint and reset the
 * polling allowance so the next visit re-reads the SD.
 *
 * 8 s because the slow poll is 5 s: the threshold must be above it or the text flickers.
 * When the game really gives up it leaves 37 s / 87 s gaps, so 8 s cleanly separates
 * "still waiting" from "user is gone". */
#define IDLE_CLEAR_MS       8000

/* ------------------------------------------------------------- current profile */
/* wiiu/fake_meter/users/u<account>, set by the appstart routing in main.c */
static char     s_dir[96];
static uint32_t s_account_id;
static uint32_t s_save_data_id;
static bool     s_samu_registered;
static bool     s_stale_pair;       /* flag=0 AND genuinely deleted (see route.h) -- the
                                       only condition that may purge a profile */
static bool     s_route_ok;
static bool     s_unpaired_cleared;

static void profile_path(char *out, uint32_t cap, const char *name) {
    snprintf(out, cap, "%s/%s", s_dir, name);
}

static void profile_dir(char *out, uint32_t cap, const char *sub) {
    snprintf(out, cap, "%s/%s", s_dir, sub);
}

/* Update the Android app's pairing-state file the moment OUR side changes it (fresh
 * pairing, unpair, reroute). fm_route_write_states() only runs at appstart, so without
 * this the app would keep showing "not paired" until the next game boot. */
static void write_pairstate(uint8_t st) {
    char path[128];
    if (!s_account_id) return;
    snprintf(path, sizeof(path), FM_DIR "/users/u%08X/pairstate.bin", s_account_id);
    fm_io_write(path, &st, 1, false);
}

/* ------------------------------------------------------------------ data */
static bool     s_connected;
static bool     s_has_ids;
static uint8_t  s_user[4];
static uint8_t  s_samu[4];
static uint8_t  s_flag = 0xFF;

/* ---- in-game user switch support -------------------------------------------
 * The game's user identity only becomes visible when it writes 0x80 (SET_IDENT).
 * When the write carries a saveDataID other than the routed account's, we reroute
 * (see apply_write). The supporting states:
 *   s_silence_rest    after a reroute to an already-paired account the rest of the
 *                     pairing session is ignored: answering would let the game
 *                     "pair" over a healthy account and reset the baseline.
 *   s_probe_unowned   answer identity 9 x FF as an unowned meter. (v0.9.4) No longer
 *                     armed automatically -- the auto-arm served the abandoned in-game
 *                     user switching; only outside callers may force related states.
 *                     and walked away mean it is now using another user. We answer
 *                     the identity read with 9 x FF ("unowned meter") so the game
 *                     offers pairing, and the 0x80 that follows reveals the target.
 *   s_force_intercept set from the passthrough sniffer (main.c / fm_capture.c): the
 *                     gate intercepts once even on a physical-only account so the
 *                     probe can run. Cleared after a reroute or a writeless session. */
static bool     s_silence_rest;
static bool     s_probe_unowned;
static int      s_ident_rejects;
static bool     s_force_intercept;
static bool     s_saw_ident, s_saw_other, s_saw_write;

/* Release-and-listen: when the routed fake account has nothing to send, the intercepted
 * sessions are silent -- the game never reads an identity, so a switch to another user
 * (e.g. one paired to a physical meter) stays invisible forever (console A, 2026-12-09).
 * After RELEASE_AFTER_SILENT consecutive silent sessions we hand the link back for ONE
 * session: a real meter on the other end gets to answer, the passthrough sniffer reads
 * its identity and main.c reroutes (meter_reroute_to_saveid). If nothing speaks, we go
 * back to intercepting so a phone upload is picked up as usual. */
#define RELEASE_AFTER_SILENT 4
static int      s_silent_conns;

/* day values, newest first, at most 60 days */
static int      s_days;
static uint16_t s_steps[60];
static uint16_t s_kcals[60];
static uint16_t s_year[60];
static uint8_t  s_month[60];
static uint8_t  s_day[60];

/* last 7 days of minutes (index = absolute minute - s_min_base) */
static int64_t  s_today_base;       /* real epoch minute of 00:00 today, console local time */
static int64_t  s_min_base;         /* real epoch minute of slot 0 in the 7-day window */
static int      s_tz = 480;         /* phone timezone (header tz_offset_min) */
static int      s_console_tz = 480; /* console timezone, derived from the app's real epoch anchor */
static int64_t  s_export_min;       /* real unix minute the app exported (file header) */
/* Timezone memory: see tz_load/tz_save further down. */
static bool     s_tz_known;         /* whether s_console_tz holds a trusted value */
static uint32_t s_tz_rev;           /* meter_data rev the timezone was derived from */
static uint8_t  s_mets[MIN_SLOTS];
static uint8_t  s_tag[MIN_SLOTS];
static int16_t  s_dz[MIN_SLOTS];
static bool     s_has_min[MIN_SLOTS];

/* Sync baseline: sync_state.txt records the totals the game has already consumed.
 * meter_data.txt stays the app's full snapshot; the plugin subtracts the baseline to
 * send deltas (legacy mode, see day_value()). */
static uint32_t s_rev;
static int64_t  s_max_abs_min;
static int64_t  s_base_last_abs_min;
static int      s_base_days;
static uint16_t s_base_year[60];
static uint8_t  s_base_month[60];
static uint8_t  s_base_day[60];
static uint16_t s_base_steps[60];
static uint16_t s_base_kcals[60];

/* Pairing watermark: see the pair_* block below. */
static bool     s_pair_known;
static int64_t  s_pair_at;
static int      s_pair_y, s_pair_m, s_pair_d;
static uint16_t s_pair_steps, s_pair_kcal;

/* set once 0x06 has been fully read; the baseline is only committed after that */
static bool     s_seen_steps06;
static bool     s_has_new_data;

/* per-session "do we answer at all" flag plus polling throttle for silent sessions */
static bool     s_answer_session;
static int      s_poll_count;
static uint64_t s_last_poll_ms;
static uint64_t s_prev_connect_ms;
static bool     s_overlay_live;     /* the plugin's hint is currently on screen */
/** 0x85 delivered a goal value that differs from the stored one. The "goal set"
 * hint is deferred to session end so it never covers the data-transfer message. */
static bool     s_goal_changed;
static int32_t  s_goal_last;
/** Re-parse guard: meter_data.txt is re-read once per session right before the
 * first data read is served. The poll parse at CONNECT can predate the phone's
 * FTP upload (measured 2026-12-12: the game consumed yesterday's snapshot and
 * drew a flat MET-20 band), so the serving moment must re-check. */
static bool     s_session_reparsed;

/* read-command workspace */
static uint8_t  s_read_buf[MAX_READ];
static uint16_t s_read_len;
static uint16_t s_read_off;
static bool     s_reading;
static bool     s_read_final;
static uint8_t  s_read_cmd;

/* write-command workspace */
static uint8_t  s_write_cmd;
static uint16_t s_write_arg;
/* One 0x82 localisation block can arrive in several frames: 510+242=752 B measured.
 * The old 640 B buffer overflowed on the second frame and dropped the whole block
 * (the log still said "saved" while no file existed). */
static uint8_t  s_write_buf[4096];
static uint16_t s_write_len;

static uint8_t  s_last_reply[METER_MAX_PACKET];
static uint16_t s_last_reply_len;

#define Q_SLOTS 8
static uint8_t  s_q[Q_SLOTS][METER_MAX_PACKET];
static uint16_t s_q_len[Q_SLOTS];
static uint8_t  s_q_head, s_q_tail, s_q_count;
static uint8_t  s_session = 0xF2;

/* ------------------------------------------------------------- helpers */
static uint8_t crc8(const uint8_t *p, uint32_t n) {
    uint8_t c = 0;
    while (n--) {
        c ^= *p++;
        for (int i = 0; i < 8; i++)
            c = (c & 0x80) ? (uint8_t)((c << 1) ^ 0x07) : (uint8_t)(c << 1);
    }
    return c;
}

static uint16_t packet_size_for(uint16_t payload_len) {
    return (uint16_t)(payload_len + (payload_len <= 0x3D ? 5 : 6) + 1);
}

static uint16_t build_packet(uint8_t session, const uint8_t *payload, uint16_t plen,
                             uint8_t *out, uint16_t expect_payload) {
    uint16_t ds = (uint16_t)(plen + 2);
    uint16_t recv = expect_payload ? packet_size_for(expect_payload) : 0;
    uint16_t n = 0;

    out[n++] = MAGIC;
    out[n++] = session;
    if (plen <= 0x3D) {
        out[n++] = (uint8_t)(ds & 0x3F);
    } else {
        out[n++] = (uint8_t)(0x40 | ((ds >> 8) & 0x3F));
        out[n++] = (uint8_t)(ds & 0xFF);
    }
    out[n++] = (uint8_t)(recv >> 8);
    out[n++] = (uint8_t)(recv & 0xFF);
    memcpy(out + n, payload, plen);
    n = (uint16_t)(n + plen);
    out[n] = crc8(out, n);
    n++;
    return n;
}

static uint16_t parse_packet(const uint8_t *p, uint16_t len, const uint8_t **payload) {
    if (len < 6 || p[0] != MAGIC) return 0;
    bool large = (p[2] & 0x40) != 0;
    uint16_t hdr = large ? 6 : 5;
    uint16_t ds = large ? (uint16_t)(((p[2] & 0x3F) << 8) | p[3]) : (uint16_t)(p[2] & 0x3F);
    if (ds < 2) return 0;
    uint16_t plen = (uint16_t)(ds - 2);
    if ((uint32_t) hdr + plen + 1 > len) return 0;
    *payload = p + hdr;
    return plen;
}

static void queue_push(const uint8_t *pkt, uint16_t len) {
    if (s_q_count >= Q_SLOTS) {
        /* queue full: drop the oldest so the newest reply still goes out */
        s_q_head = (uint8_t)((s_q_head + 1) % Q_SLOTS);
        s_q_count--;
    }
    memcpy(s_q[s_q_tail], pkt, len);
    s_q_len[s_q_tail] = len;
    s_q_tail = (uint8_t)((s_q_tail + 1) % Q_SLOTS);
    s_q_count++;
}

static void queue_ircu(const uint8_t *ircu, uint16_t len, uint16_t expect_payload) {
    uint8_t pkt[METER_MAX_PACKET];
    uint16_t n = build_packet(s_session, ircu, len, pkt, expect_payload);
    queue_push(pkt, n);
    memcpy(s_last_reply, pkt, n);
    s_last_reply_len = n;
}

static void queue_ack(bool final, uint16_t expect_payload) {
    uint8_t b = final ? IRCU_ACK_FINAL : IRCU_ACK;
    queue_ircu(&b, 1, expect_payload);
}

/* ------------------------------------------------------------- small utils */
static int64_t days_from_civil(int y, int m, int d) {
    y -= m <= 2;
    int era = (y >= 0 ? y : y - 399) / 400;
    unsigned yoe = (unsigned)(y - era * 400);
    unsigned doy = (unsigned)((153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1);
    unsigned doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return (int64_t) era * 146097 + (int64_t) doe - 719468;
}

/* Reverse of days_from_civil (Howard Hinnant's civil_from_days). */
static void civil_from_days(int64_t z, int *y, int *m, int *d) {
    z += 719468;
    int64_t era = (z >= 0 ? z : z - 146096) / 146097;
    unsigned doe = (unsigned)(z - era * 146097);
    unsigned yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t yy = (int64_t) yoe + era * 400;
    unsigned doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    unsigned mp = (5 * doy + 2) / 153;
    *d = (int)(doy - (153 * mp + 2) / 5 + 1);
    *m = (int)(mp + (mp < 10 ? 3 : -9));
    *y = (int)(yy + (*m <= 2));
}

/* Ledger index of a calendar day (the ledger holds only days that carry data). */
static int find_ledger_day(int y, int m, int d) {
    for (int i = 0; i < s_days; i++)
        if (s_year[i] == y && s_month[i] == m && s_day[i] == d) return i;
    return -1;
}

/* OSGetTime() ticks are based on local time (the RTC holds local time), so this value is
 * "console local calendar interpreted as UTC" = real unix minute + console timezone.
 * Use true_epoch_minute() (subtracting the measured timezone) when you need real unix. */
static int64_t now_epoch_minute(void) {
    const uint64_t k2000 = 946684800ULL;
    uint64_t secs = (uint64_t) OSTicksToSeconds(OSGetTime());
    return (int64_t)((k2000 + secs) / 60);
}

/* Real unix epoch minute, the same base as the app's M-line absMin / export_epoch_min. */
static int64_t true_epoch_minute(void) {
    return now_epoch_minute() - s_console_tz;
}

static int32_t to_dec(const uint8_t *b, int bytes) {
    int32_t v = 0;
    for (int i = 0; i < bytes; i++) v = (v << 8) | b[i];
    return v;
}

/* ------------------------------------------------------------- current profile */
static uint32_t be32(const uint8_t *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) |
           ((uint32_t) p[2] << 8) | (uint32_t) p[3];
}

static void clear_owner(void) {
    char path[128];
    const char empty[] = "{}";
    profile_path(path, sizeof(path), "owner.json");
    fm_io_write(path, empty, 2, false);
}

static void write_profile_json(void) {
    char path[128];
    char buf[256];
    uint32_t uid = s_has_ids ? be32(s_user) : s_save_data_id;
    uint32_t sid = s_has_ids ? be32(s_samu) : 0;
    profile_path(path, sizeof(path), "profile.json");
    snprintf(buf, sizeof(buf),
             "{\"account_id\":\"%08X\",\"save_data_id\":%u,\"save_data_id_hex\":\"%08X\","
             "\"samu_id\":%u,\"samu_id_hex\":\"%08X\"}\n",
             s_account_id, uid, uid, sid, sid);
    fm_io_write(path, buf, (uint32_t) strlen(buf), false);
}

static void load_ids(void);

/* When the user unpairs or deletes the pedometer, invalidate every device-side
 * artefact of that account.
 *
 * Why it has to go: re-pairing changes samu_id, so the old Mii, personal.bin
 * (metabolism/goal) and sync_state baseline all belong to the previous device. Keeping
 * them causes two failures:
 *   1) the app reads stale ids/Mii/personal and keeps showing the old meter and Mii, and
 *      computes calories with the old metabolism;
 *   2) sync_state's last_abs_min no longer matches meter_data, losing data on the first
 *      sync.
 * Files are removed, the directory is kept (it is the app's upload target and will be
 * repopulated). The caller then writes ids.bin as 9 x FF so the app can say "not paired
 * yet" -- an explicit signal, easier to detect than a missing file. */
static uint32_t purge_user_dir(uint32_t account) {
    /* miiinfo.bin is deliberately kept: it only holds the Mii *name*, which belongs to
     * the account rather than the meter, so the app can show "Estelle - not paired"
     * instead of "User 80000007". */
    static const char *const files[] = {
        "sync_state.txt", "meter_data.txt", "personal.bin",
        "ids.bin", "owner.json", "pair.txt",
        "mii/bank0.bin", "mii/bank1.bin", "mii/bank2.bin", "mii/bank3.bin",
        "mii/bank4.bin", "mii/bank5.bin", "mii/bank6.bin", "mii/bank7.bin",
    };
    char dir[96], path[160];
    uint32_t n = 0;
    snprintf(dir, sizeof(dir), FM_DIR "/users/u%08X", account);
    for (uint32_t i = 0; i < sizeof(files) / sizeof(files[0]); i++) {
        snprintf(path, sizeof(path), "%s/%s", dir, files[i]);
        if (fm_io_remove(path)) n++;
    }
    uint8_t ff[9];
    memset(ff, 0xFF, sizeof(ff));
    snprintf(path, sizeof(path), "%s/ids.bin", dir);
    fm_io_write(path, ff, 9, false);     /* 9 x FF = "never paired here", the app detects it instantly */
    return n;
}

static void purge_user_data(void) {
    uint32_t n = purge_user_dir(s_account_id);
    /* Drop the in-memory state too, otherwise this session still answers with old days */
    s_days = 0;
    s_base_days = 0;
    s_base_last_abs_min = 0;
    s_pair_known = false;
    s_pair_at = 0;
    s_max_abs_min = 0;
    s_has_new_data = false;
    s_answer_session = false;
    s_seen_steps06 = false;
    memset(s_has_min, 0, sizeof(s_has_min));
    fm_log_u("unpair: purged files=", n);
}

/* Also invalidate accounts whose save no longer registers a meter.
 * Deleting the pedometer only rewrites the *current* account's Step0, and appstart only
 * routes to the current account, so a deleted account never gets cleaned up once the
 * user switches (2026-12-01, Estelle). */
static void sweep_stale_accounts(void) {
    uint32_t stale[16];
    int n = fm_route_stale_accounts(stale, 16);
    for (int i = 0; i < n; i++) {
        if (stale[i] == s_account_id) continue;   /* current account goes through clear_unpaired_state() */
        uint32_t k = purge_user_dir(stale[i]);
        char line[80];
        snprintf(line, sizeof(line), "sweep: u%08X unregistered, purged=", stale[i]);
        fm_log_u(line, k);
    }
}

/* After the game deletes the pedometer, Step0's registration flag (+0x40/+0x41) becomes 0:
 * rewrite the plugin-side ids as 9 x FF. Only the current user, other directories are
 * handled by the appstart sweep. */
static void clear_unpaired_state(void) {
    char path[128];
    uint8_t ff[9];

    purge_user_data();

    memset(ff, 0xFF, sizeof(ff));
    profile_path(path, sizeof(path), "ids.bin");
    fm_io_write(path, ff, 9, false);      /* 9 x FF = "never paired here" */
    s_has_ids = false;
    memset(s_user, 0, 4);
    memset(s_samu, 0, 4);
    s_flag = 0xFF;
    clear_owner();
    write_profile_json();
    write_pairstate(0);
    fm_log("route: registration flag=0, user data purged");
}

/* Re-check the current account on the way out.
 *
 * Scenario: delete the pedometer in-game, quit immediately, switch console user, start the
 * game and pair again. There is no further CONNECT after the delete, so
 * meter_refresh_route() never runs and nobody cleans up that round; the appstart sweep
 * would only fix it on the next boot of Wii Fit U.
 *
 * Safety: if the save cannot be read (the game is still flushing, FSA hiccup) we do
 * nothing -- we never delete data because of a read failure. The real fallback is the
 * next appstart sweep. */
void meter_check_on_exit(void) {
    if (!s_route_ok || !s_account_id) return;

    fm_route_info ri;
    if (!fm_route_probe_one(s_account_id, &ri)) {
        fm_log("exit: Step0 unreadable, skip check");
        return;
    }
    if (ri.stale_pair && !s_unpaired_cleared) {
        fm_log("exit: meter deleted in game, purging current account");
        clear_unpaired_state();
        s_unpaired_cleared = true;
    }
}

static void meter_refresh_route(void) {
    if (!s_route_ok) return;

    fm_route_info ri;
    if (!fm_route_probe(&ri)) return;
    if (ri.account_id != s_account_id) return;

    s_samu_registered = ri.samu_registered;
    s_save_data_id = ri.save_data_id;
    s_stale_pair = ri.stale_pair;

    if (s_stale_pair) {
        if (!s_unpaired_cleared) {
            clear_unpaired_state();
            s_unpaired_cleared = true;
        }
        s_has_ids = false;
        return;
    }

    s_unpaired_cleared = false;
    load_ids();
    /* Step0's saveDataID does not match ids.bin: the save was recreated or swapped, the
     * old ids must not keep impersonating it. Treat as unpaired and wait for the next 0x80. */
    if (s_has_ids && be32(s_user) != s_save_data_id) {
        s_has_ids = false;
        fm_log("route: saveDataID mismatch, treat unpaired");
    }
}

void meter_set_profile(const char *dir, const fm_route_info *ri) {
    snprintf(s_dir, sizeof(s_dir), "%s", dir ? dir : FM_DIR "/users/u00000000");
    s_account_id = ri ? ri->account_id : 0;
    s_save_data_id = ri ? ri->save_data_id : 0;
    s_samu_registered = ri ? ri->samu_registered : false;
    s_stale_pair = ri ? ri->stale_pair : false;
    s_route_ok = ri ? ri->step0_found : false;
    s_unpaired_cleared = false;
}

bool meter_route_ready(void) {
    return s_route_ok;
}

/* ------------------------------------------------------------- pairing watermark */
/* The game wipes the "last transfer time" the moment pairing succeeds
 * (SAMUPairingProcessWait 0x02331674: setSAMUFirstPairingDate, then immediately
 * setSAMUTransDate(save, 0)). The first sync therefore requests the whole 10080-minute
 * ring and the day values have no baseline at all, so everything the meter holds from
 * before the pairing gets poured into this account.
 *
 * A physical meter is fine -- a new one ships empty, pairing means starting from zero.
 * But our app is one shared pool feeding several accounts, so this replays on every user
 * switch (2026-12-02: a freshly paired account received 2122 kcal / 53445 steps / 931 m,
 * exactly the app's 7-day totals).
 *
 * Compromise: drop a watermark file (pair.txt) at pairing time and, for that account only,
 *   1) days before the pairing day -> report 0xFFFF (the game skips them, keeps its values)
 *   2) the pairing day itself     -> report total minus the snapshot taken at pairing
 *   3) minutes before the pairing -> report as rest (mets 20 / tag 2 / dz 0), so they add
 *      neither altitude nor challenge progress
 * Accounts without pair.txt (upgraded from older builds) behave exactly as before. */
static void pair_snapshot(void) {
    OSCalendarTime ct;
    uint16_t y, m, d;
    OSTicksToCalendarTime(OSGetTime(), &ct);
    y = (uint16_t) ct.tm_year;
    m = (uint8_t) (ct.tm_mon + 1);
    d = (uint8_t) ct.tm_mday;
    s_pair_known = true;
    s_pair_at = true_epoch_minute();
    s_pair_y = y;
    s_pair_m = m;
    s_pair_d = d;
    s_pair_steps = 0;
    s_pair_kcal = 0;
    for (int i = 0; i < s_days; i++) {
        if (s_year[i] == y && s_month[i] == m && s_day[i] == d) {
            s_pair_steps = s_steps[i];
            s_pair_kcal = s_kcals[i];
            break;
        }
    }
    fm_log_u("pair: snapshot at=", (uint32_t) s_pair_at);
    fm_log_u("pair: day steps=", (uint32_t) s_pair_steps);
    fm_log_u("pair: day kcal=", (uint32_t) s_pair_kcal);
}

static void pair_save(void) {
    char buf[96];
    char path[128];
    int n = snprintf(buf, sizeof(buf), "at=%lld\n%04d-%02d-%02d %u %u\n",
                     (long long) s_pair_at, s_pair_y, s_pair_m, s_pair_d,
                     (unsigned) s_pair_steps, (unsigned) s_pair_kcal);
    profile_path(path, sizeof(path), "pair.txt");
    if (fm_io_write(path, buf, (uint32_t) n, false)) fm_log("pair: saved");
    else fm_log("pair: save FAILED");
}

/* Compare against the pairing day: -1 earlier, 0 same day, 1 later */
static int pair_cmp_day(int y, int m, int d) {
    if (y != s_pair_y) return y < s_pair_y ? -1 : 1;
    if (m != s_pair_m) return m < s_pair_m ? -1 : 1;
    if (d != s_pair_d) return d < s_pair_d ? -1 : 1;
    return 0;
}

/* ------------------------------------------------------------- pair / ids files */
static void load_ids(void) {
    uint8_t b[9];
    uint32_t n = 0;
    char path[128];
    s_has_ids = false;
    profile_path(path, sizeof(path), "ids.bin");
    if (!fm_io_read(path, b, sizeof(b), &n) || n != 9) return;
    /* 9 x FF means "not registered" on real hardware, and is what unpairing leaves behind */
    bool all_ff = true;
    for (int i = 0; i < 9; i++) if (b[i] != 0xFF) { all_ff = false; break; }
    if (all_ff) return;
    memcpy(s_user, b, 4);
    memcpy(s_samu, b + 4, 4);
    /* Real hardware: the host sends flags=0xFF on 0x80 (pairing started) and the meter
     * stores 0x00 afterwards (paired). The old code kept 0xFF, so the next 0x00 identity
     * read looked unpaired to the game. */
    s_flag = (b[8] == 0xFF) ? 0x00 : b[8];
    s_has_ids = true;
}

static void save_ids(void) {
    uint8_t b[9];
    char path[128];
    uint32_t uid = be32(s_user);
    uint32_t sid = be32(s_samu);

    memcpy(b, s_user, 4);
    memcpy(b + 4, s_samu, 4);
    b[8] = s_flag;
    profile_path(path, sizeof(path), "ids.bin");
    fm_io_write(path, b, 9, false);

    /* 0x80's user field is the game's saveDataID; update the profile index on success */
    s_save_data_id = uid;
    s_samu_registered = true;
    s_unpaired_cleared = false;
    write_profile_json();
    clear_owner();

    /* Re-pairing means a full resend: clear the sync baseline. The game de-duplicates by
     * "that minute's tag is still 0xFF", so resending never double counts; and deleting
     * the pedometer then pairing again is the only way to recover a window that a
     * misaligned sync had already polluted. */
    s_base_days = 0;
    s_base_last_abs_min = 0;
    profile_path(path, sizeof(path), "sync_state.txt");
    fm_io_write(path, "rev=0\nlast_abs_min=0\n", 20, false);
    fm_log("pairing: sync baseline reset");

    /* Remember the pairing instant and the day's totals; this account only gets
     * data from here on. s_days was parsed at the start of this session. */
    pair_snapshot();
    pair_save();

    /* the app reads this file: update immediately, not only at the next appstart */
    write_pairstate(2);

    fm_log_u("saved ids user=", uid);
    fm_log_u("saved ids samu=", sid);
}

/* ------------------------------------------------------------- console timezone */

/* tz_load() calls key_int(), which is defined in the meter_data section below */
static int key_int(const char *text, const char *key, int def);

/* The console never tells us its timezone, so we derive it from "when the app exported the
 * file" minus "the console's wall clock". The trouble is that upload delay leaks into that
 * difference: exported 16:34, synced 19:36 -> 3 hours of error -> timezone "+11:00"
 * (measured four times).
 *
 * console_tz only affects two things:
 *   1) the has_new test -- absolute minutes in the data are compared against
 *      sync_state's last_abs_min; if the two sessions use different scales the comparison
 *      is wrong (symptom: new data exists but the game keeps saying "No new data");
 *   2) the right edge of the 7-day minute table -- the table ends at "tomorrow 00:00", and
 *      an overestimated timezone silently pushes the newest minutes outside it.
 * (The minute streams themselves are unaffected: now and the table base shift together.)
 *
 * Rules:
 *   A. only re-evaluate when the file was really re-exported (rev changed);
 *   B. persist the result (wiiu/fake_meter/console_tz.txt) and reuse it after a reboot;
 *   C. once a trusted value exists, only accept a change of 30 minutes or more. Real
 *      timezone offsets are multiples of 30 minutes, so a one-step (15 min) drift such as
 *      "+8:15" can only be upload delay. */
static bool tz_load(void) {
    char path[128], buf[96];
    uint32_t len = 0;
    snprintf(path, sizeof(path), "%s/console_tz.txt", FM_DIR);
    if (!fm_io_read(path, buf, sizeof(buf) - 1, &len)) return false;
    buf[len] = 0;
    int tz = key_int(buf, "tz=", 0);
    if (tz < -720 || tz > 840) return false;
    s_console_tz = tz;
    s_tz_rev = (uint32_t) key_int(buf, "rev=", 0);
    s_tz_known = true;
    return true;
}

static void tz_save(void) {
    char path[128], buf[96];
    int n = snprintf(buf, sizeof(buf), "tz=%d\nrev=%u\n", s_console_tz, (unsigned) s_tz_rev);
    snprintf(path, sizeof(path), "%s/console_tz.txt", FM_DIR);
    fm_io_write(path, buf, (uint32_t) n, false);
}

/* ------------------------------------------------------------------ meter_data.txt */

static int key_int_sub(const char *text, const char *key, int def) {
    const char *p = strstr(text, key);
    if (!p) return def;
    p += strlen(key);
    int v = 0;
    bool neg = false;
    if (*p == '-') { neg = true; p++; }
    while (*p >= '0' && *p <= '9') v = v * 10 + (*p++ - '0');
    return neg ? -v : v;
}

static int key_int(const char *text, const char *key, int def) {
    const char *p = text;
    uint32_t kl = (uint32_t) strlen(key);
    while (p && *p) {
        if (strncmp(p, key, kl) == 0) {
            p += kl;
            int v = 0;
            bool neg = false;
            if (*p == '-') { neg = true; p++; }
            while (*p >= '0' && *p <= '9') v = v * 10 + (*p++ - '0');
            return neg ? -v : v;
        }
        p = strchr(p, '\n');
        if (p) p++;
    }
    return def;
}

/* ------------------------------------------------------------- pairing watermark (load) */
/* No pair.txt means a legacy account (paired before the watermark existed): behave as before. */
static void pair_load(void) {
    static char text[256];
    uint32_t len = 0;
    char path[128];
    const char *nl;
    int y = 0, m = 0, d = 0, st = 0, kc = 0;

    s_pair_known = false;
    s_pair_at = 0;
    profile_path(path, sizeof(path), "pair.txt");
    if (!fm_io_read(path, text, sizeof(text) - 1, &len)) return;
    text[len] = 0;
    s_pair_at = (int64_t) key_int(text, "at=", 0);
    nl = strchr(text, '\n');
    if (!nl) return;
    if (sscanf(nl + 1, "%d-%d-%d %d %d", &y, &m, &d, &st, &kc) != 5) return;
    if (y < 2000 || m < 1 || m > 12 || d < 1 || d > 31) return;
    s_pair_y = y;
    s_pair_m = m;
    s_pair_d = d;
    s_pair_steps = (uint16_t) (st < 0 ? 0 : (st > 0xFFFF ? 0xFFFF : st));
    s_pair_kcal = (uint16_t) (kc < 0 ? 0 : (kc > 0xFFFF ? 0xFFFF : kc));
    s_pair_known = true;
    fm_log("pair: loaded");
    fm_log_u("pair: at=", (uint32_t) (s_pair_at < 0 ? 0 : s_pair_at));
    fm_log_u("pair: steps=", (uint32_t) s_pair_steps);
    fm_log_u("pair: kcal=", (uint32_t) s_pair_kcal);
}

/* ------------------------------------------------------------- sync baseline */

static bool same_date(int i, int y, int m, int d) {
    return s_base_year[i] == (uint16_t) y &&
           s_base_month[i] == (uint8_t) m &&
           s_base_day[i] == (uint8_t) d;
}

static int find_base(int y, int m, int d) {
    for (int i = 0; i < s_base_days; i++) {
        if (same_date(i, y, m, d)) return i;
    }
    return -1;
}

static void load_sync_state(void) {
    static char text[8192];
    uint32_t len = 0;
    char path[128];

    s_base_days = 0;
    s_base_last_abs_min = 0;
    profile_path(path, sizeof(path), "sync_state.txt");
    if (!fm_io_read(path, text, sizeof(text) - 1, &len)) {
        fm_log("sync_state.txt not found (first sync)");
        return;
    }
    text[len] = 0;
    s_base_last_abs_min = (int64_t) key_int(text, "last_abs_min=", 0);

    const char *p = text;
    while (*p && s_base_days < 60) {
        const char *e = strchr(p, '\n');
        if (!e) e = p + strlen(p);
        if (p[0] == 'd' && p[1] == ' ') {
            const char *q = p + 2;
            int y = 0, m = 0, d = 0, steps = 0, kcal = 0;
            while (*q >= '0' && *q <= '9') y = y * 10 + (*q++ - '0');
            if (*q == '-') q++;
            while (*q >= '0' && *q <= '9') m = m * 10 + (*q++ - '0');
            if (*q == '-') q++;
            while (*q >= '0' && *q <= '9') d = d * 10 + (*q++ - '0');
            while (*q == ' ') q++;
            while (*q >= '0' && *q <= '9') steps = steps * 10 + (*q++ - '0');
            while (*q == ' ') q++;
            while (*q >= '0' && *q <= '9') kcal = kcal * 10 + (*q++ - '0');
            s_base_year[s_base_days] = (uint16_t) y;
            s_base_month[s_base_days] = (uint8_t) m;
            s_base_day[s_base_days] = (uint8_t) d;
            s_base_steps[s_base_days] = (uint16_t)(steps > 0xFFFF ? 0xFFFF : steps);
            s_base_kcals[s_base_days] = (uint16_t)(kcal > 0xFFFF ? 0xFFFF : kcal);
            s_base_days++;
        }
        p = (*e ? e + 1 : e);
    }
    fm_log_u("sync_state days=", (uint32_t) s_base_days);
    fm_log_u("sync_state last_min=", (uint32_t) s_base_last_abs_min);
}

/* Called only after 0x06 has been fully read and the link closed: commit what was consumed */
static void save_sync_state(void) {
    char buf[4096];
    uint32_t n = 0;
    char path[128];

    /* The baseline must not run into the future: the game derives the next request window
     * from "latest minute in the save -> now", and a future minute makes that gap negative
     * so later syncs ask for almost nothing. The app no longer exports future minutes;
     * this is the belt-and-braces clamp. */
    int64_t now = true_epoch_minute();
    if (s_max_abs_min > now) s_max_abs_min = now;
    n += (uint32_t) snprintf(buf + n, sizeof(buf) - n,
                             "rev=%u\nlast_abs_min=%lld\n",
                             s_rev, (long long) s_max_abs_min);
    OSCalendarTime ct;
    OSTicksToCalendarTime(OSGetTime(), &ct);
    n += (uint32_t) snprintf(buf + n, sizeof(buf) - n,
                             "state=complete\nsynced_at=%04d-%02d-%02d %02d:%02d\n",
                             ct.tm_year, ct.tm_mon + 1, ct.tm_mday, ct.tm_hour, ct.tm_min);
    for (int i = 0; i < s_days && n + 96 < sizeof(buf); i++) {
        n += (uint32_t) snprintf(buf + n, sizeof(buf) - n,
                                 "d %04u-%02u-%02u %u %u\n",
                                 s_year[i], s_month[i], s_day[i],
                                 s_steps[i], s_kcals[i]);
    }
    profile_path(path, sizeof(path), "sync_state.txt");
    if (fm_io_write(path, buf, n, false)) {
        fm_log_u("sync_state saved rev=", s_rev);
        /* Re-entering the sync screen in the same process must use the new baseline,
         * otherwise the data we just sent counts as new again. */
        s_base_days = s_days;
        for (int i = 0; i < s_days && i < 60; i++) {
            s_base_year[i] = s_year[i];
            s_base_month[i] = s_month[i];
            s_base_day[i] = s_day[i];
            s_base_steps[i] = s_steps[i];
            s_base_kcals[i] = s_kcals[i];
        }
        s_base_last_abs_min = s_max_abs_min;
        s_has_new_data = false;
    } else {
        fm_log("sync_state write FAILED");
    }
}

/* Does meter_data.txt hold anything newer than the baseline? Uses the parsed data only. */
static bool compute_has_new_data(void) {
    for (int i = 0; i < s_days; i++) {
        int b = find_base(s_year[i], s_month[i], s_day[i]);
        uint16_t bs = (b >= 0) ? s_base_steps[b] : 0;
        uint16_t bk = (b >= 0) ? s_base_kcals[b] : 0;
        if (s_steps[i] > bs || s_kcals[i] > bk) return true;
    }
    for (int idx = 0; idx < MIN_SLOTS; idx++) {
        if (!s_has_min[idx]) continue;
        int64_t abs_min = s_min_base + idx;
        if (abs_min > s_base_last_abs_min) return true;
    }
    return false;
}

/* read_header_rev() went away with the "wait for upload" logic. Every poll now
 * parses the whole file; that is one local read of at most 300 KB, simpler than
 * "read header then read body" and much harder to catch half-written. */

static void parse_meter_data(void) {
    static char text[MAX_FILE + 1];
    uint32_t len = 0;
    int tz;
    const char *p;
    int64_t today_days;
    bool complete = false;
    int first_nf = -1;   /* number of fields after absMin on the first M line (self-check) */

    s_days = 0;
    s_rev = 0;
    s_max_abs_min = s_base_last_abs_min;
    s_has_new_data = false;
    memset(s_has_min, 0, sizeof(s_has_min));

    /* Re-read the watermark for the routed account on every session */
    pair_load();

    char path[128];
    profile_path(path, sizeof(path), "meter_data.txt");
    if (!fm_io_read(path, text, MAX_FILE, &len)) {
        fm_log("meter_data.txt not found");
        return;
    }
    text[len] = 0;
    s_rev = (uint32_t) key_int_sub(text, "rev=", 0);
    fm_log_u("meter_data bytes=", len);
    fm_log_u("meter_data rev=", s_rev);

    tz = key_int(text, "# tz_offset_min=", 480);
    if (tz < -720 || tz > 840) tz = 480;
    s_tz = tz;

    OSCalendarTime ct;
    OSTicksToCalendarTime(OSGetTime(), &ct);
    today_days = days_from_civil(ct.tm_year, ct.tm_mon + 1, ct.tm_mday);

    /* Timezone: OSGetTime ticks are a local-time base, so now_epoch_minute() is
     * real unix + console timezone, while the header's export_epoch_min is real unix.
     * Export happens when the user taps the button but the sync happens whenever the user
     * feels like it, so the delay leaks in. Therefore:
     *   1) only evaluate when the file was just re-exported (rev changed);
     *   2) persist the result (console_tz.txt) and reuse it after a reboot;
     *   3) treat a one-step (15 min) drift and anything more than 2 h away from the phone's
     *      timezone as contamination and keep the old value.
     * See tz_load() above for the reasoning and the consequences. */
    int64_t tick_min = now_epoch_minute();
    s_export_min = key_int(text, "# export_epoch_min=", 0);
    if (s_export_min <= 0) {
        /* No anchor in the header (old app): fall back to the phone's timezone. */
        if (!s_tz_known) s_console_tz = s_tz;
    } else if (s_rev != s_tz_rev) {
        int64_t diff = tick_min - s_export_min;
        int est = (int)((diff >= 0 ? diff + 7 : diff - 7) / 15) * 15;
        int d_phone = est - s_tz;
        if (d_phone < 0) d_phone = -d_phone;
        if (est < -720 || est > 840) {
            if (!s_tz_known) s_console_tz = s_tz;
            fm_log_u("tz: estimate out of range, keep ", (uint32_t) s_console_tz);
        } else if (d_phone > 120) {
            /* More than 2 h away from the phone: either the console really is in another
             * timezone (out of scope) or the file sat around for hours -- never accept. */
            if (!s_tz_known) s_console_tz = s_tz;
            fm_log_u("tz: estimate too far from phone tz, keep ", (uint32_t) s_console_tz);
        } else if (!s_tz_known) {
            s_console_tz = est;
            fm_log_u("tz: learned ", (uint32_t) s_console_tz);
        } else {
            int d = est - s_console_tz;
            if (d < 0) d = -d;
            if (d >= 30) {
                s_console_tz = est;
                fm_log_u("tz: changed to ", (uint32_t) s_console_tz);
            } else if (d) {
                fm_log_u("tz: ignore 15-min drift, keep ", (uint32_t) s_console_tz);
            }
        }
        /* Remember this rev either way so the same file is not evaluated twice. */
        s_tz_rev = s_rev;
        s_tz_known = true;
        tz_save();
    } else if (!s_tz_known) {
        s_console_tz = s_tz;
    }
    /* Window base = real epoch minute of 00:00 today, console local time */
    s_today_base = today_days * 1440 - s_console_tz;
    s_min_base = s_today_base - (MIN_DAYS - 1) * 1440;

    char cal[64];
    snprintf(cal, sizeof(cal), "console_cal=%04d-%02d-%02d %02d:%02d",
             ct.tm_year, ct.tm_mon + 1, ct.tm_mday, ct.tm_hour, ct.tm_min);
    fm_log(cal);
    fm_log_u("tick_min=", (uint32_t) tick_min);
    fm_log_u("export_min=", (uint32_t) s_export_min);
    fm_log_u("console_tz=", (uint32_t) s_console_tz);
    fm_log_u("true_now=", (uint32_t) true_epoch_minute());
    fm_log_u("min_base=", (uint32_t) s_min_base);
    fm_log_u("base_last=", (uint32_t) s_base_last_abs_min);

    /* line by line: D (day total) / M (minute) */
    p = text;
    while (*p) {
        const char *e = strchr(p, '\n');
        if (!e) e = p + strlen(p);

        if (p[0] == '#' && p[1] == ' ' && p[2] == 'e' &&
            strncmp(p, "# end=1", 7) == 0) {
            complete = true;
        } else if (p[0] == 'D' && p[1] == ' ') {
            if (s_days < 60) {
                const char *q = p + 2;
                int y = 0, m = 0, d = 0;
                while (*q >= '0' && *q <= '9' && q < p + 12) y = y * 10 + (*q++ - '0');
                if (*q == '-') q++;
                while (*q >= '0' && *q <= '9') m = m * 10 + (*q++ - '0');
                if (*q == '-') q++;
                while (*q >= '0' && *q <= '9') d = d * 10 + (*q++ - '0');
                int steps = 0, kcal = 0;
                while (*q == ' ') q++;
                while (*q >= '0' && *q <= '9') steps = steps * 10 + (*q++ - '0');
                while (*q == ' ') q++;
                while (*q >= '0' && *q <= '9') kcal = kcal * 10 + (*q++ - '0');
                s_year[s_days] = (uint16_t) y;
                s_month[s_days] = (uint8_t) m;
                s_day[s_days] = (uint8_t) d;
                s_steps[s_days] = (uint16_t)(steps > 0xFFFF ? 0xFFFF : steps);
                s_kcals[s_days] = (uint16_t)(kcal > 0xFFFF ? 0xFFFF : kcal);
                s_days++;
            }
        } else if (p[0] == 'M' && p[1] == ' ') {
            const char *q = p + 2;
            int64_t absMin = 0;
            while (*q >= '0' && *q <= '9') absMin = absMin * 10 + (*q++ - '0');
            /* Fields after absMin: [steps] mets tag dz.
             * The old parser always read five fields and mapped vals[2]->mets,
             * vals[3]->tag, vals[4]->dz. The extra one landed past the end of the line
             * (0), shifting everything by one slot:
             *   mets <- tag (10/15), tag <- dz (0/1), dz always 0.
             * Verified byte by byte against the save on 2026-11-27: Step1's METs slots held
             * 10/15/20, tag slots 0/1/2 and every height was 0 -- exactly the shifted shape.
             * Consequences:
             *   1) "available altitude" stayed 0 forever (we sent dz=0, and SaveTag only
             *      accepts tag in [14,19] while we sent 0/1);
             *   2) the MET graph only had 1.0-2.0 MET bars (tag read as METs).
             * Now the parser adapts to the real field count: 4 = current, 3 = older. */
            int f[8] = {0};
            int nf = 0;
            for (;;) {
                while (*q == ' ') q++;
                if (!(*q == '-' || (*q >= '0' && *q <= '9'))) break;
                bool neg = false;
                if (*q == '-') { neg = true; q++; }
                int v = 0;
                while (*q >= '0' && *q <= '9') v = v * 10 + (*q++ - '0');
                if (nf < 8) f[nf++] = neg ? -v : v;
            }
            if (first_nf < 0) first_nf = nf;
            if (nf >= 3) {
                int b = (nf >= 4) ? 1 : 0;      /* 4 fields = stepsMin present */
                int idx = (int)(absMin - s_min_base);
                if (idx >= 0 && idx < MIN_SLOTS) {
                    if (absMin > s_max_abs_min) s_max_abs_min = absMin;
                    int mets = f[b];
                    if (mets < 0) mets = 0;
                    if (mets > 253) mets = 253;   /* 254/255 are the 0xFE/0xFF sentinels */
                    s_mets[idx] = (uint8_t) mets;
                    s_tag[idx] = (uint8_t)(f[b + 1] & 0xFF);
                    int dz = f[b + 2];
                    if (dz > 127) dz = 127;
                    if (dz < -120) dz = -120;
                    s_dz[idx] = (int16_t) dz;
                    s_has_min[idx] = true;
                }
            }
        }
        p = (*e ? e + 1 : e);
    }
    fm_log_u("parsed days=", (uint32_t) s_days);
    /* M-line field count: 4 = with stepsMin (current app), 3 = legacy. A different value
     * means the app and the plugin are out of sync. */
    fm_log_u("md fields=", (uint32_t)(first_nf < 0 ? 0 : first_nf));
    if (!complete) fm_log("meter_data incomplete (no # end=1)");
    s_has_new_data = complete && compute_has_new_data();
    fm_log_u("has_new=", s_has_new_data ? 1u : 0u);
}

/* ------------------------------------------------------------- reply building */

static void build_time(uint8_t *out) {
    OSCalendarTime ct;
    OSTicksToCalendarTime(OSGetTime(), &ct);
    out[0] = 0;
    out[1] = (uint8_t)(ct.tm_year % 100);     /* wut: tm_year is the full year */
    out[2] = (uint8_t)(ct.tm_mon + 1);        /* tm_mon is 0-based */
    out[3] = (uint8_t) ct.tm_mday;
    out[4] = (uint8_t) ct.tm_hour;
    out[5] = (uint8_t) ct.tm_min;
}

/* 120 B layout: [day values...][0xFFFF padding][date stamp 3 x u16][0xFFFD]
 *                [0x0000][day count][month][year][0xFFFE]
 * Byte-for-byte identical to a real 0x05/0x06 reply (console B sample:
 * ...0012 000B 001A FFFD 0000 000D 000B 001A FFFE). */
/* 0xFFFF tells the game to skip that day (matching real hardware: days without data are
 * not reported).
 *
 * We send ABSOLUTE totals, not totals minus sync_state.
 * Measured on 2026-11-27 (second sync of the same day): at 12:28 we reported 3530 steps /
 * 166 kcal and the save held exactly 3530/166; at 15:40 we sent only the delta (922/43)
 * and the save became 922/43 (4452/209 appears nowhere in the save), with "transferred"=0
 * and "today"=43. So the game stores the reported value as *the meter's running total for
 * that day* and only adds the positive difference to its own ledger (a real meter reports
 * its own daily total every time).
 * Deltas therefore always lose data when a day is synced twice: the second delta is smaller
 * than what was reported before, the difference goes negative and is clamped to 0.
 * Resending absolutes is idempotent (difference 0) and restores the real-meter semantics of
 * "transferred" and "available steps". Config key dayabs switches back for A/B. */
static uint16_t day_value(int i, bool kcal) {
    int b = find_base(s_year[i], s_month[i], s_day[i]);
    uint16_t cur = kcal ? s_kcals[i] : s_steps[i];
    uint16_t old = (b >= 0) ? (kcal ? s_base_kcals[b] : s_base_steps[b]) : 0;

    /* Watermark: days before the pairing are not reported at all (0xFFFF makes the
     * game skip them and keep whatever it has), and the pairing day only reports the
     * increment since the snapshot. */
    if (s_pair_known) {
        int c = pair_cmp_day(s_year[i], s_month[i], s_day[i]);
        if (c < 0) return 0xFFFF;
        if (c == 0) {
            uint16_t snap = kcal ? s_pair_kcal : s_pair_steps;
            cur = (cur > snap) ? (uint16_t) (cur - snap) : (uint16_t) 0;
            old = 0;
        }
    }

    if (cur > 0xFFF9) cur = 0xFFF9;             /* stay clear of the 0xFFFE/0xFFFF sentinels */
    if (fm_day_abs()) {
        if (cur == 0 && old == 0) return 0xFFFF;  /* nothing at all: skip the day */
        return cur;
    }
    if (cur <= old) return 0xFFFF;
    uint32_t d = (uint32_t) cur - old;
    return (uint16_t)(d > 0xFFFF ? 0xFFFF : d);
}

static uint16_t build_u16_stream(uint8_t *out, uint16_t size, bool kcal) {
    uint16_t vpos = 0;
    if (size < 26) return size;
    memset(out, 0xFF, size);

    uint16_t base = (uint16_t)(size - 24);
    uint16_t limit = base;

    /* Game anchoring, RPX-verified 2026-12-14 (SaveU16Data__ 0233a738 / SaveCalorie
     * 02339cb0): the first segment's entry 0 is anchored on the console's TODAY --
     * yesterday while the clock is before 03:00 -- and SaveCalorie walks the entries
     * front to back, storing each non-0xFFFF value into the anchor day and stepping the
     * anchor back ONE DAY per non-0xFFFF entry; 0xFFFF entries are skipped WITHOUT
     * consuming a day. The game never reads the per-day date stamp on the first segment
     * (a real meter always reports today's running total, so entry 0 is always today).
     * A compacted ledger (entry 0 = newest day with data) therefore shifts every day +1
     * whenever the newest ledger day is not today: measured 12/14 with no upload yet
     * that day, ledger 12-13 (5971/511) surfaced on the 12/14 widget and 12-12 on 12/13.
     * So the layout must be ABSOLUTE-DATE aligned: slot p = anchor day - p. Paired days
     * without data report 0x0000 (a real meter reports every day once paired); 0xFFFF
     * stays only before the pairing / before the ledger's oldest day, where the game
     * must keep what it already has. */
    OSCalendarTime ct;
    OSTicksToCalendarTime(OSGetTime(), &ct);
    int64_t anchor = days_from_civil(ct.tm_year, ct.tm_mon + 1, ct.tm_mday);
    if (ct.tm_hour < 3) anchor -= 1;            /* the game's 03:00 day boundary */
    int ay, am, ad;
    civil_from_days(anchor, &ay, &am, &ad);

    /* Coverage floor: days older than the ledger's oldest row stay 0xFFFF even when the
     * pairing watermark is missing, so the game's pre-FakeMeter history is never touched. */
    int64_t oldest = (s_days > 0)
        ? days_from_civil(s_year[s_days - 1], s_month[s_days - 1], s_day[s_days - 1])
        : anchor + 1;                            /* empty ledger: report nothing */

    for (uint16_t p = 0; p * 2 + 2 <= limit; p++) {
        if (anchor - (int64_t) p < oldest) break; /* before the ledger: keep 0xFFFF */
        int y, m, d;
        civil_from_days(anchor - (int64_t) p, &y, &m, &d);
        int j = find_ledger_day(y, m, d);
        uint16_t v;
        if (j >= 0) {
            v = day_value(j, kcal);
            if (v == 0xFFFF) {
                /* day_value's 0xFFFF means "skip" only for pre-pairing days; a found
                 * ledger day with no increment (0/0, or delta mode without increase)
                 * must still consume its day slot, so report 0 instead -- otherwise
                 * every older entry shifts one day into the future again. */
                if (s_pair_known && pair_cmp_day(y, m, d) < 0) break;
                v = 0;
            }
        } else {
            /* No ledger row for this day: 0 once paired, 0xFFFF before the pairing. */
            if (s_pair_known && pair_cmp_day(y, m, d) < 0) break;
            v = 0;
        }
        out[vpos++] = (uint8_t)(v >> 8);
        out[vpos++] = (uint8_t)(v & 0xFF);
    }
    /* date stamp: anchored on the game's anchor day (today, or yesterday before 03:00) */
    uint16_t y = (uint16_t) ay, m = (uint16_t) am, d = (uint16_t) ad;
    uint16_t w[12];
    w[0] = 0; w[1] = 0; w[2] = 0;            /* 0,0,0 */
    w[3] = d; w[4] = m; w[5] = (uint16_t)(y % 100);
    w[6] = 0xFFFD;
    w[7] = 0;
    w[8] = (uint16_t) s_days;                /* number of days that carry data */
    w[9] = m; w[10] = (uint16_t)(y % 100);
    w[11] = 0xFFFE;
    for (int i = 0; i < 12; i++) {
        out[base + i * 2]     = (uint8_t)(w[i] >> 8);
        out[base + i * 2 + 1] = (uint8_t)(w[i] & 0xFF);
    }
    return size;
}

/* Minute streams: newest first (index 0 = this sync, index i = i minutes ago).
 * The game's SaveMETs loop writes back from the current minute downwards while walking
 * the expanded index, so expanded[0] must be "now" -> the stream is newest-first.
 * The expander skips 0xFF/0xFE without consuming a minute slot, so the stream must not
 * contain holes: otherwise the active minutes get squeezed into the last N minutes and the
 * whole timeline shifts. A real meter reports every minute of the window -- net METs 0..14
 * while resting (median ~3), ~0 asleep, capture-verified 2026-12-12 -- and so do we: minutes
 * without an M line get the rest default, and
 * minutes older than the baseline are re-sent unchanged (SaveTag de-duplicates on
 * old==0xFF, and rewriting METs/ALT with the same value is harmless).
 * Altitude zero deltas are run-length encoded as [N, 0x00] (N <= 251, longer runs split);
 * a literal 0x00 would be swallowed as a run.
 *
 * The important one: a u8 stream must NEVER contain 0xFC / 0xFD.
 * SAMUP_SaveU8Data (0x023397dc) treats those as DAY SEPARATORS:
 *   1) it scans the buffer from the front, truncates the stream at the first hit, and only
 *      continues with the next segment when the requested length is exactly 0x2760
 *      (10080, a full week) -- otherwise it just returns;
 *   2) SAMUP_GetDatePos (0x02339a38) then searches backwards for 0xFC/0xFD and takes
 *      "position - 13" as the start of the date block, so expansion stops there.
 * The old build capped the run counter at 253 = 0xFD; the 1494-minute stream of 2026-11-25
 * hit 0xFD at byte 21, the altitude stream was cut to 8..21 values and the in-game
 * "altitude change" stayed 0 forever.
 * Another layer: the run counter must not be 0xFA / 0xFB either.
 * The altitude expander SAMUP_SaveHeight reads 0xFA as "+127 extension"
 * and 0xFB as "-120 extension": when either follows a value, that value is no longer
 * standalone but merged into the previous one (v+127 / v-120) *and one byte is not
 * consumed*, shifting the rest of the stream by one slot.
 * We emit [run count N, 0x00], so if a positive value happens to be followed by N=251 it is
 * read as v-120 (negative), the following 0x00 becomes a spurious empty minute and every
 * altitude after it is wrong. SaveTag only accumulates minutes with height >= 0, hence
 * "available altitude" stays 0 and the curve hugs the floor.
 * The 825-minute stream of 2026-11-26 had exactly `01 FB 00` at byte 42.
 * => cap the counter at 249 (0xF9). Splitting a long run into three costs nothing.
 * METs / Tag streams: SaveMETs and SaveTag use the SAME expander as SaveHeight
 * (verified in the RPX): a value byte followed by 0x00 is a zero-run ([N,0x00] = N
 * minutes of value 0), 0xFE/0xFF are skipped without consuming a minute slot, and a
 * leading 0x00 is dropped. A literal 0x00 in the stream is therefore catastrophic:
 * "00 00" (two sleep minutes, tag 0) collapses into ZERO minutes and every older day
 * of the window shifts forward, so climb tags land on minutes whose height is 0 and
 * SaveTag's [14,19] accumulator (old==0xFF && height valid) never fires. On a
 * 4355-minute Friday->Monday sync this deleted ~1490 minutes: only the newest day
 * stayed aligned (its climb was credited) while Sat/Sun were compressed, shifted by
 * +439/+360 min and partially left unwritten (0xFF). The game therefore recognized
 * 64 m of climb instead of 185 m.
 * => zero-runs are now RLE-encoded for ALL three streams ([N,0x00], N<=249, split as
 *    needed) and the tail is padded with 0xFF, so the expander reproduces exactly
 *    `size` minutes regardless of how many zero minutes the data contains. */
#define ALT_RUN_MAX 249

static uint16_t alt_flush_zeros(uint8_t *out, uint16_t w, uint16_t size, uint32_t *zrun) {
    while (*zrun && w + 2 <= size) {
        uint32_t n = *zrun > ALT_RUN_MAX ? ALT_RUN_MAX : *zrun;
        out[w++] = (uint8_t) n;
        out[w++] = 0;
        *zrun -= n;
    }
    *zrun = 0;
    return w;
}

static uint16_t build_minute_stream(uint8_t *out, uint16_t size, uint8_t kind) {
    int64_t now = true_epoch_minute();
    uint16_t w = 0;
    uint32_t zrun = 0;
    uint32_t nact = 0;
    /* All three minute streams share the game's zero-run expander (see block comment
     * above): literal 0x00 bytes are forbidden, zero-runs go out as [N,0x00] pairs and
     * the tail is 0xFF-padded (0xFF is skipped by the expander without consuming a
     * minute, so the expanded length stays exactly `size`). */
    bool rle = (kind == CMD_ALT || kind == CMD_TAG || kind == CMD_METS);

    for (uint16_t i = 0; i < size; i++) {
        int64_t abs_min = now - (int64_t) i;
        int idx = (int)(abs_min - s_min_base);
        bool have = (idx >= 0 && idx < MIN_SLOTS && s_has_min[idx]);
        /* Watermark: minutes before the pairing instant are reported as rest, they
         * produce no altitude and never enter SaveTag's [14,19] window. */
        if (have && s_pair_known && abs_min < s_pair_at) have = false;
        uint8_t v;
        if (have) nact++;
        if (kind == CMD_METS) {
            /* the app already stores mets as METs x 10 (22 = 2.2 METs), do not scale again */
            v = have ? s_mets[idx] : 20;
        } else if (kind == CMD_TAG) {
            v = have ? s_tag[idx] : 2;
            /* the fallback must not land on 0xFC/0xFD either: use 0xF9 */
            if (v == 0xFC || v == 0xFD || v == 0xFE || v == 0xFF) v = 0xF9;
        } else {
            int dz = have ? s_dz[idx] : 0;
            if (dz > 127) dz = 127;
            if (dz < -120) dz = -120;          /* -120 encodes as 0x7F+120 = 0xF7, staying clear of 0xFA/0xFB */
            if (dz > 0) v = (uint8_t) dz;
            else if (dz < 0) v = (uint8_t)(0x7F - dz);
            else v = 0;
        }
        if (rle) {
            if (v == 0) { zrun++; continue; }
            if (zrun) w = alt_flush_zeros(out, w, size, &zrun);
        }
        if (w < size) out[w++] = v;
    }
    if (rle) {
        w = alt_flush_zeros(out, w, size, &zrun);
        while (w < size) out[w++] = 0xFF;
    }

    /* Self-check: 0xFC/0xFD/0xFE would be read as separators or padding, i.e. the stream is
     * truncated. Must always be 0; anything else means the encoder leaked again. */
    uint32_t bad = 0;
    for (uint16_t i = 0; i < w; i++) {
        uint8_t b = out[i];
        if (b == 0xFC || b == 0xFD || b == 0xFE) bad++;
    }
    fm_log_u("stream kind=", (uint32_t) kind);
    fm_log_u("stream bytes=", (uint32_t) w);
    fm_log_u("stream act=", nact);
    fm_log_u("stream zleft=", zrun);
    fm_log_u("stream badctl=", bad);
    return size;
}

static void build_read(uint8_t cmd, uint16_t size) {
    if (!size) {
        if (cmd == CMD_IDENT) size = 9;
        else if (cmd == CMD_TIME) size = 6;
        else if (cmd == CMD_KCAL || cmd == CMD_STEPS) size = LOG_1DAY;
        else size = 1440;
    }
    if (size > MAX_READ) size = MAX_READ;

    uint16_t outlen = size;
    switch (cmd) {
        case CMD_IDENT:
            if (s_has_ids && !s_probe_unowned) {
                memcpy(s_read_buf, s_user, 4);
                memcpy(s_read_buf + 4, s_samu, 4);
                s_read_buf[8] = s_flag;
            } else {
                memset(s_read_buf, 0xFF, size);     /* unpaired / probe: 9 x FF */
            }
            break;
        case CMD_TIME:
            build_time(s_read_buf);
            break;
        case CMD_METS:
        case CMD_ALT:
        case CMD_TAG:
            outlen = build_minute_stream(s_read_buf, size, cmd);
            break;
        case CMD_KCAL:
            build_u16_stream(s_read_buf, size, true);
            break;
        case CMD_STEPS:
            build_u16_stream(s_read_buf, size, false);
            break;
        default:
            memset(s_read_buf, 0xFF, size);
            break;
    }

    /* XOR the payload with 0xAA (the frame header stays plain) */
    for (uint16_t i = 0; i < outlen; i++) s_read_buf[i] ^= SCRAMBLE;

    s_read_len = outlen;
    s_read_off = 0;
    s_reading = true;
    s_read_final = false;
    s_read_cmd = cmd;
}

static void send_next_chunk(void) {
    uint16_t remain = (uint16_t)(s_read_len - s_read_off);
    if (remain == 0) { s_read_final = true; return; }

    /* Derive the chunk gap from the number of chunks requested so the total time of each
     * stream lands near the target: 2900 B = 6 chunks -> 250 ms, 10080 B = 20 chunks ->
     * 75 ms, small packets capped at 300 ms. Even 300 ms is far below the game's 500 ms
     * inter-chunk timeout. */
    uint16_t blocks = (uint16_t)((s_read_len + MAX_CHUNK - 1) / MAX_CHUNK);
    uint32_t delay = IR_CHUNK_DELAY_MIN_MS;
    if (blocks > 1) {
        delay = IR_STREAM_TARGET_MS / blocks;
        if (delay < IR_CHUNK_DELAY_MIN_MS) delay = IR_CHUNK_DELAY_MIN_MS;
        if (delay > IR_CHUNK_DELAY_MAX_MS) delay = IR_CHUNK_DELAY_MAX_MS;
    }
    OSSleepTicks(OSMillisecondsToTicks(delay));

    uint16_t n = remain > MAX_CHUNK ? MAX_CHUNK : remain;
    static uint8_t buf[MAX_CHUNK + 1];
    bool final = (uint16_t)(s_read_off + n) >= s_read_len;
    /* Measured: meter-to-host data frames only carry F0 (not last) / F1 (last), never F4.
     * F4 only appears in host-to-meter commands (the F4 seen earlier was a recv field in a
     * long header). */
    buf[0] = final ? IRCU_WAIT_ACK_FIN : IRCU_WAIT_ACK;
    memcpy(buf + 1, s_read_buf + s_read_off, n);
    s_read_off = (uint16_t)(s_read_off + n);
    s_read_final = final;

    queue_ircu(buf, (uint16_t)(n + 1), 1);
}

/* ------------------------------------------------------------- persisting writes */

static void path_bank(char *out, const char *dir, int idx) {
    uint32_t n = 0;
    const char *p = dir;
    while (*p) out[n++] = *p++;
    out[n++] = '/';
    out[n++] = 'b';
    out[n++] = 'a';
    out[n++] = 'n';
    out[n++] = 'k';
    if (idx >= 10) {
        out[n++] = (char) ('0' + (idx / 10) % 10);
        out[n++] = (char) ('0' + idx % 10);
    } else {
        out[n++] = (char) ('0' + idx);
    }
    out[n++] = '.';
    out[n++] = 'b';
    out[n++] = 'i';
    out[n++] = 'n';
    out[n] = 0;
}

/* Switch the whole meter to another account mid-session (the game switched users
 * in-game). Re-reads that account's Step0, points the profile dir at it, rebuilds the
 * session state and keeps current.txt in sync so the app shows who is actually served. */
static bool reroute_account(uint32_t account) {
    fm_route_info ri;
    if (!fm_route_probe_one(account, &ri)) {
        fm_log("switch: Step0 unreadable, keep current route");
        return false;
    }
    char profile[96];
    snprintf(profile, sizeof(profile), FM_DIR "/users/u%08X", account);
    fm_io_mkdir(profile);
    meter_set_profile(profile, &ri);

    /* the old user's queue/read state must not leak into the new one */
    s_q_head = s_q_tail = s_q_count = 0;
    s_reading = false;
    s_seen_steps06 = false;
    s_has_new_data = false;
    s_answer_session = false;
    s_silence_rest = false;
    meter_init();
    /* keep the app's pairing-state file in step with the account we now serve */
    write_pairstate(s_has_ids ? 2 : (s_samu_registered ? 1 : 0));

    /* current.txt mirrors main.c's appstart write */
    char buf[192];
    if (ri.step0_found) {
        snprintf(buf, sizeof(buf),
                 "account_id=%08X\n"
                 "save_data_id=%u\n"
                 "save_data_id_hex=%08X\n"
                 "samu_registered=%d\n"
                 "title=%08X\n",
                 ri.account_id, ri.save_data_id, ri.save_data_id,
                 (int) ri.samu_registered, ri.title_lo);
    } else {
        snprintf(buf, sizeof(buf),
                 "account_id=00000000\n"
                 "save_data_id=0\n"
                 "save_data_id_hex=00000000\n"
                 "samu_registered=0\n"
                 "title=%08X\n",
                 (uint32_t) (OSGetTitleID() & 0xFFFFFFFFu));
    }
    fm_io_write(FM_DIR "/current.txt", buf, (uint32_t) strlen(buf), false);

    fm_overlay_text(fm_lang() == 0 ? "User switched"
                                   : "\xE5\xB7\xB2\xE5\x88\x87\xE6\x8F\x9B\xE7\x94\xA8\xE6\x88\xB6");
                    /* 已切換用戶 */
    s_overlay_live = true;
    fm_log_u("switch: rerouted to u", account);
    return true;
}

/* The rest of a pairing session after we rerouted to an already-paired account is
 * ignored: the game got its 0x80 ACK, but silence from here on aborts the pairing
 * before it can reset the baseline / overwrite the healthy account. */
static void silence_rest_of_session(void) {
    s_answer_session = false;
    s_silence_rest = true;
    s_q_head = s_q_tail = s_q_count = 0;
    s_reading = false;
}

static void apply_write(void) {
    uint8_t *d = s_write_buf;
    for (uint16_t i = 0; i < s_write_len; i++) d[i] ^= SCRAMBLE;

    switch (s_write_cmd) {
        case CMD_SET_IDENT:
            if (s_write_len >= 9) {
                uint32_t uid = be32(d);
                if (s_save_data_id && uid != s_save_data_id) {
                    /* The game switched users in-game: 0x80 is the first place the new
                     * user becomes visible. Reroute FIRST so nothing lands in the wrong
                     * profile dir. */
                    uint32_t target = 0;
                    bool known = fm_route_find_by_saveid(uid, &target);
                    int st = known ? fm_route_pairstate(target) : -1;
                    fm_log_u("switch: 0x80 save=", uid);
                    if (known && st == 0) {
                        /* unpaired target: genuine fresh pairing, apply it into the new dir */
                        if (reroute_account(target)) {
                            memcpy(s_user, d, 4);
                            memcpy(s_samu, d + 4, 4);
                            s_flag = (d[8] == 0xFF) ? 0x00 : d[8];
                            s_has_ids = true;
                            save_ids();
                            fm_route_idmap_update(target, uid, 2);
                            s_probe_unowned = false;
                            s_ident_rejects = 0;
                            s_force_intercept = false;
                            fm_capture_pt_reset_rejects();
                            fm_log("switch: fresh pairing applied to the new user");
                        } else {
                            silence_rest_of_session();
                        }
                    } else if (st == 1 || st == 2) {
                        /* already paired (physical or fake): never let the pairing flow
                         * complete -- it would reset the baseline / overwrite the healthy
                         * account. Refuse silently; the next session serves normally
                         * (fake) or passes through to the real meter (physical). */
                        if (reroute_account(target)) {
                            fm_route_idmap_update(target, uid, st);
                            s_probe_unowned = false;
                            s_ident_rejects = 0;
                            s_force_intercept = false;
                            fm_capture_pt_reset_rejects();
                        }
                        silence_rest_of_session();
                    } else {
                        /* unknown saveDataID (user created after appstart): behave as
                         * before, save the pairing into the currently routed dir */
                        memcpy(s_user, d, 4);
                        memcpy(s_samu, d + 4, 4);
                        s_flag = (d[8] == 0xFF) ? 0x00 : d[8];
                        s_has_ids = true;
                        save_ids();
                        fm_route_idmap_update(s_account_id, uid, 2);
                        fm_log("saved ids.bin + profile.json (unknown save id, kept route)");
                    }
                } else {
                    memcpy(s_user, d, 4);
                    memcpy(s_samu, d + 4, 4);
                    s_flag = (d[8] == 0xFF) ? 0x00 : d[8];
                    s_has_ids = true;
                    save_ids();
                    fm_route_idmap_update(s_account_id, uid, 2);
                    fm_log("saved ids.bin + profile.json");
                }
            }
            break;
        case CMD_SET_TIME:
            /* kept for pairing compatibility only; 0x01 uses system time and is not persisted */
            fm_log("skip time.bin");
            break;
        case CMD_SET_PERSONAL:
            if (s_write_len >= 15) {
                char path[128];
                /* 0x85 PersonalData, 15 bytes (layout verified byte-for-byte against the
                 * REAL meter capture, meter_capture.log 2026-11 sessions: the game sends
                 * the identical frame to real hardware, 0xAA-scrambled on the wire):
                 *   byte0     metabolism (u8, observed 0x7C=124 constant; the APK kcal
                 *             formula reproduces the game's own day totals only with 124)
                 *   byte1..2  daily calorie goal (u16 BE) -- 0xFFFF when unset; the old
                 *             code read d+2 (0xB2FF=45823), a one-byte offset error
                 *   byte13..14 average kcal (u16 BE) -- the pre-0.9.3 code read it at d+26
                 * RPX-verified 2026-12-14 (SetPersonalData__11SAMUProcessFv 02330cb4):
                 *   goal==0 in the profile encodes as 0xFFFF on the wire; the 0xFF-forcing
                 *   variant of the sender is only used for pet accounts (isPet), and the
                 *   frame is queued in EVERY receive session, not just on goal delivery. */
                int32_t met = (int32_t) d[0];
                int32_t goal = to_dec(d + 1, 2);
                int32_t avg = to_dec(d + 13, 2);
                /* Goal-change hint: because 0x85 re-arrives in every session, "goal set"
                 * may only fire when the value actually differs from the stored one --
                 * and only while the waiting hint is up (a data transfer or pairing
                 * keeps its own message). */
                uint8_t prev[15];
                uint32_t plen = 0;
                int32_t prev_goal = -1;
                profile_path(path, sizeof(path), "personal.bin");
                if (fm_io_read(path, prev, sizeof(prev), &plen) && plen >= 3)
                    prev_goal = (int32_t) to_dec(prev + 1, 2);
                profile_path(path, sizeof(path), "personal.bin");
                fm_io_write(path, d, 15, false);
                fm_log_u("saved personal met=", (uint32_t) met);
                fm_log_u("saved personal goal=", (uint32_t) goal);
                fm_log_u("saved personal avg=", (uint32_t) avg);
                if (goal != 0xFFFF && goal != prev_goal) {
                    /* deferred to session end (see meter_on_disconnect) so it never
                     * covers the "transferring data" message */
                    s_goal_last = goal;
                    s_goal_changed = true;
                    fm_log("overlay: goal changed (deferred to session end)");
                }
            }
            break;
        case CMD_SET_MII:
            if (s_write_len == 400 && s_write_arg < 8) {
                char path[128];
                char dir[128];
                profile_dir(dir, sizeof(dir), "mii");
                fm_io_mkdir(dir);
                path_bank(path, dir, (int) s_write_arg);
                fm_io_write(path, d, 400, false);
                fm_log_u("saved bank=", s_write_arg);
            }
            break;
        case CMD_SET_LOCALIZE:
            /* a fake meter has no LCD and the game never reads localisation back: ACK only */
            fm_log_u("skip localize=", s_write_arg);
            break;
        case CMD_SET_MIIINFO:
            {
                char path[128];
                profile_path(path, sizeof(path), "miiinfo.bin");
                fm_io_write(path, d, s_write_len, false);
                fm_log("saved miiinfo.bin");
            }
            break;
        case CMD_UNPAIR: {
            /* Real timing: F4 F0 -> F2 Ack -> F1 with one data byte -> F3; this branch fires on
             * the last frame. This is the in-game "cancel pairing" path; "delete pedometer"
             * sends no IR at all and is handled by meter_refresh_route() reading SAMUID=0
             * from Step0. Both paths share clear_unpaired_state(). */
            fm_log("unpair: game requested, purging user data");
            clear_unpaired_state();
            break;
        }
        default:
            break;
    }
    s_write_len = 0;
}

/* ------------------------------------------------------------- state machine */

/* OSGetTime ticks start at 2000-01-01; converted to ms this is only used to compare gaps */
static uint64_t now_ms(void) {
    return OSTicksToMilliseconds(OSGetTime());
}

void meter_init(void) {
    s_q_head = s_q_tail = s_q_count = 0;
    s_connected = false;
    s_reading = false;
    s_days = 0;
    s_has_ids = false;
    s_unpaired_cleared = false;
    s_seen_steps06 = false;
    s_has_new_data = false;
    s_answer_session = false;
    s_poll_count = 0;
    s_last_poll_ms = 0;
    s_prev_connect_ms = 0;
    s_overlay_live = false;
    s_goal_changed = false;
    s_silence_rest = false;
    s_probe_unowned = false;
    s_ident_rejects = 0;
    s_force_intercept = false;
    s_silent_conns = 0;
    s_saw_ident = s_saw_other = s_saw_write = false;

    /* timezone: prefer the persisted value, estimate once on the first meter_data parse */
    s_tz_known = false;
    s_tz_rev = 0;
    if (!tz_load()) fm_log("console_tz.txt not found (will estimate once)");

    load_sync_state();

    /* first sweep stale profiles of other accounts, then handle the current one */
    if (s_route_ok) sweep_stale_accounts();

    /* flag=0 alone is NOT "unpaired" (fresh fake pairings keep flag=0 until the first
     * transfer); only a genuinely stale pair may be purged */
    if (s_route_ok && s_stale_pair) {
        clear_unpaired_state();
        s_unpaired_cleared = true;
        return;
    }
    load_ids();
    if (s_has_ids && s_save_data_id && be32(s_user) != s_save_data_id) {
        s_has_ids = false;
        fm_log("init: saveDataID mismatch, treat unpaired");
    }
}

/* CONNECT: decides whether the game gets to see a pedometer this round.
 *
 * Real hardware (capture meter_capture1120-2.log): with no meter present the game loops
 *   CONNECT(result=0) -> RECV(1000 ms timeout, size=0) -> DISCONNECT
 * about every 1.1 s with no error dialog. So "nothing new" simply does the same: CONNECT
 * succeeds as usual, but not a single packet is queued and the host times itself out --
 * that is what "do not answer the game" means.
 *
 * We only answer when there is new data (or the meter is not paired yet), and then we wait
 * the 1.5 s BEFORE queueing, so this CONNECT call really spends 1.5 s discovering the meter.
 * Upstream IRCUConnect uses timeout+1000 and only starts counting after we return, so
 * blocking inside those 1.5 s does not trip its timeout (see TECHNICAL.md, "IR call chain"). */
void meter_on_connect(void) {
    uint64_t t = now_ms();

    /* A long silence followed by a CONNECT means the user reopened the sync screen: reset the allowance */
    if (s_prev_connect_ms && t - s_prev_connect_ms > POLL_RESET_GAP_MS) {
        s_poll_count = 0;
        s_last_poll_ms = 0;
    }
    s_prev_connect_ms = t;

    s_connected = true;
    s_q_head = s_q_tail = s_q_count = 0;
    s_reading = false;
    s_seen_steps06 = false;
    s_answer_session = false;
    s_silence_rest = false;
    s_saw_ident = s_saw_other = s_saw_write = false;
    s_session_reparsed = false;
    s_goal_changed = false;
    fm_overlay_init();

    /* not paired yet: always answer, otherwise the user can never pair */
    bool need_pair = !s_has_ids;

    /* probe mode: the game rejected our meter twice, so it is now using another user.
     * Answer as an unowned meter (9 x FF identity) to make the game offer pairing --
     * the 0x80 that follows reveals the target account and apply_write reroutes. */
    if (s_probe_unowned) {
        s_answer_session = true;
    }

    /* release-and-listen bookkeeping: answering sessions reset the streak */
    if (s_answer_session) s_silent_conns = 0;
    else s_silent_conns++;

    if (s_probe_unowned) {
        fm_overlay_text(fm_lang() == 0 ? "Identifying meter..."
                                       : "\xE8\xAD\x98\xE5\x88\xA5\xE8\xA8\x88\xE6\xAD\xA5\xE5\x99\xA8...");
                    /* 識別計步器... */
        s_overlay_live = true;
        fm_log("connect: probe mode, answering as unowned");
        OSSleepTicks(OSMillisecondsToTicks(SYNC_PRE_DELAY_MS));
        uint8_t b = IRCU_ACK_FINAL;
        queue_ircu(&b, 1, 4);
        return;
    }

    if (need_pair) {
        s_answer_session = true;
    } else {
        uint32_t interval = s_poll_count < POLL_FAST_MAX ? POLL_FAST_MS : POLL_SLOW_MS;
        bool due = (!s_last_poll_ms) || (t - s_last_poll_ms >= interval);
        if (due) {
            /* Only accept a complete file (header tag end=1): a half-uploaded file fails
             * validation here and the next poll simply retries, so the game is never fed
             * half a day. */
            parse_meter_data();
            s_last_poll_ms = t;
            s_poll_count++;
            fm_log_u("poll new=", s_has_new_data ? 1u : 0u);
            fm_log_u("poll count=", (uint32_t) s_poll_count);
        }
        s_answer_session = s_has_new_data;
        /* v0.9.4 rev3: without new data the plugin is completely silent -- the game sees
         * "no meter", exactly like a real Fit Meter whose button was not pressed. The
         * calorie goal (0x85) rides the first data session after the next upload. */
    }

    if (!s_answer_session) {
        /* silent: queue nothing, the game's RECV times out and retries (same as "no meter").
         * Re-drawing the same text on every retry is harmless and keeps the hint alive;
         * the 8 s idle clear removes it once the user leaves the sync screen. */
        fm_overlay_text(fm_lang() == 0
            ? "No new data, waiting for phone upload..."
            : "\xE6\xB2\xA1\xE6\x9C\x89\xE6\x96\xB0\xE6\x95\xB8\xE6\x93\x9A\xEF\xBC\x8C\xE7\xAD\x89\xE5\xBE\x85\xE6\x89\x8B\xE6\xA9\x9F\xE4\xB8\x8A\xE8\xBC\x89...");
                /* 没有新數據，等待手機上載... */
        s_overlay_live = true;
        fm_log("connect: silent (no new data)");
        return;
    }

    /* let the host discover the meter first, then hand over the reply */
    if (need_pair) {
        fm_overlay_text(fm_lang() == 0 ? "Pairing Fit Meter..."
                                       : "\xE9\x85\x8D\xE5\xAF\xBE\xE8\xA8\x88\xE6\xAD\xA9\xE5\x99\xA8...");
                  /* 配対計歩器... */
    } else {
        fm_overlay_text(fm_lang() == 0 ? "New data received, transferring data..."
                                       : "\xE5\x8F\x96\xE5\xBE\x97\xE6\x96\xB0\xE6\x95\xB8\xE6\x93\x9A\xEF\xBC\x8C\xE8\xBB\xA2\xE9\x80\x81\xE4\xB8\xAD...");
                  /* 取得新數據，転送中... */
    }
    s_overlay_live = true;
    fm_log(need_pair ? "connect: pairing, pre-delay"
                     : "connect: new data, pre-delay");
    OSSleepTicks(OSMillisecondsToTicks(SYNC_PRE_DELAY_MS));

    uint8_t b = IRCU_ACK_FINAL;
    queue_ircu(&b, 1, 4);
    fm_log(s_has_ids ? "connect: paired" : "connect: unpaired");
    fm_log_u("connect has_new=", s_has_new_data ? 1u : 0u);
}

void meter_on_disconnect(void) {
    /* Only when 0x06's last ACK arrived and the link closed has the game fully consumed
     * this snapshot. Cancelling early or reading only 0x00 leaves the baseline untouched,
     * so data that was never persisted is not marked as synced. */
    if (s_connected && s_seen_steps06 && s_has_ids) {
        save_sync_state();
    }

    /* Goal-change hint: 0x85 rides every receive-type session, so under the
     * physical-meter model it arrives inside a data session -- showing it only after
     * the session ends keeps the "transferring data" message intact. */
    if (s_goal_changed) {
        char msg[64];
        if (fm_lang() == 0)
            snprintf(msg, sizeof(msg), "Goal set: %d kcal", s_goal_last);
        else
            snprintf(msg, sizeof(msg),
                     "\xE7\x9B\xAE\xE6\xA8\x99\xE5\xB7\xB2\xE8\xA8\xAD\xE5\xAE\x9A: %d kcal",
                     s_goal_last);                   /* 目標已設定: N kcal (JIS-safe glyphs) */
        fm_overlay_text(msg);
        s_overlay_live = true;
        s_goal_changed = false;
        fm_log("overlay: goal changed shown");
    }

    /* (v0.9.4) The old auto probe-arming -- two identity-only sessions in a row, then
     * answer as an unowned meter to lure the pairing flow -- served the abandoned
     * in-game user switching and is retired. With courtesy sessions now answering
     * routinely, routine identity-only polls must never arm it. The passthrough sniffer
     * can still force an intercept from outside (meter_set_force_intercept); such a
     * forced session that ends without any pairing write was a false alarm (or the user
     * declined pairing): give the link back, the sniffer re-arms. */
    if (s_saw_other || s_saw_write) {
        /* the game engaged with the meter: whatever it is, it accepted us */
        if (s_probe_unowned) fm_log("session accepted: probe mode off");
        s_probe_unowned = false;
    } else if (s_saw_ident && !s_saw_other && !s_saw_write && s_force_intercept) {
        s_force_intercept = false;
        fm_capture_pt_reset_rejects();
        fm_log("forced intercept ended without pairing write: released");
    }
    s_ident_rejects = 0;
    s_saw_ident = s_saw_other = s_saw_write = false;

    s_connected = false;
    s_reading = false;
    s_q_head = s_q_tail = s_q_count = 0;
    /* silent sessions (every timeout lands here) keep the hint, otherwise it blinks 10x in 10 s */
    if (s_answer_session) {
        fm_overlay_blank();
        s_overlay_live = false;
    }
    s_answer_session = false;
}

/* Heartbeat, driven by the VPADRead hook in main.c.
 * One job: the game has stopped asking for the meter, so erase "No new data, waiting..."
 * and reset the polling allowance (the next visit re-reads the SD immediately).
 * That keeps the hint from blinking during a silent session while still clearing it when
 * the user wanders back to the main menu. */
void meter_idle_tick(void) {
    if (!s_overlay_live) return;
    if (!s_prev_connect_ms) return;
    if (s_connected && s_answer_session) return;   /* transfer in progress, do not interfere */
    if (now_ms() - s_prev_connect_ms < IDLE_CLEAR_MS) return;

    fm_overlay_blank();
    s_overlay_live = false;
    s_poll_count = 0;
    s_last_poll_ms = 0;
    fm_log("idle: no connect 8s, overlay cleared");
}

/* Only a real answer counts as connected: during silent polling we report 0 to the upper
 * layer (no meter), matching the empty sessions (flags=0x00/0x01) in real captures. */
bool meter_is_connected(void) { return s_connected && s_answer_session; }
bool meter_has_data(void)     { return s_q_count > 0; }

uint16_t meter_pop_reply(uint8_t *out, uint16_t out_size) {
    if (!s_q_count) return 0;
    uint16_t n = s_q_len[s_q_head];
    if (n > out_size) n = out_size;
    memcpy(out, s_q[s_q_head], n);
    s_q_head = (uint8_t)((s_q_head + 1) % Q_SLOTS);
    s_q_count--;
    return n;
}

void meter_on_host_packet(const uint8_t *packet, uint16_t len) {
    const uint8_t *pl = NULL;
    uint16_t plen = parse_packet(packet, len, &pl);
    if (!plen) return;

    uint8_t t = pl[0];

    if (t == IRCU_RETRANSMIT) {
        if (s_last_reply_len) queue_push(s_last_reply, s_last_reply_len);
        return;
    }

    if (t == IRCU_SEND && plen >= 4) {
        /* after a mid-session reroute to an already-paired account the rest of the
         * pairing sequence is ignored (see apply_write CMD_SET_IDENT) */
        if (s_silence_rest) return;
        uint8_t cmd = pl[1];
        uint16_t arg = (uint16_t)((pl[2] << 8) | pl[3]);
        s_session = packet[1];
        if (cmd & 0x80) {
            s_saw_write = true;
            s_write_cmd = cmd;
            s_write_arg = arg;
            s_write_len = 0;
            queue_ack(false, 0);
        } else {
            if (cmd == CMD_IDENT) {
                s_saw_ident = true;
                meter_refresh_route();
                /* No sleep here any more. Whether to answer was decided at CONNECT
                 * and the 1.5 s was spent before replying; this must return immediately or
                 * the host hits its 1000 ms timeout. */
            } else {
                s_saw_other = true;
            }
            if (!s_session_reparsed) {
                /* Fresh parse before the first data read is served: the CONNECT-time
                 * poll may have parsed the file before the phone's upload landed
                 * (2026-12-12 20:26: the game read yesterday's snapshot, got a flat
                 * MET-20 band and shifted day rows). Serving time is the last chance
                 * to catch the upload that raced us. */
                s_session_reparsed = true;
                parse_meter_data();
                fm_log("read: fresh parse before serving");
            }
            build_read(cmd, (uint16_t)(arg ? arg : 0));
            fm_log_u("read cmd=", (uint32_t) cmd);
            fm_log_u("read arg=", (uint32_t) arg);
            send_next_chunk();
        }
        return;
    }

    if (t == IRCU_WAIT_ACK || t == IRCU_WAIT_ACK_FIN) {
        uint16_t n = (uint16_t)(plen - 1);
        if ((uint32_t) s_write_len + n <= sizeof(s_write_buf)) {
            memcpy(s_write_buf + s_write_len, pl + 1, n);
            s_write_len = (uint16_t)(s_write_len + n);
        } else {
            fm_log_u("write overflow cmd=", (uint32_t) s_write_cmd);
            fm_log_u("write overflow len=", (uint32_t) (s_write_len + n));
            s_write_len = 0;                 /* overflow guard: drop this chunk */
        }
        bool final = (t == IRCU_WAIT_ACK_FIN);
        queue_ack(final, 0);
        if (final) apply_write();
        return;
    }

    if (t == IRCU_ACK) {
        if (s_reading && !s_read_final) send_next_chunk();
        return;
    }

    if (t == IRCU_ACK_FINAL) {
        if (s_reading && s_read_final) {
            fm_log_u("read done cmd=", (uint32_t) s_read_cmd);
            if (s_read_cmd == CMD_STEPS) s_seen_steps06 = true;
            uint8_t b = IRCU_ACK_FINAL;
            queue_ircu(&b, 1, 4);
            s_reading = false;
        }
        return;
    }
}

/* ---- in-game user switch: gate helpers (see meter.h) ---- */

bool meter_physical_active(void) {
    /* routed account registers a real meter and we hold no fake ids for it:
     * the IR link belongs to the physical meter */
    return s_samu_registered && !s_has_ids;
}

bool meter_force_intercept(void) {
    return s_force_intercept;
}

void meter_set_force_intercept(bool on) {
    if (s_force_intercept != on) {
        s_force_intercept = on;
        fm_log_u("force intercept ", on ? 1u : 0u);
    }
}

/* Called by main.c at CONNECT: after RELEASE_AFTER_SILENT silent sessions, hand the link
 * to the real hardware for this one session (see the block comment at s_silent_conns). */
bool meter_take_release(void) {
    if (s_silent_conns < RELEASE_AFTER_SILENT) return false;
    s_silent_conns = 0;
    fm_log("release: silent streak, passthrough for one session");
    return true;
}

/* Called after a released (passthrough) session: the sniffer captured the real meter's
 * identity reply; reroute to the account that owns this saveDataID. A physical target
 * keeps the gate off by itself (meter_physical_active), a fake target resumes serving. */
bool meter_reroute_to_saveid(uint32_t uid) {
    uint32_t target = 0;
    if (!uid || !fm_route_find_by_saveid(uid, &target)) return false;
    if (uid == s_save_data_id) return true;          /* already the routed account */
    if (!reroute_account(target)) return false;
    s_silent_conns = 0;
    fm_log_u("release: rerouted by real-meter identity, u", target);
    return true;
}
