/*
 * FakeMeter — status hint through the system NotificationModule.
 *
 * Same module ScreenshotWUPS uses: a persistent dynamic notification whose text can be
 * updated, shown on TV and GamePad at once, no OSScreen needed. */
#include <notifications/notifications.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

#include "fm_notify.h"
#include "fm_io.h"

static bool s_lib_ready;
static bool s_active;
static NotificationModuleHandle s_handle;

bool fm_notify_init(void) {
    if (s_lib_ready) return true;
    NotificationModuleStatus st = NotificationModule_InitLibrary();
    if (st != NOTIFICATION_MODULE_RESULT_SUCCESS) {
        fm_log("notification module not available");
        return false;
    }
    s_lib_ready = true;
    fm_log("notification module ready");
    return true;
}

bool fm_notify_ready(void) {
    return s_lib_ready;
}

void fm_notify_show(const char *text) {
    if (!s_lib_ready || !text) return;

    NMColor white = {255, 255, 255, 255};
    NMColor black = {0, 0, 0, 210};

    if (s_active) {
        if (NotificationModule_UpdateDynamicNotificationText(s_handle, text) ==
            NOTIFICATION_MODULE_RESULT_SUCCESS) {
            return;
        }
        /* Recreate the notification when the handle went stale (e.g. after an app switch). */
        s_active = false;
        s_handle = 0;
    }

    if (NotificationModule_AddDynamicNotificationEx(text, &s_handle,
                                                    white, black,
                                                    NULL, NULL, true) ==
        NOTIFICATION_MODULE_RESULT_SUCCESS) {
        s_active = true;
    } else {
        fm_log("notification add failed");
    }
}

void fm_notify_finish(void) {
    if (!s_lib_ready || !s_active) return;
    NotificationModule_FinishDynamicNotification(s_handle, 0.6f);
    s_active = false;
    s_handle = 0;
}
