#pragma once

/* In-game sync status hint on the GamePad/DRC.
 * Drawn with coreinit OSScreen, so the game's main view is untouched and the TV keeps
 * showing the game itself. */
void fm_overlay_init(void);
void fm_overlay_text(const char *text);
void fm_overlay_show(const char *line1, const char *line2);
void fm_overlay_show3(const char *line1, const char *line2, const char *line3);
void fm_overlay_blank(void);
