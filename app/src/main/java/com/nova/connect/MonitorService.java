package com.nova.connect;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.RingtoneManager;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.*;

/**
 * The watcher. It pings the router every half second (every 5 s when the device is idle on battery) and checks the real
 * internet. After repeated misses it moves to the best other saved network that has a password; when none works it can
 * hand over to mobile data. It never connects to a network without a password.
 */
@SuppressWarnings("deprecation")
public class MonitorService extends Service {
    static final int OK = 0, WEAK = 1, DOWN = 2, PAUSED = 3;
    static final int SLOW_MS = 1500, AMBER_MS = 1000, STALL_MS = 3000;

    /** What the screens, the lamp and the report show. */
    static final class State {
        volatile int level = PAUSED;
        volatile String title = "Starting", network = "", mac = "";
        volatile int ping = -1, net = -1, rssi = -127, lost = 0, checks = 0;
        volatile long rate = 0;
        volatile String lastSwitch = "none yet";
        volatile boolean onData, roamAsk;
        volatile String openAsk = "";
    }
    static final State S = new State();
    static volatile boolean running;
    private static volatile long beat;

    /** Milliseconds since the watcher last moved. */
    static long silentFor() { return SystemClock.elapsedRealtime() - beat; }

    private volatile boolean stop, switchNow, stayAsked, useDataAsked, fullSpeed = true;
    private Thread loop, netLoop;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;
    private volatile int netFails, slowChecks, amberChecks;
    private int gwFails, openId = -1, afterLeft;
    private boolean gwAnswered, inFailure, roamOk;
    private String gwSsid = "", openName = "", higher = "";
    private long lastSwitchAt, quietUntil, minuteStart, lastScan, downSince, soundAt, higherSince, higherChecked, slowSwitchAt, dataTryAt, openToldAt, roamToldAt, dataStayUntil, dataProbeAt;
    private int dataRound, dataGood;
    private final HashMap<String, Long> bad = new HashMap<>();
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private final ArrayDeque<Long> switches = new ArrayDeque<>();
    private int mChecks, mLost, mPingSum, mPingN, mNetSum, mNetN, mRssiSum, mRssiN;
    private long mRx, mTx;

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

    private void dump(String why) {
        Logs.append(this, Logs.DETAILS, null, "--- " + Logs.now() + " " + why);
        for (String s : recent) Logs.append(this, Logs.DETAILS, null, s);
        recent.clear();
        afterLeft = 360;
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
            + "\nRouter MAC: " + (S.mac.isEmpty() ? "-" : S.mac)
            + "\nMonitoring: " + (running ? (P.on(c, "paused", false) ? "paused" : "on") : "off")
            + "\nChoosing by: " + (Rank.myOrder(c) ? "my order" : "best performance")
            + "\nSignal: " + (S.rssi > -127 ? S.rssi + " dBm" : "-")
            + "\nRouter: " + ms(S.ping) + " · Internet: " + ms(S.net)
            + (Blind.active(c) ? "\nLocation off: " + Blind.list(c).size() + " saved numbers to try" : "")
            + "\nLost checks: " + S.lost + " of " + S.checks
            + "\nVPN: " + (Net.vpnOn(c) ? "on" : "off")
            + "\nLast switch: " + S.lastSwitch;
    }

    static String ms(int v) { return v < 0 ? "-" : v + " ms"; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        beat = SystemClock.elapsedRealtime();
        startForeground(Lamp.ID, Lamp.notification(this));
        long boot = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        if (P.on(this, "svcUp", false) && Math.abs(boot - P.time(this, "svcBoot")) < 60_000)
            Logs.event(this, "restart", "", "monitoring was started again after it had stopped");
        P.set(this, "svcUp", true);
        P.set(this, "svcBoot", boot);
        Watchdog.next(this, Watchdog.EVERY);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaConnect:watch");
        wake.acquire();
        wifiLock = Net.wifi(this).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NovaConnect");
        wifiLock.setReferenceCounted(false);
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
        String a = i == null ? null : i.getAction();
        if ("switch".equals(a)) switchNow = true;
        if ("stay".equals(a)) stayAsked = true;
        if ("usedata".equals(a)) useDataAsked = true;
        if ("test".equals(a)) {
            Context app = getApplicationContext();
            new Thread(() -> Speed.test(app)).start();
        }
        if ("pause".equals(a)) {
            boolean p = !P.on(this, "paused", false);
            P.set(this, "pausedAt", p ? System.currentTimeMillis() : 0L);
            P.set(this, "paused", p);
            Logs.event(this, p ? "paused" : "resumed", S.network, "by user");
        }
        if ("refresh".equals(a)) Lamp.update(this);
        return START_STICKY;
    }

    /** Swiped away from the recent apps: come straight back. */
    @Override public void onTaskRemoved(Intent root) {
        Watchdog.next(this, 2000);
        super.onTaskRemoved(root);
    }

    @Override public void onDestroy() {
        Watchdog.next(this, 5000);          // the system or a cleaner stopped the service: start again
        running = false;
        stop = true;
        if (loop != null) loop.interrupt();
        if (netLoop != null) netLoop.interrupt();
        leaveData();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        Lamp.remove(this);
        super.onDestroy();
    }

    private void netLoop() {
        long checkedAt = 0, houseAt = 0;
        while (!stop) {
            try {
                long now = System.currentTimeMillis();
                int every = netFails > 0 ? 1000 : fullSpeed ? 5000 : 30_000;
                if (now - checkedAt >= every) {
                    checkedAt = now;
                    if (!P.on(this, "paused", false) && (Net.wifiConnected(this) || Net.wired(this) || Net.cellularUp(this))) {
                        String on = Net.wifiConnected(this) ? S.network : "";
                        int ms = Net.internet(this);
                        S.net = ms;
                        Net.quality(ms);
                        if (ms < 0 || ms >= STALL_MS) netFails++;   // an answer after 3 s or more is no use to you
                        else {
                            netFails = 0;
                            mNetSum += ms;
                            mNetN++;
                            if (!on.isEmpty() && on.equals(S.network)) Rank.sample(this, on, ms);
                        }
                        slowChecks = ms > SLOW_MS ? slowChecks + 1 : 0;
                        amberChecks = ms > AMBER_MS ? amberChecks + 1 : 0;
                    } else { netFails = slowChecks = amberChecks = 0; S.net = -1; }
                }
                if (now - houseAt >= 30_000) {
                    houseAt = now;
                    Blind.remember(this);
                    Updater.maybe(this);
                    Speed.maybe(this);
                    Speed.watchPlace(this);
                }
                Connector.maybe(this);
                Thread.sleep(1000);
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
            beat = SystemClock.elapsedRealtime();
            autoResume(t0);
            try { tick(); }
            catch (Exception e) {
                Logs.event(this, "error", S.network, String.valueOf(e));
                Net.sleep(3000);
            }
            long wait = (fullSpeed ? P.checkMs(this) : 5000) - (System.currentTimeMillis() - t0);
            Net.sleep(Math.max(50, wait));
        }
    }

    /** A pause ends by itself after one hour. */
    private void autoResume(long now) {
        if (!P.on(this, "paused", false)) return;
        long at = P.time(this, "pausedAt");
        if (at == 0) { P.set(this, "pausedAt", now); return; }
        if (now - at < 3600_000L) return;
        P.set(this, "paused", false);
        Logs.event(this, "resumed", S.network, "by itself after 1 hour");
    }

    // ---- test: switching with Location off (see Blind)
    private String blindName = "";
    private int blindNext;
    private long blindQuiet, blindToldAt;

    /** Tries the noted saved networks one by one until one gives internet. */
    private void blindSwitch(String reason, boolean asked) {
        long now = System.currentTimeMillis();
        if (!asked && now < blindQuiet) return;
        List<Blind.Entry> all = Blind.list(this);
        if (all.isEmpty()) {
            if (now - blindToldAt > 600_000) {
                blindToldAt = now;
                Logs.event(this, "blind", "", "Location is off and no network numbers were noted since the phone started: switch Location on once");
            }
            blindQuiet = now + 60_000;
            return;
        }
        Logs.event(this, "blind", blindName, "Location off, trying saved networks: " + reason);
        for (int n = 0; n < Math.min(5, all.size()); n++) {
            if (stop || P.on(this, "paused", false) || !Blind.active(this)) return;
            Blind.Entry e = all.get(Math.abs(blindNext++ % all.size()));
            show(WEAK, "Location off: trying saved network", e.ssid);
            beat = SystemClock.elapsedRealtime();
            long t = System.currentTimeMillis();
            int joined = Blind.join(this, e.id);
            beat = SystemClock.elapsedRealtime();
            if (joined == 0) { Logs.event(this, "blind", e.ssid, "could not join"); continue; }
            if (Net.internet(this) < 0 && Net.internet(this) < 0) { Logs.event(this, "blind", e.ssid, joined > 0 ? "joined, no internet" : "Android did not leave the old network"); continue; }
            long took = System.currentTimeMillis() - t;
            blindName = joined > 0 ? e.ssid : "";            // the name is only certain when the old network was left
            S.network = blindName;
            S.onData = false;
            gwFails = netFails = slowChecks = amberChecks = 0;
            gwAnswered = inFailure = false;
            lastSwitchAt = System.currentTimeMillis();
            blindQuiet = lastSwitchAt + 15_000;
            S.lastSwitch = String.format(Locale.US, "%.1f s, %s", took / 1000.0, Logs.now().substring(5, 16));
            P.set(this, "lastSwitch", S.lastSwitch);
            Logs.event(this, "switch", blindName, joined > 0 ? "Location off, saved number · " + took + " ms"
                : "Location off: internet is back, but Android did not leave the old network");
            return;
        }
        blindQuiet = System.currentTimeMillis() + 60_000;
        gwFails = netFails = 0;
        Logs.event(this, "blind", "", "no internet on the networks tried, next try in 1 minute");
        try { Net.wifi(this).reconnect(); } catch (Exception ignored) { }
        if (!S.onData && !asked) toData(reason);
    }

    private long warnAt;

    /** New Android hides the saved list: tell the user which networks are near, so that he can choose by hand. */
    private void warnByHand(String why) {
        long now = System.currentTimeMillis();
        if (Build.VERSION.SDK_INT < 29 || now - warnAt < 600_000 || Blind.list(this).size() > 0 || Net.anyUsable(this, S.network)) return;
        warnAt = now;
        StringBuilder near = new StringBuilder();
        try {
            ArrayList<android.net.wifi.ScanResult> sr = new ArrayList<>(Net.wifi(this).getScanResults());
            Collections.sort(sr, (a, b) -> b.level - a.level);
            HashSet<String> seen = new HashSet<>();
            for (android.net.wifi.ScanResult r : sr) {
                if (r.SSID == null || r.SSID.isEmpty() || r.SSID.equals(S.network) || !seen.add(r.SSID)) continue;
                String cap = String.valueOf(r.capabilities);
                if (!(cap.contains("WPA") || cap.contains("PSK") || cap.contains("SAE") || cap.contains("EAP")) || cap.contains("OWE")) continue;
                if (near.length() > 0) near.append(", ");
                near.append(r.SSID).append(" (").append(r.level).append(" dBm)");
                if (seen.size() >= 4) break;
            }
        } catch (Exception ignored) { }
        Logs.event(this, "warn", S.network, why + ": asked you to choose another network by hand");
        Updater.wifiWarn(this, S.network.isEmpty() ? "Wi-Fi problem" : S.network + ": " + why,
            "Tap to open the Wi-Fi list and choose another network." + (near.length() > 0 ? " Nearby with a password: " + near : ""));
    }

    private long lastRateAt, lastRateBytes, powerAt;

    /** Full speed while the screen is on, while charging or while data is flowing. */
    private void power(long now) {
        if (now - powerAt < 2000) return;
        powerAt = now;
        boolean full = true;
        if (P.on(this, "batterySave", true)) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            boolean charging = b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            full = pm.isInteractive() || charging || S.rate > 30_000;
        }
        fullSpeed = full;
        if (full && !wifiLock.isHeld()) wifiLock.acquire();
        if (!full && wifiLock.isHeld()) wifiLock.release();
    }

    private void tick() {
        long now = System.currentTimeMillis();
        if (now - lastRateAt >= 2000) {
            long total = TrafficStats.getTotalRxBytes() + TrafficStats.getTotalTxBytes();
            if (lastRateAt > 0) S.rate = Math.max(0, (total - lastRateBytes) * 1000 / (now - lastRateAt));
            lastRateAt = now;
            lastRateBytes = total;
        }
        power(now);
        if (now - minuteStart >= 60_000) minute(now);
        if (P.on(this, "paused", false)) { leaveData(); S.openAsk = ""; S.roamAsk = false; show(PAUSED, "Paused", S.network); switchNow = false; Net.sleep(1000); return; }
        if (Net.wired(this)) { leaveData(); show(netFails >= 2 ? DOWN : OK, netFails >= 2 ? "No internet on cable" : "Wired connection", "Ethernet"); Net.sleep(1000); return; }
        if (!Net.wifi(this).isWifiEnabled()) {
            S.onData = false;
            S.mac = "";
            boolean cell = Net.cellularUp(this);
            show(cell ? WEAK : PAUSED, cell ? "Mobile data (Wi-Fi is off)" : "Wi-Fi is off", "");
            Net.sleep(1000);
            return;
        }
        if (stayAsked) { stayAsked = false; stay(); return; }
        if (useDataAsked) { useDataAsked = false; roamOk = true; S.roamAsk = false; toData("asked by you"); return; }

        if (!Net.wifiConnected(this)) {
            S.rssi = -127;
            S.ping = -1;
            S.mac = "";
            if (S.onData) {
                downSince = 0;
                show(netFails >= 3 ? DOWN : WEAK, netFails >= 3 ? "Mobile data: no internet" : "Mobile data", "");
                if (switchNow || now - dataTryAt >= 120_000) {
                    switchNow = false;
                    if (Blind.active(this)) { dataTryAt = now; blindSwitch("on mobile data", false); }
                    else retryFromData();
                }
                return;
            }
            if (downSince == 0) {
                downSince = now;
                if (openName.isEmpty()) { Logs.event(this, "drop", S.network, "Wi-Fi disconnected"); dump("Wi-Fi disconnected"); Rank.drop(this, S.network); alarm(); }
            }
            record(Logs.now() + " not connected");
            boolean cell = Net.cellularUp(this);
            show(cell ? WEAK : DOWN, cell ? "Mobile data" : "Not connected", cell ? "" : S.network);
            if (switchNow || now - downSince >= 2500) {
                switchNow = false;
                blindName = "";
                if (Blind.active(this)) blindSwitch("not connected", false);
                else switchBest("not connected", true);
            }
            return;
        }
        downSince = 0;
        if (S.onData && stayOnData(now)) return;
        if (S.onData) { S.onData = false; dataRound = 0; Logs.event(this, "wifi", Net.clean(Net.info(this).getSSID()), "back from mobile data"); }
        WifiInfo wi = Net.info(this);
        String ssid = Net.clean(wi.getSSID());
        int rssi = wi.getRssi();
        Logs.remember(this, ssid);

        // Never stay on a network without a password unless you said so.
        if (Net.currentOpen(this, wi)) {
            if (ssid.isEmpty() || !ssid.equals(P.str(this, "openOk", ""))) { blockOpen(ssid, wi.getNetworkId()); return; }
        } else if (!ssid.isEmpty()) {
            P.set(this, "openOk", "");
        }
        openName = "";
        if (S.openAsk.equals(ssid)) S.openAsk = "";
        boolean blind = Blind.active(this);
        if (!ssid.isEmpty()) blindName = "";

        if (!ssid.equals(gwSsid)) { gwSsid = ssid; gwFails = 0; gwAnswered = false; netFails = slowChecks = amberChecks = 0; S.lost = 0; S.checks = 0; }
        S.network = ssid.isEmpty() && blind ? blindName : ssid;
        S.mac = Net.mac(wi);
        S.rssi = rssi;
        mRssiSum += rssi;
        mRssiN++;

        int ping = Net.ping(Net.gateway(this));
        S.ping = ping;
        S.checks++;
        mChecks++;
        if (ping >= 0) { gwAnswered = true; gwFails = 0; mPingSum += ping; mPingN++; }
        else if (gwAnswered) { gwFails++; S.lost++; mLost++; }   // routers that never answer ping are not counted
        record(Logs.now() + " " + ssid + " " + S.mac + " signal " + rssi + " router " + ms(ping) + " internet " + ms(S.net));

        boolean routerDown = gwFails >= P.misses(this);
        boolean netDown = netFails >= P.misses(this);
        if (routerDown || netDown) show(DOWN, routerDown ? "Router not answering" : "No internet", ssid);
        else if (amberChecks >= 2) { show(WEAK, "Slow internet", ssid); if (amberChecks >= 6) warnByHand("slow internet"); }
        else if (rssi < -75 || gwFails > 0 || netFails > 0) show(WEAK, "Weak connection", ssid);
        else { show(OK, blind ? "Connected, Location off" : "Connected", S.network); S.roamAsk = false; roamOk = false; }

        if (!routerDown && !netDown) inFailure = false;
        else if (!inFailure) {
            inFailure = true;
            String why = routerDown ? "router stopped answering" : "no internet";
            Logs.event(this, "failure", ssid, why);
            Rank.drop(this, ssid);
            warnByHand(why);
            dump(why);
            alarm();
        }

        boolean settled = now - lastSwitchAt > P.holdS(this) * 1000L;
        if (blind && (switchNow || routerDown || netDown)) {
            boolean asked = switchNow;
            switchNow = false;
            if (asked || now - lastSwitchAt > 8000) blindSwitch(asked ? "asked by you" : routerDown ? "router stopped answering" : "no internet", asked);
            return;
        }
        if (switchNow) { switchNow = false; switchBest("asked by you", true); return; }
        if (routerDown || netDown) {
            if (now - lastSwitchAt > 8000) switchBest(routerDown ? "router stopped answering" : "no internet", true);
        } else if (rssi < -78 && settled && P.on(this, "weakSwitch", true)) {
            switchBest("weak signal " + rssi + " dBm", false);
        } else if (slowChecks >= 3 && settled && S.rate < 200_000 && now - slowSwitchAt > 300_000) {
            slowSwitchAt = now;          // a busy line answers slowly too, so only when little data is flowing
            switchBest("slow internet " + S.net + " ms", false);
        } else {
            if (Rank.myOrder(this)) backToHigher(now);
            boolean low = rssi < -70 && P.on(this, "prepare", true);
            if ((low || (Rank.myOrder(this) && fullSpeed)) && now - lastScan > (low ? 30_000 : 60_000)) scan();
        }
    }

    /** "My order": go back to a higher choice once it has been in good range for a minute. */
    private void backToHigher(long now) {
        if (now - higherChecked < 5000) return;
        higherChecked = now;
        List<String> order = Rank.list(this, "order");
        int mine = order.indexOf(S.network);
        int above = mine < 0 ? order.size() : mine;
        if (above == 0 || now - lastScan > 90_000) { higher = ""; return; }
        List<String> never = Rank.list(this, "never");
        Net.Saved best = null;
        int at = above;
        for (Net.Saved s : Net.saved(this)) {
            int p = order.indexOf(s.ssid);
            if (p < 0 || p >= at || s.open || !s.visible || s.rssi < -72 || never.contains(s.ssid) || !Net.canConnect(this, s)) continue;
            Long b = bad.get(s.ssid);
            if (b != null && now - b < 600_000) continue;
            best = s;
            at = p;
        }
        if (best == null) { higher = ""; return; }
        if (!best.ssid.equals(higher)) { higher = best.ssid; higherSince = now; return; }
        if (now - higherSince >= 60_000 && now - lastSwitchAt > P.holdS(this) * 1000L) {
            higher = "";
            go(best, "your higher choice is back");
        }
    }

    private void scan() {
        lastScan = System.currentTimeMillis();
        try { Net.wifi(this).startScan(); } catch (Exception ignored) { }
    }

    /** The best protected saved network in range, not counting the one in use. */
    private Net.Saved best(List<Net.Saved> all) {
        long now = System.currentTimeMillis();
        List<String> never = Rank.list(this, "never");
        Rank.sort(this, all);
        for (Net.Saved s : all) {
            Logs.remember(this, s.ssid);
            if (s.ssid.equals(S.network) && Net.wifiConnected(this)) continue;
            if (s.open || !s.visible || s.rssi < -85 || never.contains(s.ssid) || !Net.canConnect(this, s)) continue;
            Long b = bad.get(s.ssid);
            if (b != null && now - b < 120_000) continue;
            return s;
        }
        return null;
    }

    private void switchBest(String reason, boolean failure) {
        long now = System.currentTimeMillis();
        if (now < quietUntil && !reason.startsWith("asked")) return;
        if (now - lastScan > 10_000) scan();
        List<Net.Saved> all = Net.saved(this);
        Net.Saved best = best(all);
        if (best == null) {
            quietUntil = now + 5000;
            if (failure && Net.wifiConnected(this) && !S.onData && !reason.startsWith("asked")) toData(reason);
            return;
        }
        if (!failure) {
            Net.Saved current = null;
            for (Net.Saved s : all) if (s.ssid.equals(S.network)) current = s;
            if (best.rssi < -70) return;
            if (reason.startsWith("slow")) {
                int seen = Rank.latency(this, best.ssid);
                if (seen > 0 && seen > S.net * 6 / 10) return;
            } else if (current != null && Rank.score(this, best) < Rank.score(this, current) + 12) {
                lastSwitchAt = now;
                return;
            }
        }
        if (failure && !S.network.isEmpty() && !reason.startsWith("asked")) bad.put(S.network, now);
        go(best, reason);
    }

    private void go(Net.Saved best, String reason) {
        String from = S.network;
        show(WEAK, "Switching", best.ssid);
        long t = System.currentTimeMillis();
        boolean ok = Net.connect(this, best.id, best.ssid, 8000);
        long took = System.currentTimeMillis() - t;
        lastSwitchAt = System.currentTimeMillis();
        gwFails = netFails = slowChecks = amberChecks = 0;
        if (ok) {
            S.network = best.ssid;
            openName = "";
            S.lastSwitch = String.format(Locale.US, "%.1f s, %s", took / 1000.0, Logs.now().substring(5, 16));
            P.set(this, "lastSwitch", S.lastSwitch);
            Logs.event(this, "switch", best.ssid, "from " + from + " · " + reason + " · " + took + " ms · " + best.mac);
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

    private void waitDisconnected() {
        for (int i = 0; i < 12 && Net.wifiConnected(this); i++) Net.sleep(250);
    }

    /** No saved Wi-Fi works: let go of Wi-Fi so that Android uses mobile data. */
    private void toData(String reason) {
        if (!P.on(this, "useData", true) || !Net.dataAvailable(this)) return;
        long now = System.currentTimeMillis();
        if (Net.roaming(this) && !roamOk) {
            S.roamAsk = true;
            if (now - roamToldAt > 600_000) {
                roamToldAt = now;
                Lamp.ask(this, 22, "No Wi-Fi internet", "Mobile data is roaming and may cost money.", "USE MOBILE DATA", "usedata");
            }
            return;
        }
        Net.wifi(this).disconnect();
        waitDisconnected();
        S.onData = true;
        S.roamAsk = false;
        dataTryAt = now;
        dataRound = 1;
        dataGood = 0;
        dataProbeAt = 0;
        dataStayUntil = now + 30_000;
        netFails = gwFails = 0;
        lastSwitchAt = now;
        Logs.event(this, "mobile-data", S.network, "no saved Wi-Fi works: " + reason);
        show(WEAK, "Mobile data", "");
    }

    /**
     * Android joins the saved Wi-Fi again by itself a moment after Nova lets go of it. While that Wi-Fi has no working
     * internet, Nova stays on "mobile data" and does not flip back: it asks Android to let go again every 30 s, then
     * 1, 2, 4 and at most 5 minutes. Wi-Fi counts as back only after 3 good checks in a row, 5 s apart.
     */
    private boolean stayOnData(long now) {
        if (!Net.dataAvailable(this)) return false;
        if (now - dataProbeAt >= 5000) {
            dataProbeAt = now;
            boolean good = Net.ping(Net.gateway(this)) >= 0;
            if (good) { int ms = Net.internet(this); good = ms >= 0 && ms < STALL_MS; }
            dataGood = good ? dataGood + 1 : 0;
            if (dataGood >= 3) { netFails = gwFails = slowChecks = amberChecks = 0; return false; }
            if (!good && now >= dataStayUntil && Net.dataAvailable(this)) {
                dataRound = Math.min(dataRound + 1, 5);
                dataStayUntil = now + Math.min(300_000L, 30_000L << (dataRound - 2));
                Net.wifi(this).disconnect();
                waitDisconnected();
                dataTryAt = System.currentTimeMillis();
                Logs.event(this, "mobile-data", S.network, "Wi-Fi still has no internet: staying on mobile data, next look in " + (dataStayUntil - now) / 1000 + " s");
            }
        }
        show(WEAK, "Mobile data", "Wi-Fi not good yet");
        return true;
    }

    /** Every 2 minutes on mobile data: try the best saved network and stay only if the internet works there. */
    private void retryFromData() {
        dataTryAt = System.currentTimeMillis();
        scan();
        S.network = "";
        Net.Saved best = best(Net.saved(this));
        if (best == null) return;
        boolean ok = Net.connect(this, best.id, best.ssid, 8000);
        if (ok && (Net.internet(this) >= 0 || Net.internet(this) >= 0)) {
            S.onData = false;
            S.network = best.ssid;
            roamOk = false;
            lastSwitchAt = System.currentTimeMillis();
            netFails = gwFails = slowChecks = amberChecks = 0;
            Logs.event(this, "wifi", best.ssid, "back from mobile data");
            return;
        }
        bad.put(best.ssid, System.currentTimeMillis() + 150_000);   // so the next try picks another one
        Net.wifi(this).disconnect();
        waitDisconnected();
    }

    /** Lets Android join Wi-Fi again after Nova had let go of it. */
    private void leaveData() {
        if (!S.onData && openName.isEmpty()) return;
        S.onData = false;
        openName = "";
        try { Net.wifi(this).reconnect(); } catch (Exception ignored) { }
    }

    private void blockOpen(String ssid, int id) {
        long now = System.currentTimeMillis();
        Net.wifi(this).disconnect();
        openName = ssid.isEmpty() ? "open network" : ssid;
        openId = id;
        S.openAsk = openName;
        if (now - openToldAt > 60_000) {
            openToldAt = now;
            Logs.event(this, "open-blocked", openName, "left a network without a password");
            Lamp.ask(this, 23, "Left open Wi-Fi: " + openName, "It has no password. Stay only if you chose it.", "STAY ON IT", "stay");
        }
        show(WEAK, "Open Wi-Fi blocked", openName);
        waitDisconnected();
        S.network = "";
    }

    private void stay() {
        if (S.openAsk.isEmpty() || openId < 0) return;
        String ssid = S.openAsk;
        P.set(this, "openOk", ssid);
        S.openAsk = "";
        openName = "";
        S.onData = false;
        Logs.event(this, "open-allowed", ssid, "by user");
        Net.connect(this, openId, ssid, 8000);
        lastSwitchAt = System.currentTimeMillis();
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
        String k = level + title + network + S.openAsk + S.roamAsk + (S.net >= 0 ? S.net / 50 : -1);
        if (!k.equals(shown)) { shown = k; Lamp.update(this); }
    }
}
