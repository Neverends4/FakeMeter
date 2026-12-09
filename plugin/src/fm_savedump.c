/* FakeMeter — one-shot game-save dumper for offline pairing-state analysis.
 *
 * Why: the FTP server cannot read the save area (550 Not owner), but the plugin's
 * stdio devoptab can. To find out which save field actually reflects "the meter was
 * deleted / is a physical meter", we copy the per-account save files to the SD and
 * diff them over FTP: paper (physical paired) vs accounts whose meter the game
 * reports as deleted, vs fake-paired accounts.
 *
 * Trigger: SD file wiiu/fake_meter/dump_save.txt. Lines are either 8-hex-digit
 * account ids (dump user/<acc>/Step*.dat) or "LIST <absolute vol path>" (log a
 * directory listing — the save layout is not FTP-listable either). Common-save
 * candidates (FitData.dat/StepCommon.dat) are probed in several known locations. */
#include <coreinit/title.h>
#include <dirent.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include "fm_io.h"
#include "fm_savedump.h"

static const char *const SAVE_FILES[] = {
    "FitData.dat", "Step0.dat", "Step1.dat", "Step2.dat", "StepCommon.dat",
};

/* chunked stdio->fm_io copy; static buffer, this runs once on the main thread */
static uint8_t s_copybuf[16384] __attribute__((aligned(64)));

static void copy_save(const char *src_fs, const char *dst_rel) {
    FILE *in = fopen(src_fs, "rb");
    if (!in) return;
    fm_io_remove(dst_rel);
    uint32_t total = 0;
    size_t n;
    while ((n = fread(s_copybuf, 1, sizeof(s_copybuf), in)) > 0) {
        if (!fm_io_write(dst_rel, s_copybuf, (uint32_t) n, true)) {
            fm_log("savedump: dst write failed");
            total = 0;
            break;
        }
        total += (uint32_t) n;
    }
    fclose(in);
    fm_log_u("savedump bytes=", total);
}

/* log every entry of a save-area directory (name + size) */
static void list_dir(const char *fspath) {
    DIR *d = opendir(fspath);
    if (!d) {
        char line[200];
        snprintf(line, sizeof(line), "savedump ls: opendir failed: %s", fspath);
        fm_log(line);
        return;
    }
    struct dirent *e;
    char line[300];
    snprintf(line, sizeof(line), "savedump ls: %s", fspath);
    fm_log(line);
    while ((e = readdir(d)) != NULL) {
        char full[600];
        snprintf(full, sizeof(full), "%s/%s", fspath, e->d_name);
        struct stat st;
        if (stat(full, &st) == 0)
            snprintf(line, sizeof(line), "savedump ls:   %s size=%u", e->d_name,
                     (unsigned) st.st_size);
        else
            snprintf(line, sizeof(line), "savedump ls:   %s (stat failed)", e->d_name);
        fm_log(line);
    }
    closedir(d);
}

/* create nested dirs one level at a time (FSAMakeDir has no parents flag) */
static void mkdir_rel2(const char *a, const char *b) {
    fm_io_mkdir(a);
    char path[128];
    snprintf(path, sizeof(path), "%s/%s", a, b);
    fm_io_mkdir(path);
}

/* FitData.dat / StepCommon.dat are not in user/<pid>/; probe plausible locations of
 * the title's common save and copy the first hit to diag/global/. */
static void dump_global(void) {
    static const char *const dirs[] = { "user/common", "common", "user", "" };
    for (uint32_t f = 0; f < sizeof(SAVE_FILES) / sizeof(SAVE_FILES[0]); f++) {
        const char *file = SAVE_FILES[f];
        if (strcmp(file, "FitData.dat") != 0 && strcmp(file, "StepCommon.dat") != 0)
            continue;
        bool found = false;
        for (uint32_t d = 0; d < sizeof(dirs) / sizeof(dirs[0]) && !found; d++) {
            char src[256];
            snprintf(src, sizeof(src),
                     "fs:/vol/storage_usb01/usr/save/00050000/10102300%s%s%s",
                     dirs[d][0] ? "/" : "", dirs[d], file);
            FILE *in = fopen(src, "rb");
            if (!in) continue;
            fclose(in);
            char dst[128], line[192];
            mkdir_rel2(FM_DIR "/diag", "global");
            snprintf(dst, sizeof(dst), FM_DIR "/diag/global/%s", file);
            copy_save(src, dst);
            snprintf(line, sizeof(line), "savedump: %s found under %s%s", file,
                     dirs[d][0] ? "/" : "", dirs[d][0] ? dirs[d] : "title root");
            fm_log(line);
            found = true;
        }
        if (!found) {
            char line[160];
            snprintf(line, sizeof(line), "savedump: %s not found in any common location",
                     file);
            fm_log(line);
        }
    }
}

bool fm_savedump_run(void) {
    char list[512];
    uint32_t len = 0;
    if (!fm_io_read(FM_DIR "/dump_save.txt", list, sizeof(list) - 1, &len)) return false;
    list[len] = 0;

    uint64_t title = OSGetTitleID();
    uint32_t thi = (uint32_t) (title >> 32);
    uint32_t tlo = (uint32_t) (title & 0xFFFFFFFFu);

    fm_log("savedump: begin");
    char *p = list;
    while (*p) {
        while (*p == '\r' || *p == '\n' || *p == ' ' || *p == '\t') p++;
        if (p[0] == 'L' && p[1] == 'I' && p[2] == 'S' && p[3] == 'T') {
            p += 4;
            while (*p == ' ' || *p == '\t') p++;
            char fspath[300];
            int k = 0;
            while (*p && *p != '\r' && *p != '\n' && k < (int) sizeof(fspath) - 1)
                fspath[k++] = *p++;
            fspath[k] = 0;
            if (k) list_dir(fspath);
            continue;
        }

        char hex[9];
        int k = 0;
        while (k < 8) {
            char c = p[k];
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                hex[k] = (char) (c | 0x20);
                k++;
            } else {
                break;
            }
        }
        hex[k] = 0;
        if (k != 8) {   /* skip the rest of a malformed line */
            while (*p && *p != '\n') p++;
            continue;
        }
        p += k;

        uint32_t acc = 0;
        for (int i = 0; i < 8; i++) {
            char c = hex[i];
            acc = (acc << 4) | (uint32_t) (c <= '9' ? c - '0' : 10 + c - 'a');
        }

        for (uint32_t f = 0; f < sizeof(SAVE_FILES) / sizeof(SAVE_FILES[0]); f++) {
            const char *file = SAVE_FILES[f];
            if (strcmp(file, "FitData.dat") == 0 || strcmp(file, "StepCommon.dat") == 0)
                continue;   /* not per-account; handled by dump_global() */
            char src[256], dst[128], dir[96], line[160];
            snprintf(src, sizeof(src),
                     "fs:/vol/storage_usb01/usr/save/%08X/%08X/user/%08X/%s",
                     thi, tlo, acc, file);
            FILE *in = fopen(src, "rb");
            if (!in) {
                snprintf(src, sizeof(src),
                         "fs:/vol/storage_mlc01/usr/save/%08X/%08X/user/%08X/%s",
                         thi, tlo, acc, file);
                in = fopen(src, "rb");
            }
            if (!in) {
                snprintf(line, sizeof(line), "savedump: u%08X %s not found", acc, file);
                fm_log(line);
                continue;
            }
            fclose(in);
            mkdir_rel2(FM_DIR "/diag", "uXXXX");
            snprintf(dir, sizeof(dir), FM_DIR "/diag/u%08X", acc);
            fm_io_mkdir(dir);
            snprintf(dst, sizeof(dst), "%s/%s", dir, file);
            copy_save(src, dst);
            snprintf(line, sizeof(line), "savedump: u%08X %s done", acc, file);
            fm_log(line);
        }
    }

    /* discover where the common save lives, then copy it once */
    {
        char fspath[128];
        snprintf(fspath, sizeof(fspath),
                 "fs:/vol/storage_usb01/usr/save/%08X/%08X/user", thi, tlo);
        list_dir(fspath);
        snprintf(fspath, sizeof(fspath),
                 "fs:/vol/storage_usb01/usr/save/%08X/%08X/user/%08X",
                 thi, tlo, 0x80000003u);
        list_dir(fspath);
    }
    dump_global();

    fm_log("savedump: end");
    return true;
}
