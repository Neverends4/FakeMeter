#pragma once
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * The capture side-channel, ported from the standalone MeterCapture prototype.
 *
 * Only meaningful for a user that is NOT intercepted (set to false in the config menu):
 * the plugin is then a pure passthrough, so what runs on the wire is a real meter's traffic
 * and is worth recording. While intercepting, the plugin *is* the meter and recording its
 * own fabrication is pointless.
 *
 * Three hard rules, all learned the hard way -- do not change them:
 *   1) all formatting along the capture path is hand-rolled (mini_fmt); never touch libc
 *      printf from inside the IR callback;
 *   2) a failed SD write logs one line and gives up, NEVER OSFatal (that is the only
 *      source of black-screen crashes seen so far);
 *   3) session state is rebuilt on every appstart, no "already initialised" static guard
 *      (WUPS reuses the data segment across processes). */

/* called from appstart/init: reset session state and write the header line */
void fm_capture_init(const char *where);

/* called on exit: close the session and force a flush */
void fm_capture_exit(void);

/*
 * IR bypass recorder. When enabled is false this is a single boolean test.
 * Callers must invoke it after real_CCRCDCPerIrdaControl() (ret is the real return value). */
void fm_capture_hook(bool enabled, const void *request, uint32_t requestSize,
                     void *response, uint32_t responseSize, int32_t ret);

/* IR state-flag change (throttled logging) */
void fm_capture_status(bool enabled, uint32_t chan, uint32_t flags);

#ifdef __cplusplus
}
#endif
