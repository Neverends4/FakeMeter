#include "route.h"
#include "fm_io.h"

#include <coreinit/filesystem_fsa.h>
#include <coreinit/title.h>
#include <coreinit/debug.h>
#include <nn/act.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

/* Raw FSA reads/writes need 0x40-aligned buffers (measured with fm_io: unaligned buffers
 * create the file but reads/writes fail; stdio works because devoptab bounces through an
 * aligned buffer). Stack buffers do not qualify, so route through an aligned static one. */
static uint8_t s_iobuf[0x80] __attribute__((aligned(64)));
static FSAStat s_stat __attribute__((aligned(64)));

static uint32_t be32(const uint8_t *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) |
           ((uint32_t) p[2] << 8) | (uint32_t) p[3];
}

/* Raw FSA reads fail in some game processes; fm_io already proved stdio's fs: devoptab
 * works. Step0.dat lives on storage_usb01/storage_mlc01 and fs: maps /vol just as well. */
static bool stdio_read_file(const char *path, void *buf, uint32_t cap,
                            uint32_t *out_len) {
    char fs_path[800];
    snprintf(fs_path, sizeof(fs_path), "fs:%s", path);
    FILE *f = fopen(fs_path, "rb");
    if (!f) return false;
    uint32_t n = (uint32_t) fread(buf, 1, cap, f);
    fclose(f);
    if (out_len) *out_len = n;
    return n > 0;
}

static bool file_mtime(const char *path, FSAFileHandle client, uint64_t *out_mtime) {
    memset(&s_stat, 0, sizeof(s_stat));
    if (FSAGetStat(client, path, &s_stat) == FS_ERROR_OK) {
        *out_mtime = s_stat.modified;
        return true;
    }
    char fs_path[800];
    snprintf(fs_path, sizeof(fs_path), "fs:%s", path);
    struct stat s;
    if (stat(fs_path, &s) == 0) {
        *out_mtime = (uint64_t) s.st_mtime;
        return true;
    }
    return false;
}

static bool read_file(FSAFileHandle client, const char *path, void *buf,
                      uint32_t cap, uint32_t *out_len) {
    FSAFileHandle h = 0;
    memset(&s_stat, 0, sizeof(s_stat));

    FSError rc = FSAGetStat(client, path, &s_stat);
    if (rc == FS_ERROR_OK) {
        rc = FSAOpenFileEx(client, path, "r", (FSMode) 0x600,
                           FS_OPEN_FLAG_NONE, 0, &h);
        if (rc == FS_ERROR_OK) {
            uint32_t n = s_stat.size;
            if (n > cap) n = cap;
            if (n <= sizeof(s_iobuf)) {
                rc = FSAReadFile(client, s_iobuf, n, 1, h, 0);
                FSACloseFile(client, h);
                if (rc == FS_ERROR_OK) {
                    memcpy(buf, s_iobuf, n);
                    if (out_len) *out_len = n;
                    return true;
                }
            } else {
                FSACloseFile(client, h);
            }
        }
    }
    return stdio_read_file(path, buf, cap, out_len);
}

static bool try_title(FSAFileHandle client, const char *root,
                      uint32_t title_hi, uint32_t title_lo,
                      uint32_t account, fm_route_info *out) {
    char path[256];
    char line[160];
    uint8_t step0[0x100];
    uint32_t len = 0;

    snprintf(path, sizeof(path),
             "/vol/%s/usr/save/%08X/%08X/user/%08X/Step0.dat",
             root, title_hi, title_lo, account);

    if (!read_file(client, path, step0, sizeof(step0), &len)) {
        snprintf(line, sizeof(line), "route: %s u%08X Step0 unreadable", root, account);
        fm_log(line);
        return false;
    }
    if (len < 0x4B) {
        snprintf(line, sizeof(line), "route: %s u%08X Step0 short len=%u", root, account, (unsigned) len);
        fm_log(line);
        return false;
    }
    if (memcmp(step0, "STEP0005", 8) != 0) {
        snprintf(line, sizeof(line), "route: %s u%08X Step0 header mismatch", root, account);
        fm_log(line);
        return false;
    }

    out->save_data_id = be32(step0 + 0x3B);
    out->samuid = be32(step0 + 0x47);
    /* Registration state lives at profile +0x34/+0x36 (file 0x40/0x41): 03 08 for a live
     * meter, all zero after "delete pedometer". SAMUID (+0x47) is only a session counter
     * and survives deletion, so it must not be used here (2026-12-09 analysis of the
     * 80000003/06/07 saves pulled over FTP).
     * CAVEAT (2026-12-09, console A): a FRESH fake pairing also leaves flag=0 -- the game
     * only sets it later (probably at the first data transfer). flag=0 alone therefore
     * means nothing; see eval_pair_state(). */
    out->paired_flag = step0[0x40] != 0 || step0[0x41] != 0;
    out->samu_registered = out->paired_flag;
    out->step0_found = true;

    /* transfer records at +0x90: wiped by pairing-complete and by "delete pedometer",
     * filled in by every data transfer. Non-zero = this account has synced at least once
     * since the last wipe, i.e. it is alive whatever the flag says. */
    out->x90_present = false;
    if (len >= 0xD0) {
        for (uint32_t i = 0x90; i < 0xD0; i++) {
            if (step0[i]) { out->x90_present = true; break; }
        }
    }
    out->step0_mtime = 0;
    file_mtime(path, client, &out->step0_mtime);

    /* Mii name: UTF-16BE at +0x0C, up to 10 chars, NUL-terminated */
    int k = 0;
    for (int i = 0; i < 10; i++) {
        uint16_t c = (uint16_t) ((step0[0x0C + 2 * i] << 8) | step0[0x0D + 2 * i]);
        if (c == 0) break;
        out->mii_name[k++] = (c >= 0x20 && c < 0x7F) ? (char) c : '?';
    }
    out->mii_name[k] = 0;

    snprintf(line, sizeof(line), "route: %s u%08X save=%08X samuid=%08X paired=%d",
             root, account, out->save_data_id, out->samuid, (int) out->paired_flag);
    fm_log(line);
    return true;
}

/* Decide whether a flag-less account is "meter deleted in game" or "freshly fake-paired,
 * flag not yet set by the game".
 *
 * Evidence (console A, 2026-12-09): Renne paired with the fake meter in game, the user
 * quit before any data transfer -> flag=0, yet the pairing is real. Deleting the meter is
 * a LATER rewrite of Step0, so:
 *   stale  = flag=0 AND our ids.bin valid AND Step0 mtime is well after ids.bin mtime
 *            AND the +0x90 transfer records are wiped (deletion clears them).
 *   alive  = flag set, or transfer records present, or Step0 written around pairing time.
 * Without a usable mtime we assume alive (never delete on uncertainty). */
static void eval_pair_state(FSAFileHandle client, const char *sd_base, fm_route_info *ri) {
    ri->ids_valid = false;
    ri->stale_pair = false;
    if (ri->paired_flag) { ri->ids_valid = true; ri->stale_pair = false; return; }
    /* note: for flag-set accounts ids_valid is filled by the caller when it cares; here we
     * only need the flag-less case, but reading ids anyway keeps callers simple. */
    char path[768];
    snprintf(path, sizeof(path), "%s/ids.bin", sd_base);
    uint8_t ids[9];
    uint32_t n = 0;
    ri->ids_valid = read_file(client, path, ids, sizeof(ids), &n) && n == 9 &&
                    !(be32(ids) == 0xFFFFFFFFu && be32(ids + 4) == 0xFFFFFFFFu);
    if (!ri->ids_valid) return;

    /* alive on stronger evidence alone */
    if (ri->x90_present) return;

    uint64_t ids_mt = 0;
    if (!file_mtime(path, client, &ids_mt) || !ri->step0_mtime) return;
    /* deletion rewrites Step0 long after pairing wrote ids.bin; pairing-time writes land
     * within seconds. 300 s margin, and the transfer records must be wiped. */
    if (ri->step0_mtime > ids_mt + 300) {
        ri->stale_pair = true;
        fm_log("route: flag=0, Step0 rewritten after pairing, records wiped -> stale");
    }
}

/* nn::act may return 0 forever inside this plugin (the game's account service is not
 * exposed to plugins). Fallback: scan users/u<account> on the SD card and pick the profile
 * that has meter_data.txt/profile.json AND whose ids.bin user matches Step0's saveDataID.
 * With several candidates we refuse to guess (a newer mtime does not mean the current
 * player, and feeding the wrong one makes the game report a "wrong pedometer"). */
static uint32_t probe_sd_profiles(FSAFileHandle client, uint32_t title_hi,
                                  uint32_t title_lo, fm_route_info *out) {
    uint32_t best = 0;
    uint64_t best_time = 0;
    int candidates = 0;
    char line[160];

    for (uint32_t account = 0x80000000u; account <= 0x8000000Fu; account++) {
        char base[256], path[768];
        snprintf(base, sizeof(base),
                 "/vol/external01/wiiu/fake_meter/users/u%08X", account);

        uint64_t mtime = 0;
        bool has_upload = false;

        snprintf(path, sizeof(path), "%s/meter_data.txt", base);
        uint64_t t = 0;
        if (file_mtime(path, client, &t)) {
            has_upload = true;
            if (t > mtime) mtime = t;
        }
        snprintf(path, sizeof(path), "%s/profile.json", base);
        t = 0;
        if (file_mtime(path, client, &t)) {
            has_upload = true;
            if (t > mtime) mtime = t;
        }
        if (!has_upload) {
            /* if both mtime probes fail, fall back to existence: a readable ids.bin counts as a profile */
            uint8_t ids[9];
            uint32_t n = 0;
            snprintf(path, sizeof(path), "%s/ids.bin", base);
            if (read_file(client, path, ids, sizeof(ids), &n) && n == 9) {
                has_upload = true;
                fm_log("route: mtime unavailable, ids.bin existence fallback");
            }
        }
        if (!has_upload) continue;

        fm_route_info tmp;
        memset(&tmp, 0, sizeof(tmp));
        tmp.account_id = account;
        tmp.title_hi = title_hi;
        tmp.title_lo = title_lo;
        bool found = try_title(client, "storage_usb01", title_hi, title_lo, account, &tmp);
        if (!found)
            found = try_title(client, "storage_mlc01", title_hi, title_lo, account, &tmp);
        if (!found) continue;

        uint8_t ids[9];
        uint32_t ids_len = 0;
        snprintf(path, sizeof(path), "%s/ids.bin", base);
        if (!read_file(client, path, ids, sizeof(ids), &ids_len) || ids_len != 9) {
            snprintf(line, sizeof(line), "route: u%08X ids.bin unreadable", account);
            fm_log(line);
            continue;
        }
        if (be32(ids) != tmp.save_data_id) {
            snprintf(line, sizeof(line), "route: u%08X ids user %08X != save %08X",
                     account, be32(ids), tmp.save_data_id);
            fm_log(line);
            continue;
        }

        candidates++;
        if (mtime >= best_time) {
            best = account;
            best_time = mtime;
            *out = tmp;
        }
    }

    if (candidates > 1) {
        snprintf(line, sizeof(line),
                 "route: %d SD profiles match, no authoritative account, refuse to guess",
                 candidates);
        fm_log(line);
        memset(out, 0, sizeof(*out));
        return 0;
    }
    if (best) {
        snprintf(line, sizeof(line), "route: sd pick u%08X save=%08X", best, out->save_data_id);
        fm_log(line);
    }
    return best;
}

bool fm_route_probe(fm_route_info *out) {
    if (!out) return false;
    memset(out, 0, sizeof(*out));

    /* the game already initialised the account service; Initialize/Finalize only refcount */
    nn::act::Initialize();
    uint32_t account = (uint32_t) nn::act::GetPersistentId();
    fm_log_u("route: act primary=", account);

    /* The current slot is not always bound yet and GetPersistentId() returns 0.
     * Try the current slot, then the default slot; only enumerate slots when there is a
     * single account, to avoid landing in somebody else's save. */
    if (!account) {
        uint8_t slot = nn::act::GetSlotNo();
        if (slot) account = (uint32_t) nn::act::GetPersistentIdEx(slot);
        fm_log_u("route: act slotno=", slot);
        fm_log_u("route: act slot=", account);
    }
    if (!account) {
        uint8_t slot = nn::act::GetDefaultAccount();
        if (slot) account = (uint32_t) nn::act::GetPersistentIdEx(slot);
        fm_log_u("route: act default=", account);
    }
    if (!account && nn::act::GetNumOfAccounts() == 1) {
        for (uint8_t slot = 0; slot < 12; slot++) {
            uint32_t id = (uint32_t) nn::act::GetPersistentIdEx(slot);
            if (id) { account = id; break; }
        }
        fm_log_u("route: act enum=", account);
    }
    nn::act::Finalize();
    fm_log_u("route: act account=", account);

    uint64_t title = OSGetTitleID();
    out->title_hi = (uint32_t) (title >> 32);
    out->title_lo = (uint32_t) (title & 0xFFFFFFFFu);

    FSAInit();
    FSAFileHandle client = FSAAddClient(NULL);
    if (!client) {
        fm_log("route: FSAAddClient failed");
        return false;
    }

    if (!account) {
        account = probe_sd_profiles(client, out->title_hi, out->title_lo, out);
    }
    if (!account) {
        fm_log("route: nn::act=0 and no usable SD profile");
        FSADelClient(client);
        memset(out, 0, sizeof(*out));
        return false;
    }

    out->account_id = account;
    bool ok = out->step0_found;
    /* the running game lives on USB; digital copies/other consoles use MLC. Read-only. */
    if (!ok) ok = try_title(client, "storage_usb01", out->title_hi, out->title_lo, account, out);
    if (!ok) ok = try_title(client, "storage_mlc01", out->title_hi, out->title_lo, account, out);
    if (ok) {
        char sd_base[128];
        snprintf(sd_base, sizeof(sd_base), "/vol/external01/" FM_DIR "/users/u%08X", account);
        eval_pair_state(client, sd_base, out);
    }

    FSADelClient(client);
    if (!ok) {
        char line[96];
        snprintf(line, sizeof(line), "route: no Step0 for account %08X", account);
        fm_log(line);
        memset(out, 0, sizeof(*out));
    }
    return ok;
}

/* Read Step0 once for a known account without touching nn::act (exit path) */
extern "C" bool fm_route_probe_one(uint32_t account, fm_route_info *out) {
    if (!out || !account) return false;
    memset(out, 0, sizeof(*out));

    uint64_t title = OSGetTitleID();
    out->title_hi = (uint32_t) (title >> 32);
    out->title_lo = (uint32_t) (title & 0xFFFFFFFFu);
    out->account_id = account;

    FSAInit();
    FSAFileHandle client = FSAAddClient(NULL);
    if (!client) {
        fm_log("probe_one: FSAAddClient failed");
        return false;
    }
    bool ok = try_title(client, "storage_usb01", out->title_hi, out->title_lo, account, out);
    if (!ok) ok = try_title(client, "storage_mlc01", out->title_hi, out->title_lo, account, out);
    if (ok) {
        char sd_base[128];
        snprintf(sd_base, sizeof(sd_base), "/vol/external01/" FM_DIR "/users/u%08X", account);
        eval_pair_state(client, sd_base, out);
    }
    FSADelClient(client);
    return ok;
}

/* Scan every profile and report accounts whose save no longer registers a meter.
 * See route.h -- the trigger was "delete the meter, switch console user, and the deleted
 * account never gets cleaned up". */
extern "C" int fm_route_stale_accounts(uint32_t *out, int max) {
    if (!out || max <= 0) return 0;

    uint64_t title = OSGetTitleID();
    uint32_t thi = (uint32_t) (title >> 32);
    uint32_t tlo = (uint32_t) (title & 0xFFFFFFFFu);

    FSAInit();
    FSAFileHandle client = FSAAddClient(NULL);
    if (!client) {
        fm_log("sweep: FSAAddClient failed");
        return 0;
    }

    uint32_t missing[16];
    int n = 0, n_missing = 0, readable = 0;

    for (uint32_t account = 0x80000000u; account <= 0x8000000Fu; account++) {
        char base[256], path[768];
        snprintf(base, sizeof(base),
                 "/vol/external01/wiiu/fake_meter/users/u%08X", account);

        /* no ids.bin, or already 9 x FF (cleaned last time): no need to look at the save */
        uint8_t ids[9];
        uint32_t ilen = 0;
        snprintf(path, sizeof(path), "%s/ids.bin", base);
        if (!read_file(client, path, ids, sizeof(ids), &ilen) || ilen != 9) continue;
        if (be32(ids) == 0xFFFFFFFFu && be32(ids + 4) == 0xFFFFFFFFu) continue;

        fm_route_info tmp;
        memset(&tmp, 0, sizeof(tmp));
        bool found = try_title(client, "storage_usb01", thi, tlo, account, &tmp);
        if (!found) found = try_title(client, "storage_mlc01", thi, tlo, account, &tmp);

        if (!found) {
            if (n_missing < 16) missing[n_missing++] = account;
            continue;
        }
        readable++;
        eval_pair_state(client, base, &tmp);
        if (tmp.stale_pair && n < max) out[n++] = account;
    }

    if (readable > 0) {
        /* at least one save was readable, so FSA works and "cannot read" really means "gone" */
        for (int i = 0; i < n_missing && n < max; i++) out[n++] = missing[i];
    } else if (n_missing > 0) {
        fm_log_u("sweep: no Step0 readable, skipped=", (uint32_t) n_missing);
    }

    FSADelClient(client);
    return n;
}

/* Enumerate all accounts for the config menu; only called in the menu process */
extern "C" int fm_act_list(fm_act_user *out, int max) {
    if (!out || max <= 0) return 0;
    nn::act::Initialize();
    int n = (int) nn::act::GetNumOfAccounts();
    int got = 0;
    for (int slot = 1; slot <= n && got < max; slot++) {
        uint32_t id = (uint32_t) nn::act::GetPersistentIdEx((uint8_t) slot);
        if (!id) continue;
        int16_t wname[11];
        memset(wname, 0, sizeof(wname));
        nn::act::GetMiiNameEx(wname, (uint8_t) slot);
        out[got].account = id;
        int k = 0;
        for (int i = 0; i < 11 && wname[i] != 0; i++) {
            out[got].name[k++] = (wname[i] >= 0x20 && wname[i] < 0x7F)
                                     ? (char) wname[i] : '?';
        }
        out[got].name[k] = 0;
        got++;
    }
    nn::act::Finalize();
    return got;
}

/* Write users/uXXXXXXXX/pairstate.bin for every account so the Android app can tell the
 * three pairing states apart without touching the save itself:
 *   0 = the game registers no meter for this account ("not paired")
 *   1 = a physical meter is registered and we have no ids.bin for it ("physical paired")
 *   2 = our fake meter is paired (valid ids.bin)                        ("fake paired")
 * Physical-only accounts also get a profile.json refresh (name/save ids straight from
 * Step0), so the app can show the real Mii name instead of "User 80000003".
 * Accounts whose Step0 cannot be read keep whatever state file they already have. */
extern "C" void fm_route_write_states(void) {
    uint64_t title = OSGetTitleID();
    uint32_t thi = (uint32_t) (title >> 32);
    uint32_t tlo = (uint32_t) (title & 0xFFFFFFFFu);

    FSAInit();
    FSAFileHandle client = FSAAddClient(NULL);
    if (!client) {
        fm_log("states: FSAAddClient failed");
        return;
    }

    /* 00000000 is the console's default-user placeholder, never a real player: drop the
     * directory so it stops showing up in the app's user list. */
    {
        char d[64];
        snprintf(d, sizeof(d), FM_DIR "/users/u00000000");
        if (fm_io_remove(d))
            fm_log("states: removed default-user dir u00000000");
    }

    for (uint32_t account = 0x80000000u; account <= 0x8000000Fu; account++) {
        char base[96], path[256], line[160];
        snprintf(base, sizeof(base), FM_DIR "/users/u%08X", account);

        fm_route_info tmp;
        memset(&tmp, 0, sizeof(tmp));
        bool found = try_title(client, "storage_usb01", thi, tlo, account, &tmp);
        if (!found) found = try_title(client, "storage_mlc01", thi, tlo, account, &tmp);
        if (!found) continue;                     /* no save -> keep previous state */

        /* three states with the freshness fix: a flag-less account with valid ids.bin is
         * a fresh fake pairing (state 2) unless it looks genuinely deleted (stale_pair) */
        char base_sd[128];
        snprintf(base_sd, sizeof(base_sd), "/vol/external01/%s", base);
        eval_pair_state(client, base_sd, &tmp);
        uint8_t state;
        if (tmp.paired_flag)    state = tmp.ids_valid ? 2 : 1;
        else if (tmp.ids_valid) state = tmp.stale_pair ? 0 : 2;
        else                    state = 0;
        snprintf(path, sizeof(path), "%s/pairstate.bin", base);
        fm_io_write(path, &state, 1, false);

        /* feed the saveDataID -> account map used by the in-game user-switch reroute */
        if (tmp.save_data_id)
            fm_route_idmap_update(account, tmp.save_data_id, (int) state);

        if (state == 1) {
            /* physical-only: refresh profile.json so the app shows the Mii name */
            fm_io_mkdir(base);
            char json[256];
            snprintf(json, sizeof(json),
                     "{\"account_id\":\"%08X\",\"save_data_id\":%u,\"save_data_id_hex\":\"%08X\","
                     "\"samu_id\":%u,\"samu_id_hex\":\"%08X\",\"mii_name\":\"%s\"}\n",
                     account, tmp.save_data_id, tmp.save_data_id,
                     tmp.samuid, tmp.samuid, tmp.mii_name);
            snprintf(path, sizeof(path), "%s/profile.json", base);
            fm_io_write(path, json, (uint32_t) strlen(json), false);
        }
        if (state == 0 && tmp.ids_valid) {
            /* stale fake pairing: the sweep purges it; just note it here */
            snprintf(line, sizeof(line), "states: u%08X unregistered (stale ids)", account);
            fm_log(line);
        }
    }

    FSADelClient(client);
}

/* ------------------------------------------------------------ saveDataID -> account map */
/* Built at appstart (fm_route_write_states reads every account's Step0 anyway) and queried
 * from the 0x80 handler when the game switches users in-game. O(n) over <=16 entries is
 * microseconds -- safe inside the SEND hook (1000 ms timeout). */
#define FM_IDMAP_MAX 16
typedef struct {
    uint32_t save_id;
    uint32_t account;
    int      state;    /* 0 unpaired / 1 physical / 2 fake */
} fm_idmap_entry;
static fm_idmap_entry s_idmap[FM_IDMAP_MAX];
static int s_idmap_n;

extern "C" bool fm_route_find_by_saveid(uint32_t save_id, uint32_t *out_account) {
    for (int i = 0; i < s_idmap_n; i++) {
        if (s_idmap[i].save_id == save_id) {
            if (out_account) *out_account = s_idmap[i].account;
            return true;
        }
    }
    return false;
}

extern "C" int fm_route_pairstate(uint32_t account) {
    for (int i = 0; i < s_idmap_n; i++)
        if (s_idmap[i].account == account) return s_idmap[i].state;
    return -1;
}

extern "C" void fm_route_idmap_update(uint32_t account, uint32_t save_id, int state) {
    if (!account || !save_id) return;
    for (int i = 0; i < s_idmap_n; i++) {
        if (s_idmap[i].account == account) {
            s_idmap[i].save_id = save_id;
            s_idmap[i].state   = state;
            return;
        }
        if (s_idmap[i].save_id == save_id) {
            /* saveDataID re-used by a different account (save recreated): rebind it */
            s_idmap[i].account = account;
            s_idmap[i].state   = state;
            return;
        }
    }
    if (s_idmap_n < FM_IDMAP_MAX) {
        s_idmap[s_idmap_n].save_id = save_id;
        s_idmap[s_idmap_n].account = account;
        s_idmap[s_idmap_n].state   = state;
        s_idmap_n++;
    }
}
