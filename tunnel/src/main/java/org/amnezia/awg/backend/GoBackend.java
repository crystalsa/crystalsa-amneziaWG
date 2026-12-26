/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.backend;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.OsConstants;
import android.util.Log;

import org.amnezia.awg.backend.BackendException.Reason;
import org.amnezia.awg.backend.Tunnel.State;
import org.amnezia.awg.tunnel.R;
import org.amnezia.awg.util.SharedLibraryLoader;
import org.amnezia.awg.config.Config;
import org.amnezia.awg.config.InetEndpoint;
import org.amnezia.awg.config.InetNetwork;
import org.amnezia.awg.config.Peer;
import org.amnezia.awg.crypto.Key;
import org.amnezia.awg.crypto.KeyFormatException;
import org.amnezia.awg.util.NonNullForAll;

import java.net.InetAddress;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import androidx.annotation.Nullable;
import androidx.collection.ArraySet;

import static org.amnezia.awg.GoBackend.*;

/**
 * Implementation of {@link Backend} that uses the amneziawg-go userspace implementation to provide
 * AmneziaWG tunnels.
 */
@NonNullForAll
public final class GoBackend implements Backend {
    private static final int DNS_RESOLUTION_RETRIES = 10;
    private static final long TRAFFIC_POLL_INTERVAL_MS = 2000L;
    private static final String TAG = "AmneziaWG/GoBackend";
    private static final String PREFS_VPN_STATE = "awg_vpn_state";
    private static final String KEY_PAUSED_TUNNEL_NAME = "paused_tunnel_name";
    private static final ExecutorService ACTION_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "GoBackendAction");
        t.setDaemon(true);
        return t;
    });

    @Nullable private static AlwaysOnCallback alwaysOnCallback;
    @Nullable private static volatile GoBackend activeInstance;
    @Nullable private static volatile BackendProvider backendProvider;
    @Nullable private static volatile TunnelControlDelegate controlDelegate;
    private static GhettoCompletableFuture<VpnService> vpnService = new GhettoCompletableFuture<>();

    private final Context context;
    private final Object stateLock = new Object();
    private final Object notificationLock = new Object();
    private final Object screenLock = new Object();
    private final AtomicLong trafficSessionId = new AtomicLong(0);
    private final boolean nativeLibraryAvailable;

    @Nullable private volatile Config currentConfig;
    @Nullable private volatile Tunnel currentTunnel;
    private volatile int currentTunnelHandle = -1;
    @Nullable private Thread statusThread;
    @Nullable private Thread trafficThread;
    @Nullable private Tunnel pausedTunnel;
    @Nullable private String pausedTunnelName;
    @Nullable private Config pausedConfig;
    private boolean keepServiceForPause;
    @Nullable private StatusCallback statusCallback;

    /**
     * Public constructor for GoBackend.
     *
     * @param context An Android {@link Context}
     */
    public GoBackend(final Context context) {
        boolean loaded = false;
        try {
            SharedLibraryLoader.loadSharedLibrary(context, "wg-go");
            loaded = true;
        } catch (final Throwable e) {
            Log.w(TAG, "libwg-go native library unavailable; running with stubbed Go backend", e);
        }
        this.nativeLibraryAvailable = loaded;
        this.context = context.getApplicationContext();
        activeInstance = this;
    }

    /**
     * Set a {@link AlwaysOnCallback} to be invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     *
     * @param cb Callback to be invoked
     */
    public static void setAlwaysOnCallback(final AlwaysOnCallback cb) {
        alwaysOnCallback = cb;
    }

    public static void setBackendProvider(@Nullable final BackendProvider provider) {
        backendProvider = provider;
    }

    public static void setTunnelControlDelegate(@Nullable final TunnelControlDelegate delegate) {
        controlDelegate = delegate;
    }

    /**
     * Clears any leftover notification if the OS restarted the app and no tunnel is active or paused.
     */
    public static void clearStaleNotificationIfIdle(final Context context) {
        final GoBackend instance = activeInstance;
        if (instance != null) {
            synchronized (instance.stateLock) {
                if (instance.currentTunnel != null || instance.pausedTunnel != null)
                    return;
            }
        }
        final String persistedPaused = getPersistedPausedTunnelName(context);
        if (persistedPaused != null) {
            final TunnelControlDelegate delegate = controlDelegate;
            if (delegate != null && delegate.resolveTunnel(persistedPaused) != null)
                return;
            setPersistedPausedTunnelName(context, null);
        }
        final NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null)
            manager.cancel(VpnService.TRAFFIC_NOTIFICATION_ID);
    }

    @Nullable
    private static String getPersistedPausedTunnelName(final Context context) {
        final SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_VPN_STATE, Context.MODE_PRIVATE);
        return prefs.getString(KEY_PAUSED_TUNNEL_NAME, null);
    }

    private static void setPersistedPausedTunnelName(final Context context, @Nullable final String name) {
        final SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_VPN_STATE, Context.MODE_PRIVATE);
        if (name == null)
            prefs.edit().remove(KEY_PAUSED_TUNNEL_NAME).apply();
        else
            prefs.edit().putString(KEY_PAUSED_TUNNEL_NAME, name).apply();
    }

    /**
     * Method to get the names of running tunnels.
     *
     * @return A set of string values denoting names of running tunnels.
     */
    @Override
    public Set<String> getRunningTunnelNames() {
        final Tunnel tunnel = currentTunnel;
        if (tunnel != null) {
            final Set<String> runningTunnels = new ArraySet<>();
            runningTunnels.add(tunnel.getName());
            return runningTunnels;
        }
        return Collections.emptySet();
    }

    /**
     * Get the associated {@link State} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to examine the state of.
     * @return {@link State} associated with the given tunnel.
     */
    @Override
    public State getState(final Tunnel tunnel) {
        return currentTunnel == tunnel ? State.UP : State.DOWN;
    }

    /**
     * Get the associated {@link Statistics} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve statistics for.
     * @return {@link Statistics} associated with the given tunnel.
     */
    @Override
    public Statistics getStatistics(final Tunnel tunnel) {
        final Statistics stats = new Statistics();
        final int handle = currentTunnelHandle;
        if (!nativeLibraryAvailable || tunnel != currentTunnel || handle == -1)
            return stats;
        final String config = awgGetConfig(handle);
        if (config == null)
            return stats;
        Key key = null;
        long rx = 0;
        long tx = 0;
        long latestHandshakeMSec = 0;
        for (final String line : config.split("\\n")) {
            if (line.startsWith("public_key=")) {
                if (key != null)
                    stats.add(key, rx, tx, latestHandshakeMSec);
                rx = 0;
                tx = 0;
                latestHandshakeMSec = 0;
                try {
                    key = Key.fromHex(line.substring(11));
                } catch (final KeyFormatException ignored) {
                    key = null;
                }
            } else if (line.startsWith("rx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    rx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    rx = 0;
                }
            } else if (line.startsWith("tx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    tx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    tx = 0;
                }
            } else if (line.startsWith("last_handshake_time_sec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(24)) * 1000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            } else if (line.startsWith("last_handshake_time_nsec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(25)) / 1000000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            }
        }
        if (key != null)
            stats.add(key, rx, tx, latestHandshakeMSec);
        return stats;
    }

    /**
     * Get the last handshake time for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve the last handshake time for.
     * @return Last handshake time in seconds (>=0), -1 if no handshake found, -2 on error, -3 if tunnel not active.
     */
    @Override
    public long getLastHandshake(final Tunnel tunnel) {
        final int handle = currentTunnelHandle;
        if (!nativeLibraryAvailable || tunnel != currentTunnel || handle == -1)
            return -3; // Tunnel not active
        final String config = awgGetConfig(handle);
        if (config == null) {
            Log.e(TAG, "Failed to get tunnel config");
            return -2;
        }

        for (final String line : config.split("\\n")) {
            if (line.startsWith("last_handshake_time_sec=")) {
                try {
                    return Long.parseLong(line.substring(24));
                } catch (final NumberFormatException ignored) {
                    Log.e(TAG, "Failed to parse last_handshake_time_sec");
                    return -2;
                }
            }
        }

        Log.e(TAG, "Failed to get last_handshake_time_sec");
        return -1;
    }

    /**
     * Set a callback to be notified when connection status changes.
     *
     * @param callback The callback to invoke on status change
     */
    @Override
    public void setStatusCallback(@Nullable final StatusCallback callback) {
        this.statusCallback = callback;
    }

    @Override
    public void onTunnelDeleted(final Tunnel tunnel) {
        synchronized (stateLock) {
            final boolean isPausedTarget = tunnel == pausedTunnel
                    || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()))
                    || tunnel.getName().equals(getPersistedPausedTunnelName(context));
            if (isPausedTarget) {
                clearPausedStateLocked();
                if (currentTunnel == null) {
                    stopTrafficNotification();
                    stopServiceIfRunning();
                }
            }
        }
    }

    @Override
    public void onTunnelRenamed(final Tunnel tunnel, final String oldName) {
        synchronized (stateLock) {
            final boolean isPausedTarget = tunnel == pausedTunnel
                    || (pausedTunnelName != null && pausedTunnelName.equals(oldName))
                    || oldName.equals(getPersistedPausedTunnelName(context));
            if (isPausedTarget) {
                pausedTunnel = tunnel;
                pausedTunnelName = tunnel.getName();
                setPersistedPausedTunnelName(context, pausedTunnelName);
                if (currentTunnel == null) {
                    try {
                        vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(tunnel.getName(), null);
                    } catch (final Exception ignored) { }
                }
            }
        }
    }

    @Override
    public void onTunnelConfigUpdated(final Tunnel tunnel, final Config newConfig) {
        synchronized (stateLock) {
            final boolean isPausedTarget = tunnel == pausedTunnel
                    || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()));
            if (isPausedTarget) {
                pausedTunnel = tunnel;
                pausedTunnelName = tunnel.getName();
                pausedConfig = newConfig;
            }
        }
    }

    private void clearPausedStateLocked() {
        pausedTunnel = null;
        pausedTunnelName = null;
        pausedConfig = null;
        setPersistedPausedTunnelName(context, null);
    }

    private void stopServiceIfRunning() {
        try {
            if (vpnService.isDone())
                vpnService.get(0, TimeUnit.NANOSECONDS).stopSelf();
        } catch (final Exception ignored) { }
    }

    /**
     * Launch a background thread to poll handshake status and determine connection state.
     * This is called after tunnel creation to wait for the first successful handshake.
     */
    private void launchStatusJob() {
        stopStatusJob();
        Log.d(TAG, "Launch status job");
        final Tunnel targetTunnel = currentTunnel;
        statusThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                if (targetTunnel == null || targetTunnel != currentTunnel)
                    break;
                final long lastHandshake = getLastHandshake(targetTunnel);

                // Check if tunnel is no longer active (race condition protection)
                if (lastHandshake == -3L) {
                    Log.d(TAG, "Tunnel is no longer active, stopping status job");
                    break;
                }

                // 0 means no handshake yet, wait and retry
                if (lastHandshake == 0L) {
                    try {
                        Thread.sleep(1000);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }

                // Only positive handshake time indicates successful connection
                if (lastHandshake > 0L) {
                    if (statusCallback != null) {
                        statusCallback.onStatusChanged(true);
                    }
                    break;
                }

                // For -1 or -2, retry after delay instead of reporting disconnected
                try {
                    Thread.sleep(1000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            statusThread = null;
        }, "StatusJob");
        statusThread.start();
    }

    /**
     * Stop the status polling thread if running.
     */
    private void stopStatusJob() {
        if (statusThread != null) {
            statusThread.interrupt();
            statusThread = null;
        }
    }

    /**
     * Get the version of the underlying amneziawg-go library.
     *
     * @return {@link String} value of the version of the amneziawg-go library.
     */
    @Override
    public String getVersion() {
        if (!nativeLibraryAvailable)
            return "stub (native library stripped)";
        return awgVersion();
    }

    /**
     * Change the state of a given {@link Tunnel}, optionally applying a given {@link Config}.
     *
     * @param tunnel The tunnel to control the state of.
     * @param state  The new state for this tunnel. Must be {@code UP}, {@code DOWN}, or
     *               {@code TOGGLE}.
     * @param config The configuration for this tunnel, may be null if state is {@code DOWN}.
     * @return {@link State} of the tunnel after state changes are applied.
     * @throws Exception Exception raised while changing tunnel state.
     */
    @Override
    public State setState(final Tunnel tunnel, State state, @Nullable final Config config) throws Exception {
        synchronized (stateLock) {
            final State originalState = getState(tunnel);

            if (state == State.TOGGLE)
                state = originalState == State.UP ? State.DOWN : State.UP;
            if (state == originalState && tunnel == currentTunnel && config == currentConfig)
                return originalState;
            if (state == State.UP) {
                final Config originalConfig = currentConfig;
                final Tunnel originalTunnel = currentTunnel;
                if (currentTunnel != null)
                    setStateInternal(currentTunnel, null, State.DOWN);
                try {
                    setStateInternal(tunnel, config, state);
                } catch (final Exception e) {
                    if (originalTunnel != null) {
                        try {
                            setStateInternal(originalTunnel, originalConfig, State.UP);
                        } catch (final Exception ignored) { }
                    }
                    throw e;
                }
            } else if (state == State.DOWN) {
                if (tunnel == currentTunnel) {
                    setStateInternal(tunnel, null, State.DOWN);
                } else if (tunnel == pausedTunnel
                        || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()))) {
                    clearPausedStateLocked();
                    stopTrafficNotification();
                    stopServiceIfRunning();
                }
            }
            return getState(tunnel);
        }
    }

    private void setStateInternal(final Tunnel tunnel, @Nullable final Config config, final State state)
            throws Exception {
        Log.i(TAG, "Bringing tunnel " + tunnel.getName() + ' ' + state);

        if (state == State.UP) {
            if (config == null)
                throw new BackendException(Reason.TUNNEL_MISSING_CONFIG);

            if (VpnService.prepare(context) != null)
                throw new BackendException(Reason.VPN_NOT_AUTHORIZED);

            if (!nativeLibraryAvailable)
                throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, -1);

            final VpnService service;
            if (!vpnService.isDone()) {
                Log.d(TAG, "Requesting to start VpnService");
                context.startService(new Intent(context, VpnService.class));
            }

            try {
                service = vpnService.get(2, TimeUnit.SECONDS);
            } catch (final TimeoutException e) {
                final Exception be = new BackendException(Reason.UNABLE_TO_START_VPN);
                be.initCause(e);
                throw be;
            }
            service.setOwner(this);

            if (currentTunnelHandle != -1) {
                Log.w(TAG, "Tunnel already up");
                return;
            }

            dnsRetry: for (int i = 0; i < DNS_RESOLUTION_RETRIES; ++i) {
                // Pre-resolve IPs so they're cached when building the userspace string
                for (final Peer peer : config.getPeers()) {
                    final InetEndpoint ep = peer.getEndpoint().orElse(null);
                    if (ep == null)
                        continue;
                    if (ep.getResolved().orElse(null) == null) {
                        if (i < DNS_RESOLUTION_RETRIES - 1) {
                            Log.w(TAG, "DNS host \"" + ep.getHost() + "\" failed to resolve; trying again");
                            Thread.sleep(1000);
                            continue dnsRetry;
                        } else
                            throw new BackendException(Reason.DNS_RESOLUTION_FAILURE, ep.getHost());
                    }
                }
                break;
            }

            // Build config
            final String goConfig = config.toAwgUserspaceString();

            // Create the vpn tunnel with android API
            final VpnService.Builder builder = service.getBuilder();
            builder.setSession(tunnel.getName());

            for (final String excludedApplication : config.getInterface().getExcludedApplications())
                builder.addDisallowedApplication(excludedApplication);

            for (final String includedApplication : config.getInterface().getIncludedApplications())
                builder.addAllowedApplication(includedApplication);

            for (final InetNetwork addr : config.getInterface().getAddresses())
                builder.addAddress(addr.getAddress(), addr.getMask());

            for (final InetAddress addr : config.getInterface().getDnsServers())
                builder.addDnsServer(addr.getHostAddress());

            for (final String dnsSearchDomain : config.getInterface().getDnsSearchDomains())
                builder.addSearchDomain(dnsSearchDomain);

            boolean sawDefaultRoute = false;
            for (final Peer peer : config.getPeers()) {
                for (final InetNetwork addr : peer.getAllowedIps()) {
                    if (addr.getMask() == 0)
                        sawDefaultRoute = true;
                    builder.addRoute(addr.getAddress(), addr.getMask());
                }
            }

            // "Kill-switch" semantics
            if (!(sawDefaultRoute && config.getPeers().size() == 1)) {
                builder.allowFamily(OsConstants.AF_INET);
                builder.allowFamily(OsConstants.AF_INET6);
            }

            builder.setMtu(config.getInterface().getMtu().orElse(1280));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                builder.setMetered(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                service.setUnderlyingNetworks(null);

            builder.setBlocking(true);
            try (final ParcelFileDescriptor tun = builder.establish()) {
                if (tun == null)
                    throw new BackendException(Reason.TUN_CREATION_ERROR);
                Log.d(TAG, "Go backend " + awgVersion());
                currentTunnelHandle = awgTurnOn(tunnel.getName(), tun.detachFd(), goConfig);
            }
            if (currentTunnelHandle < 0)
                throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, currentTunnelHandle);

            clearPausedStateLocked();
            currentTunnel = tunnel;
            currentConfig = config;

            service.protect(awgGetSocketV4(currentTunnelHandle));
            service.protect(awgGetSocketV6(currentTunnelHandle));

            launchStatusJob();
            startTrafficNotification(service, tunnel);
        } else {
            if (currentTunnelHandle == -1) {
                Log.w(TAG, "Tunnel already down");
                return;
            }
            stopStatusJob();
            stopTrafficNotification();
            final int handleToClose = currentTunnelHandle;
            currentTunnel = null;
            currentTunnelHandle = -1;
            currentConfig = null;
            if (nativeLibraryAvailable)
                awgTurnOff(handleToClose);
            if (!keepServiceForPause) {
                stopServiceIfRunning();
            }
        }

        tunnel.onStateChange(state);
    }

    // Notification actions: pause keeps the service (and a resume button) alive,
    // disconnect ends everything.
    void pauseCurrentTunnel() {
        synchronized (stateLock) {
            final Tunnel tunnel = currentTunnel;
            final Config config = currentConfig;
            if (tunnel == null || config == null)
                return;
            pausedTunnel = tunnel;
            pausedTunnelName = tunnel.getName();
            pausedConfig = config;
            setPersistedPausedTunnelName(context, pausedTunnelName);
            keepServiceForPause = true;
            try {
                setStateInternal(tunnel, null, State.DOWN);
                if (vpnService.isDone())
                    vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(tunnel.getName(), null);
                final TunnelControlDelegate delegate = controlDelegate;
                if (delegate != null)
                    delegate.onTunnelStateChangedFromNotification(tunnel, State.DOWN);
            } catch (final Exception e) {
                Log.e(TAG, "Failed to pause tunnel", e);
                clearPausedStateLocked();
                stopTrafficNotification();
                stopServiceIfRunning();
            } finally {
                keepServiceForPause = false;
            }
        }
    }

    void resumePausedTunnel() {
        synchronized (stateLock) {
            if (currentTunnel != null) {
                // Already active; ignore rapid duplicate taps
                return;
            }
            Tunnel targetTunnel = pausedTunnel;
            String targetName = pausedTunnelName != null
                    ? pausedTunnelName
                    : getPersistedPausedTunnelName(context);
            if (targetName == null && targetTunnel != null)
                targetName = targetTunnel.getName();
            if (targetName == null) {
                clearPausedStateLocked();
                stopTrafficNotification();
                stopServiceIfRunning();
                return;
            }

            Config targetConfig = pausedConfig;
            final TunnelControlDelegate delegate = controlDelegate;
            if (delegate != null) {
                final ResolvedTunnel resolved = delegate.resolveTunnel(targetName);
                if (resolved == null) {
                    // Tunnel was deleted while paused
                    Log.w(TAG, "Paused tunnel \"" + targetName + "\" no longer exists; clearing paused notification");
                    clearPausedStateLocked();
                    stopTrafficNotification();
                    stopServiceIfRunning();
                    return;
                }
                targetTunnel = resolved.tunnel;
                if (resolved.config != null)
                    targetConfig = resolved.config;
            }

            if (targetTunnel == null || targetConfig == null) {
                clearPausedStateLocked();
                stopTrafficNotification();
                stopServiceIfRunning();
                return;
            }

            try {
                setStateInternal(targetTunnel, targetConfig, State.UP);
                if (delegate != null)
                    delegate.onTunnelStateChangedFromNotification(targetTunnel, State.UP);
            } catch (final Exception e) {
                Log.e(TAG, "Failed to resume tunnel", e);
                if (e instanceof BackendException
                        && ((BackendException) e).getReason() == Reason.TUNNEL_MISSING_CONFIG) {
                    clearPausedStateLocked();
                    stopTrafficNotification();
                    stopServiceIfRunning();
                } else {
                    // Keep paused state intact so Resume and Disconnect buttons continue working
                    pausedTunnel = targetTunnel;
                    pausedTunnelName = targetTunnel.getName();
                    pausedConfig = targetConfig;
                    setPersistedPausedTunnelName(context, pausedTunnelName);
                    try {
                        if (!vpnService.isDone())
                            context.startService(new Intent(context, VpnService.class));
                        final VpnService service = vpnService.get(1, TimeUnit.SECONDS);
                        service.setOwner(this);
                        service.showPausedNotification(
                                targetTunnel.getName(),
                                context.getString(R.string.traffic_resume_failed));
                    } catch (final Exception notifyErr) {
                        Log.w(TAG, "Unable to update paused failure notification", notifyErr);
                    }
                }
            }
        }
    }

    void disconnectCurrentTunnel() {
        synchronized (stateLock) {
            final Tunnel tunnel = currentTunnel;
            clearPausedStateLocked();
            try {
                if (tunnel != null) {
                    setStateInternal(tunnel, null, State.DOWN);
                    final TunnelControlDelegate delegate = controlDelegate;
                    if (delegate != null)
                        delegate.onTunnelStateChangedFromNotification(tunnel, State.DOWN);
                } else {
                    stopTrafficNotification();
                    stopServiceIfRunning();
                }
            } catch (final Exception e) {
                Log.e(TAG, "Failed to disconnect tunnel", e);
                stopTrafficNotification();
                stopServiceIfRunning();
            }
        }
    }

    // Live traffic notification: download/upload rates with arrows, updated every 2 seconds
    // while screen is on and a tunnel is up, pausing polling completely when screen is off.
    private void startTrafficNotification(final VpnService service, final Tunnel tunnel) {
        stopTrafficNotification();
        final long sessionId = trafficSessionId.incrementAndGet();
        trafficThread = new Thread(() -> {
            final PowerManager powerManager = context.getSystemService(PowerManager.class);
            final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(final Context ctx, final Intent intent) {
                    synchronized (screenLock) {
                        screenLock.notifyAll();
                    }
                }
            };
            boolean receiverRegistered = false;
            try {
                final IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_SCREEN_ON);
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                else
                    context.registerReceiver(screenReceiver, filter);
                receiverRegistered = true;
            } catch (final Exception e) {
                Log.w(TAG, "Failed to register screen state receiver", e);
            }

            try {
                long prevRx = -1;
                long prevTx = -1;
                long prevTime = SystemClock.elapsedRealtime();
                while (!Thread.currentThread().isInterrupted() && sessionId == trafficSessionId.get()) {
                    if (currentTunnel != tunnel || currentTunnelHandle == -1)
                        break;

                    if (powerManager != null && !powerManager.isInteractive()) {
                        synchronized (screenLock) {
                            while (!Thread.currentThread().isInterrupted()
                                    && sessionId == trafficSessionId.get()
                                    && currentTunnel == tunnel
                                    && currentTunnelHandle != -1
                                    && !powerManager.isInteractive()) {
                                try {
                                    screenLock.wait(60_000L);
                                } catch (final InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        }
                        if (Thread.currentThread().isInterrupted() || sessionId != trafficSessionId.get())
                            break;
                        // Reset baseline after screen wakes so spike isn't skewed
                        prevRx = -1;
                        prevTx = -1;
                        prevTime = SystemClock.elapsedRealtime();
                    }

                    final Statistics stats = getStatistics(tunnel);
                    final long rx = stats.totalRx();
                    final long tx = stats.totalTx();
                    final long now = SystemClock.elapsedRealtime();
                    final double seconds = Math.max(0.001, (now - prevTime) / 1000.0);
                    final long rxRate = prevRx < 0 ? 0 : Math.max(0, Math.round((rx - prevRx) / seconds));
                    final long txRate = prevTx < 0 ? 0 : Math.max(0, Math.round((tx - prevTx) / seconds));
                    prevRx = rx;
                    prevTx = tx;
                    prevTime = now;

                    if (Thread.currentThread().isInterrupted() || sessionId != trafficSessionId.get())
                        break;
                    service.showTrafficNotification(sessionId, tunnel.getName(), rxRate, txRate, rx, tx);

                    try {
                        Thread.sleep(TRAFFIC_POLL_INTERVAL_MS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                if (receiverRegistered) {
                    try {
                        context.unregisterReceiver(screenReceiver);
                    } catch (final Exception ignored) { }
                }
            }
        }, "TrafficNotification");
        trafficThread.start();
    }

    private void stopTrafficNotification() {
        trafficSessionId.incrementAndGet();
        if (trafficThread != null) {
            trafficThread.interrupt();
            trafficThread = null;
        }
        synchronized (screenLock) {
            screenLock.notifyAll();
        }
        synchronized (notificationLock) {
            try {
                if (vpnService.isDone())
                    vpnService.get(0, TimeUnit.NANOSECONDS).cancelTrafficNotification();
                else {
                    final NotificationManager manager = context.getSystemService(NotificationManager.class);
                    if (manager != null)
                        manager.cancel(VpnService.TRAFFIC_NOTIFICATION_ID);
                }
            } catch (final Exception ignored) { }
        }
    }

    static String formatTrafficRate(final long bytesPerSecond) {
        return formatTrafficBytes(bytesPerSecond) + "/s";
    }

    static String formatTrafficBytes(final long bytes) {
        if (bytes < 1000)
            return bytes + " B";
        if (bytes < 1000 * 1000)
            return String.format(Locale.US, "%.1f KB", bytes / 1000.0);
        if (bytes < 1000 * 1000 * 1000)
            return String.format(Locale.US, "%.2f MB", bytes / (1000.0 * 1000.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1000.0 * 1000.0 * 1000.0));
    }

    /**
     * Callback for {@link GoBackend} that is invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     */
    public interface AlwaysOnCallback {
        void alwaysOnTriggered();
    }

    public interface BackendProvider {
        @Nullable GoBackend getBackend();
    }

    public static final class ResolvedTunnel {
        public final Tunnel tunnel;
        @Nullable public final Config config;

        public ResolvedTunnel(final Tunnel tunnel, @Nullable final Config config) {
            this.tunnel = tunnel;
            this.config = config;
        }
    }

    public interface TunnelControlDelegate {
        @Nullable ResolvedTunnel resolveTunnel(String name);

        void onTunnelStateChangedFromNotification(Tunnel tunnel, State newState);
    }

    private static final class GhettoCompletableFuture<V> {
        private final LinkedBlockingQueue<V> completion = new LinkedBlockingQueue<>(1);
        private final FutureTask<V> result = new FutureTask<>(completion::peek);

        public boolean complete(final V value) {
            final boolean offered = completion.offer(value);
            if (offered)
                result.run();
            return offered;
        }

        public V get() throws ExecutionException, InterruptedException {
            return result.get();
        }

        public V get(final long timeout, final TimeUnit unit) throws ExecutionException, InterruptedException, TimeoutException {
            return result.get(timeout, unit);
        }

        public boolean isDone() {
            return !completion.isEmpty();
        }

        public GhettoCompletableFuture<V> newIncompleteFuture() {
            return new GhettoCompletableFuture<>();
        }
    }

    /**
     * {@link android.net.VpnService} implementation for {@link GoBackend}
     */
    public static class VpnService extends android.net.VpnService {
        @Nullable private GoBackend owner;

        private static final int TRAFFIC_NOTIFICATION_ID = 1001;
        private static final String TRAFFIC_CHANNEL_ID = "traffic";
        private static final Object STATIC_NOTIFY_LOCK = new Object();

        private void ensureNotificationChannel(final NotificationManager manager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = manager.getNotificationChannel(TRAFFIC_CHANNEL_ID);
                if (channel == null) {
                    channel = new NotificationChannel(TRAFFIC_CHANNEL_ID,
                            getString(R.string.traffic_channel_name), NotificationManager.IMPORTANCE_LOW);
                    channel.setDescription(getString(R.string.traffic_channel_description));
                    channel.setShowBadge(false);
                    manager.createNotificationChannel(channel);
                }
            }
        }

        void showTrafficNotification(final long sessionId, final String tunnelName,
                                     final long rxRate, final long txRate,
                                     final long rxTotal, final long txTotal) {
            final GoBackend backend = owner;
            final Object lock = backend != null ? backend.notificationLock : STATIC_NOTIFY_LOCK;
            synchronized (lock) {
                if (backend == null
                        || sessionId != backend.trafficSessionId.get()
                        || backend.currentTunnel == null
                        || backend.currentTunnelHandle == -1) {
                    return;
                }
                final NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager == null)
                    return;
                ensureNotificationChannel(manager);
                final Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
                PendingIntent contentIntent = null;
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    contentIntent = PendingIntent.getActivity(this, 0, launch,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                }
                final Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(this, TRAFFIC_CHANNEL_ID)
                        : new Notification.Builder(this);
                builder.setSmallIcon(R.drawable.ic_stat_traffic)
                        .setContentTitle(tunnelName + " \u2022 " + getString(R.string.traffic_connected))
                        .setContentText("\u2193 " + formatTrafficRate(rxRate) + " (" + formatTrafficBytes(rxTotal)
                                + ")   \u2191 " + formatTrafficRate(txRate) + " (" + formatTrafficBytes(txTotal) + ")")
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setShowWhen(false)
                        .setCategory(Notification.CATEGORY_SERVICE)
                        .setVisibility(Notification.VISIBILITY_PUBLIC);
                if (contentIntent != null)
                    builder.setContentIntent(contentIntent);
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, getString(R.string.traffic_pause),
                        actionIntent(ACTION_PAUSE, 1)).build());
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.traffic_disconnect),
                        actionIntent(ACTION_DISCONNECT, 2)).build());
                manager.notify(TRAFFIC_NOTIFICATION_ID, builder.build());
            }
        }

        static final String ACTION_PAUSE = "org.amnezia.awg.action.PAUSE_TUNNEL";
        static final String ACTION_RESUME = "org.amnezia.awg.action.RESUME_TUNNEL";
        static final String ACTION_DISCONNECT = "org.amnezia.awg.action.DISCONNECT_TUNNEL";

        private PendingIntent actionIntent(final String action, final int requestCode) {
            final Intent intent = new Intent(this, VpnService.class).setAction(action);
            return PendingIntent.getService(this, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }

        void showPausedNotification(final String tunnelName, @Nullable final String statusText) {
            final GoBackend backend = owner;
            final Object lock = backend != null ? backend.notificationLock : STATIC_NOTIFY_LOCK;
            synchronized (lock) {
                final NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager == null)
                    return;
                ensureNotificationChannel(manager);
                final Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(this, TRAFFIC_CHANNEL_ID)
                        : new Notification.Builder(this);
                builder.setSmallIcon(R.drawable.ic_stat_traffic)
                        .setContentTitle(tunnelName + " \u2022 " + getString(R.string.traffic_paused))
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setShowWhen(false)
                        .setCategory(Notification.CATEGORY_SERVICE)
                        .setVisibility(Notification.VISIBILITY_PUBLIC);
                if (statusText != null && !statusText.isEmpty())
                    builder.setContentText(statusText);
                final Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    builder.setContentIntent(PendingIntent.getActivity(this, 0, launch,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
                }
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play, getString(R.string.traffic_resume),
                        actionIntent(ACTION_RESUME, 3)).build());
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.traffic_disconnect),
                        actionIntent(ACTION_DISCONNECT, 2)).build());
                manager.notify(TRAFFIC_NOTIFICATION_ID, builder.build());
            }
        }

        void cancelTrafficNotification() {
            final NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null)
                manager.cancel(TRAFFIC_NOTIFICATION_ID);
        }

        public Builder getBuilder() {
            return new Builder();
        }

        @Override
        public void onCreate() {
            vpnService.complete(this);
            super.onCreate();
        }

        @Override
        public void onDestroy() {
            cancelTrafficNotification();
            final GoBackend backend = owner;
            if (backend != null) {
                synchronized (backend.stateLock) {
                    backend.stopStatusJob();
                    backend.stopTrafficNotification();
                    final Tunnel tunnel = backend.currentTunnel;
                    if (tunnel != null) {
                        if (backend.nativeLibraryAvailable && backend.currentTunnelHandle != -1)
                            awgTurnOff(backend.currentTunnelHandle);
                        backend.currentTunnel = null;
                        backend.currentTunnelHandle = -1;
                        backend.currentConfig = null;
                        tunnel.onStateChange(State.DOWN);
                    }
                }
            }
            vpnService = vpnService.newIncompleteFuture();
            super.onDestroy();
        }

        @Override
        public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
            vpnService.complete(this);
            final String action = intent == null ? null : intent.getAction();
            if (ACTION_PAUSE.equals(action) || ACTION_RESUME.equals(action) || ACTION_DISCONNECT.equals(action)) {
                ACTION_EXECUTOR.submit(() -> handleNotificationAction(action));
                return START_STICKY;
            }
            if (intent == null || intent.getComponent() == null || !intent.getComponent().getPackageName().equals(getPackageName())) {
                Log.d(TAG, "Service started by Always-on VPN feature");
                if (alwaysOnCallback != null)
                    alwaysOnCallback.alwaysOnTriggered();
            }
            return super.onStartCommand(intent, flags, startId);
        }

        private void handleNotificationAction(final String action) {
            GoBackend backend = owner != null ? owner : activeInstance;
            if (backend == null && backendProvider != null) {
                backend = backendProvider.getBackend();
            }
            if (backend == null) {
                setPersistedPausedTunnelName(this, null);
                cancelTrafficNotification();
                stopSelf();
                return;
            }
            this.owner = backend;
            if (ACTION_PAUSE.equals(action)) {
                backend.pauseCurrentTunnel();
            } else if (ACTION_RESUME.equals(action)) {
                backend.resumePausedTunnel();
            } else {
                backend.disconnectCurrentTunnel();
            }
        }

        public void setOwner(final GoBackend owner) {
            this.owner = owner;
        }
    }
}
