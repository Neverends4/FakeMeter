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
 *   file 0x3B = profile +0x30 = saveDataID (u32 BE)
 *   file 0x47 = profile +0x3C = SAMUID     (u32 BE; 0 = the game deleted the meter) */
typedef struct fm_route_info {
    uint32_t account_id;       /* nn::act::GetPersistentId(), e.g. 0x80000007 */
    uint32_t save_data_id;     /* the user field of 0x80, e.g. 0xFCD77092 */
    uint32_t samuid;           /* registration flag / internal id; do NOT compare it with 0x80's samu */
    bool     samu_registered;  /* samuid != 0 */
    bool     step0_found;      /* Step0.dat of the current account was read successfully */
    uint32_t title_hi;         /* 00050000 */
    uint32_t title_lo;         /* 10102300 */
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
 * Criterion: ids.bin is not 9 x FF (pairing info still present) AND that account's Step0 has
 * SAMUID == 0; or Step0 does not exist at all (save deleted). If not a single Step0 can be
 * read, this is a filesystem/permission problem and nothing is reported (no accidental
 * deletion).
 * Returns the count; out must hold at least max entries. */
int fm_route_stale_accounts(uint32_t *out, int max);

/*
 * Read Step0 once for a given account (never touches nn::act).
 * Used when leaving the game: the account service may already be finalised and
 * re-initialising it is risky, while we already know the account id. false means the save
 * could not be read and the caller must do nothing. */
bool fm_route_probe_one(uint32_t account, fm_route_info *out);

#ifdef __cplusplus
}
#endif
