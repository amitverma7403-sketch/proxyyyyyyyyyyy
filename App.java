package com.nodemax.app;

import android.app.Application;

/** Runs first whenever any part of the app starts: sets up the crash log and push notifications. */
public class App extends Application {
    /** The NodeMax server this app talks to (set in app.build.gradle). */
    static final String SERVER = BuildConfig.SERVER;
    /** Balance, earnings and payouts. Switched off while the project is for personal use; true brings the screens back. */
    static final boolean COMMERCIAL = false;

    @Override
    public void onCreate() {
        super.onCreate();
        MainActivity.installCrashLog(this);
        Push.start(this);
    }
}
