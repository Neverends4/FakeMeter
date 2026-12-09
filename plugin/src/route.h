#pragma once
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Current Wii U account -> Wii Fit U save: saveDataID and the SAMUID registration flag.
 *
 * Background: the user field of 0x80 is NOT nn::act::GetPersistentId() but
 * RPStepProfileData::getSaveDataID() from the save (Step0.dat profile +0x30).
 * The account directory is only used to locate Step0.dat; the real 0x80 user / profile key
 * is save_data_id.
 *
 * Step0.dat layout (verified on accounts 80000003/80000006/80000007):
 *   profile starts at 0x0B
 *   file 0x0C        = Mii name, UTF-16BE, up to 10 chars ("Paper", "Renne", ...)
 *   file 0x3B = profile +0x30 = saveDataID (u32 BE)
 *   file 0x47 = profile +0x3C = SAMUID     (u32 BE; session counter, it INCREMENTS on
 *              syncs and survives "delete pedometer" -- NOT an unpair marker)
 *   file 0x40 = profile +0x34 (u16) and file 0x41 = profile +0x36 (u8):
 *              the real registration state. 03 08 for a live physical meter, all zero
 *              once the user deletes the pedometer in game (the game rewrites Step0 and
 *              also wipes the transfer-history block at 0x90+). Verified: 80000003
 *              (physical paired) = 03 08; 80000006/80000007 (deleted) = 00 00, and their
 *              Step0 mtimes match the deletion, not the last fake sync. */
typedef struct fm_route_info {
    uint32_t account_id;       /* nn::act::GetPersistentId(), e.g. 0x80000007 */
    uint32_t save_data_id;     /* the user field of 0x80, e.g. 0xFCD77092 */
    uint32_t samuid;           /* session counter from +0x47; do NOT compare it with 0x80's samu */
    bool     samu_registered;  /* the +0x40/+0x41 registration flag is non-zero */
    bool     paired_flag;      /* raw flag bytes differ from zero */
    bool     step0_found;      /* Step0.dat of the current account was read successfully */
    char     mii_name[12];     /* ASCII-folded Mii name from Step0, empty if unknown */
    uint32_t title_hi;         /* 00050000 */
    uint32_t title_lo;         /* 10102300 */
    /* ---- fake-pairing liveness (2026-12-09: the game does NOT set the +0x40 flag at
     * fake pairing time -- it only appears later, likely at the first data transfer.
     * A fresh fake-paired account therefore has flag=0 and must NOT be purged.) ---- */
    bool     ids_valid;        /* our ids.bin exists and is not 9 x FF */
    bool     x90_present;      /* Step0 +0x90.. transfer-record area has entries (a transfer
                                 happened since the last wipe) */
    bool     stale_pair;       /* flag=0 AND ids.bin valid AND Step0 was rewritten well
                                 AFTER ids.bin AND the transfer records are wiped:
                                 the user really deleted the meter in game */
    uint64_t step0_mtime;      /* Step0.dat mtime (POSIX seconds), 0 if unavailable */
} fm_route_info;

/*
 * Read the Step0.dat of the account owning this game process.
 * Read-only, the save is never modified; USB first, then MLC.
 * On false, out is all zeros and the caller must treat the plugin as unrouted. */
bool fm_route_probe(fm_route_info *out);

/* Used by the config menu: enumerate every account on the console.
 * name is an ASCII-folded Mii name (non-ASCII becomes '?'), empty string if unknown. */
typedef struct fm_act_user {
    uint32_t account;
    char     name[12];
} fm_act_user;

int fm_act_list(fm_act_user *out, int max);

/*
 * Scan every profile on the SD card (users/uXXXXXXXX) and report the accounts whose save no
 * longer registers a meter.
 *
 * Why: deleting the pedometer only rewrites the *current* account's Step0 (SAMUID=0), and
 * appstart only routes to the current account. So the round where the user deletes the meter
 * and then switches console user leaves the deleted account permanently uncleaned: the old
 * ids/Mii stay on the SD card and the app keeps showing an avatar.
 *
 * Criterion: ids.bin is not 9 x FF (pairing info still present) AND that account's Step0
 * registration flag (+0x40/+0x41) is zero (game deleted the meter); or Step0 does not exist
 * at all (save deleted). If not a single Step0 can be read, this is a filesystem/permission
 * problem and nothing is reported (no accidental deletion).
 * Returns the count; out must hold at least max entries. */
int fm_route_stale_accounts(uint32_t *out, int max);

/* Write the per-account pairing-state file the Android app reads (users/uXXXXXXXX/
 * pairstate.bin, one byte): 0 = the game registers no meter, 1 = a *physical* meter is
 * registered (no ids.bin on our side), 2 = the fake meter is paired (ids.bin valid).
 * Also refreshes profile.json for physical-only accounts (name/save ids from Step0), so the
 * app can show "Paper - physical meter" without any fake-meter artefacts.
 * Accounts with no Step0 at all keep their previous pairstate (no overwrite).
 * Runs at appstart; never modifies the save. */
void fm_route_write_states(void);

/* ---- in-game user switch support (saveDataID -> account map) ----
 * The game's user identity only becomes visible to the plugin when it writes 0x80
 * (SET_IDENT, saveDataID). To reroute mid-session we need the reverse of the routing:
 * saveDataID -> account + pairing state. The map is built at appstart by
 * fm_route_write_states() (which reads every account's Step0 anyway) and kept current
 * by fm_route_idmap_update() after a fresh pairing. Pure in-memory lookups: the 0x80
 * handler runs inside the SEND hook and must return immediately (1000 ms timeout). */
bool fm_route_find_by_saveid(uint32_t save_id, uint32_t *out_account);
int  fm_route_pairstate(uint32_t account);   /* 0/1/2, -1 = unknown */
void fm_route_idmap_update(uint32_t account, uint32_t save_id, int state);

/*
 * Read Step0 once for a given account (never touches nn::act).
 * Used when leaving the game: the account service may already be finalised and
 * re-initialising it is risky, while we already know the account id. false means the save
 * could not be read and the caller must do nothing. */
bool fm_route_probe_one(uint32_t account, fm_route_info *out);

#ifdef __cplusplus
}
#endif
