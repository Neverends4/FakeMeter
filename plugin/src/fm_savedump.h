#pragma once
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Diagnostic: when wiiu/fake_meter/dump_save.txt exists (lines = 8-hex account ids),
 * copy each listed account's save files (FitData/Step0/Step1/Step2/StepCommon.dat)
 * from the game save into wiiu/fake_meter/diag/u<account>/ so they become
 * FTP-readable. Intended for offline analysis of the pairing state fields. */
bool fm_savedump_run(void);

#ifdef __cplusplus
}
#endif
