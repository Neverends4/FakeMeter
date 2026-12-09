package com.avin.fakemeter;

import java.util.Locale;

/**
 * One Wii U user profile on the console.
 *
 * accountId is nn::act::GetPersistentId() (the users/u<accountId> directory);
 * saveDataId is RPStepProfileData::getSaveDataID() from Step0.dat of the Wii Fit U save,
 * which is also the user field the game sends in 0x80. They are different numbers.
 */
public class Profile {
    public String accountId = "";      // 8 hex digits, upper case
    public long saveDataId;
    public long samuId;
    public String name = "";
    public boolean current;
    public int banks;
    /** Whether this account still has a pedometer registered on the SD card (ids.bin is not 9xFF).
     *  Deleting the pedometer in game makes the plugin write 9xFF, so this becomes false. */
    public boolean paired = true;
    /** True when the game registers a *physical* pedometer for this account (pairstate.bin
     *  written by the plugin at game start). Such accounts have no fake-meter data: no Mii
     *  banks, no personal.bin, and sync is not applicable. */
    public boolean physical = false;

    public String basePath() {
        return Prefs.REMOTE_ROOT + "/users/u" + accountId;
    }

    public String displayName() {
        if (name != null && !name.trim().isEmpty()) return name.trim();
        return Str.r(R.string.main_user) + accountId;
    }

    /** Name shown in lists and titles: append a hint so the pairing state is obvious. */
    public String label() {
        String n = displayName();
        if (!paired) return n + Str.r(R.string.main_not_paired);
        if (physical) return n + Str.r(R.string.main_physical);
        return n;
    }

    /** What end users need: the account id. Save ID and Mii-block counts mean nothing to them. */
    public String detail() {
        return Str.r(R.string.prof_account, accountId);
    }
}
