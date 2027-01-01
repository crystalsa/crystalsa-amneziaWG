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
import android.content.pm.ServiceInfo;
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
import java.util.concurrent.ConcurrentHashMap;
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
    private static final long DNS_RESOLUTION_TIMEOUT_MS = 10_000L;
    private static final long RESUME_DNS_TIMEOUT_MS = 3_000L;
    private static final long STATUS_JOB_TIMEOUT_MS = 180_000L;
    private static final long STATISTICS_CACHE_TTL_MS = 2_500L;
    private static final long TRAFFIC_POLL_INTERVAL_MS = 2000L;
    private static final long TRAFFIC_POLL_MAX_INTERVAL_MS = 15000L;
    private static final long TRAFFIC_POLL_IDLE_INTERVAL_MS = 10000L;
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
    private final Object statisticsLock = new Object();
    private final AtomicLong trafficSessionId = new AtomicLong(0);
    // Per-tunnel generation, bumped when a stop/delete/disconnect intent must
    // cancel a pending activation or invalidate a stale notification action.
    private final ConcurrentHashMap<String, AtomicLong> tunnelStateGenerations = new ConcurrentHashMap<>();
    private final boolean nativeLibraryAvailable;

    @Nullable private volatile Config currentConfig;
    @Nullable private volatile Tunnel currentTunnel;
    private volatile int currentTunnelHandle = -1;
    @Nullable private volatile Tunnel connectedTunnel;
    @Nullable private volatile Thread statusThread;
    @Nullable private Thread trafficThread;
    @Nullable private volatile Thread pendingUpThread;
    @Nullable private volatile String pendingUpTunnelName;
    @Nullable private Tunnel pausedTunnel;
    @Nullable private String pausedTunnelName;
    @Nullable private Config pausedConfig;
    private boolean keepServiceForPause;
    @Nullable private volatile StatusCallback statusCallback;
    @Nullable private Statistics cachedStatistics;
    @Nullable private Tunnel cachedStatisticsTunnel;
    private int cachedStatisticsHandle = -1;
    private long cachedStatisticsAtMs;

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
            if (delegate != null) {
                try {
                    if (delegate.resolveTunnel(persistedPaused) != null) {
                        // Valid pause, but its notification may be gone
                        // (process death, notifications toggled): republish.
                        requestShowPausedNotification(context, persistedPaused);
                        return;
                    }
                } catch (final TunnelResolutionException e) {
                    if (!e.isTunnelDeleted()) {
                        requestShowPausedNotification(context, persistedPaused);
                        return;
                    }
                } catch (final RuntimeException e) {
                    Log.w(TAG, "Unable to verify paused tunnel; keeping paused state", e);
                    return;
                }
            }
            setPersistedPausedTunnelName(context, null);
        }
        final NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null)
            manager.cancel(VpnService.TRAFFIC_NOTIFICATION_ID);
    }

    /**
     * Starts the VPN service as a foreground service where supported. The
     * service calls startForeground immediately in onStartCommand, well
     * within the system's deadline.
     */
    private static void startVpnService(final Context context, final Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            context.startForegroundService(intent);
        else
            context.startService(intent);
    }

    /** Starts the service just to (re)post the paused notification, e.g.
     *  after process death or a rename while the service was not running. */
    static void requestShowPausedNotification(final Context context, final String tunnelName) {
        try {
            final Intent intent = new Intent(context, VpnService.class)
                    .setAction(VpnService.ACTION_SHOW_PAUSED)
                    .putExtra(VpnService.EXTRA_TUNNEL_NAME, tunnelName);
            startVpnService(context, intent);
        } catch (final Exception e) {
            Log.w(TAG, "Unable to republish paused notification", e);
        }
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
            prefs.edit().remove(KEY_PAUSED_TUNNEL_NAME).commit();
        else
            prefs.edit().putString(KEY_PAUSED_TUNNEL_NAME, name).commit();
    }

    private long generationFor(final String tunnelName) {
        return tunnelStateGenerations.computeIfAbsent(tunnelName, name -> new AtomicLong()).get();
    }

    private void bumpGeneration(final String tunnelName) {
        tunnelStateGenerations.computeIfAbsent(tunnelName, name -> new AtomicLong()).incrementAndGet();
    }

    /**
     * Cancel a pending activation of the named tunnel (for example a resume
     * still resolving DNS) so a following stop/delete/disconnect is not stuck
     * behind it and the tunnel does not come up after the user stopped it.
     */
    public void requestCancelPendingUp(final String tunnelName) {
        bumpGeneration(tunnelName);
        interruptPendingUp(tunnelName);
    }

    // Notification disconnect: only cancel if the intent is not stale, i.e.
    // no stop/delete/disconnect for this tunnel happened since it was shown.
    boolean requestCancelPendingUp(final String tunnelName, final long expectedGeneration) {
        final AtomicLong generation = tunnelStateGenerations.computeIfAbsent(tunnelName, name -> new AtomicLong());
        if (!generation.compareAndSet(expectedGeneration, expectedGeneration + 1))
            return false;
        interruptPendingUp(tunnelName);
        return true;
    }

    private void interruptPendingUp(final String tunnelName) {
        final Thread thread = pendingUpThread;
        if (thread != null && tunnelName.equals(pendingUpTunnelName))
            thread.interrupt();
    }

    private void throwIfUpCancelled(final String tunnelName, final long expectedGeneration)
            throws InterruptedException {
        if (generationFor(tunnelName) != expectedGeneration) {
            // Clear the interrupt flag so pooled threads stay usable.
            Thread.interrupted();
            throw new InterruptedException("Activation of tunnel " + tunnelName + " cancelled");
        }
    }

    /** Current stop/delete/disconnect generation of the named tunnel. */
    public long getTunnelStateGeneration(final String tunnelName) {
        return generationFor(tunnelName);
    }

    /** Whether the named tunnel is currently paused (resume still offered). */
    public boolean isTunnelPaused(final String tunnelName) {
        synchronized (stateLock) {
            return tunnelName.equals(pausedTunnelName)
                    || (pausedTunnel != null && tunnelName.equals(pausedTunnel.getName()))
                    || tunnelName.equals(getPersistedPausedTunnelName(context));
        }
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
        final int handle = currentTunnelHandle;
        if (!nativeLibraryAvailable || tunnel != currentTunnel || handle == -1)
            return new Statistics();
        // The traffic-notification poller and the UI poller both ask every
        // two seconds; serve the second one from the first one's native read
        // instead of calling awgGetConfig twice for the same sample.
        return readStatistics(tunnel, false);
    }

    private Statistics getStatisticsFresh(final Tunnel tunnel) {
        return readStatistics(tunnel, true);
    }

    private static Statistics copyStatistics(final Statistics source) {
        final Statistics copy = new Statistics();
        for (final Key key : source.peers()) {
            final Statistics.PeerStats peer = source.peer(key);
            if (peer != null)
                copy.add(key, peer.rxBytes(), peer.txBytes(), peer.latestHandshakeEpochMillis());
        }
        return copy;
    }

    private void clearStatisticsCache() {
        synchronized (statisticsLock) {
            cachedStatistics = null;
            cachedStatisticsTunnel = null;
            cachedStatisticsHandle = -1;
            cachedStatisticsAtMs = 0;
        }
    }

    private Statistics readStatistics(final Tunnel tunnel, final boolean forceFresh) {
        final Statistics stats = new Statistics();
        final int handle = currentTunnelHandle;
        if (!nativeLibraryAvailable || tunnel != currentTunnel || handle == -1)
            return stats;
        // Serialized so concurrent pollers cannot both do the native read;
        // the second one rechecks the cache once it gets the lock.
        synchronized (statisticsLock) {
            // Recheck under the lock: the tunnel may have been stopped and
            // another brought up (reusing the handle) while we waited.
            if (tunnel != currentTunnel || handle != currentTunnelHandle)
                return stats;
            if (!forceFresh && cachedStatistics != null && cachedStatisticsTunnel == tunnel
                    && cachedStatisticsHandle == handle
                    && SystemClock.elapsedRealtime() - cachedStatisticsAtMs < STATISTICS_CACHE_TTL_MS)
                return copyStatistics(cachedStatistics);
            return readStatisticsLocked(tunnel, handle, stats);
        }
    }

    private Statistics readStatisticsLocked(final Tunnel tunnel, final int handle, final Statistics stats) {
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
        cachedStatistics = stats;
        cachedStatisticsTunnel = tunnel;
        cachedStatisticsHandle = handle;
        cachedStatisticsAtMs = SystemClock.elapsedRealtime();
        return copyStatistics(stats);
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
        // A fast handshake may have completed before the callback was
        // registered; replay the connected state instead of losing it.
        final Tunnel connected = connectedTunnel;
        if (callback != null && connected != null && connected == currentTunnel)
            callback.onStatusChanged(true);
    }

    @Override
    public void onTunnelDeleted(final Tunnel tunnel) {
        synchronized (stateLock) {
            bumpGeneration(tunnel.getName());
            final boolean isPausedTarget = tunnel == pausedTunnel
                    || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()))
                    || tunnel.getName().equals(getPersistedPausedTunnelName(context));
            if (isPausedTarget)
                clearPausedStateLocked();
            if (tunnel == currentTunnel) {
                // A resume racing the delete must not leave a deleted tunnel up.
                try {
                    setStateInternal(tunnel, null, State.DOWN, generationFor(tunnel.getName()), 0);
                } catch (final Exception e) {
                    Log.e(TAG, "Failed to stop deleted tunnel", e);
                }
            } else if (isPausedTarget && currentTunnel == null) {
                stopTrafficPolling();
                stopForegroundNotificationAndService();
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
                    if (vpnService.isDone()) {
                        try {
                            vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(tunnel.getName(), null);
                        } catch (final Exception ignored) { }
                    } else {
                        // Service died with the process: the old notification
                        // still carries the old name and dead buttons.
                        requestShowPausedNotification(context, tunnel.getName());
                    }
                }
            }
        }
    }

    @Override
    public void onTunnelConfigUpdated(final Tunnel tunnel, final Config newConfig) {
        synchronized (stateLock) {
            final boolean isPausedTarget = tunnel == pausedTunnel
                    || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()))
                    || tunnel.getName().equals(getPersistedPausedTunnelName(context));
            if (isPausedTarget) {
                // Editing a paused tunnel keeps the pause, now with the fresh
                // config; refresh the notification so it stays visible.
                pausedTunnel = tunnel;
                pausedTunnelName = tunnel.getName();
                pausedConfig = newConfig;
                setPersistedPausedTunnelName(context, pausedTunnelName);
                if (currentTunnel == null) {
                    if (vpnService.isDone()) {
                        try {
                            vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(tunnel.getName(), null);
                        } catch (final Exception ignored) { }
                    } else {
                        requestShowPausedNotification(context, tunnel.getName());
                    }
                }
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
        final Thread thread = new Thread(() -> {
            final long startedAt = SystemClock.elapsedRealtime();
            final long deadline = startedAt + STATUS_JOB_TIMEOUT_MS;
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    if (targetTunnel == null || targetTunnel != currentTunnel)
                        break;
                    final long lastHandshake = getLastHandshake(targetTunnel);

                    // Check if tunnel is no longer active (race condition protection)
                    if (lastHandshake == -3L) {
                        Log.d(TAG, "Tunnel is no longer active, stopping status job");
                        break;
                    }

                    // Only positive handshake time indicates successful connection
                    if (lastHandshake > 0L) {
                        if (targetTunnel == currentTunnel) {
                            connectedTunnel = targetTunnel;
                            final StatusCallback callback = statusCallback;
                            if (callback != null)
                                callback.onStatusChanged(true);
                        }
                        break;
                    }

                    // 0 (no handshake yet) and -1/-2 (read error): retry
                    // until the deadline instead of polling forever.
                    final long remaining = deadline - SystemClock.elapsedRealtime();
                    try {
                        // Adaptive: fast while a handshake is likely,
                        // slower as the wait drags on. Past the deadline
                        // keep checking slowly: a very late handshake must
                        // still flip the UI to connected. The job stops
                        // for good on the first handshake.
                        final long waited = SystemClock.elapsedRealtime() - startedAt;
                        final long interval = remaining <= 0 ? 10_000L
                                : waited < 15_000L ? 1000L
                                : waited < 60_000L ? 2000L : 5000L;
                        Thread.sleep(remaining <= 0 ? interval : Math.min(interval, remaining));
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                // Only clear the reference if it still points at this thread;
                // a newer status job must not lose its handle.
                synchronized (stateLock) {
                    if (statusThread == Thread.currentThread())
                        statusThread = null;
                }
            }
        }, "StatusJob");
        statusThread = thread;
        thread.start();
    }

    /**
     * Stop the status polling thread if running.
     */
    private void stopStatusJob() {
        final Thread thread = statusThread;
        if (thread != null) {
            thread.interrupt();
            if (statusThread == thread)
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
                final long generation = generationFor(tunnel.getName());
                final long originalGeneration = originalTunnel == null ? 0 : generationFor(originalTunnel.getName());
                final long dnsDeadline = SystemClock.elapsedRealtime() + DNS_RESOLUTION_TIMEOUT_MS;
                if (currentTunnel != null)
                    setStateInternal(currentTunnel, null, State.DOWN, originalGeneration, 0);
                try {
                    setStateInternal(tunnel, config, state, generation, dnsDeadline);
                } catch (final Exception e) {
                    // Do not resurrect the previous tunnel after a user
                    // stop/delete cancelled this activation.
                    if (originalTunnel != null
                            && !(e instanceof InterruptedException)
                            && generationFor(originalTunnel.getName()) == originalGeneration) {
                        try {
                            setStateInternal(originalTunnel, originalConfig, State.UP, originalGeneration,
                                    SystemClock.elapsedRealtime() + RESUME_DNS_TIMEOUT_MS);
                        } catch (final Exception ignored) { }
                    }
                    throw e;
                }
            } else if (state == State.DOWN) {
                // No generation bump here: the automatic network reconnect
                // also downs the tunnel through this path and must not
                // invalidate a queued Pause tap. Explicit stop/delete/
                // disconnect entry points bump the generation themselves.
                if (tunnel == currentTunnel) {
                    setStateInternal(tunnel, null, State.DOWN, generationFor(tunnel.getName()), 0);
                } else if (tunnel == pausedTunnel
                        || (pausedTunnelName != null && pausedTunnelName.equals(tunnel.getName()))
                        || tunnel.getName().equals(getPersistedPausedTunnelName(context))) {
                    clearPausedStateLocked();
                    stopTrafficPolling();
                    stopForegroundNotificationAndService();
                }
            }
            return getState(tunnel);
        }
    }

    private void setStateInternal(final Tunnel tunnel, @Nullable final Config config, final State state,
                                  final long expectedGeneration, final long dnsDeadlineMs)
            throws Exception {
        Log.i(TAG, "Bringing tunnel " + tunnel.getName() + ' ' + state);

        if (state == State.UP) {
            pendingUpThread = Thread.currentThread();
            pendingUpTunnelName = tunnel.getName();
            VpnService service = null;
            boolean serviceStartRequested = false;
            boolean connectingNotificationPosted = false;
            try {
                throwIfUpCancelled(tunnel.getName(), expectedGeneration);
                if (config == null)
                    throw new BackendException(Reason.TUNNEL_MISSING_CONFIG);

                if (VpnService.prepare(context) != null)
                    throw new BackendException(Reason.VPN_NOT_AUTHORIZED);

                if (!nativeLibraryAvailable)
                    throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, -1);

                if (!vpnService.isDone()) {
                    Log.d(TAG, "Requesting to start VpnService");
                    serviceStartRequested = true;
                    startVpnService(context, new Intent(context, VpnService.class));
                }

                final long serviceWaitMs = dnsDeadlineMs > 0
                        ? Math.min(2000L, Math.max(0L, dnsDeadlineMs - SystemClock.elapsedRealtime()))
                        : 2000L;
                try {
                    service = vpnService.get(serviceWaitMs, TimeUnit.MILLISECONDS);
                } catch (final TimeoutException e) {
                    final Exception be = new BackendException(Reason.UNABLE_TO_START_VPN);
                    be.initCause(e);
                    throw be;
                }
                service.setOwner(this);

                if (currentTunnelHandle != -1) {
                    if (currentTunnel == tunnel) {
                        Log.w(TAG, "Tunnel already up");
                        return;
                    }
                    throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, currentTunnelHandle);
                }
                connectedTunnel = null;
                clearStatisticsCache();

                // Go foreground immediately, before the slow DNS work below:
                // the connecting notification is replaced in place (same id)
                // by the live traffic notification once the tunnel is up.
                connectingNotificationPosted = true;
                service.showConnectingNotification(tunnel.getName());

                dnsRetry: for (int i = 0; i < DNS_RESOLUTION_RETRIES; ++i) {
                    throwIfUpCancelled(tunnel.getName(), expectedGeneration);
                    // Pre-resolve IPs so they're cached when building the userspace string
                    for (final Peer peer : config.getPeers()) {
                        final InetEndpoint ep = peer.getEndpoint().orElse(null);
                        if (ep == null)
                            continue;
                        if (ep.getResolved().orElse(null) == null) {
                            final long remainingMs = dnsDeadlineMs - SystemClock.elapsedRealtime();
                            if (i < DNS_RESOLUTION_RETRIES - 1 && remainingMs > 0) {
                                Log.w(TAG, "DNS host \"" + ep.getHost() + "\" failed to resolve; trying again");
                                try {
                                    Thread.sleep(Math.min(1000L, remainingMs));
                                } catch (final InterruptedException e) {
                                    throwIfUpCancelled(tunnel.getName(), expectedGeneration);
                                    throw e;
                                }
                                continue dnsRetry;
                            } else
                                throw new BackendException(Reason.DNS_RESOLUTION_FAILURE, ep.getHost());
                        }
                    }
                    break;
                }
                throwIfUpCancelled(tunnel.getName(), expectedGeneration);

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
                final int newHandle;
                try (final ParcelFileDescriptor tun = builder.establish()) {
                    if (tun == null)
                        throw new BackendException(Reason.TUN_CREATION_ERROR);
                    Log.d(TAG, "Go backend " + awgVersion());
                    newHandle = awgTurnOn(tunnel.getName(), tun.detachFd(), goConfig);
                } catch (final Exception e) {
                    // Never keep a failed native handle around: it would make
                    // every later activation think a tunnel is already up.
                    currentTunnelHandle = -1;
                    throw e;
                }
                if (newHandle < 0) {
                    currentTunnelHandle = -1;
                    throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, newHandle);
                }
                try {
                    throwIfUpCancelled(tunnel.getName(), expectedGeneration);
                } catch (final InterruptedException e) {
                    if (nativeLibraryAvailable)
                        awgTurnOff(newHandle);
                    currentTunnelHandle = -1;
                    throw e;
                }
                currentTunnelHandle = newHandle;

                clearPausedStateLocked();
                currentTunnel = tunnel;
                currentConfig = config;
                connectedTunnel = null;

                try {
                    service.protect(awgGetSocketV4(currentTunnelHandle));
                    service.protect(awgGetSocketV6(currentTunnelHandle));
                } catch (final RuntimeException e) {
                    Log.w(TAG, "Failed to protect tunnel sockets", e);
                }

                launchStatusJob();
                try {
                    startTrafficNotification(service, tunnel);
                } catch (final RuntimeException e) {
                    Log.w(TAG, "Failed to start traffic notification", e);
                }
            } catch (final Exception e) {
                // Activation failed: do not leave a stale "connecting"
                // foreground notification behind. A paused tunnel keeps its
                // foreground paused notification; otherwise drop foreground
                // (the service itself is left for the next attempt, as
                // before). A tunnel that did come up keeps its notification.
                if (currentTunnel == null && (connectingNotificationPosted || serviceStartRequested)) {
                    VpnService failedService = service;
                    if (failedService == null && vpnService.isDone()) {
                        try {
                            failedService = vpnService.get(0, TimeUnit.NANOSECONDS);
                        } catch (final Exception ignored) { }
                    }
                    if (failedService != null) {
                        final String pausedName = pausedTunnelName != null
                                ? pausedTunnelName : getPersistedPausedTunnelName(context);
                        if (pausedName != null)
                            failedService.showPausedNotification(pausedName, null);
                        else
                            failedService.removeForegroundNotification();
                    }
                }
                throw e;
            } finally {
                if (pendingUpThread == Thread.currentThread()) {
                    pendingUpThread = null;
                    pendingUpTunnelName = null;
                }
            }
        } else {
            if (currentTunnelHandle == -1) {
                if (currentTunnel != tunnel) {
                    Log.w(TAG, "Tunnel already down");
                    return;
                }
                // Handle already gone but state not synced; sync it below.
                stopStatusJob();
                stopTrafficPolling();
                currentTunnel = null;
                currentConfig = null;
                connectedTunnel = null;
                clearStatisticsCache();
                // Pause keeps the service foreground with its paused
                // notification; a full disconnect drops foreground.
                if (!keepServiceForPause)
                    stopForegroundNotificationAndService();
            } else {
                stopStatusJob();
                stopTrafficPolling();
                final int handleToClose = currentTunnelHandle;
                currentTunnel = null;
                currentTunnelHandle = -1;
                currentConfig = null;
                connectedTunnel = null;
                clearStatisticsCache();
                if (nativeLibraryAvailable)
                    awgTurnOff(handleToClose);
                if (!keepServiceForPause)
                    stopForegroundNotificationAndService();
            }
        }

        tunnel.onStateChange(state);
    }

    // Notification actions: pause keeps the service (and a resume button) alive,
    // disconnect ends everything. The expected name/generation identify the
    // notification the user tapped, so a stale action queued behind a
    // stop/delete/reconnect is not applied to a different state.
    private boolean isStaleNotificationAction(@Nullable final String expectedName, final long expectedGeneration) {
        return expectedName != null && expectedGeneration != -1
                && generationFor(expectedName) != expectedGeneration;
    }

    private void showPausedFailureNotificationLocked(final String tunnelName) {
        try {
            if (!vpnService.isDone())
                startVpnService(context, new Intent(context, VpnService.class));
            final VpnService service = vpnService.get(1, TimeUnit.SECONDS);
            service.setOwner(this);
            service.showPausedNotification(
                    tunnelName, context.getString(R.string.traffic_resume_failed));
        } catch (final Exception notifyErr) {
            Log.w(TAG, "Unable to update paused failure notification", notifyErr);
        }
    }

    void pauseCurrentTunnel(@Nullable final String expectedName, final long expectedGeneration) {
        synchronized (stateLock) {
            if (isStaleNotificationAction(expectedName, expectedGeneration))
                return;
            final Tunnel tunnel = currentTunnel;
            final Config config = currentConfig;
            if (tunnel == null) {
                // The tunnel may have been brought down by the automatic
                // network reconnect after the user tapped Pause. The
                // generation check above proves no stop/delete intervened,
                // so record the pause instead of silently dropping it.
                if (expectedName == null || !vpnService.isDone())
                    return;
                final String existingPaused = pausedTunnelName != null
                        ? pausedTunnelName : getPersistedPausedTunnelName(context);
                if (existingPaused != null) {
                    if (existingPaused.equals(expectedName)) {
                        try {
                            vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(expectedName, null);
                        } catch (final Exception ignored) { }
                    }
                    return;
                }
                Tunnel resolvedTunnel = null;
                Config resolvedConfig = null;
                final TunnelControlDelegate delegate = controlDelegate;
                if (delegate != null) {
                    try {
                        final ResolvedTunnel resolved = delegate.resolveTunnel(expectedName);
                        if (resolved == null)
                            return;
                        resolvedTunnel = resolved.tunnel;
                        resolvedConfig = resolved.config;
                    } catch (final TunnelResolutionException e) {
                        if (e.isTunnelDeleted())
                            return;
                        // Transient config read error: keep the pause by name;
                        // resume will resolve the config again.
                        Log.w(TAG, "Unable to resolve paused tunnel config yet", e);
                    } catch (final RuntimeException e) {
                        Log.w(TAG, "Unable to resolve paused tunnel config yet", e);
                    }
                }
                pausedTunnel = resolvedTunnel;
                pausedTunnelName = expectedName;
                pausedConfig = resolvedConfig;
                setPersistedPausedTunnelName(context, pausedTunnelName);
                try {
                    final VpnService service = vpnService.get(0, TimeUnit.NANOSECONDS);
                    service.setOwner(this);
                    service.showPausedNotification(expectedName, null);
                } catch (final Exception ignored) { }
                if (delegate != null && resolvedTunnel != null)
                    delegate.onTunnelStateChangedFromNotification(resolvedTunnel, State.DOWN);
                return;
            }
            if (config == null || (expectedName != null && !expectedName.equals(tunnel.getName())))
                return;
            pausedTunnel = tunnel;
            pausedTunnelName = tunnel.getName();
            pausedConfig = config;
            setPersistedPausedTunnelName(context, pausedTunnelName);
            keepServiceForPause = true;
            try {
                setStateInternal(tunnel, null, State.DOWN, generationFor(tunnel.getName()), 0);
                if (vpnService.isDone())
                    vpnService.get(0, TimeUnit.NANOSECONDS).showPausedNotification(tunnel.getName(), null);
                final TunnelControlDelegate delegate = controlDelegate;
                if (delegate != null)
                    delegate.onTunnelStateChangedFromNotification(tunnel, State.DOWN);
            } catch (final Exception e) {
                Log.e(TAG, "Failed to pause tunnel", e);
                final TunnelControlDelegate delegate = controlDelegate;
                if (delegate != null)
                    delegate.onNotificationActionFailed(tunnel.getName(), "pause", e);
                clearPausedStateLocked();
                stopTrafficPolling();
                stopForegroundNotificationAndService();
            } finally {
                keepServiceForPause = false;
            }
        }
    }

    void resumePausedTunnel(@Nullable final String expectedName, final long expectedGeneration) {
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
                stopTrafficPolling();
                stopForegroundNotificationAndService();
                return;
            }
            if (expectedName != null && !expectedName.equals(targetName))
                return;
            if (isStaleNotificationAction(expectedName, expectedGeneration))
                return;

            final long generation = generationFor(targetName);
            final long dnsDeadline = SystemClock.elapsedRealtime() + RESUME_DNS_TIMEOUT_MS;
            Config targetConfig = pausedConfig;
            final TunnelControlDelegate delegate = controlDelegate;
            if (delegate != null) {
                final ResolvedTunnel resolved;
                try {
                    resolved = delegate.resolveTunnel(targetName);
                } catch (final TunnelResolutionException e) {
                    if (e.isTunnelDeleted()) {
                        Log.w(TAG, "Paused tunnel \"" + targetName + "\" was deleted; clearing paused state");
                        clearPausedStateLocked();
                        stopTrafficPolling();
                        stopForegroundNotificationAndService();
                    } else {
                        // Transient config read error must not lose the pause.
                        Log.e(TAG, "Failed to read paused tunnel config; keeping paused state", e);
                        pausedTunnelName = targetName;
                        setPersistedPausedTunnelName(context, pausedTunnelName);
                        showPausedFailureNotificationLocked(targetName);
                    }
                    return;
                } catch (final RuntimeException e) {
                    Log.e(TAG, "Failed to resolve paused tunnel; keeping paused state", e);
                    pausedTunnelName = targetName;
                    setPersistedPausedTunnelName(context, pausedTunnelName);
                    showPausedFailureNotificationLocked(targetName);
                    return;
                }
                if (resolved == null) {
                    // Tunnel was deleted while paused
                    Log.w(TAG, "Paused tunnel \"" + targetName + "\" no longer exists; clearing paused notification");
                    clearPausedStateLocked();
                    stopTrafficPolling();
                    stopForegroundNotificationAndService();
                    return;
                }
                targetTunnel = resolved.tunnel;
                if (resolved.config != null)
                    targetConfig = resolved.config;
            }

            if (targetTunnel == null || targetConfig == null) {
                // Not proof of deletion; keep the pause so the user can retry.
                pausedTunnelName = targetName;
                setPersistedPausedTunnelName(context, pausedTunnelName);
                showPausedFailureNotificationLocked(targetName);
                return;
            }

            try {
                setStateInternal(targetTunnel, targetConfig, State.UP, generation, dnsDeadline);
                if (delegate != null)
                    delegate.onTunnelStateChangedFromNotification(targetTunnel, State.UP);
            } catch (final InterruptedException e) {
                // Cancelled by a queued disconnect/delete/stop, which will
                // clear the paused state itself; do not resurrect it here.
                Thread.interrupted();
                Log.i(TAG, "Resume of tunnel " + targetName + " cancelled");
            } catch (final Exception e) {
                Log.e(TAG, "Failed to resume tunnel", e);
                if (delegate != null)
                    delegate.onNotificationActionFailed(targetTunnel.getName(), "resume", e);
                // Keep paused state intact so Resume and Disconnect buttons
                // continue working; the native handle was already cleared.
                pausedTunnel = targetTunnel;
                pausedTunnelName = targetTunnel.getName();
                pausedConfig = targetConfig;
                setPersistedPausedTunnelName(context, pausedTunnelName);
                showPausedFailureNotificationLocked(targetTunnel.getName());
            }
        }
    }

    void disconnectCurrentTunnel(@Nullable final String expectedName) {
        disconnectCurrentTunnel(expectedName, -1L);
    }

    void disconnectCurrentTunnel(@Nullable final String expectedName, final long generation) {
        synchronized (stateLock) {
            final Tunnel tunnel = currentTunnel;
            final Tunnel paused = pausedTunnel;
            final String targetName = tunnel != null ? tunnel.getName()
                    : pausedTunnelName != null ? pausedTunnelName
                    : getPersistedPausedTunnelName(context);
            if (expectedName != null && targetName != null && !expectedName.equals(targetName))
                return;
            // Stale disconnect: an explicit user turn-on after the tap
            // bumped the generation again; do not kill the fresh tunnel.
            // (The tap itself bumped it once, hence generation + 1.)
            if (generation != -1L && targetName != null
                    && generationFor(targetName) != generation + 1)
                return;
            if (targetName != null)
                bumpGeneration(targetName);
            clearPausedStateLocked();
            try {
                final TunnelControlDelegate delegate = controlDelegate;
                if (tunnel != null) {
                    setStateInternal(tunnel, null, State.DOWN, generationFor(tunnel.getName()), 0);
                    if (delegate != null)
                        delegate.onTunnelStateChangedFromNotification(tunnel, State.DOWN);
                } else {
                    stopTrafficPolling();
                    stopForegroundNotificationAndService();
                    if (delegate != null && paused != null)
                        delegate.onTunnelStateChangedFromNotification(paused, State.DOWN);
                }
            } catch (final Exception e) {
                Log.e(TAG, "Failed to disconnect tunnel", e);
                final TunnelControlDelegate delegate = controlDelegate;
                if (delegate != null && targetName != null)
                    delegate.onNotificationActionFailed(targetName, "disconnect", e);
                stopTrafficPolling();
                stopForegroundNotificationAndService();
            }
        }
    }

    // Live traffic notification: download/upload rates with arrows, updated every 2 seconds
    // while screen is on and a tunnel is up, pausing polling completely when screen is off.
    private void startTrafficNotification(final VpnService service, final Tunnel tunnel) {
        // Only the polling thread restarts; the foreground notification
        // stays up and is replaced in place by the first traffic update.
        stopTrafficPolling();
        final long sessionId = trafficSessionId.incrementAndGet();
        final Thread thread = new Thread(() -> {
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
                boolean hasShownNotification = false;
                boolean notificationsWereEnabled = true;
                long lastShownRxRate = -1;
                long lastShownTxRate = -1;
                long lastShownRx = -1;
                long lastShownTx = -1;
                String lastShownFlag = null;
                long pollIntervalMs = TRAFFIC_POLL_INTERVAL_MS;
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
                        // Reset baseline after screen wakes so spike isn't skewed;
                        // also republish, in case notifications were toggled
                        // off/on while the screen was off.
                        hasShownNotification = false;
                        prevRx = -1;
                        prevTx = -1;
                        prevTime = SystemClock.elapsedRealtime();
                        pollIntervalMs = TRAFFIC_POLL_INTERVAL_MS;
                    }

                    final boolean notificationsEnabled = service.areTrafficNotificationsEnabled();
                    if (!notificationsEnabled && notificationsWereEnabled)
                        hasShownNotification = false;
                    notificationsWereEnabled = notificationsEnabled;
                    final TunnelControlDelegate delegate = controlDelegate;
                    final boolean statisticsUiActive = delegate != null && delegate.isStatisticsUiActive();
                    if (!notificationsEnabled && !statisticsUiActive) {
                        // Nobody can see the numbers: do not read statistics
                        // or rebuild a notification that cannot be posted,
                        // and check back rarely (battery).
                        prevRx = -1;
                        prevTx = -1;
                        prevTime = SystemClock.elapsedRealtime();
                        pollIntervalMs = TRAFFIC_POLL_IDLE_INTERVAL_MS;
                    } else {
                        final Statistics stats = getStatisticsFresh(tunnel);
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
                        // Skip rebuilding the notification when nothing it
                        // shows has changed (steady zero traffic included).
                        // A late country-flag result counts as a change, so
                        // the title updates as soon as the flag is known.
                        final String flag = delegate != null
                                ? delegate.tunnelFlag(tunnel.getName()) : null;
                        final boolean unchanged = hasShownNotification
                                && rxRate == lastShownRxRate && txRate == lastShownTxRate
                                && rx == lastShownRx && tx == lastShownTx
                                && java.util.Objects.equals(flag, lastShownFlag);
                        if (notificationsEnabled && !unchanged
                                && service.showTrafficNotification(sessionId, tunnel.getName(), rxRate, txRate, rx, tx)) {
                            hasShownNotification = true;
                            lastShownRxRate = rxRate;
                            lastShownTxRate = txRate;
                            lastShownRx = rx;
                            lastShownTx = tx;
                            lastShownFlag = flag;
                        }
                        // Adaptive polling: fast while traffic moves,
                        // backing off while rates stay at zero. Screen-off
                        // already pauses this thread entirely above.
                        if (rxRate == 0 && txRate == 0)
                            pollIntervalMs = Math.min(pollIntervalMs * 2, TRAFFIC_POLL_MAX_INTERVAL_MS);
                        else
                            pollIntervalMs = TRAFFIC_POLL_INTERVAL_MS;
                    }

                    try {
                        Thread.sleep(pollIntervalMs);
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
                if (trafficThread == Thread.currentThread())
                    trafficThread = null;
            }
        }, "TrafficNotification");
        trafficThread = thread;
        thread.start();
    }

    /** Stops the traffic polling thread only; the notification is untouched. */
    private void stopTrafficPolling() {
        trafficSessionId.incrementAndGet();
        final Thread thread = trafficThread;
        if (thread != null) {
            thread.interrupt();
            if (trafficThread == thread)
                trafficThread = null;
        }
        synchronized (screenLock) {
            screenLock.notifyAll();
        }
    }

    /** Drops foreground state and removes the traffic/paused notification. */
    private void removeForegroundNotification() {
        synchronized (notificationLock) {
            try {
                if (vpnService.isDone())
                    vpnService.get(0, TimeUnit.NANOSECONDS).removeForegroundNotification();
                else {
                    final NotificationManager manager = context.getSystemService(NotificationManager.class);
                    if (manager != null)
                        manager.cancel(VpnService.TRAFFIC_NOTIFICATION_ID);
                }
            } catch (final Exception ignored) { }
        }
    }

    /** Full disconnect: leave foreground, remove the notification, stop. */
    private void stopForegroundNotificationAndService() {
        removeForegroundNotification();
        stopServiceIfRunning();
    }

    /**
     * The VpnService is going away (killed/revoked/stopped): a paused tunnel
     * can no longer be resumed from its notification, so clear the paused
     * state and tell the UI instead of leaving both stale.
     */
    void onVpnServiceDestroyed() {
        Tunnel stoppedTunnel = null;
        Tunnel stoppedPausedTunnel = null;
        synchronized (stateLock) {
            stopStatusJob();
            stopTrafficPolling();
            removeForegroundNotification();
            final Tunnel tunnel = currentTunnel;
            if (tunnel != null) {
                bumpGeneration(tunnel.getName());
                if (nativeLibraryAvailable && currentTunnelHandle != -1)
                    awgTurnOff(currentTunnelHandle);
                currentTunnel = null;
                currentTunnelHandle = -1;
                currentConfig = null;
                connectedTunnel = null;
                clearStatisticsCache();
                stoppedTunnel = tunnel;
            }
            final String pausedName = pausedTunnelName != null
                    ? pausedTunnelName : getPersistedPausedTunnelName(context);
            if (pausedName != null) {
                bumpGeneration(pausedName);
                stoppedPausedTunnel = pausedTunnel;
                clearPausedStateLocked();
            }
            keepServiceForPause = false;
        }
        if (stoppedTunnel != null)
            stoppedTunnel.onStateChange(State.DOWN);
        final TunnelControlDelegate delegate = controlDelegate;
        if (delegate != null) {
            if (stoppedTunnel != null)
                delegate.onTunnelStateChangedFromNotification(stoppedTunnel, State.DOWN);
            if (stoppedPausedTunnel != null && stoppedPausedTunnel != stoppedTunnel)
                delegate.onTunnelStateChangedFromNotification(stoppedPausedTunnel, State.DOWN);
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

    /**
     * Resolution failure that distinguishes a really deleted tunnel (config
     * file gone / tunnel no longer in the list) from a transient read error,
     * which must not clear the paused state.
     */
    public static final class TunnelResolutionException extends RuntimeException {
        private final boolean tunnelDeleted;

        public TunnelResolutionException(final boolean tunnelDeleted, @Nullable final Throwable cause) {
            super(cause);
            this.tunnelDeleted = tunnelDeleted;
        }

        public boolean isTunnelDeleted() {
            return tunnelDeleted;
        }
    }

    public interface TunnelControlDelegate {
        @Nullable ResolvedTunnel resolveTunnel(String name);

        void onTunnelStateChangedFromNotification(Tunnel tunnel, State newState);

        /**
         * Run a notification action under the same lock as UI tunnel
         * operations (delete/edit/state changes), so they cannot race.
         */
        default void runNotificationAction(final Runnable action) {
            action.run();
        }

        /** A pause/resume/disconnect from the notification failed. */
        default void onNotificationActionFailed(final String tunnelName, final String action,
                                                final Throwable error) {
        }

        /** Whether statistics are currently visible in the UI. */
        default boolean isStatisticsUiActive() {
            return false;
        }

        /** Flag emoji of the tunnel's exit-IP country (globe if unknown). */
        default String tunnelFlag(final String tunnelName) {
            return "\uD83C\uDF10";
        }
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

        // Foreground state, guarded by foregroundLock. There is only ever
        // one notification (TRAFFIC_NOTIFICATION_ID): connecting, traffic
        // and paused variants replace each other in place.
        private final Object foregroundLock = new Object();
        private boolean foregroundStarted;
        private boolean foregroundStartFailed;
        @Nullable private Notification lastNotification;
        @Nullable private String lastNotificationTunnelName;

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

        boolean areTrafficNotificationsEnabled() {
            final NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled())
                return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                final NotificationChannel channel = manager.getNotificationChannel(TRAFFIC_CHANNEL_ID);
                if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE)
                    return false;
            }
            return true;
        }

        /**
         * Posts the single service notification, promoting the service to
         * foreground with it when needed. {@code forceForeground} re-calls
         * startForeground even if already foreground, which the system
         * requires after every startForegroundService. Routine traffic
         * updates of an already-foreground service go through notify().
         * A startForeground failure is logged and reported to the app log
         * through the delegate, never silently swallowed; the notification
         * is still posted normally so its buttons keep working.
         */
        private boolean postNotification(final Notification notification,
                                         final boolean forceForeground,
                                         @Nullable final String tunnelName) {
            synchronized (foregroundLock) {
                lastNotification = notification;
                lastNotificationTunnelName = tunnelName;
                if (!forceForeground && (foregroundStarted || foregroundStartFailed)) {
                    final NotificationManager manager = getSystemService(NotificationManager.class);
                    if (manager == null)
                        return false;
                    ensureNotificationChannel(manager);
                    manager.notify(TRAFFIC_NOTIFICATION_ID, notification);
                    return true;
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(TRAFFIC_NOTIFICATION_ID, notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    } else {
                        startForeground(TRAFFIC_NOTIFICATION_ID, notification);
                    }
                    foregroundStarted = true;
                    foregroundStartFailed = false;
                    return true;
                } catch (final Exception e) {
                    foregroundStarted = false;
                    foregroundStartFailed = true;
                    Log.e(TAG, "Failed to start foreground service", e);
                    final TunnelControlDelegate delegate = controlDelegate;
                    if (delegate != null) {
                        try {
                            delegate.onNotificationActionFailed(
                                    tunnelName != null ? tunnelName : "", "foreground-service", e);
                        } catch (final RuntimeException delegateError) {
                            Log.e(TAG, "Failed to report foreground service error", delegateError);
                        }
                    }
                    final NotificationManager manager = getSystemService(NotificationManager.class);
                    if (manager == null)
                        return false;
                    ensureNotificationChannel(manager);
                    manager.notify(TRAFFIC_NOTIFICATION_ID, notification);
                    return true;
                }
            }
        }

        /** Leaves foreground state and removes the service notification. */
        void removeForegroundNotification() {
            synchronized (foregroundLock) {
                if (foregroundStarted) {
                    try {
                        stopForeground(STOP_FOREGROUND_REMOVE);
                    } catch (final RuntimeException e) {
                        Log.e(TAG, "Failed to stop foreground service", e);
                    }
                }
                foregroundStarted = false;
                foregroundStartFailed = false;
                lastNotification = null;
                lastNotificationTunnelName = null;
                final NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager != null)
                    manager.cancel(TRAFFIC_NOTIFICATION_ID);
            }
        }

        private Notification.Builder newNotificationBuilder(final String title) {
            final Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, TRAFFIC_CHANNEL_ID)
                    : new Notification.Builder(this);
            builder.setSmallIcon(R.drawable.ic_stat_traffic)
                    .setContentTitle(title)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setVisibility(Notification.VISIBILITY_PUBLIC);
            final Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                builder.setContentIntent(PendingIntent.getActivity(this, 0, launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
            return builder;
        }

        private String tunnelFlag(final String tunnelName) {
            final TunnelControlDelegate flagDelegate = controlDelegate;
            return flagDelegate != null ? flagDelegate.tunnelFlag(tunnelName) : "\uD83C\uDF10";
        }

        private void addPauseAndDisconnectActions(final Notification.Builder builder,
                                                  @Nullable final String tunnelName) {
            if (tunnelName != null) {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, getString(R.string.traffic_pause),
                        actionIntent(ACTION_PAUSE, 1, tunnelName)).build());
            }
            builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.traffic_disconnect),
                    actionIntent(ACTION_DISCONNECT, 2, tunnelName)).build());
        }

        /**
         * Foreground "connecting" notification, posted as soon as a tunnel
         * starts coming up (before DNS) and replaced by the traffic
         * notification. A null name is the generic variant used when the
         * system starts the service before a tunnel is known.
         */
        boolean showConnectingNotification(@Nullable final String tunnelName) {
            final NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null)
                return false;
            ensureNotificationChannel(manager);
            final String title = tunnelName != null
                    ? tunnelFlag(tunnelName) + " " + tunnelName + " \u2022 "
                            + getString(R.string.traffic_connecting)
                    : getString(R.string.traffic_connecting);
            final Notification.Builder builder = newNotificationBuilder(title);
            addPauseAndDisconnectActions(builder, tunnelName);
            return postNotification(builder.build(), true, tunnelName);
        }

        /**
         * Makes sure the service is foreground right now, re-posting the
         * current notification if there is one. Called first thing from
         * onStartCommand so a startForegroundService start is always
         * answered in time, whatever the intent turns out to be.
         */
        void ensureForegroundNotification() {
            final Notification existing;
            final String existingName;
            synchronized (foregroundLock) {
                existing = lastNotification;
                existingName = lastNotificationTunnelName;
            }
            if (existing != null) {
                postNotification(existing, true, existingName);
                return;
            }
            final GoBackend backend = owner != null ? owner : activeInstance;
            if (backend != null && backend.currentTunnel != null) {
                showConnectingNotification(backend.currentTunnel.getName());
                return;
            }
            final String pausedName = backend != null && backend.pausedTunnelName != null
                    ? backend.pausedTunnelName : getPersistedPausedTunnelName(this);
            if (pausedName != null)
                showPausedNotification(pausedName, null, true);
            else
                showConnectingNotification(null);
        }

        boolean showTrafficNotification(final long sessionId, final String tunnelName,
                                        final long rxRate, final long txRate,
                                        final long rxTotal, final long txTotal) {
            final GoBackend backend = owner;
            final Object lock = backend != null ? backend.notificationLock : STATIC_NOTIFY_LOCK;
            synchronized (lock) {
                if (backend == null
                        || sessionId != backend.trafficSessionId.get()
                        || backend.currentTunnel == null
                        || backend.currentTunnelHandle == -1) {
                    return false;
                }
                final NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager == null)
                    return false;
                ensureNotificationChannel(manager);
                // Updates are skipped while notifications are off (the
                // foreground connecting notification and its buttons are
                // already up); polling resumes posting once re-enabled.
                if (!areTrafficNotificationsEnabled())
                    return false;
                final Notification.Builder builder = newNotificationBuilder(
                        tunnelFlag(tunnelName) + " " + tunnelName + " \u2022 "
                                + getString(R.string.traffic_connected));
                builder.setContentText("\u2193 " + formatTrafficRate(rxRate) + " (" + formatTrafficBytes(rxTotal)
                        + ")   \u2191 " + formatTrafficRate(txRate) + " (" + formatTrafficBytes(txTotal) + ")");
                addPauseAndDisconnectActions(builder, tunnelName);
                return postNotification(builder.build(), false, tunnelName);
            }
        }

        static final String ACTION_PAUSE = "org.amnezia.awg.action.PAUSE_TUNNEL";
        static final String ACTION_RESUME = "org.amnezia.awg.action.RESUME_TUNNEL";
        static final String ACTION_DISCONNECT = "org.amnezia.awg.action.DISCONNECT_TUNNEL";
        static final String ACTION_SHOW_PAUSED = "org.amnezia.awg.action.SHOW_PAUSED";
        private static final String EXTRA_TUNNEL_NAME = "tunnel_name";
        private static final String EXTRA_GENERATION = "generation";

        private PendingIntent actionIntent(final String action, final int requestCode,
                                           @Nullable final String tunnelName) {
            final Intent intent = new Intent(this, VpnService.class).setAction(action);
            intent.putExtra(EXTRA_TUNNEL_NAME, tunnelName);
            final GoBackend backend = owner;
            intent.putExtra(EXTRA_GENERATION,
                    backend == null || tunnelName == null ? -1L : backend.generationFor(tunnelName));
            // Foreground-service pending intents so a tap can also start
            // the service from the background; onStartCommand answers with
            // startForeground immediately.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return PendingIntent.getForegroundService(this, requestCode, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
            return PendingIntent.getService(this, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }

        void showPausedNotification(final String tunnelName, @Nullable final String statusText) {
            showPausedNotification(tunnelName, statusText, false);
        }

        void showPausedNotification(final String tunnelName, @Nullable final String statusText,
                                    final boolean forceForeground) {
            final GoBackend backend = owner;
            final Object lock = backend != null ? backend.notificationLock : STATIC_NOTIFY_LOCK;
            synchronized (lock) {
                final NotificationManager manager = getSystemService(NotificationManager.class);
                if (manager == null)
                    return;
                ensureNotificationChannel(manager);
                // Posted (as the foreground notification) even if the user
                // turned notifications off: a paused tunnel must keep the
                // service foreground so it is not killed while paused.
                final Notification.Builder builder = newNotificationBuilder(
                        tunnelFlag(tunnelName) + " " + tunnelName + " \u2022 "
                                + getString(R.string.traffic_paused));
                if (statusText != null && !statusText.isEmpty())
                    builder.setContentText(statusText);
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play, getString(R.string.traffic_resume),
                        actionIntent(ACTION_RESUME, 3, tunnelName)).build());
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.traffic_disconnect),
                        actionIntent(ACTION_DISCONNECT, 2, tunnelName)).build());
                postNotification(builder.build(), forceForeground, tunnelName);
            }
        }

        void cancelTrafficNotification() {
            removeForegroundNotification();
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
        public void onRevoke() {
            final GoBackend backend = owner;
            if (backend != null)
                backend.onVpnServiceDestroyed();
            super.onRevoke();
        }

        @Override
        public void onDestroy() {
            final GoBackend backend = owner;
            if (backend != null)
                backend.onVpnServiceDestroyed();
            else
                setPersistedPausedTunnelName(this, null);
            cancelTrafficNotification();
            // Only clear the future if it still points at this instance;
            // a newer service may already have completed it.
            try {
                if (vpnService.isDone() && vpnService.get(0, TimeUnit.NANOSECONDS) == this)
                    vpnService = vpnService.newIncompleteFuture();
            } catch (final Exception ignored) { }
            super.onDestroy();
        }

        @Override
        public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
            vpnService.complete(this);
            if (owner == null)
                owner = activeInstance;
            final String action = intent == null ? null : intent.getAction();
            if (ACTION_SHOW_PAUSED.equals(action)) {
                final String pausedName = intent.getStringExtra(EXTRA_TUNNEL_NAME);
                if (pausedName != null)
                    showPausedNotification(pausedName, null, true);
                else
                    ensureForegroundNotification();
                return START_STICKY;
            }
            // Answer every other start (tunnel up, notification action,
            // always-on) with startForeground before any slow work, as
            // startForegroundService requires.
            ensureForegroundNotification();
            if (ACTION_PAUSE.equals(action) || ACTION_RESUME.equals(action) || ACTION_DISCONNECT.equals(action)) {
                final String tunnelName = intent.getStringExtra(EXTRA_TUNNEL_NAME);
                final long generation = intent.getLongExtra(EXTRA_GENERATION, -1L);
                if (ACTION_DISCONNECT.equals(action) && tunnelName != null) {
                    // Cancel a pending resume immediately, before it can hold
                    // the operation lock through its DNS retries; a stale
                    // disconnect intent is dropped instead.
                    final GoBackend backend = owner != null ? owner : activeInstance;
                    if (backend != null) {
                        if (generation != -1L) {
                            if (!backend.requestCancelPendingUp(tunnelName, generation))
                                return START_STICKY;
                        } else {
                            backend.requestCancelPendingUp(tunnelName);
                        }
                    }
                }
                ACTION_EXECUTOR.submit(() -> handleNotificationAction(action, tunnelName, generation));
                return START_STICKY;
            }
            if (intent == null || intent.getComponent() == null || !intent.getComponent().getPackageName().equals(getPackageName())) {
                Log.d(TAG, "Service started by Always-on VPN feature");
                if (alwaysOnCallback != null)
                    alwaysOnCallback.alwaysOnTriggered();
            }
            return START_STICKY;
        }

        private void handleNotificationAction(final String action, @Nullable final String tunnelName,
                                              final long generation) {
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
            final GoBackend targetBackend = backend;
            final Runnable task = () -> {
                // A cancel interrupt aimed at the previous action on this
                // pooled thread must not leak into this one.
                Thread.interrupted();
                if (ACTION_PAUSE.equals(action)) {
                    targetBackend.pauseCurrentTunnel(tunnelName, generation);
                } else if (ACTION_RESUME.equals(action)) {
                    targetBackend.resumePausedTunnel(tunnelName, generation);
                } else {
                    targetBackend.disconnectCurrentTunnel(tunnelName, generation);
                }
            };
            final TunnelControlDelegate delegate = controlDelegate;
            if (delegate != null)
                delegate.runNotificationAction(task);
            else
                task.run();
        }

        public void setOwner(final GoBackend owner) {
            this.owner = owner;
        }
    }
}
