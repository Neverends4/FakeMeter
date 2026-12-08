package com.avin.fakemeter;

import android.app.Application;

/**
 * Exists only to hand an Application Context to {@link Str}: every string lives in
 * res/values(-zh)/strings.xml, and {@code Str.r(R.string.some_key)} needs a Context to
 * resolve it. Doing it in Application initialises once at startup, so no Activity or
 * helper class has to carry a Context around.
 */
public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        Str.init(this);
        /* Launcher icon follows the system language unless the user forced one: checked once
         * per start, which also covers the first start after installing. */
        IconSwitcher.apply(this);
    }
}
