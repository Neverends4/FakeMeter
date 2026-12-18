/*
 * FakeMeter — virtual Fit Meter for Wii Fit U (Aroma plugin).
 *
 * Takes over the console's IRDA side of the pedometer link and answers the
 * game's FIT METER command set from a text file the phone app writes over FTP.
 * See ../README.md for usage and ../TECHNICAL.md for the protocol and the reasoning.
 *
 * Responsibilities of this file:
 *   - hook CONNECT / SEND / RECEIVE / DISCONNECT so the GamePad IR hardware is
 *     never touched;
 *   - route to a per-account profile directory (users/u<account>/) using
 *     nn::act::GetPersistentId() plus Step0.dat's saveDataID/SAMUID;
 *   - keep the Aroma config menu in sync (per-user intercept switch, capture);
 *   - heartbeat: any frame that reads the GamePad proves the game is still
 *     alive, a long silence after a CONNECT means the user left the sync screen.
 *
 * Profile directory layout (per Wii U account):
 *   sd:/wiiu/fake_meter/users/u<account>/
 *     meter_data.txt  profile.json   ids.bin      personal.bin
 *     sync_state.txt  pair.txt       owner.json   miiinfo.bin
 *     mii/bank0..7.bin
 *   sd:/wiiu/fake_meter/current.txt, console_tz.txt, fakemeter.log
 */
#include <coreinit/debug.h>
#include <coreinit/title.h>
#include <nsysccr/irda.h>
#include <vpad/input.h>
#include <vpadbase/base.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <wups.h>

#include "fm_capture.h"
#include "fm_config.h"
#include "fm_io.h"
#include "fm_overlay.h"
#include "fm_savedump.h"
#include "meter.h"
#include "route.h"

WUPS_PLUGIN_NAME("FakeMeter");
WUPS_PLUGIN_DESCRIPTION("Virtual Fit Meter: account/saveDataID routing, capture pairing and serve meter_data.txt.");
WUPS_PLUGIN_VERSION("v0.9.4");
WUPS_PLUGIN_AUTHOR("Wii Fit U Localization Project");
WUPS_PLUGIN_LICENSE("MIT");

WUPS_USE_WUT_DEVOPTAB();
/* Without this line every WUPSStorageAPI_* call returns -0xF0 (NOT_INITIALIZED) and
 * all per-user switches silently fall back to true, i.e. a user you disabled is
 * intercepting again after a reboot. It installs the INIT_STORAGE hook that wires
 * the storage backend to sd:/wiiu/environments/aroma/plugins/config/FakeMeter.json. */
WUPS_USE_STORAGE("FakeMeter");

static const uint64_t kWiiFitUTitles[] = {
    0x0005000010102200ULL,   /* JPN */
    0x0005000010102300ULL,   /* USA (the build this project targets) */
    0x0005000010102400ULL,   /* EUR */
};
#define TITLE_COUNT (sizeof(kWiiFitUTitles) / sizeof(kWiiFitUTitles[0]))

static bool s_active;
static uint32_t s_account;      /* account the plugin is currently routed to */
static bool s_gate_latch;       /* decided at CONNECT, held until DISCONNECT so a mid-session
                                   reroute never flips the gate under the game's feet */

/* Per-user gate: an unchecked user passes straight through to the real IR link.
 * A physical-only account must NOT be intercepted either -- the real meter owns the link.
 * Exception: the passthrough sniffer saw identity-only sessions (the game rejected the
 * real meter, i.e. it switched to another user in-game), so we intercept once and let the
 * 0x80 pairing write reveal the target (meter_set_force_intercept). */
static bool fm_gate_on(void) {
    if (!s_active || !fm_intercept_enabled(s_account)) return false;
    if (meter_physical_active() && !meter_force_intercept()) return false;
    return true;
}

/* Capture only makes sense on the passthrough path: when we intercept, the traffic we
 * see is our own fabrication, not a real Fit Meter's. */
static bool fm_capture_on(void) {
    return fm_capture_switch() && !fm_gate_on();
}

/* This wut build does not export __init_wut_thread and plugins never take that path. */
void __init_wut_thread(void) {}

static void write_current_txt(const fm_route_info *ri) {
    char buf[192];
    if (ri && ri->step0_found) {
        snprintf(buf, sizeof(buf),
                 "account_id=%08X\n"
                 "save_data_id=%u\n"
                 "save_data_id_hex=%08X\n"
                 "samu_registered=%d\n"
                 "title=%08X\n",
                 ri->account_id, ri->save_data_id, ri->save_data_id,
                 (int) ri->samu_registered, ri->title_lo);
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
}

/* ------------------------------------------------------------- IR takeover */

/* appstart runs before the game initialises nn::act, so GetPersistentId() can return 0.
 * Probe again when the game actually opens a CCR connection and switch the profile dir. */
static void retry_route_if_needed(void) {
    if (!s_active || meter_route_ready()) return;

    fm_route_info ri;
    if (!fm_route_probe(&ri)) {
        fm_log("route retry: still no usable profile");
        return;
    }

    char profile[96];
    snprintf(profile, sizeof(profile), FM_DIR "/users/u%08X", ri.account_id);
    fm_io_mkdir(profile);
    meter_set_profile(profile, &ri);
    write_current_txt(&ri);
    meter_init();
    s_account = ri.account_id;

    fm_log("=== route retry ok ===");
    fm_log_u("account=", ri.account_id);
    fm_log_u("save_id=", ri.save_data_id);
    fm_log_u("samu_reg=", ri.samu_registered ? 1u : 0u);
    fm_log_u("gate=", fm_intercept_enabled(s_account) ? 1u : 0u);
}

DECL_FUNCTION(int32_t, CCRCDCPerIrdaControl,
              CCRCDCDestination dest, void *request, uint32_t requestSize,
              void *response, uint32_t responseSize) {
    uint8_t cmd = request ? *(uint8_t *) request : 0xFFu;

    /* CONNECT re-evaluates the gate for the coming session (per-user switch, physical
     * state, sniffed rejections); every other call holds the latched decision so a
     * mid-session reroute never flips the gate under the game's feet. */
    bool gate = (cmd == CCR_IRDA_COMMAND_CONNECT) ? fm_gate_on() : s_gate_latch;

    if (!gate || !request || !response) {
        int32_t ret = real_CCRCDCPerIrdaControl(dest, request, requestSize, response, responseSize);
        /* Passthrough: capture on demand (cheap boolean check when disabled). The pt
         * observer runs regardless: it is what detects an in-game user switch while a
         * physical meter owns the link. */
        fm_capture_hook(!gate, request, requestSize, response, responseSize, ret);
        fm_capture_pt_observe(request, requestSize, response, responseSize);
        /* a released session ended: if the real meter identified itself, reroute to the
         * account that owns it (keeps current.txt and the baselines consistent) */
        if (!gate && request) {
            uint32_t uid;
            if (*(uint8_t *) request == CCR_IRDA_COMMAND_DISCONNECT &&
                fm_capture_pt_take_uid(&uid)) {
                meter_reroute_to_saveid(uid);
            }
        }
        return ret;
    }

    switch (cmd) {
        case CCR_IRDA_COMMAND_CONNECT: {
            CCRCDCIrdaConnectReply *rep = (CCRCDCIrdaConnectReply *) response;
            if (responseSize >= sizeof(CCRCDCIrdaConnectReply)) rep->result = 0;
            fm_capture_pt_reset_session();
            /* physical meter on the link + repeated identity-only sessions: the game has
             * switched to a user without a physical meter -- intercept once so the 0x80
             * pairing write reveals the target account */
            if (fm_capture_pt_rejected() && meter_physical_active()) {
                meter_set_force_intercept(true);
                fm_capture_pt_reset_rejects();
                fm_log("passthrough: identity-only sessions, forcing intercept");
            }
            s_gate_latch = fm_gate_on();
            /* release-and-listen: a silent fake account keeps the game blind; after a
             * streak of silent sessions let a possibly-present real meter speak once.
             * Its identity is rerouted on at DISCONNECT (fm_capture_pt_take_uid). */
            if (meter_take_release()) s_gate_latch = false;
            if (!s_gate_latch) {
                /* the gate flipped off after all (e.g. physical-only account): pass this
                 * CONNECT through, the real meter owns the link from here */
                int32_t ret = real_CCRCDCPerIrdaControl(dest, request, requestSize, response, responseSize);
                fm_capture_hook(true, request, requestSize, response, responseSize, ret);
                fm_capture_pt_observe(request, requestSize, response, responseSize);
                return ret;
            }
            retry_route_if_needed();
            meter_on_connect();
            fm_log("ccr connect");
            return 0;
        }
        case CCR_IRDA_COMMAND_SEND: {
            CCRCDCIrdaSendRequest *req = (CCRCDCIrdaSendRequest *) request;
            CCRCDCIrdaSendReply *rep = (CCRCDCIrdaSendReply *) response;
            if (req->size && req->size <= METER_MAX_PACKET) {
                meter_on_host_packet(req->data, req->size);
            }
            if (responseSize >= sizeof(CCRCDCIrdaSendReply)) rep->result = 0;
            return 0;
        }
        case CCR_IRDA_COMMAND_RECEIVE: {
            CCRCDCIrdaReceiveReply *rep = (CCRCDCIrdaReceiveReply *) response;
            uint8_t pkt[METER_MAX_PACKET];
            uint16_t n = meter_pop_reply(pkt, sizeof(pkt));
            if (!n || (uint32_t) n + 3 > responseSize) {
                rep->result = 1;              /* no pending reply / buffer too small */
                rep->size = 0;
                return 0;
            }
            rep->result = 0;
            rep->size = (uint16_t)(n - 1);    /* size excludes the trailing CRC */
            memcpy(rep->data, pkt, n);
            return 0;
        }
        case CCR_IRDA_COMMAND_DISCONNECT: {
            CCRCDCIrdaDisconnectReply *rep = (CCRCDCIrdaDisconnectReply *) response;
            if (responseSize >= sizeof(CCRCDCIrdaDisconnectReply)) rep->result = 0;
            meter_on_disconnect();
            fm_log("ccr disconnect");
            return 0;
        }
        default:
            return real_CCRCDCPerIrdaControl(dest, request, requestSize, response, responseSize);
    }
}

WUPS_MUST_REPLACE_FOR_PROCESS(CCRCDCPerIrdaControl, WUPS_LOADER_LIBRARY_NSYSCCR,
                              CCRCDCPerIrdaControl, WUPS_FP_TARGET_PROCESS_GAME);

/* ------------------------------------------------------------- state flags */

DECL_FUNCTION(VPADIRCStatusFlags, VPADBASEGetIRCStatus, VPADChan chan) {
    if (!s_gate_latch) {
        VPADIRCStatusFlags st = real_VPADBASEGetIRCStatus(chan);
        fm_capture_status(fm_capture_on(), (uint32_t) chan, (uint32_t) st);
        return st;
    }

    VPADIRCStatusFlags st = 0;
    if (meter_is_connected()) st |= 2;        /* CONNECTED */
    if (meter_has_data())     st |= 1;        /* HAS_DATA  */
    return st;
}

WUPS_MUST_REPLACE_FOR_PROCESS(VPADBASEGetIRCStatus, WUPS_LOADER_LIBRARY_VPADBASE,
                              VPADBASEGetIRCStatus, WUPS_FP_TARGET_PROCESS_GAME);

DECL_FUNCTION(void, VPADBASEClearIRCEvent, VPADChan chan) {
    if (!s_gate_latch) real_VPADBASEClearIRCEvent(chan);
    /* Events live in our own queue, there is no hardware state to clear. */
}

WUPS_MUST_REPLACE_FOR_PROCESS(VPADBASEClearIRCEvent, WUPS_LOADER_LIBRARY_VPADBASE,
                              VPADBASEClearIRCEvent, WUPS_FP_TARGET_PROCESS_GAME);

DECL_FUNCTION(BOOL, VPADGetTVMenuStatus, VPADChan chan) {
    if (!fm_gate_on()) return real_VPADGetTVMenuStatus(chan);
    return 0;                                  /* never block IR just because the TV menu is open */
}

WUPS_MUST_REPLACE_FOR_PROCESS(VPADGetTVMenuStatus, WUPS_LOADER_LIBRARY_VPAD,
                              VPADGetTVMenuStatus, WUPS_FP_TARGET_PROCESS_GAME);

/* Heartbeat. The game reads the GamePad every frame (jet::Update -> VPADRead), so a
 * long silence after a CONNECT means the user walked away from the sync screen. After
 * 8 s without a CONNECT we erase the on-screen hint and reset the polling allowance.
 * Only the GAME process is hooked, and when idle this is a single boolean test. */
DECL_FUNCTION(int32_t, VPADRead, VPADChan chan, VPADStatus *buffers,
              uint32_t count, VPADReadError *outError) {
    if (s_active) meter_idle_tick();
    return real_VPADRead(chan, buffers, count, outError);
}

WUPS_MUST_REPLACE_FOR_PROCESS(VPADRead, WUPS_LOADER_LIBRARY_VPAD,
                              VPADRead, WUPS_FP_TARGET_PROCESS_GAME);

/* ------------------------------------------------------------- init */

static void fm_setup(const char *where) {
    uint64_t title = OSGetTitleID();

    s_active = false;
    for (size_t i = 0; i < TITLE_COUNT; i++) {
        if (title == kWiiFitUTitles[i]) { s_active = true; break; }
    }

    /* .data survives across process switches: drop every FSA handle and flag. */
    fm_io_reset();
    if (s_active) {
        fm_io_mkdir("wiiu");
        fm_io_mkdir(FM_DIR);
        fm_io_mkdir(FM_DIR "/users");

        /* account -> save's saveDataID -> users/u<account>/. No Mii names, no active.txt:
         * both numbers are stable. */
        fm_route_info ri;
        char profile[96];
        bool routed = fm_route_probe(&ri);
        if (routed) {
            snprintf(profile, sizeof(profile), FM_DIR "/users/u%08X", ri.account_id);
        } else {
            snprintf(profile, sizeof(profile), FM_DIR "/users/u00000000");
            memset(&ri, 0, sizeof(ri));
            ri.account_id = 0;
            fm_log("route failed: nn::act=0 and no usable SD profile");
        }
        fm_io_mkdir(profile);
        meter_set_profile(profile, &ri);
        write_current_txt(routed ? &ri : NULL);
        meter_init();
        s_account = ri.account_id;

        fm_log("=== FakeMeter v0.9.4 rev3 (physical-meter silence: no answer without new data; fresh parse before serving; 0x85 goal at d+1) start ===");
        fm_log(where);
        fm_log_u("account=", ri.account_id);
        fm_log_u("save_id=", ri.save_data_id);
        fm_log_u("samu_reg=", ri.samu_registered ? 1u : 0u);
        fm_log_u("gate=", fm_intercept_enabled(s_account) ? 1u : 0u);
        fm_config_log_status();
        fm_log_u("capture=", fm_capture_switch() ? 1u : 0u);
        /* Capture side-channel: only in the real game process (title check gates SD access). */
        fm_capture_init(where);
        fm_log_u("fsa_w=", (uint32_t) fm_io_fsa_probe());
        fm_log_u("title=", (uint32_t) (title & 0xFFFFFFFFu));
        /* refresh users/uXXXXXXXX/pairstate.bin for the Android app (3 pairing states) */
        fm_route_write_states();
    }
    (void) where;
}

INITIALIZE_PLUGIN() {
    fm_config_init();
    fm_setup("init");
}

ON_APPLICATION_START() {
    fm_setup("appstart");
}

ON_APPLICATION_ENDS() {
    if (s_active) {
        meter_on_disconnect();
        meter_check_on_exit();   /* the user may unpair and quit: re-check on the way out */
        fm_overlay_blank();      /* silent sessions keep the hint, so clear it on exit */
        fm_capture_exit();       /* flush the capture log */
        fm_log("=== app ends ===");
    }
}

DEINITIALIZE_PLUGIN() {
    if (s_active) {
        fm_capture_exit();
        fm_log("=== deinit ===");
    }
}
