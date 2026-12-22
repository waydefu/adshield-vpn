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
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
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

    private static final String CHANNEL_ID = "adshield_vpn_channel";
    private static final int NOTIF_ID = 1001;

    private final class VpnSession {
        final AtomicBoolean alive = new AtomicBoolean(true);
        final Object writeLock = new Object();
        ParcelFileDescriptor pfd;
        FileOutputStream out;
        Thread readerThread;
        final ExecutorService executor = new ThreadPoolExecutor(
                2, 8, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
        final UpstreamDnsResolver resolver = new UpstreamDnsResolver(new UpstreamDnsResolver.SocketProtector() {
            @Override
            public boolean protectUdp(DatagramSocket socket) {
                return protect(socket);
            }

            @Override
            public boolean protectTcp(Socket socket) {
                return protect(socket);
            }
        });
        final DnsResolutionCoordinator coordinator = new DnsResolutionCoordinator(
                new DnsCache(),
                () -> VpnStateStore.getInstance().isPaused(),
                domain -> BlocklistEngine.getInstance().match(domain),
                domain -> BlocklistEngine.getInstance().isWhitelisted(domain),
                this::resolve,
                resolver::closeConnections,
                System::currentTimeMillis,
                UPSTREAM_TIMEOUT_MS * 2L);
        final Runnable rulesChanged = () -> coordinator.invalidate(true);

        byte[] resolve(long epoch, byte[] query) {
            long generation = resolver.getDotGeneration();
            if (coordinator.getEpoch() != epoch) return null;
            BlocklistEngine engine = BlocklistEngine.getInstance();
            return resolver.resolve(engine.getUpstreamMode(), engine.getCustomDotSpec(), query, generation);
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
            resolver.shutdown();
            coordinator.closeSession();
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                }
            }
            if (readerThread != null) {
                readerThread.interrupt();
            }
            executor.shutdownNow();
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final VpnSessionEvents<VpnSession> sessions = new VpnSessionEvents<>(mainHandler::post);
    private volatile boolean notifUpdateScheduled = false;
    private ConnectivityManager.NetworkCallback networkCallback;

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
                sessions.get().coordinator.invalidate(false);
                updateNotification();
                store.notifyNow();
                requestTileSync();
            }
        }
    };

    private boolean isSessionAlive() {
        VpnSession s = sessions.get();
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
                    VpnStateStore.getInstance().pauseForMillis(60_000L);
                    sessions.get().coordinator.invalidate(false);
                    mainHandler.removeCallbacks(pauseExpiryTick);
                    mainHandler.postDelayed(pauseExpiryTick, 1000);
                    updateNotification();
                    requestTileSync();
                }
                return START_STICKY;

            case ACTION_RESUME:
                if (isSessionAlive()) {
                    VpnStateStore.getInstance().resumeNow();
                    sessions.get().coordinator.invalidate(false);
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
        if (sessions.get() != null) stopVpnInternal(false);
        VpnStateStore.getInstance().clearLastError();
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
        boolean scopeApplied = DnsResolutionCoordinator.applyScopePolicy(
                scopeMode,
                targetPkg,
                engine.getExcludedPackagesSnapshot(),
                getPackageName(),
                pkg -> {
                    try {
                        // addAllowedApplication accepts a package that is gone: the VPN would run and filter nothing
                        getPackageManager().getPackageInfo(pkg, 0);
                        builder.addAllowedApplication(pkg);
                        return true;
                    } catch (Exception e) {
                        Log.w(TAG, "Single-app target unavailable; refusing system-wide fallback");
                        return false;
                    }
                },
                pkg -> {
                    try {
                        builder.addDisallowedApplication(pkg);
                        return true;
                    } catch (Exception ignored) {
                        return false;
                    }
                });
        if (!scopeApplied) {
            VpnStateStore.getInstance().setLastError(
                    "指定單一 App 套件不存在（" + targetPkg + "），已拒絕靜默擴大為全機防護");
            stopVpn();
            stopSelf();
            return;
        }

        final VpnSession session = new VpnSession();
        sessions.set(session);
        try {
            session.pfd = builder.establish();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to establish VPN interface", t);
            VpnStateStore.getInstance().setLastError("無法建立本機 VPN 介面");
            stopVpn();
            stopSelf();
            return;
        }

        if (session.pfd == null) {
            Log.e(TAG, "VPN establish returned null (permission missing or revoked)");
            VpnStateStore.getInstance().setLastError("VPN 權限未授予或已被系統撤銷");
            stopVpn();
            stopSelf();
            return;
        }

        session.out = new FileOutputStream(session.pfd.getFileDescriptor());
        BlocklistEngine.getInstance().addRulesChangedListener(session.rulesChanged);
        registerNetworkChangeCallback(session);
        VpnStateStore.getInstance().addListener(stateListener);
        VpnStateStore.getInstance().setRunning(true);
        requestTileSync();

        session.readerThread = new Thread(() -> runTunReadLoop(session), "AdShield-TunReader");
        session.readerThread.start();
        updateNotification();
        Log.i(TAG, "AdShield VPN started (scope=" + scopeMode.name() + ")");
    }

    private void runTunReadLoop(final VpnSession session) {
        byte[] buffer = new byte[4096];
        boolean unexpectedExit = false;
        try {
            FileInputStream in = new FileInputStream(session.pfd.getFileDescriptor());
            while (session.alive.get()) {
                int len = in.read(buffer);
                if (len < 0) {
                    unexpectedExit = session.alive.get();
                    break;
                }
                if (len == 0) {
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
                unexpectedExit = true;
                Log.w(TAG, "TUN read loop ended unexpectedly: " + e.getMessage());
            }
        } catch (Throwable t) {
            if (session.alive.get()) {
                unexpectedExit = true;
                Log.e(TAG, "TUN read loop crashed", t);
            }
        } finally {
            if (unexpectedExit && session.alive.get()) {
                handleUnexpectedTunExit(session);
            }
        }
    }

    private void handleUnexpectedTunExit(final VpnSession failedSession) {
        failedSession.close();
        sessions.post(failedSession, () -> {
            VpnStateStore.getInstance().setLastError("VPN TUN 介面異常中斷，防護已自動停止");
            stopVpn();
            stopSelf();
        });
    }

    private void handleDnsRequest(final VpnSession session, final DnsPacket.ParsedUdpPacket req) {
        final String domain = req.queryDomain;
        final VpnStateStore store = VpnStateStore.getInstance();
        final String cacheKey = DnsPacket.extractQueryCacheKey(req.dnsPayload);

        // 1. Non-blocking fast path (direct rule block or cache hit)
        DnsResolutionCoordinator.Decision fast = session.coordinator.tryFastPath(req.dnsPayload, domain, cacheKey);
        if (fast != null) {
            deliverDecision(session, req, domain, fast, store);
            return;
        }

        if (!session.alive.get() || session.executor.isShutdown()) return;

        // 2. Upstream resolve with same-generation coalescing & bounded worker queue
        try {
            session.executor.execute(() -> {
                if (!session.alive.get()) return;
                DnsResolutionCoordinator.Decision dec = session.coordinator.resolveUpstream(req.dnsPayload, domain, cacheKey);
                if (!session.alive.get()) return;
                deliverDecision(session, req, domain, dec, store);
            });
        } catch (RuntimeException rejected) {
            if (!session.alive.get()) return;
            byte[] sf = DnsPacket.buildServFailResponse(req.dnsPayload);
            session.writePacket(DnsPacket.buildUdpResponsePacket(req, sf, sf.length));
            if (domain != null) {
                store.recordQuery(domain, VpnStateStore.Outcome.FAILED, null, false);
            }
        }
    }

    private void deliverDecision(
            VpnSession session,
            DnsPacket.ParsedUdpPacket req,
            String domain,
            DnsResolutionCoordinator.Decision dec,
            VpnStateStore store) {
        boolean wrote = (dec.outcome == VpnStateStore.Outcome.BLOCKED)
                ? writeBlockResponse(session, req, dec.dnsResponse)
                : writeDnsResponseCheckingMtu(session, req, dec.dnsResponse);
        store.recordDelivery(domain, dec.outcome, dec.match, dec.cacheHit, wrote, session.alive.get());
    }

    /** A block response that cannot be built counts as a failed rule block write, not a reader crash. */
    private boolean writeBlockResponse(VpnSession session, DnsPacket.ParsedUdpPacket req, byte[] dnsResp) {
        byte[] packet;
        try {
            packet = DnsPacket.buildUdpResponsePacket(req, dnsResp, dnsResp.length);
        } catch (RuntimeException e) {
            return false;
        }
        return session.writePacket(packet);
    }

    private boolean writeDnsResponseCheckingMtu(VpnSession session, DnsPacket.ParsedUdpPacket req, byte[] dnsResp) {
        byte[] respPkt = DnsPacket.buildUdpResponsePacket(req, dnsResp, dnsResp.length);
        if (respPkt.length > VPN_MTU) {
            byte[] tc = DnsPacket.buildTruncatedResponse(req.dnsPayload);
            respPkt = DnsPacket.buildUdpResponsePacket(req, tc, tc.length);
        }
        return session.writePacket(respPkt);
    }

    private void registerNetworkChangeCallback(VpnSession session) {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    invalidateIfCurrent();
                }

                @Override
                public void onLost(Network network) {
                    invalidateIfCurrent();
                }

                private void invalidateIfCurrent() {
                    if (sessions.get() == session && session.alive.get()) session.coordinator.invalidate(true);
                }
            };
            cm.registerDefaultNetworkCallback(cb, mainHandler);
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
        VpnSession old = sessions.get();
        sessions.set(null);
        if (old != null) {
            BlocklistEngine.getInstance().removeRulesChangedListener(old.rulesChanged);
            old.close();
        }
        unregisterNetworkChangeCallback();
        VpnStateStore.getInstance().removeListener(stateListener);
        mainHandler.removeCallbacks(pauseExpiryTick);
        mainHandler.removeCallbacks(notifRefreshRunnable);

        if (clearForeground) {
            VpnStateStore.getInstance().flushHistoryAsync();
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
        VpnSession revoked = sessions.get();
        sessions.post(revoked, () -> {
            Log.i(TAG, "VPN permission revoked by system");
            stopVpn();
            stopSelf();
        });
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
        BlocklistEngine.ScopeMode scopeMode = engine.getScopeMode();
        String rate = VpnStateStore.formatBlockRate(snap.blocked, snap.allowed);

        String title;
        String text;
        if (paused) {
            title = "AdShield 暫停放行中（剩餘 " + store.getPauseRemainingSeconds() + " 秒）";
            text = "DNS 查詢暫時放行，倒數結束後自動恢復過濾";
        } else {
            if (scopeMode == BlocklistEngine.ScopeMode.ONLY) {
                title = "AdShield 單一 App 過濾中 · " + engine.getTargetPackage();
            } else if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE) {
                title = "AdShield 全機過濾（排除 " + engine.getExcludedPackagesSnapshot().size() + " 個 App）";
            } else {
                title = "AdShield 全機 DNS 過濾中";
            }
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
