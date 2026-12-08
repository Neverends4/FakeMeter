#pragma once
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Per-user intercept switch.
 * Checked (default) = the plugin takes over the IR link and fabricates data;
 * unchecked = passthrough, a physical Fit Meter works for that user.
 * Stored in WUPS Storage under key "u%08X" (account PersistentId). */

void fm_config_init(void);              /* must be called from INITIALIZE_PLUGIN only */
bool fm_intercept_enabled(uint32_t account);  /* always true when account == 0 */

/* Raw data capture switch (WUPS Storage key "capture", default off).
 * Only meaningful for users that are NOT intercepted; callers AND it with !fm_gate_on(). */
bool fm_capture_switch(void);

/* How 0x05/0x06 day totals are sent.
 * true (default) = absolute totals; false = deltas against sync_state (legacy).
 * Measured 2026-11-27: the game stores "the total the meter reported" and only adds the
 * positive difference, so sending deltas makes the second sync of a day shrink that stored
 * total -- the UI then shows only the delta for today and 0 transferred. */
bool fm_day_abs(void);
/* Plugin UI language (WUPS Storage key "lang", default 0).
 * 0 = English, 1 = Chinese (JIS-safe strings, all chars exist in CafeStd,
 * the font the WUPS config menu and NotificationModule render with).
 * The menu only re-reads the value when it is (re)opened, but notifications
 * pick it up immediately. */
int fm_lang(void);

/* Log the return codes of the last storage read/write/save so "my switch flipped
 * back to true" can be diagnosed (-0xF0 = storage backend not initialised). */
void fm_config_log_status(void);

#ifdef __cplusplus
}
#endif