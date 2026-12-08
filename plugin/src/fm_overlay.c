/*
 * FakeMeter — sync status hint.
 *
 * Prefers the NotificationModule dynamic notification (like ScreenshotWUPS, TV+DRC);
 * without NotificationModule it falls back to OSScreen on the GamePad (DRC) only. */
#include <coreinit/screen.h>
#include <coreinit/memory.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>

#include "fm_overlay.h"
#include "fm_notify.h"

static void *s_drc_buf;
static bool s_os_ready;

static void os_init(void) {
    if (s_os_ready) return;
    OSScreenInit();
    uint32_t sz = OSScreenGetBufferSizeEx(SCREEN_DRC);
    if (!sz) return;
    s_drc_buf = OSAllocFromSystem(sz, 0x100);
    if (!s_drc_buf) return;
    OSScreenSetBufferEx(SCREEN_DRC, s_drc_buf);
    OSScreenEnableEx(SCREEN_DRC, TRUE);
    s_os_ready = true;
}

void fm_overlay_init(void) {
    if (fm_notify_init()) return;       /* system notifications available: OSScreen is not needed */
    os_init();
}

void fm_overlay_text(const char *text) {
    if (fm_notify_ready()) {
        fm_notify_show(text);
        return;
    }
    if (!s_os_ready) return;
    OSScreenEnableEx(SCREEN_DRC, TRUE);
    OSScreenClearBufferEx(SCREEN_DRC, 0x00000000);
    if (text) OSScreenPutFontEx(SCREEN_DRC, 2, 10, text);
    OSScreenFlipBuffersEx(SCREEN_DRC);
}

void fm_overlay_show3(const char *line1, const char *line2, const char *line3) {
    if (fm_notify_ready()) {
        char buf[256];
        snprintf(buf, sizeof(buf), "%s %s %s",
                 line1 ? line1 : "", line2 ? line2 : "", line3 ? line3 : "");
        fm_notify_show(buf);
        return;
    }
    if (!s_os_ready) return;

    OSScreenEnableEx(SCREEN_DRC, TRUE);
    OSScreenClearBufferEx(SCREEN_DRC, 0x00000000);
    if (line1) OSScreenPutFontEx(SCREEN_DRC, 2, 9,  line1);
    if (line2) OSScreenPutFontEx(SCREEN_DRC, 2, 11, line2);
    if (line3) OSScreenPutFontEx(SCREEN_DRC, 2, 13, line3);
    OSScreenFlipBuffersEx(SCREEN_DRC);
}

void fm_overlay_show(const char *line1, const char *line2) {
    fm_overlay_show3(line1, line2, NULL);
}

void fm_overlay_blank(void) {
    fm_notify_finish();
    if (!s_os_ready) return;
    OSScreenClearBufferEx(SCREEN_DRC, 0x00000000);
    OSScreenFlipBuffersEx(SCREEN_DRC);
    OSScreenEnableEx(SCREEN_DRC, FALSE);
}
