#pragma once
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/* every path is relative to the SD root: /vol/external01/... */
#define FM_SD_ROOT   "/vol/external01"
#define FM_DIR       "wiiu/fake_meter"

/* called at appstart: .data survives process switches, so drop stale FSA client handles */
void fm_io_reset(void);

bool fm_io_read(const char *rel, void *buf, uint32_t cap, uint32_t *out_len);
bool fm_io_write(const char *rel, const void *buf, uint32_t len, bool append);
bool fm_io_mkdir(const char *rel);
/* Remove one file (stdio remove first, FSARemove as fallback).
 * false only means "it is still there", usually because it never existed -- callers should
 * not treat it as an error. */
bool fm_io_remove(const char *rel);

/* error code of the last FSA call (FS_ERROR_OK=0); not updated when stdio succeeded */
int fm_io_last_fsa_err(void);
/* diagnostic: write 16 B to diag_fsa.bin through FSA and return the error code (0 = ok) */
int fm_io_fsa_probe(void);

/* append one line to wiiu/fake_meter/fakemeter.log (adds \n) */
void fm_log(const char *msg);
/* log line with one decimal number: "tag=123\n" */
void fm_log_u(const char *tag, uint32_t value);

#ifdef __cplusplus
}
#endif
