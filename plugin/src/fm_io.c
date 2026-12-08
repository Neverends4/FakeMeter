/*
 * FakeMeter — SD file IO.
 *
 * What the hardware taught us on 2026-11-22:
 *   - FSA can FSAMakeDir, and FSAOpenFileEx("w") does create a file, but after
 *     FSAWriteFile the file is still 0 bytes (ids/mii/personal/log all empty);
 *   - the 277 KB meter_capture*.log was written with **stdio**
 *     (fopen/fwrite, fs:/vol/...), so stdio's devoptab does work inside the game process.
 *   => reads and writes go through stdio first, FSA is the fallback; mkdir still uses FSA
 *      (that one was verified to work). */
#include <coreinit/filesystem_fsa.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include "fm_io.h"

static FSAClientHandle s_client;
static bool s_mounted;
static int s_last_fsa_err;

int fm_io_last_fsa_err(void) { return s_last_fsa_err; }

static void build_path(const char *rel, char *out, uint32_t cap) {
    uint32_t n = 0;
    const char *p = FM_SD_ROOT "/";
    while (*p && n + 1 < cap) out[n++] = *p++;
    while (*rel && n + 1 < cap) out[n++] = *rel++;
    out[n] = 0;
}

static void build_path_fs(const char *rel, char *out, uint32_t cap) {
    uint32_t n = 0;
    const char *p = "fs:" FM_SD_ROOT "/";
    while (*p && n + 1 < cap) out[n++] = *p++;
    while (*rel && n + 1 < cap) out[n++] = *rel++;
    out[n] = 0;
}

static bool fm_probe(void) {
    if (s_mounted) return true;
    FSAInit();
    s_client = FSAAddClient(NULL);
    if (!s_client) return false;
    FSError rc = FSAMount(s_client, "/dev/sdcard01", "/vol/external01",
                         (FSAMountFlags) 0, NULL, 0);
    if (rc != FS_ERROR_OK && rc != FS_ERROR_ALREADY_EXISTS) {
        FSADelClient(s_client);
        s_client = 0;
        return false;
    }
    s_mounted = true;
    return true;
}

void fm_io_reset(void) {
    if (s_client) {
        FSADelClient(s_client);
        s_client = 0;
    }
    s_mounted = false;
}

/* Diagnostic: write 16 B to diag_fsa.bin through FSA and return the FSA error code (0 = ok).
 * If stdio logging works on the console while this code is non-zero, FSA writes are truly
 * unusable there. */
int fm_io_fsa_probe(void) {
    char path[256];
    FSAFileHandle h = 0;
    FSError rc;
    static const char probe[16] = "0123456789ABCDE";

    if (!fm_probe()) return -1;
    build_path(FM_DIR "/diag_fsa.bin", path, sizeof(path));
    rc = FSAOpenFileEx(s_client, path, "w", (FSMode) 0x600,
                       FS_OPEN_FLAG_NONE, 0, &h);
    if (rc != FS_ERROR_OK) { s_last_fsa_err = (int) rc; return (int) rc; }
    rc = FSAWriteFile(s_client, (void *) probe, sizeof(probe), 1, h, 0);
    FSACloseFile(s_client, h);
    s_last_fsa_err = (int) rc;
    return (int) rc;
}

/* ------------------------------------------------------------- directories */

bool fm_io_mkdir(const char *rel) {
    char path[256];
    if (fm_probe()) {
        build_path(rel, path, sizeof(path));
        FSError rc = FSAMakeDir(s_client, path, (FSMode) 0x600);
        if (rc == FS_ERROR_OK || rc == FS_ERROR_ALREADY_EXISTS) return true;
        s_last_fsa_err = (int) rc;
    }
    char fs_path[300];
    build_path_fs(rel, fs_path, sizeof(fs_path));
    if (mkdir(fs_path, 0777) == 0) return true;
    return false;
}

/* ------------------------------------------------------------- remove */

/* Unpairing has to invalidate the account's artefacts, which needs a way to
 * delete a file. Like writes, try stdio remove first (devoptab works inside the game) and
 * fall back to FSA. A file that was not there returns false -- normal during bulk cleanup,
 * not an error. */
bool fm_io_remove(const char *rel) {
    char paths[2][300];
    build_path_fs(rel, paths[0], sizeof(paths[0]));
    build_path(rel, paths[1], sizeof(paths[1]));
    if (remove(paths[0]) == 0) return true;
    if (remove(paths[1]) == 0) return true;
    if (fm_probe()) {
        FSError rc = FSARemove(s_client, paths[1]);
        s_last_fsa_err = (int) rc;
        if (rc == FS_ERROR_OK) return true;
    }
    return false;
}

/* ------------------------------------------------------------- write */

static bool stdio_write(const char *rel, const void *buf, uint32_t len, bool append) {
    char paths[2][300];
    build_path_fs(rel, paths[0], sizeof(paths[0]));
    build_path(rel, paths[1], sizeof(paths[1]));

    for (int i = 0; i < 2; i++) {
        const char *mode = append ? "ab" : "wb";
        FILE *f = fopen(paths[i], mode);
        if (!f && append) f = fopen(paths[i], "wb");   /* first write: create the file, then append */
        if (!f) continue;
        size_t w = (len ? fwrite(buf, 1, len, f) : 0);
        fflush(f);
        if (fclose(f) != 0) continue;
        if (len == 0 || w == len) return true;
    }
    return false;
}

bool fm_io_write(const char *rel, const void *buf, uint32_t len, bool append) {
    if (len == 0) return true;

    /* 1) stdio (verified working) */
    if (stdio_write(rel, buf, len, append)) return true;

    /* 2) FSA fallback */
    char path[256];
    if (!fm_probe()) return false;
    build_path(rel, path, sizeof(path));

    for (int attempt = 0; attempt < 2; ++attempt) {
        FSAFileHandle h = 0;
        FSError rc = FSAOpenFileEx(s_client, path, append ? "a" : "w",
                                   (FSMode) 0x600, FS_OPEN_FLAG_NONE, 0, &h);
        if (rc != FS_ERROR_OK && append) {
            rc = FSAOpenFileEx(s_client, path, "w",
                               (FSMode) 0x600, FS_OPEN_FLAG_NONE, 0, &h);
        }
        if (rc != FS_ERROR_OK) {
            s_last_fsa_err = (int) rc;
            if (attempt == 0) { fm_io_reset(); continue; }
            return false;
        }
        rc = FSAWriteFile(s_client, (void *) buf, len, 1, h, 0);
        FSACloseFile(s_client, h);
        s_last_fsa_err = (int) rc;
        if (rc == FS_ERROR_OK) return true;
        if (attempt == 0) { fm_io_reset(); continue; }
        return false;
    }
    return false;
}

/* ------------------------------------------------------------- read */

static bool stdio_read(const char *rel, void *buf, uint32_t cap, uint32_t *out_len) {
    char paths[2][300];
    build_path_fs(rel, paths[0], sizeof(paths[0]));
    build_path(rel, paths[1], sizeof(paths[1]));

    for (int i = 0; i < 2; i++) {
        FILE *f = fopen(paths[i], "rb");
        if (!f) continue;
        uint32_t n = 0;
        uint32_t got;
        while (n < cap && (got = (uint32_t) fread((char *) buf + n, 1, cap - n, f)) > 0) n += got;
        fclose(f);
        if (out_len) *out_len = n;
        return true;
    }
    return false;
}

bool fm_io_read(const char *rel, void *buf, uint32_t cap, uint32_t *out_len) {
    if (out_len) *out_len = 0;
    if (stdio_read(rel, buf, cap, out_len)) return true;

    /* FSA fallback */
    char path[256];
    FSAStat st;
    FSAFileHandle h = 0;
    FSError rc;

    if (!fm_probe()) return false;
    build_path(rel, path, sizeof(path));

    for (int attempt = 0; attempt < 2; ++attempt) {
        memset(&st, 0, sizeof(st));
        rc = FSAGetStat(s_client, path, &st);
        if (rc != FS_ERROR_OK) {
            s_last_fsa_err = (int) rc;
            if (attempt == 0) { fm_io_reset(); continue; }
            return false;
        }
        rc = FSAOpenFileEx(s_client, path, "r",
                           (FSMode) 0x600, FS_OPEN_FLAG_NONE, 0, &h);
        if (rc != FS_ERROR_OK) {
            s_last_fsa_err = (int) rc;
            if (attempt == 0) { fm_io_reset(); continue; }
            return false;
        }
        uint32_t n = st.size;
        if (n > cap) n = cap;
        rc = FSAReadFile(s_client, buf, n, 1, h, 0);
        FSACloseFile(s_client, h);
        s_last_fsa_err = (int) rc;
        if (rc != FS_ERROR_OK) {
            if (attempt == 0) { fm_io_reset(); continue; }
            return false;
        }
        if (out_len) *out_len = n;
        return true;
    }
    return false;
}

/* ------------------------------------------------------------- logging */

static void u32_to_dec(uint32_t v, char *out, int *n) {
    char tmp[12];
    int k = 0;
    if (!v) tmp[k++] = '0';
    while (v) { tmp[k++] = (char) ('0' + (v % 10)); v /= 10; }
    for (int i = k - 1; i >= 0; --i) out[(*n)++] = tmp[i];
}

void fm_log(const char *msg) {
    char line[192];
    uint32_t n = 0;
    while (msg && *msg && n + 2 < sizeof(line)) line[n++] = *msg++;
    line[n++] = '\n';
    fm_io_mkdir(FM_DIR);
    fm_io_write(FM_DIR "/fakemeter.log", line, n, true);
}

void fm_log_u(const char *tag, uint32_t value) {
    char line[96];
    int n = 0;
    while (tag && *tag && n + 2 < sizeof(line)) line[n++] = *tag++;
    u32_to_dec(value, line, &n);
    line[n++] = '\n';
    fm_io_mkdir(FM_DIR);
    fm_io_write(FM_DIR "/fakemeter.log", line, (uint32_t) n, true);
}
