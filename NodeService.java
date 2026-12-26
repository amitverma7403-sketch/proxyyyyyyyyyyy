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
 * timer except a safety check every 5 minutes (KeepAlive).
 */
public class NodeService extends Service {
    static volatile String status = "Stopped";
    static volatile String publicIp = "-";
    static volatile String networkType = "-";
    static volatile String lastLog = "";
    static final String CHECK = "check";          // nudge from KeepAlive
    static volatile Link link = null;             // the direct link while it is running
    static volatile int quiet = 240;              // the server never leaves the link silent for longer than this (seconds)
    static volatile boolean managed = false;      // the server runs the update queue, so this phone waits for its turn
    static volatile long carriedToday = 0;        // traffic carried today, counted by the server
    static volatile long carriedAt = 0;           // Link.carried when the server last said so
    static volatile String wakeMode = "auto";     // auto: awake only while traffic moves (or on the charger) | always | never
    static volatile boolean chargingNow = false;
    static volatile boolean netOk = true;         // last known real internet state
    static volatile boolean running = false;

    private static final String CHANNEL = "node";
    private volatile boolean stopped = false;
    private Thread worker;
    private final Object kickLock = new Object();
    private boolean kicked = false;
    private ConnectivityManager.NetworkCallback netCb;
    private Network net;                          // the network the link was opened on
    private volatile long wokeAt = 0;
    private boolean alerted = false;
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
            if (l != null && l.up && System.currentTimeMillis() - l.lastRx > (quiet + 100) * 1000L) {
                MainActivity.note(this, "link silent for too long, reconnecting");
                l.stop();  // the server speaks at least that often, so this link is dead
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
            new java.io.File(getFilesDir(), "frpc.toml").delete();  // left by app versions before 3.1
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
                meter(NodeService.this);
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
                    meter(NodeService.this);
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
                return info(getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)).toString();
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
        int wait = 1, failed = 0;
        while (!stopped) {
            try {
                if (!hasNetwork()) {
                    netOk = false;
                    say("No internet");
                    pause(10 * 60000L);
                    wait = 1;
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
                    failed = 0;
                    if (System.currentTimeMillis() - t0 > 30000) {
                        wait = 1;
                    }
                } else if (r == Link.NO_REACH) {
                    if (++failed == 7 && !alerted) {  // about a minute of tries on a network that claims to work
                        alerted = true;
                        alertNoInternet();
                    }
                } else {  // reached the server, but it did not accept the link (being updated, or missing the nginx rule)
                    MainActivity.note(this, "server answered " + r);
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
        status = "Removed in the panel. Open the app to connect again.";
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
            settings(m);
            managed = m.optBoolean("managed");
            quiet = Math.max(60, Math.min(600, m.optInt("quiet", 280)));
            carriedAt = l.carried.get();
            carriedToday = m.optLong("carried_today", carriedToday);
            publicIp = m.optString("ip", publicIp);
            if (alerted) {
                alerted = false;
                cancelNotice(2);
            }
            say("Connected");
            if (!managed) {
                Updater.background(this, false);
            }
        } catch (Throwable e) {
            MainActivity.note(this, "server message: " + e);
        }
    }

    /** Tells the server how an update is going, so its queue can move on to the next phone. */
    static void tellUpdate(String s) {
        Link l = link;
        if (l != null && l.up && managed) {
            try {
                l.send(new JSONObject().put("upd", s).toString());
            } catch (Exception ignored) {
            }
        }
    }

    private void settings(JSONObject hb) throws Exception {
        SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String panel = sp.getString("panel", ""), token = sp.getString("token", "");
        MainActivity.markCrashSent(this);  // the server has the crash report now
        wakeMode = hb.optString("wake", wakeMode);
        sp.edit().putString("wake", wakeMode).apply();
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

    // ----------------------------------------------------------------- info
    private synchronized JSONObject info(SharedPreferences sp) throws Exception {
        JSONObject o = new JSONObject();
        o.put("app_ver", MainActivity.appVersion(this));
        o.put("app_code", Updater.myCode(this));
        String sim = sp.getString("sim_number", "");
        if (sim.length() == 10) {
            o.put("sim_number", sim);  // only after the person picked it in Android's own window
        }
        Link lk = link;
        if (lk != null) {
            o.put("diag", new JSONObject().put("v4_ok", lk.ok4.get()).put("v4_slow", lk.slow4.get()).put("v6_ok", lk.ok6.get())
                    .put("v6_slow", lk.slow6.get()).put("dns_ok", lk.dnsOk.get()).put("dns_backup", lk.dnsBackup.get()).put("dns_fail", lk.dnsBad.get()));
        }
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
                chargingNow = bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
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
