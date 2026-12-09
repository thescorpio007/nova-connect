package com.nova.connect;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.RingtoneManager;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.net.wifi.WifiManager;
import java.util.*;

/**
 * The watcher. Every half second it pings the router; every 5 s (every second once something looks wrong) it checks the
 * real internet. After 2 misses it moves to the best other saved network.
 */
@SuppressWarnings("deprecation")
public class MonitorService extends Service {
    static final int OK = 0, WEAK = 1, DOWN = 2, PAUSED = 3;

    /** What the screens, the lamp and the report show. */
    static final class State {
        volatile int level = PAUSED;
        volatile String title = "Starting", network = "";
        volatile int ping = -1, net = -1, rssi = -127, lost = 0, checks = 0;
        volatile long rate = 0;
        volatile String lastSwitch = "none yet";
    }
    static final State S = new State();
    static volatile boolean running;

    private volatile boolean stop, switchNow;
    private Thread loop, netLoop;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;
    private volatile int netFails;
    private int gwFails;
    private boolean gwAnswered;
    private String gwSsid = "";
    private long lastSwitchAt, quietUntil, minuteStart, lastScan, downSince;
    private final HashMap<String, Long> bad = new HashMap<>();
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private final ArrayDeque<Long> switches = new ArrayDeque<>();
    private int mChecks, mLost, mPingSum, mPingN, mNetSum, mNetN, mRssiSum, mRssiN;
    private long mRx, mTx;

    private int afterLeft;
    private boolean inFailure;
    private long soundAt;

    /** About 5 minutes of checks are held back; after a failure the next 3 minutes are written too. */
    private void record(String line) {
        if (afterLeft > 0) {
            Logs.append(this, Logs.DETAILS, null, line);
            if (--afterLeft == 0) Logs.append(this, Logs.DETAILS, null, "--- end");
            return;
        }
        recent.addLast(line);
        while (recent.size() > 600) recent.removeFirst();
    }

    private void alarm() {
        long now = System.currentTimeMillis();
        if (!P.on(this, "sound", false) || now - soundAt < 30_000) return;
        soundAt = now;
        try { RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)).play(); }
        catch (Exception ignored) { }
    }

    static void start(Context c) {
        Intent i = new Intent(c, MonitorService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception e) {
            Logs.event(c, "error", "", "could not start monitoring: " + e.getMessage());
        }
    }

    static String statusText(Context c) {
        return "State: " + S.title + (S.network.isEmpty() ? "" : " · " + S.network)
            + "\nMonitoring: " + (running ? (P.on(c, "paused", false) ? "paused" : "on") : "off")
            + "\nSignal: " + (S.rssi > -127 ? S.rssi + " dBm" : "-")
            + "\nRouter: " + ms(S.ping) + " · Internet: " + ms(S.net)
            + "\nLost checks: " + S.lost + " of " + S.checks
            + "\nVPN: " + (Net.vpnOn(c) ? "on" : "off")
            + "\nLast switch: " + S.lastSwitch;
    }

    static String ms(int v) { return v < 0 ? "-" : v + " ms"; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        startForeground(Lamp.ID, Lamp.notification(this));
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaConnect:watch");
        wake.acquire();
        wifiLock = Net.wifi(this).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NovaConnect");
        wifiLock.acquire();
        S.lastSwitch = P.str(this, "lastSwitch", "none yet");
        minuteStart = System.currentTimeMillis();
        mRx = TrafficStats.getTotalRxBytes();
        mTx = TrafficStats.getTotalTxBytes();
        Logs.event(this, "start", "", "monitoring started, build " + Updater.current(this));
        loop = new Thread(this::loop, "watch");
        loop.start();
        netLoop = new Thread(this::netLoop, "internet");
        netLoop.start();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && "switch".equals(i.getAction())) switchNow = true;
        if (i != null && "test".equals(i.getAction())) {
            Context app = getApplicationContext();
            new Thread(() -> Speed.test(app)).start();
        }
        if (i != null && "pause".equals(i.getAction())) {
            boolean p = !P.on(this, "paused", false);
            P.set(this, "paused", p);
            Logs.event(this, p ? "paused" : "resumed", S.network, "by user");
        }
        if (i != null && "refresh".equals(i.getAction())) Lamp.update(this);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        stop = true;
        if (loop != null) loop.interrupt();
        if (netLoop != null) netLoop.interrupt();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        Lamp.remove(this);
        super.onDestroy();
    }

    private void netLoop() {
        int n = 0;
        while (!stop) {
            try {
                if (!P.on(this, "paused", false) && (Net.wifiConnected(this) || Net.wired(this))) {
                    int ms = Net.internet(this);
                    S.net = ms;
                    Net.quality(ms);
                    if (ms < 0) netFails++; else { netFails = 0; mNetSum += ms; mNetN++; }
                } else { netFails = 0; S.net = -1; }
                int wait = netFails > 0 ? 1 : 5;
                for (int k = 0; k < wait && !stop; k++) Thread.sleep(1000);
                if (++n % 6 == 0) {
                    Updater.maybe(this);
                    Speed.maybe(this);
                    Speed.watchPlace(this);
                }
                Connector.maybe(this);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Logs.event(this, "error", "", String.valueOf(e));
                Net.sleep(3000);
            }
        }
    }

    private void loop() {
        while (!stop) {
            long t0 = System.currentTimeMillis();
            try { tick(); }
            catch (Exception e) {
                Logs.event(this, "error", S.network, String.valueOf(e));
                Net.sleep(3000);
            }
            long wait = P.checkMs(this) - (System.currentTimeMillis() - t0);
            Net.sleep(Math.max(50, wait));
        }
    }

    private long lastRateAt, lastRateBytes;

    private void tick() {
        long now = System.currentTimeMillis();
        if (now - lastRateAt >= 2000) {
            long total = TrafficStats.getTotalRxBytes() + TrafficStats.getTotalTxBytes();
            if (lastRateAt > 0) S.rate = Math.max(0, (total - lastRateBytes) * 1000 / (now - lastRateAt));
            lastRateAt = now;
            lastRateBytes = total;
        }
        if (now - minuteStart >= 60_000) minute(now);
        if (P.on(this, "paused", false)) { show(PAUSED, "Paused", S.network); switchNow = false; Net.sleep(1000); return; }
        if (Net.wired(this)) { show(netFails >= 2 ? DOWN : OK, netFails >= 2 ? "No internet on cable" : "Wired connection", "Ethernet"); Net.sleep(1000); return; }
        if (!Net.wifi(this).isWifiEnabled()) { show(PAUSED, "Wi-Fi is off", ""); Net.sleep(1000); return; }

        if (!Net.wifiConnected(this)) {
            if (downSince == 0) { downSince = now; Logs.event(this, "drop", S.network, "Wi-Fi disconnected"); dump("Wi-Fi disconnected"); alarm(); }
            record(Logs.now() + " not connected");
            show(DOWN, "Not connected", S.network);
            S.rssi = -127;
            S.ping = -1;
            if (switchNow || now - downSince >= 2500) { switchNow = false; switchBest("not connected", true); }
            return;
        }
        downSince = 0;
        WifiInfo wi = Net.info(this);
        String ssid = Net.clean(wi.getSSID());
        int rssi = wi.getRssi();
        Logs.remember(this, ssid);
        if (!ssid.equals(gwSsid)) { gwSsid = ssid; gwFails = 0; gwAnswered = false; netFails = 0; S.lost = 0; S.checks = 0; }
        S.network = ssid;
        S.rssi = rssi;
        mRssiSum += rssi;
        mRssiN++;

        int ping = Net.ping(Net.gateway(this));
        S.ping = ping;
        S.checks++;
        mChecks++;
        if (ping >= 0) { gwAnswered = true; gwFails = 0; mPingSum += ping; mPingN++; }
        else if (gwAnswered) { gwFails++; S.lost++; mLost++; }   // routers that never answer ping are not counted
        record(Logs.now() + " " + ssid + " signal " + rssi + " router " + ms(ping) + " internet " + ms(S.net));

        boolean routerDown = gwFails >= P.misses(this);
        boolean netDown = netFails >= P.misses(this);
        if (routerDown || netDown) show(DOWN, routerDown ? "Router not answering" : "No internet", ssid);
        else if (rssi < -75 || gwFails > 0 || netFails > 0) show(WEAK, "Weak connection", ssid);
        else show(OK, "Connected", ssid);

        if (!routerDown && !netDown) inFailure = false;
        else if (!inFailure) {
            inFailure = true;
            String why = routerDown ? "router stopped answering" : "no internet";
            Logs.event(this, "failure", ssid, why);
            dump(why);
            alarm();
        }

        if (switchNow) { switchNow = false; switchBest("asked by you", true); return; }
        if (routerDown || netDown) {
            if (now - lastSwitchAt > 8000) switchBest(routerDown ? "router stopped answering" : "no internet", true);
        } else if (rssi < -78 && now - lastSwitchAt > P.holdS(this) * 1000L && P.on(this, "weakSwitch", true)) {
            switchBest("weak signal " + rssi + " dBm", false);
        } else if (rssi < -70 && now - lastScan > 30_000 && P.on(this, "prepare", true)) {
            scan();
        }
    }

    private void scan() {
        lastScan = System.currentTimeMillis();
        try { Net.wifi(this).startScan(); } catch (Exception ignored) { }
    }

    private int score(Net.Saved s, List<String> order) {
        int v = s.rssi + (s.fast && s.rssi > -70 ? 8 : 0);
        int p = order.indexOf(s.ssid);
        if (p >= 0) v += Math.max(0, 40 - p * 10);
        return v;
    }

    private void switchBest(String reason, boolean failure) {
        long now = System.currentTimeMillis();
        if (now < quietUntil && !reason.startsWith("asked")) return;
        if (now - lastScan > 10_000) scan();
        List<String> order = Arrays.asList(P.str(this, "order", "").split("\n"));
        List<String> off = Arrays.asList(P.str(this, "never", "").split("\n"));
        Net.Saved best = null;
        int current = Integer.MIN_VALUE;
        for (Net.Saved s : Net.saved(this)) {
            Logs.remember(this, s.ssid);
            if (s.ssid.equals(S.network) && Net.wifiConnected(this)) { current = score(s, order); continue; }
            if (!s.visible || s.rssi < -85 || off.contains(s.ssid)) continue;
            Long b = bad.get(s.ssid);
            if (b != null && now - b < 120_000) continue;
            if (best == null || score(s, order) > score(best, order)) best = s;
        }
        if (best == null) { quietUntil = now + 5000; return; }
        if (!failure && (best.rssi < -70 || score(best, order) < current + 12)) { lastSwitchAt = now; return; }

        String from = S.network;
        if (failure && !from.isEmpty() && !reason.startsWith("asked")) { bad.put(from, now); }
        show(WEAK, "Switching", best.ssid);
        long t = System.currentTimeMillis();
        boolean ok = Net.connect(this, best.id, best.ssid, 8000);
        long took = System.currentTimeMillis() - t;
        lastSwitchAt = System.currentTimeMillis();
        gwFails = 0;
        netFails = 0;
        if (ok) {
            S.network = best.ssid;
            S.lastSwitch = String.format(Locale.US, "%.1f s, %s", took / 1000.0, Logs.now().substring(5, 16));
            P.set(this, "lastSwitch", S.lastSwitch);
            Logs.event(this, "switch", best.ssid, "from " + from + " · " + reason + " · " + took + " ms");
        } else {
            bad.put(best.ssid, lastSwitchAt);
            Logs.event(this, "switch-failed", best.ssid, "from " + from + " · " + reason);
        }
        switches.addLast(lastSwitchAt);
        while (!switches.isEmpty() && lastSwitchAt - switches.peekFirst() > 120_000) switches.removeFirst();
        if (switches.size() >= 4) {          // the internet itself is probably down: stop jumping for a minute
            quietUntil = lastSwitchAt + 60_000;
            switches.clear();
            Logs.event(this, "pause-switching", S.network, "4 switches in 2 minutes, waiting 60 s");
        }
    }

    private void dump(String why) {
        Logs.append(this, Logs.DETAILS, null, "--- " + Logs.now() + " " + why);
        for (String s : recent) Logs.append(this, Logs.DETAILS, null, s);
        recent.clear();
        afterLeft = 360;
    }

    private void minute(long now) {
        long rx = TrafficStats.getTotalRxBytes(), tx = TrafficStats.getTotalTxBytes();
        if (mChecks > 0) Logs.append(this, Logs.MINUTES, "time,network,signal_dbm,router_ms,internet_ms,checks,lost,received_kb,sent_kb",
            Logs.now() + "," + Logs.csv(S.network) + "," + (mRssiN > 0 ? mRssiSum / mRssiN : "") + "," + (mPingN > 0 ? mPingSum / mPingN : "") + ","
            + (mNetN > 0 ? mNetSum / mNetN : "") + "," + mChecks + "," + mLost + "," + Math.max(0, rx - mRx) / 1024 + "," + Math.max(0, tx - mTx) / 1024);
        mChecks = mLost = mPingSum = mPingN = mNetSum = mNetN = mRssiSum = mRssiN = 0;
        mRx = rx;
        mTx = tx;
        minuteStart = now;
    }

    private String shown = "";

    private void show(int level, String title, String network) {
        S.level = level;
        S.title = title;
        String k = level + title + network + (S.net >= 0 ? S.net / 50 : -1);
        if (!k.equals(shown)) { shown = k; Lamp.update(this); }
    }
}
