#pragma once

#include <stdbool.h>

/* NotificationModule wrapper: a persistent notification whose text can be updated and that
 * shows on both TV and DRC. Returns false when the module is missing; fm_overlay then falls
 * back to OSScreen. */
bool fm_notify_init(void);
bool fm_notify_ready(void);
void fm_notify_show(const char *text);
void fm_notify_finish(void);
