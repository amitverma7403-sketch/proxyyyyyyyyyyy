package com.nodemax.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Runs while the person has tapped Connect. It keeps this phone linked to the NodeMax server through Link: one quiet
 * connection that the server uses for traffic, status questions and messages. Nothing in here wakes the phone on a
 * timer except a safety check every 15 minutes (KeepAlive).
 * If the server is older and has no direct link, it falls back to the bundled frpc tunnel program with a check-in.
 */
public class FrpcService extends Service {
    static volatile String status = "Stopped";
    static volatile String publicIp = "-";
    static volatile String networkType = "-";
    static volatile String lastLog = "";
    static final String CHECK = "check";          // nudge from KeepAlive
    static volatile Link link = null;             // the direct link while it is running
    static volatile boolean viaFrp = false;       // true while the older tunnel is in use
    static volatile long carriedToday = 0;        // traffic carried today, counted by the server
    static volatile long carriedAt = 0;           // Link.carried when the server last said so
    static volatile int hbSecs = 45;              // check-in interval of the older tunnel, set by the server
    static volatile String wakeMode = "auto";     // auto: awake only while traffic moves (or on the charger) | always | never
    static volatile boolean chargingNow = false;
    static volatile boolean netOk = true;         // last known real internet state
    static volatile boolean running = false;
    private static String cachedIp = null;
    private static long cachedIpAt = 0;

    private static final String CHANNEL = "node";
    private volatile boolean stopped = false;
    private Thread worker;
    private final Object kickLock = new Object();
    private boolean kicked = false;
    private ConnectivityManager.NetworkCallback netCb;
    private Network net;                          // the network the link was opened on
    private volatile long wokeAt = 0;
    private boolean alerted = false;
    private Process frpc;
    private String cfgHash = "";
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        MainActivity.installCrashLog(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Android requires startForeground() right after startForegroundService(), even if we then stop
        try {
            startAsForeground("Starting...");
        } catch (Throwable e) {
            MainActivity.note(this, "startForeground: " + e);
            stopSelf();
            return START_NOT_STICKY;
        }
        SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (!sp.getBoolean("enabled", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        KeepAlive.on(this);
        if (intent != null && CHECK.equals(intent.getAction())) {
            Link l = link;
            if (l != null && l.up && System.currentTimeMillis() - l.lastRx > 11 * 60000L) {
                MainActivity.note(this, "link silent for too long, reconnecting");
                l.stop();  // the server speaks at least every 5 minutes, so this link is dead
            }
            kick();
        }
        if (worker == null || !worker.isAlive()) {
            stopped = false;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && wake == null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nodemax:tunnel");
                wake.setReferenceCounted(false);
            }
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null && wifiLock == null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nodemax:wifi");
                    wifiLock.setReferenceCounted(false);
                }
            } catch (Throwable ignored) {
            }
            hbSecs = sp.getInt("hb_secs", 45);
            wakeMode = sp.getString("wake", "auto");
            applyWake();
            watchNetwork();
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "node-loop");
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopped = true;
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
        Link l = link;
        if (l != null) {
            l.stop();
        }
        if (netCb != null) {
            try {
                ((ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb);
            } catch (Throwable ignored) {
            }
            netCb = null;
        }
        if (KeepAlive.wanted(this)) {
            KeepAlive.alarm(this, 2000);  // Android is taking the service down, not the person: come back
        }
        stopFrpc();
        try {
            if (wake != null && wake.isHeld()) {
                wake.release();
            }
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
        wake = null;
        wifiLock = null;
        status = "Stopped";
        super.onDestroy();
    }

    /** Swiped away from recents. The service normally keeps running; on phones that kill it anyway this brings it back. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (KeepAlive.wanted(this)) {
            KeepAlive.alarm(this, 2000);
        }
        super.onTaskRemoved(rootIntent);
    }

    /** True when the phone should stay fully awake: the server asked for it, or it is on the charger anyway. */
    private boolean holdAwake() {
        return "always".equals(wakeMode) || ("auto".equals(wakeMode) && chargingNow);
    }

    private synchronized void applyWake() {
        boolean want = holdAwake();
        try {
            if (wake != null) {
                if (want) {
                    wake.acquire();
                } else if (wake.isHeld()) {
                    wake.release();
                    wokeAt = 0;
                }
            }
            if (wifiLock != null) {
                if (want && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                } else if (!want && wifiLock.isHeld()) {
                    wifiLock.release();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Traffic is moving: stay awake for a few more seconds. In between, the phone sleeps and incoming data wakes it. */
    private void stayAwake(long ms) {
        long now = System.currentTimeMillis();
        if (now - wokeAt < 3000 && ms < 20000 || "never".equals(wakeMode)) {
            return;
        }
        wokeAt = now;
        synchronized (this) {
            try {
                if (wake != null && !holdAwake()) {
                    wake.acquire(ms);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ network changes
    /** Android tells us when the phone moves between Wi-Fi and mobile data, so nothing has to poll for it. */
    private void watchNetwork() {
        if (netCb != null) {
            return;
        }
        netCb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                meter(FrpcService.this);
                boolean moved = net != null && !net.equals(n);
                net = n;
                if (moved) {
                    dropLink();  // the old connection belongs to the old network
                }
                kick();
            }

            @Override
            public void onLost(Network n) {
                if (n.equals(net)) {
                    meter(FrpcService.this);
                    net = null;
                    netOk = false;
                    dropLink();
                }
            }

            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                netOk = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                networkType = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                        : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "mobile" : "unknown";
            }
        };
        try {
            ((ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE)).registerDefaultNetworkCallback(netCb);
        } catch (Throwable e) {
            MainActivity.note(this, "network watch: " + e);
            netCb = null;
        }
    }

    private void dropLink() {
        final Link l = link;
        if (l != null) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    l.stop();
                }
            }).start();
        }
    }

    private void kick() {
        synchronized (kickLock) {
            kicked = true;
            kickLock.notifyAll();
        }
    }

    /** Waits, but returns at once (true) when something changed that makes a new try worthwhile. */
    private boolean pause(long ms) {
        long end = System.currentTimeMillis() + ms;
        synchronized (kickLock) {
            while (!kicked && !stopped) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                try {
                    kickLock.wait(left);
                } catch (InterruptedException e) {
                    return true;
                }
            }
            boolean k = kicked;
            kicked = false;
            return k;
        }
    }

    // ------------------------------------------------------------ how much data this phone really used
    /** Android's own counter for this app (it includes all overhead), added up per day and per network type. */
    static synchronized long[] meter(Context c) {
        SharedPreferences sp = c.getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String day = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
        int uid = android.os.Process.myUid();
        long rx = TrafficStats.getUidRxBytes(uid), tx = TrafficStats.getUidTxBytes(uid);
        boolean same = day.equals(sp.getString("m_day", ""));
        long mobile = same ? sp.getLong("m_mobile", 0) : 0, wifi = same ? sp.getLong("m_wifi", 0) : 0;
        if (rx >= 0 && tx >= 0) {
            long now = rx + tx, last = sp.getLong("m_last", -1);
            long add = last < 0 ? 0 : now >= last ? now - last : now;  // smaller = the phone was restarted, counter began at 0
            if ("wifi".equals(networkType)) {
                wifi += add;
            } else {
                mobile += add;
            }
            sp.edit().putString("m_day", day).putLong("m_mobile", mobile).putLong("m_wifi", wifi).putLong("m_last", now).apply();
        }
        return new long[]{mobile, wifi};
    }

    // ------------------------------------------------------------ main loop
    private final Link.Host host = new Link.Host() {
        @Override
        public void busy() {
            stayAwake(10000);
        }

        @Override
        public String report() {
            try {
                return info(getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE), false).toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @Override
        public void message(Link l, String json) {
            fromServer(l, json);
        }

        @Override
        public void log(String s) {
            lastLog = s;
        }
    };

    private void loop() {
        SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String panel = sp.getString("panel", "");
        String token = sp.getString("token", "");
        status = "Connecting...";
        int wait = 1, refused = 0, failed = 0;
        long frpUntil = 0;
        while (!stopped) {
            try {
                if (!hasNetwork()) {
                    netOk = false;
                    say("No internet");
                    pause(10 * 60000L);
                    wait = 1;
                    continue;
                }
                if (System.currentTimeMillis() < frpUntil) {
                    if (!frpRound(sp, panel, token)) {
                        return;
                    }
                    pause(hbSecs * 1000L);
                    continue;
                }
                stayAwake(30000);
                pause(0);  // forget old nudges, this try answers them
                Link l = new Link(panel, token, BuildConfig.TEST, host);
                link = l;
                long t0 = System.currentTimeMillis();
                int r = stopped ? Link.LOST : l.run();
                link = null;
                if (stopped) {
                    return;
                }
                if (r == 401) {  // the phone was removed on the server: stop cleanly, the app asks to connect again
                    removed(sp);
                    return;
                }
                if (r == Link.LOST) {
                    refused = failed = 0;
                    if (System.currentTimeMillis() - t0 > 30000) {
                        wait = 1;
                    }
                } else if (r == Link.NO_REACH) {
                    if (++failed == 7 && !alerted) {  // about a minute of tries on a network that claims to work
                        alerted = true;
                        alertNoInternet();
                    }
                } else if (r == 404 || ++refused >= 6) {  // server without the direct link: use the older tunnel for a while
                    refused = 0;
                    frpUntil = System.currentTimeMillis() + 30 * 60000L;
                    MainActivity.note(this, "no direct link (" + r + "), using the older tunnel");
                    continue;
                }
                say("Reconnecting...");
            } catch (Throwable e) {
                MainActivity.note(this, "loop: " + e);
            }
            if (pause(wait * 1000L + (long) (Math.random() * 700))) {
                wait = 1;
            } else {
                wait = Math.min(60, wait * 2);
            }
        }
    }

    private void removed(SharedPreferences sp) {
        status = "Disconnected by the server. Open the app and tap Connect.";
        sp.edit().putBoolean("enabled", false).apply();
        updateNotification(status);
        KeepAlive.off(this);
        stopSelf();
    }

    private void say(String s) {
        if (!s.equals(status)) {
            status = s;
            updateNotification(s);
        }
    }

    /** Settings, questions and messages that arrive over the link. */
    private void fromServer(Link l, String json) {
        try {
            JSONObject m = new JSONObject(json);
            if (m.has("lanes")) {
                l.grow(m.getInt("lanes"));
                return;
            }
            if ("info".equals(m.optString("q"))) {
                l.sendReport();
                return;
            }
            if (m.optBoolean("update")) {
                Updater.background(this, true);
                return;
            }
            if (viaFrp) {
                stopFrpc();
                viaFrp = false;
            }
            settings(m);
            carriedAt = l.carried.get();
            carriedToday = m.optLong("carried_today", carriedToday);
            publicIp = m.optString("ip", publicIp);
            if (alerted) {
                alerted = false;
                cancelNotice(2);
            }
            say("Connected");
            Updater.background(this, false);
        } catch (Throwable e) {
            MainActivity.note(this, "server message: " + e);
        }
    }

    private void settings(JSONObject hb) throws Exception {
        SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String panel = sp.getString("panel", ""), token = sp.getString("token", "");
        MainActivity.markCrashSent(this);  // the server has the crash report now
        hbSecs = Math.max(10, Math.min(120, hb.optInt("hb_secs", hbSecs)));
        wakeMode = hb.optString("wake", wakeMode);
        sp.edit().putInt("hb_secs", hbSecs).putString("wake", wakeMode).apply();
        applyWake();
        JSONArray cmds = hb.optJSONArray("commands");
        for (int i = 0; cmds != null && i < cmds.length(); i++) {
            // this app has no remote controls: say so, so the server does not keep asking
            sendAck(panel, token, cmds.getJSONObject(i).getInt("id"), false, "not supported by this app");
        }
        JSONArray notices = hb.optJSONArray("notices");
        if (notices != null && notices.length() > 0) {
            JSONArray ids = new JSONArray();
            for (int i = 0; i < notices.length(); i++) {
                JSONObject n = notices.getJSONObject(i);
                showNotice(this, 1000 + n.getInt("id"), n.optString("title", "NodeMax"), n.optString("body", ""));
                ids.put(n.getInt("id"));
            }
            try {
                http("POST", panel + "/agent/notice_ack", token, new JSONObject().put("ids", ids).toString());
            } catch (Exception e) {
                MainActivity.note(this, "notice ack: " + e);
            }
        }
    }

    /** One check-in with the older frpc tunnel. Returns false when the server no longer knows this phone. */
    private boolean frpRound(SharedPreferences sp, String panel, String token) {
        stayAwake(20000);
        try {
            viaFrp = true;
            JSONObject hb = new JSONObject(http("POST", panel + "/agent/heartbeat", token, info(sp, true).toString()));
            String hash = hb.getString("cfg_hash");
            if (!hash.equals(cfgHash) || !frpcAlive()) {
                startFrpc(panel, token);
                cfgHash = hash;
            }
            settings(hb);
            if (!"never".equals(wakeMode)) {
                synchronized (this) {
                    wake.acquire();  // this tunnel drops if the phone sleeps
                }
            }
            say(frpcAlive() ? "Connected" : "Tunnel program not running");
            Updater.background(this, false);
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains("HTTP 401")) {
                removed(sp);
                return false;
            }
            MainActivity.note(this, "check-in: " + e);
            say(netOk ? "Reconnecting..." : "No internet");
        }
        return true;
    }

    // ----------------------------------------------------------------- frpc
    private boolean frpcAlive() {
        if (frpc == null) {
            return false;
        }
        try {
            frpc.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private void startFrpc(String panel, String token) throws Exception {
        stopFrpc();
        String toml = http("GET", panel + "/agent/frpc.toml", token, null);
        File cfg = new File(getFilesDir(), "frpc.toml");
        cfg.setReadable(false, false);  // holds the device token: owner only
        cfg.setReadable(true, true);
        FileOutputStream fo = new FileOutputStream(cfg);
        try {
            fo.write(toml.getBytes("UTF-8"));
        } finally {
            fo.close();
        }
        File bin = new File(getApplicationInfo().nativeLibraryDir, "libfrpc.so");
        if (!bin.exists()) {
            throw new Exception("tunnel program missing for this phone's CPU");
        }
        // Every proxied connection costs the tunnel program two file handles, and some phones start apps with a low
        // limit (1024). Raise it to the most the phone allows before starting; fall back to a plain start if there is no shell.
        ProcessBuilder pb;
        if (new File("/system/bin/sh").exists()) {
            pb = new ProcessBuilder("/system/bin/sh", "-c",
                    "ulimit -n $(ulimit -Hn) 2>/dev/null; exec \"$0\" \"$@\"",
                    bin.getAbsolutePath(), "-c", cfg.getAbsolutePath());
        } else {
            pb = new ProcessBuilder(bin.getAbsolutePath(), "-c", cfg.getAbsolutePath());
        }
        pb.directory(getFilesDir());
        pb.redirectErrorStream(true);
        final Process p = pb.start();
        frpc = p;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                    String line;
                    while ((line = r.readLine()) != null) {
                        lastLog = line;
                    }
                } catch (Exception ignored) {
                }
            }
        }, "frpc-log").start();
    }

    private void stopFrpc() {
        if (frpc != null) {
            frpc.destroy();
            frpc = null;
            cfgHash = "";
        }
    }

    private void sendAck(String panel, String token, int id, boolean ok, String result) {
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("ok", ok);
            body.put("result", result);
            http("POST", panel + "/agent/ack", token, body.toString());
        } catch (Exception ignored) {
        }
    }

    // --------------------------------------------- internet on but not working
    private boolean hasNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable e) {
            return true;
        }
    }

    private void alertNoInternet() {
        MainActivity.note(this, "network on but the server could not be reached");
        showNotice(this, 2, "Internet is not working",
                "Your phone is on a network but could not reach NodeMax for a minute. Check mobile data, signal or the recharge.");
    }

    private void cancelNotice(int id) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(id);
        }
    }

    /** Shows a message from NodeMax. Used for server notifications, push messages and the internet warning. */
    static void showNotice(Context ctx, int id, String title, String body) {
        showNotice(ctx, id, title, body, new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    static void showNotice(Context ctx, int id, String title, String body, Intent open) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            PendingIntent pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("alert", "Messages from NodeMax", NotificationManager.IMPORTANCE_HIGH));
                b = new Notification.Builder(ctx, "alert");
            } else {
                b = new Notification.Builder(ctx);
            }
            nm.notify(id, b.setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------- location
    static volatile double locLat = 0, locLon = 0;
    static volatile long locAt = 0;

    private void storeLocation(Location l) {
        if (l == null) {
            return;
        }
        locLat = Math.round(l.getLatitude() * 100.0) / 100.0;  // two decimals is about 1 km: city level, not a street
        locLon = Math.round(l.getLongitude() * 100.0) / 100.0;
        locAt = System.currentTimeMillis();
    }

    /** One position fix per hour, only while sharing is on and only if the person allowed location. */
    private void maybeLocate(SharedPreferences sp) {
        long now = System.currentTimeMillis();
        if (now - sp.getLong("loc_try", 0) < 3600000L) {
            return;
        }
        if (checkSelfPermission("android.permission.ACCESS_COARSE_LOCATION") != 0) {
            return;
        }
        sp.edit().putLong("loc_try", now).apply();
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                return;
            }
            String prov = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ? LocationManager.NETWORK_PROVIDER
                    : (lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) ? LocationManager.PASSIVE_PROVIDER : null);
            if (prov == null) {
                return;
            }
            Location last = lm.getLastKnownLocation(prov);
            if (last != null && now - last.getTime() < 3600000L) {
                storeLocation(last);
            } else if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(prov, null, getMainExecutor(), new java.util.function.Consumer<Location>() {
                    @Override
                    public void accept(Location l) {
                        storeLocation(l);
                    }
                });
            } else {
                storeLocation(last);
            }
        } catch (Throwable e) {
            MainActivity.note(this, "location: " + e);
        }
    }

    // ----------------------------------------------------------------- info
    private synchronized JSONObject info(SharedPreferences sp, boolean needIp) throws Exception {
        JSONObject o = new JSONObject();
        long nowMs = System.currentTimeMillis();
        if (needIp && (cachedIp == null || nowMs - cachedIpAt > 600000L)) {  // on the direct link the server sees the address itself
            String fresh = fetchPublicIp();
            if (fresh != null) {
                cachedIp = fresh;
                cachedIpAt = nowMs;
            }
        }
        if (needIp && cachedIp != null) {
            publicIp = cachedIp;
            o.put("ip", cachedIp);
        }
        maybeLocate(sp);
        if (locAt > 0) {  // approximate position (about 1 km), refreshed at most once an hour
            JSONObject l = new JSONObject();
            l.put("lat", locLat);
            l.put("lon", locLon);
            l.put("at", locAt);
            o.put("loc", l);
        }
        o.put("app_ver", MainActivity.appVersion(this));
        long[] used = meter(this);
        o.put("net", new JSONObject().put("day", getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getString("m_day", ""))
                .put("mobile", used[0]).put("wifi", used[1]));
        String crash = MainActivity.pendingCrashReport(this);
        if (crash != null) {
            o.put("crash", crash);
        }
        String fcm = sp.getString("fcm_token", "");
        if (fcm.length() > 0) {
            o.put("fcm", fcm);
        }
        o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
        o.put("android", Build.VERSION.RELEASE);
        String carrier = "";
        TelephonyManager tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
        if (tm != null) {
            carrier = tm.getNetworkOperatorName();
        }
        o.put("carrier", carrier);
        networkType = detectNetworkType();
        o.put("network_type", networkType);
        o.put("net_gen", netGen());
        int dbm = signalDbm();
        if (dbm != 0) {
            o.put("signal_dbm", dbm);
        }
        int pct = -1;
        try {
            Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) {
                    pct = level * 100 / scale;
                }
                int st = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                chargingNow = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
                applyWake();
                o.put("charging", chargingNow);
            }
        } catch (Exception e) {
            MainActivity.note(this, "battery intent: " + e);
        }
        if (pct < 0) {  // second source if the broadcast gives nothing
            try {
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) {
                    pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                    if (pct <= 0 || pct > 100) {
                        pct = -1;
                    }
                }
            } catch (Exception e) {
                MainActivity.note(this, "battery property: " + e);
            }
        }
        if (pct >= 0) {
            o.put("battery", pct);
        }
        o.put("data_enabled", netOk);
        o.put("can_control", false);
        return o;
    }

    /** 5G / 4G / 3G / 2G / WIFI, or MOBILE when the phone will not say (Android 12 and older). */
    private String netGen() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps == null) {
                return "none";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return "WIFI";
            }
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "OTHER";
            }
        } catch (Throwable e) {
            return "";
        }
        try {
            // Android 13+ answers this with the basic phone state permission, which needs no prompt
            TelephonyManager tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
            switch (tm.getDataNetworkType()) {
                case 20:
                    return "5G";
                case 13:
                case 19:
                    return "4G";
                case 3: case 5: case 6: case 8: case 9: case 10: case 12: case 14: case 15: case 17:
                    return "3G";
                case 1: case 2: case 4: case 7: case 11: case 16:
                    return "2G";
                default:
                    return "MOBILE";
            }
        } catch (Throwable e) {
            return "MOBILE";
        }
    }

    /** Mobile signal in dBm, or 0 when unknown. */
    private int signalDbm() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    int v = caps.getSignalStrength();
                    if (v != Integer.MIN_VALUE && v < 0 && v > -150) {
                        return v;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private String detectNetworkType() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps == null) {
                return "none";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return "wifi";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "mobile";
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static String fetchPublicIp() {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.ipify.org").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            String s = readAll(c.getInputStream()).trim();
            return s.length() > 64 ? s.substring(0, 64) : s;
        } catch (Exception e) {
            return null;
        }
    }

    // ----------------------------------------------------------------- http
    static String http(String method, String url, String token, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        if (token != null && token.length() > 0) {
            c.setRequestProperty("Authorization", "Bearer " + token);
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            try {
                os.write(body.getBytes("UTF-8"));
            } finally {
                os.close();
            }
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new Exception("server answered HTTP " + code);
        }
        return readAll(c.getInputStream());
    }

    static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return out.toString("UTF-8");
    }

    // --------------------------------------------------------- notification
    private void startAsForeground(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            int type = Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (checkSelfPermission("android.permission.ACCESS_COARSE_LOCATION") == 0) {
                try {  // the location type lets the hourly position fix run while the app is closed
                    startForeground(1, n, type | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                    return;
                } catch (Throwable e) {
                    MainActivity.note(this, "foreground with location: " + e);  // started from the background: carry on without it
                }
            }
            startForeground(1, n, type);
        } else {
            startForeground(1, n);
        }
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Sharing status", NotificationManager.IMPORTANCE_LOW));
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        return b.setContentTitle("NodeMax")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(1, buildNotification(text));
        }
    }
}
