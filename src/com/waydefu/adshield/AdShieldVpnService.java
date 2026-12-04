package com.waydefu.adshield;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.service.quicksettings.TileService;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DNS-only local VpnService.
 * Routes ONLY virtual DNS IPs (/32 and /128) through TUN so app data traffic bypasses VPN completely.
 * Supports bounded TTL cache, in-flight query coalescing, CNAME chain filtering, and upstream TCP fallback.
 */
public final class AdShieldVpnService extends VpnService {

    private static final String TAG = "AdShieldVpn";

    public static final String ACTION_START = "com.waydefu.adshield.ACTION_START";
    public static final String ACTION_STOP = "com.waydefu.adshield.ACTION_STOP";
    public static final String ACTION_PAUSE_60S = "com.waydefu.adshield.ACTION_PAUSE_60S";
    public static final String ACTION_RESUME = "com.waydefu.adshield.ACTION_RESUME";
    public static final String ACTION_RECONFIGURE = "com.waydefu.adshield.ACTION_RECONFIGURE";

    private static final int VPN_MTU = 1500;
    private static final String VIRTUAL_IPV4 = "10.111.222.1";
    private static final String VIRTUAL_DNS_V4 = "10.111.222.2";
    private static final String VIRTUAL_IPV6 = "fd00:1:fd00:1:fd00:1:fd00:1";
    private static final String VIRTUAL_DNS_V6 = "fd00:1:fd00:1:fd00:1:fd00:2";

    private static final int UPSTREAM_TIMEOUT_MS = 2200;
    private static final int MAX_INFLIGHT_COALESCE = 64;

    private static final String CHANNEL_ID = "adshield_vpn_channel";
    private static final int NOTIF_ID = 1001;

    private static final class VpnSession {
        final AtomicBoolean alive = new AtomicBoolean(true);
        final Object writeLock = new Object();
        final ParcelFileDescriptor pfd;
        final FileOutputStream out;
        final ExecutorService executor;
        final ConcurrentHashMap<String, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();
        Thread readerThread;

        VpnSession(ParcelFileDescriptor pfd) {
            this.pfd = pfd;
            this.out = new FileOutputStream(pfd.getFileDescriptor());
            // Bounded thread pool & bounded queue prevent unbounded memory growth under DNS floods.
            this.executor = new ThreadPoolExecutor(
                    2, 8, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(64));
        }

        boolean writePacket(byte[] packet) {
            if (!alive.get()) return false;
            synchronized (writeLock) {
                if (!alive.get()) return false;
                try {
                    out.write(packet);
                    return true;
                } catch (IOException e) {
                    if (alive.get()) {
                        Log.w(TAG, "TUN write failed: " + e.getMessage());
                    }
                    return false;
                }
            }
        }

        void close() {
            if (!alive.compareAndSet(true, false)) {
                return;
            }
            for (CompletableFuture<byte[]> f : inFlight.values()) {
                f.complete(null);
            }
            inFlight.clear();
            try {
                pfd.close();
            } catch (IOException ignored) {
            }
            if (readerThread != null) {
                readerThread.interrupt();
            }
            executor.shutdownNow();
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DnsCache dnsCache = new DnsCache();
    private final UpstreamDnsResolver upstreamResolver = new UpstreamDnsResolver(new UpstreamDnsResolver.SocketProtector() {
        @Override
        public boolean protectUdp(DatagramSocket socket) {
            return protect(socket);
        }

        @Override
        public boolean protectTcp(Socket socket) {
            return protect(socket);
        }
    });
    private volatile VpnSession currentSession;
    private volatile boolean notifUpdateScheduled = false;
    private ConnectivityManager.NetworkCallback networkCallback;

    private final Runnable rulesChangedListener = () -> {
        dnsCache.clear();
        upstreamResolver.closeConnections();
    };

    private final Runnable notifRefreshRunnable = () -> {
        notifUpdateScheduled = false;
        if (isSessionAlive()) {
            updateNotification();
        }
    };

    private final VpnStateStore.Listener stateListener = this::scheduleNotificationUpdate;

    private void scheduleNotificationUpdate() {
        if (!isSessionAlive() || notifUpdateScheduled) return;
        notifUpdateScheduled = true;
        mainHandler.postDelayed(notifRefreshRunnable, 1500L);
    }

    private final Runnable pauseExpiryTick = new Runnable() {
        @Override
        public void run() {
            if (!isSessionAlive()) return;
            VpnStateStore store = VpnStateStore.getInstance();
            if (store.isPaused()) {
                updateNotification();
                store.notifyNow();
                mainHandler.postDelayed(this, 1000);
            } else {
                dnsCache.clear();
                updateNotification();
                store.notifyNow();
                requestTileSync();
            }
        }
    };

    private boolean isSessionAlive() {
        VpnSession s = currentSession;
        return s != null && s.alive.get();
    }

    public static void startService(Context context) {
        Intent i = new Intent(context, AdShieldVpnService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static void stopService(Context context) {
        Intent i = new Intent(context, AdShieldVpnService.class);
        i.setAction(ACTION_STOP);
        context.startService(i);
    }

    public static void reconfigureIfRunning(Context context) {
        if (!VpnStateStore.getInstance().isRunning()) return;
        Intent i = new Intent(context, AdShieldVpnService.class);
        i.setAction(ACTION_RECONFIGURE);
        context.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        BlocklistEngine.getInstance().ensureInitialized(this);
        VpnStateStore.getInstance().ensureStorageInitialized(this);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        BlocklistEngine.getInstance().ensureInitialized(this);
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;

        switch (action) {
            case ACTION_STOP:
                stopVpn();
                stopSelf();
                return START_NOT_STICKY;

            case ACTION_PAUSE_60S:
                if (isSessionAlive()) {
                    dnsCache.clear();
                    VpnStateStore.getInstance().pauseForMillis(60_000L);
                    mainHandler.removeCallbacks(pauseExpiryTick);
                    mainHandler.postDelayed(pauseExpiryTick, 1000);
                    updateNotification();
                    requestTileSync();
                }
                return START_STICKY;

            case ACTION_RESUME:
                if (isSessionAlive()) {
                    dnsCache.clear();
                    VpnStateStore.getInstance().resumeNow();
                    mainHandler.removeCallbacks(pauseExpiryTick);
                    updateNotification();
                    requestTileSync();
                }
                return START_STICKY;

            case ACTION_RECONFIGURE:
                if (isSessionAlive()) {
                    stopVpnInternal(false);
                    startVpn();
                }
                return START_STICKY;

            case ACTION_START:
            default:
                startVpn();
                return START_STICKY;
        }
    }

    private void startVpn() {
        startAsForeground();
        if (isSessionAlive()) {
            updateNotification();
            return;
        }
        if (VpnService.prepare(this) != null) {
            Log.w(TAG, "VPN permission not granted; stopping service cleanly");
            stopVpn();
            stopSelf();
            return;
        }

        Builder builder = new Builder();
        builder.setSession("AdShield DNS");
        builder.setMtu(VPN_MTU);
        builder.setBlocking(true);

        // DNS-only split routing: route ONLY virtual DNS endpoints (/32 and /128).
        builder.addAddress(VIRTUAL_IPV4, 32);
        builder.addDnsServer(VIRTUAL_DNS_V4);
        builder.addRoute(VIRTUAL_DNS_V4, 32);

        try {
            builder.addAddress(VIRTUAL_IPV6, 128);
            builder.addDnsServer(VIRTUAL_DNS_V6);
            builder.addRoute(VIRTUAL_DNS_V6, 128);
        } catch (Throwable t) {
            Log.w(TAG, "IPv6 virtual DNS setup skipped: " + t.getMessage());
        }

        BlocklistEngine engine = BlocklistEngine.getInstance();
        BlocklistEngine.ScopeMode scopeMode = engine.getScopeMode();
        String targetPkg = engine.getTargetPackage();
        boolean appliedSingleApp = false;
        // Strictly enforce Android VpnService.Builder allow/disallow mutual exclusivity.
        if (scopeMode == BlocklistEngine.ScopeMode.ONLY && !targetPkg.isEmpty()) {
            try {
                builder.addAllowedApplication(targetPkg);
                appliedSingleApp = true;
            } catch (Exception e) {
                Log.w(TAG, "Target package not found (" + targetPkg + "), falling back to system-wide: " + e.getMessage());
            }
        }
        if (!appliedSingleApp) {
            try {
                builder.addDisallowedApplication(getPackageName());
            } catch (Exception ignored) {
            }
            if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE) {
                Set<String> excluded = engine.getExcludedPackagesSnapshot();
                for (String pkg : excluded) {
                    try {
                        builder.addDisallowedApplication(pkg);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        ParcelFileDescriptor pfd;
        try {
            pfd = builder.establish();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to establish VPN interface", t);
            stopVpn();
            stopSelf();
            return;
        }

        if (pfd == null) {
            Log.e(TAG, "VPN establish returned null (permission missing or revoked)");
            stopVpn();
            stopSelf();
            return;
        }

        dnsCache.clear();
        BlocklistEngine.getInstance().addRulesChangedListener(rulesChangedListener);
        registerNetworkChangeCallback();

        final VpnSession session = new VpnSession(pfd);
        currentSession = session;
        VpnStateStore.getInstance().addListener(stateListener);
        VpnStateStore.getInstance().setRunning(true);
        requestTileSync();

        session.readerThread = new Thread(() -> runTunReadLoop(session), "AdShield-TunReader");
        session.readerThread.start();
        updateNotification();
        Log.i(TAG, "AdShield VPN started (singleApp=" + appliedSingleApp + ", target=" + targetPkg + ")");
    }

    private void runTunReadLoop(final VpnSession session) {
        byte[] buffer = new byte[4096];
        FileInputStream in = new FileInputStream(session.pfd.getFileDescriptor());
        try {
            while (session.alive.get()) {
                int len = in.read(buffer);
                if (len <= 0) {
                    if (!session.alive.get()) break;
                    continue;
                }
                final DnsPacket.ParsedUdpPacket req = DnsPacket.parseIncomingDns(buffer, len);
                if (req != null) {
                    handleDnsRequest(session, req);
                    continue;
                }
                // shortcut: inbound TUN TCP-53 returns RST instead of a userspace TCP stack; upgrade if Do53-TCP becomes mandatory.
                byte[] tcpRst = DnsPacket.buildTcpResetIfSynToDns(buffer, len);
                if (tcpRst != null) {
                    session.writePacket(tcpRst);
                }
            }
        } catch (IOException e) {
            if (session.alive.get()) {
                Log.w(TAG, "TUN read loop ended: " + e.getMessage());
            }
        }
    }

    private void handleDnsRequest(final VpnSession session, final DnsPacket.ParsedUdpPacket req) {
        final String domain = req.queryDomain;
        final VpnStateStore store = VpnStateStore.getInstance();
        final BlocklistEngine engine = BlocklistEngine.getInstance();
        final boolean paused = store.isPaused();

        // 1. Direct rule match (fast path on reader thread, < 3us P99)
        if (domain != null && !paused) {
            final BlocklistEngine.MatchResult match = engine.match(domain);
            if (match.blocked) {
                byte[] nx = DnsPacket.buildNxDomainResponse(req.dnsPayload);
                byte[] respPkt = DnsPacket.buildUdpResponsePacket(req, nx, nx.length);
                boolean wrote = session.writePacket(respPkt);
                store.recordQuery(
                        domain,
                        wrote ? VpnStateStore.Outcome.BLOCKED : VpnStateStore.Outcome.FAILED,
                        wrote ? match : null,
                        false);
                return;
            }
        }

        // 2. Cache hit check (when not paused and query carries safe cache/coalesce metadata)
        final String cacheKey = DnsPacket.extractQueryCacheKey(req.dnsPayload);
        if (!paused && cacheKey != null) {
            byte[] cached = dnsCache.getForQuery(cacheKey, req.dnsPayload, System.currentTimeMillis());
            if (cached != null) {
                boolean wrote = writeDnsResponseCheckingMtu(session, req, cached);
                store.recordQuery(
                        domain,
                        wrote ? VpnStateStore.Outcome.ALLOWED : VpnStateStore.Outcome.FAILED,
                        null,
                        wrote);
                return;
            }
        }

        if (!session.alive.get() || session.executor.isShutdown()) return;

        // 3. Upstream resolve with in-flight coalescing & bounded worker queue
        try {
            session.executor.execute(() -> resolveUpstreamAndDeliver(session, req, domain, cacheKey, paused));
        } catch (RuntimeException rejected) {
            byte[] sf = DnsPacket.buildServFailResponse(req.dnsPayload);
            session.writePacket(DnsPacket.buildUdpResponsePacket(req, sf, sf.length));
            if (domain != null) {
                store.recordQuery(domain, VpnStateStore.Outcome.FAILED, null, false);
            }
        }
    }

    private void resolveUpstreamAndDeliver(
            VpnSession session,
            DnsPacket.ParsedUdpPacket req,
            String domain,
            String cacheKey,
            boolean paused) {
        if (!session.alive.get()) return;
        VpnStateStore store = VpnStateStore.getInstance();
        BlocklistEngine engine = BlocklistEngine.getInstance();

        byte[] upstreamResp = resolveWithCoalescing(session, req.dnsPayload, cacheKey);
        if (upstreamResp == null || upstreamResp.length < 12) {
            byte[] sf = DnsPacket.buildServFailResponse(req.dnsPayload);
            session.writePacket(DnsPacket.buildUdpResponsePacket(req, sf, sf.length));
            if (domain != null) {
                store.recordQuery(domain, VpnStateStore.Outcome.FAILED, null, false);
            }
            return;
        }

        byte[] tailored = DnsPacket.rewriteResponseForQuery(upstreamResp, req.dnsPayload, 0);
        if (!DnsPacket.validateResponseMatchesQuery(req.dnsPayload, tailored)) {
            byte[] sf = DnsPacket.buildServFailResponse(req.dnsPayload);
            session.writePacket(DnsPacket.buildUdpResponsePacket(req, sf, sf.length));
            if (domain != null) {
                store.recordQuery(domain, VpnStateStore.Outcome.FAILED, null, false);
            }
            return;
        }

        // Upstream error RCODE (SERVFAIL/REFUSED/FORMERR/NOTIMP): deliver as-is, never cache, count as FAILED
        if (DnsPacket.isErrorRcode(tailored)) {
            writeDnsResponseCheckingMtu(session, req, tailored);
            if (domain != null) {
                store.recordQuery(domain, VpnStateStore.Outcome.FAILED, null, false);
            }
            return;
        }

        // CNAME chain filtering (honors explicit user whitelist on original queried domain)
        if (domain != null && !paused && !engine.isWhitelisted(domain)) {
            List<String> cnames = DnsPacket.extractCnameTargets(tailored);
            for (String cname : cnames) {
                BlocklistEngine.MatchResult cnameMatch = engine.match(cname);
                if (cnameMatch.blocked) {
                    byte[] nx = DnsPacket.buildNxDomainResponse(req.dnsPayload);
                    byte[] respPkt = DnsPacket.buildUdpResponsePacket(req, nx, nx.length);
                    boolean wrote = session.writePacket(respPkt);
                    store.recordQuery(
                            domain,
                            wrote ? VpnStateStore.Outcome.BLOCKED : VpnStateStore.Outcome.FAILED,
                            wrote ? cnameMatch : null,
                            false);
                    return;
                }
            }
        }

        // Cache safe response before delivering
        if (!paused && cacheKey != null) {
            dnsCache.put(cacheKey, tailored, System.currentTimeMillis());
        }

        boolean delivered = writeDnsResponseCheckingMtu(session, req, tailored);
        if (domain != null) {
            VpnStateStore.Outcome outcome = delivered
                    ? (paused ? VpnStateStore.Outcome.PAUSED : VpnStateStore.Outcome.ALLOWED)
                    : VpnStateStore.Outcome.FAILED;
            store.recordQuery(domain, outcome, null, false);
        }
    }

    private byte[] resolveWithCoalescing(VpnSession session, byte[] dnsQuery, String cacheKey) {
        if (cacheKey == null || session.inFlight.size() >= MAX_INFLIGHT_COALESCE) {
            return forwardToUpstreamWithTcpFallback(dnsQuery);
        }
        CompletableFuture<byte[]> newFuture = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = session.inFlight.putIfAbsent(cacheKey, newFuture);
        if (existing != null) {
            try {
                return existing.get(UPSTREAM_TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                return null;
            }
        }
        byte[] resp = null;
        try {
            resp = forwardToUpstreamWithTcpFallback(dnsQuery);
            return resp;
        } finally {
            newFuture.complete(resp);
            session.inFlight.remove(cacheKey, newFuture);
        }
    }

    private boolean writeDnsResponseCheckingMtu(VpnSession session, DnsPacket.ParsedUdpPacket req, byte[] dnsResp) {
        byte[] respPkt = DnsPacket.buildUdpResponsePacket(req, dnsResp, dnsResp.length);
        if (respPkt.length > VPN_MTU) {
            byte[] tc = DnsPacket.buildTruncatedResponse(req.dnsPayload);
            respPkt = DnsPacket.buildUdpResponsePacket(req, tc, tc.length);
        }
        return session.writePacket(respPkt);
    }

    private byte[] forwardToUpstreamWithTcpFallback(byte[] dnsQuery) {
        BlocklistEngine engine = BlocklistEngine.getInstance();
        return upstreamResolver.resolve(engine.getUpstreamMode(), engine.getCustomDotSpec(), dnsQuery);
    }

    private void registerNetworkChangeCallback() {
        unregisterNetworkChangeCallback();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    dnsCache.clear();
                    upstreamResolver.closeConnections();
                }

                @Override
                public void onLost(Network network) {
                    dnsCache.clear();
                    upstreamResolver.closeConnections();
                }
            };
            cm.registerDefaultNetworkCallback(cb);
            networkCallback = cb;
        } catch (Throwable ignored) {
        }
    }

    private void unregisterNetworkChangeCallback() {
        ConnectivityManager.NetworkCallback cb = networkCallback;
        networkCallback = null;
        if (cb == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Throwable ignored) {
        }
    }

    private void stopVpn() {
        stopVpnInternal(true);
    }

    private void stopVpnInternal(boolean clearForeground) {
        notifUpdateScheduled = false;
        dnsCache.clear();
        upstreamResolver.closeConnections();
        BlocklistEngine.getInstance().removeRulesChangedListener(rulesChangedListener);
        unregisterNetworkChangeCallback();
        VpnStateStore.getInstance().removeListener(stateListener);
        mainHandler.removeCallbacks(pauseExpiryTick);
        mainHandler.removeCallbacks(notifRefreshRunnable);

        VpnSession old = currentSession;
        currentSession = null;
        if (old != null) {
            old.close();
        }
        if (clearForeground) {
            VpnStateStore.getInstance().flushHistoryNow();
            VpnStateStore.getInstance().setRunning(false);
            requestTileSync();
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onRevoke() {
        Log.i(TAG, "VPN permission revoked by system");
        stopVpn();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }

    private void startAsForeground() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    private void updateNotification() {
        if (!isSessionAlive()) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification());
        }
    }

    private Notification buildNotification() {
        VpnStateStore store = VpnStateStore.getInstance();
        VpnStateStore.StatsSnapshot snap = store.getSnapshot();
        BlocklistEngine engine = BlocklistEngine.getInstance();
        boolean paused = store.isPaused();
        boolean singleApp = engine.isSingleAppMode();
        String rate = VpnStateStore.formatBlockRate(snap.blocked, snap.allowed);

        String title;
        String text;
        if (paused) {
            title = "AdShield 暫停放行中（剩餘 " + store.getPauseRemainingSeconds() + " 秒）";
            text = "DNS 查詢暫時放行，倒數結束後自動恢復過濾";
        } else {
            title = singleApp ? "AdShield DNS 過濾中 · " + engine.getTargetPackage() : "AdShield 全機 DNS 過濾中";
            String failedPart = (snap.failed > 0) ? (" · 失敗 " + snap.failed) : "";
            text = "DNS 攔截 " + snap.blocked + " 次（比例 " + rate + "）" + failedPart + " · 低耗電過濾";
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, AdShieldVpnService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_shield)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi);

        if (paused) {
            Intent resumeIntent = new Intent(this, AdShieldVpnService.class).setAction(ACTION_RESUME);
            PendingIntent resumePi = PendingIntent.getService(
                    this, 2, resumeIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder(null, "立即恢復", resumePi).build());
        } else {
            Intent pauseIntent = new Intent(this, AdShieldVpnService.class).setAction(ACTION_PAUSE_60S);
            PendingIntent pausePi = PendingIntent.getService(
                    this, 2, pauseIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder(null, "暫停 60 秒", pausePi).build());
        }
        nb.addAction(new Notification.Action.Builder(null, "關閉", stopPi).build());

        return nb.build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(getString(R.string.notif_channel_desc));
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void requestTileSync() {
        try {
            TileService.requestListeningState(this, new ComponentName(this, AdShieldTileService.class));
        } catch (Throwable ignored) {
        }
    }
}
