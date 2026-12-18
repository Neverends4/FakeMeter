/*
 * Every switch used to come back true after a reboot because main.c lacked
 * WUPS_USE_STORAGE(), so WUPSStorageAPI_* always returned
 * WUPS_STORAGE_ERROR_INTERNAL_NOT_INITIALIZED (-0xF0), gate_load() fell back to true and
 * StoreBool failed silently.
 * Now: 1) WUPS_USE_STORAGE("FakeMeter") writes to plugins/config/FakeMeter.json;
 *      2) every change calls SaveStorage(true) immediately, so the user pressing Home on
 *         the settings page still persists;
 *      3) every storage return code goes to fakemeter.log, so the next failure shows
 *         whether reading or writing broke. */
#include <wups.h>
#include <wups/config_api.h>
#include <wups/config/WUPSConfigItemBoolean.h>
#include <wups/config/WUPSConfigItemStub.h>
#include <wups/config/WUPSConfigItemMultipleValues.h>
#include <wups/storage.h>

#include <stdio.h>
#include <string.h>

#include "fm_config.h"
#include "fm_io.h"
#include "route.h"

#define MAX_USERS 16

typedef struct {
    uint32_t id;
    bool     enabled;
    bool     known;
} gate_t;

static gate_t s_gate[MAX_USERS];

/* Global raw-data-capture switch (default off).
 * Only meaningful for users that are not intercepted: the plugin is then a pure passthrough
 * and records a real meter's traffic. */
static bool s_capture;
static bool s_capture_known;

/* Send absolute day totals (default on); off = legacy delta behaviour */
static bool s_day_abs;
static bool s_day_abs_known;

/* UI language: 0 = English, 1 = Chinese. The Chinese strings use only glyphs
 * that exist in CafeStd (the font both the WUPS config menu and
 * NotificationModule render with), so nothing can turn into tofu. */
static int s_lang;
static bool s_lang_known;

/* last storage return codes, reported by fm_config_log_status() */
static int s_last_get_err = 0;
static int s_last_store_err = 0;
static int s_last_save_err = 0;

static gate_t *gate_find(uint32_t id) {
    for (int i = 0; i < MAX_USERS; i++) {
        if (s_gate[i].known && s_gate[i].id == id) return &s_gate[i];
    }
    return NULL;
}

static gate_t *gate_slot(void) {
    for (int i = 0; i < MAX_USERS; i++) {
        if (!s_gate[i].known) return &s_gate[i];
    }
    return NULL;
}

static bool gate_load(uint32_t id) {
    char key[16];
    snprintf(key, sizeof(key), "u%08X", id);
    bool v = true;                          /* default = intercept */
    WUPSStorageError e = WUPSStorageAPI_GetBool(NULL, key, &v);
    s_last_get_err = (int) e;
    if (e != WUPS_STORAGE_ERROR_SUCCESS && e != WUPS_STORAGE_ERROR_NOT_FOUND) {
        /* -0xF0 = storage backend not initialised (missing WUPS_USE_STORAGE), -0x06 = read failed */
        fm_log("config: GetBool failed, using default");
        fm_log_u("config: get err=", (uint32_t) (-(int) e));
        v = true;
    }
    fm_log_u("config: loaded gate=", v ? 1u : 0u);
    return v;
}

bool fm_intercept_enabled(uint32_t account) {
    if (!account) return true;
    gate_t *g = gate_find(account);
    if (!g) {
        g = gate_slot();
        if (!g) return true;
        g->id = account;
        g->enabled = gate_load(account);
        g->known = true;
    }
    return g->enabled;
}

bool fm_capture_switch(void) {
    if (!s_capture_known) {
        bool v = false;
        WUPSStorageError e = WUPSStorageAPI_GetBool(NULL, "capture", &v);
        s_last_get_err = (int) e;
        if (e != WUPS_STORAGE_ERROR_SUCCESS && e != WUPS_STORAGE_ERROR_NOT_FOUND) v = false;
        s_capture = v;
        s_capture_known = true;
        fm_log_u("config: capture=", v ? 1u : 0u);
    }
    return s_capture;
}

bool fm_day_abs(void) {
    if (!s_day_abs_known) {
        bool v = true;
        WUPSStorageError e = WUPSStorageAPI_GetBool(NULL, "dayabs", &v);
        s_last_get_err = (int) e;
        if (e != WUPS_STORAGE_ERROR_SUCCESS && e != WUPS_STORAGE_ERROR_NOT_FOUND) v = true;
        s_day_abs = v;
        s_day_abs_known = true;
        fm_log_u("config: day_abs=", v ? 1u : 0u);
    }
    return s_day_abs;
}

int fm_lang(void) {
    if (!s_lang_known) {
        int32_t v = 0;
        WUPSStorageError e = WUPSStorageAPI_GetInt(NULL, "lang", &v);
        s_last_get_err = (int) e;
        if (e != WUPS_STORAGE_ERROR_SUCCESS && e != WUPS_STORAGE_ERROR_NOT_FOUND) v = 0;
        s_lang = (v == 1) ? 1 : 0;
        s_lang_known = true;
        fm_log_u("config: lang=", (uint32_t) s_lang);
    }
    return s_lang;
}

static void capture_changed(ConfigItemBoolean *item, bool newValue) {
    (void) item;
    s_capture = newValue;
    s_capture_known = true;
    WUPSStorageError e = WUPSStorageAPI_StoreBool(NULL, "capture", newValue);
    s_last_store_err = (int) e;
    WUPSStorageError sv = WUPSStorageAPI_SaveStorage(true);
    s_last_save_err = (int) sv;
    fm_log(newValue ? "config: capture on -> saved" : "config: capture off -> saved");
    fm_log_u("config: store err=", (uint32_t) (-(int) e));
    fm_log_u("config: save err=", (uint32_t) (-(int) sv));
}

static void lang_changed(ConfigItemMultipleValues *item, uint32_t newValue) {
    (void) item;
    s_lang = (newValue == 1) ? 1 : 0;
    s_lang_known = true;
    WUPSStorageError e = WUPSStorageAPI_StoreInt(NULL, "lang", (int32_t) s_lang);
    s_last_store_err = (int) e;
    WUPSStorageError sv = WUPSStorageAPI_SaveStorage(true);
    s_last_save_err = (int) sv;
    fm_log_u("config: lang changed -> saved, value=", (uint32_t) s_lang);
    fm_log_u("config: store err=", (uint32_t) (-(int) e));
    fm_log_u("config: save err=", (uint32_t) (-(int) sv));
}

static void bool_changed(ConfigItemBoolean *item, bool newValue) {
    if (!item || !item->identifier) return;
    unsigned int id = 0;
    if (sscanf(item->identifier, "u%08X", &id) != 1) return;
    gate_t *g = gate_find((uint32_t) id);
    if (!g) g = gate_slot();
    if (g) {
        g->id = (uint32_t) id;
        g->enabled = newValue;
        g->known = true;
    }
    WUPSStorageError e = WUPSStorageAPI_StoreBool(NULL, item->identifier, newValue);
    s_last_store_err = (int) e;
    /* persist immediately: the user may leave via Home without menu_closed firing */
    WUPSStorageError s = WUPSStorageAPI_SaveStorage(true);
    s_last_save_err = (int) s;
    fm_log(newValue ? "config: user enabled -> saved" : "config: user disabled -> saved");
    fm_log_u("config: store err=", (uint32_t) (-(int) e));
    fm_log_u("config: save err=", (uint32_t) (-(int) s));
}

void fm_config_log_status(void) {
    fm_log_u("config: last get abs=", (uint32_t) (s_last_get_err < 0 ? -s_last_get_err : s_last_get_err));
    fm_log_u("config: last store abs=", (uint32_t) (s_last_store_err < 0 ? -s_last_store_err : s_last_store_err));
    fm_log_u("config: last save abs=", (uint32_t) (s_last_save_err < 0 ? -s_last_save_err : s_last_save_err));
}

static bool sd_has_data(uint32_t id) {
    char path[128];
    uint8_t b;
    uint32_t n;
    snprintf(path, sizeof(path), FM_DIR "/users/u%08X/meter_data.txt", id);
    if (fm_io_read(path, &b, 1, &n)) return true;
    snprintf(path, sizeof(path), FM_DIR "/users/u%08X/profile.json", id);
    if (fm_io_read(path, &b, 1, &n)) return true;
    snprintf(path, sizeof(path), FM_DIR "/users/u%08X/ids.bin", id);
    return fm_io_read(path, &b, 1, &n);
}

static WUPSConfigAPICallbackStatus menu_opened(WUPSConfigCategoryHandle root) {
    /* A stub only renders one line: \n would overlap or overflow, so one sentence per entry.
     * Keep each line under about 60 characters; these stay near 55.
     * Explanation paragraphs start with "-- " and indent their continuation lines so
     * they read differently from the per-user entries ("- name - ...").
     * The Chinese strings use only glyphs present in CafeStd (JIS set), verified
     * against the font's cmap table, so nothing renders as tofu. */
    int lang = fm_lang();

    /* Language selector: shown first, right side lists English / 中文 */
    static ConfigItemMultipleValuesPair lang_pairs[] = {
        { 0, "English" },
        { 1, "\xE4\xB8\xAD\xE6\x96\x87" },      /* 中文 */
    };
    WUPSConfigItemMultipleValues_AddToCategory(root, "lang", "Language/\xE8\xAA\x9E\xE8\xA8\x80" /* Language/語言 */,
                                               0, lang, lang_pairs, 2, lang_changed);

    fm_log("config: menu opened");

    fm_act_user users[MAX_USERS];
    int n = fm_act_list(users, MAX_USERS);
    for (int i = 0; i < n; i++) {
        char key[16];
        char disp[96];
        snprintf(key, sizeof(key), "u%08X", users[i].account);
        /* middle dot + name, visually distinct from the "-- " explanation lines below */
        snprintf(disp, sizeof(disp),
                 lang == 0 ? "\xC2\xB7 %s - SD data: %s"
                           : "\xC2\xB7 %s - SD\xE6\x95\xB8\xE6\x93\x9A: %s",
                         /* SD數據 */
                 users[i].name[0] ? users[i].name : (lang == 0 ? "(no Mii)" : "(\xE7\x84\xA1" "Mii)"),
                         /* (無Mii) */
                 lang == 0 ? (sd_has_data(users[i].account) ? "yes" : "no")
                           : (sd_has_data(users[i].account) ? "\xE6\x9C\x89"   /* 有 */
                                                            : "\xE7\x84\xA1")); /* 無 */
        WUPSConfigItemBoolean_AddToCategory(root, key, disp, true,
                                            fm_intercept_enabled(users[i].account),
                                            bool_changed);
    }
    if (n == 0) {
        WUPSConfigItemStub_AddToCategory(root, lang == 0
            ? "-- No users found (nn::act unavailable)."
            : "-- \xE6\xB2\xA1\xE6\x9C\x89\xE4\xB8\xBB\xE6\xA9\x9F\xE5\xB8\xB3\xE5\x8F\xB7");
                /* 没有主机帳号 */
        fm_log("config: no users found");
    }

    /* The three-line English intro collapses to one line: the plugin's behaviour
     * is fully described by "set this user to false to use a physical meter".
     * Sits below the user list so the layout matches the capture block below:
     * option on top, explanation directly underneath. */
    WUPSConfigItemStub_AddToCategory(root, lang == 0
        ? "-- Set to False to use a physical Fit Meter."
        : "-- \xE8\xA8\xAD\xE7\x82\xBA""False\xE4\xBB\xA5\xE4\xBD\xBF\xE7\x94\xA8\xE5\xAE\x9F\xE4\xBD\x93\xE8\xA8\x88\xE6\xAD\xA9\xE5\x99\xA8");
            /* 設爲false以使用實體計歩器 */

    /* The capture switch sits below the user list, its explanation one line further.
     * Capture and simulation are mutually exclusive by nature -- one owner per IR exchange --
     * so the switch only matters for users set to false. */
    WUPSConfigItemBoolean_AddToCategory(root, "capture",
                                        lang == 0 ? "Raw data capture"
                                                  : "\xE5\x8E\x9F\xE5\xA7\x8B\xE6\x95\xB8\xE6\x93\x9A\xE6\x8A\x93\xE5\x8F\x96",
                                        /* 原始數據抓取 */
                                        false, fm_capture_switch(), capture_changed);
    WUPSConfigItemStub_AddToCategory(root, lang == 0
        ? "-- Only valid for user(s) set to false (passthrough)."
        : "-- \xE5\x8F\xAA\xE5\xAF\xBE\xE8\xA8\xAD\xE7\x82\xBA""False\xE7\x9A\x84\xE5\xB8\xB3\xE5\x8F\xB7\xE7\x94\x9F\xE6\x95\x88");
            /* 只対設爲False的帳号生效 */

    /* The day-value mode is not exposed in the menu (a debugging leftover
     * normal users should not see). The config key dayabs still works: putting
     *   "dayabs": false
     * into plugins/config/FakeMeter.json restores the legacy delta behaviour for A/B tests.
     * Absent = true = absolute totals, matching a real meter. */

    return WUPSCONFIG_API_CALLBACK_RESULT_SUCCESS;
}

static void menu_closed(void) {
    WUPSStorageError e = WUPSStorageAPI_SaveStorage(true);
    s_last_save_err = (int) e;
    fm_log("config: menu closed, storage saved");
    fm_log_u("config: save err=", (uint32_t) (-(int) e));
}

void fm_config_init(void) {
    WUPSConfigAPIOptionsV1 opt = { .name = "FakeMeter" };
    WUPSConfigAPI_Init(opt, menu_opened, menu_closed);
}
