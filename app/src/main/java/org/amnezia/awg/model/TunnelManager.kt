/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.model

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.databinding.BaseObservable
import androidx.databinding.Bindable
import org.amnezia.awg.Application.Companion.get
import org.amnezia.awg.Application.Companion.getBackend
import org.amnezia.awg.Application.Companion.getTunnelManager
import org.amnezia.awg.BR
import org.amnezia.awg.QuickTileService
import org.amnezia.awg.R
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Statistics
import org.amnezia.awg.backend.StatusCallback
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.configStore.ConfigStore
import org.amnezia.awg.databinding.ObservableSortedKeyedArrayList
import org.amnezia.awg.util.AppLog
import org.amnezia.awg.util.DecoyPacketGenerator
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.util.QuantityFormatter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Job
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.amnezia.awg.util.UserKnobs
import org.amnezia.awg.util.applicationScope
import org.amnezia.awg.config.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maintains and mediates changes to the set of available AmneziaWG tunnels,
 */
class TunnelManager(private val configStore: ConfigStore) : BaseObservable() {
    private val tunnels = CompletableDeferred<ObservableSortedKeyedArrayList<String, ObservableTunnel>>()
    private val context: Context = get()
    // User-defined list order (drag reorder), persisted by tunnel name.
    // Tunnels not in the list sort after ordered ones, naturally by name.
    private val tunnelOrder: MutableList<String> = loadTunnelOrder()
    private val tunnelOrderComparator = Comparator<String> { a, b ->
        val ia = tunnelOrder.indexOf(a)
        val ib = tunnelOrder.indexOf(b)
        when {
            ia >= 0 && ib >= 0 -> ia.compareTo(ib)
            ia >= 0 -> -1
            ib >= 0 -> 1
            else -> TunnelComparator.compare(a, b)
        }
    }
    private val tunnelMap: ObservableSortedKeyedArrayList<String, ObservableTunnel> = ObservableSortedKeyedArrayList(tunnelOrderComparator)
    private val anyTunnelUp = MutableStateFlow(false)
    private var lastConnectedName: String? = loadLastConnectedName()
    private val countryDetecting: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val countryAttempted: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val operationMutex = Mutex()
    private val foregroundUiCount = AtomicInteger(0)
    private val isUiForeground = MutableStateFlow(false)
    private val tunnelListUiCount = AtomicInteger(0)
    private val isTunnelListVisible = MutableStateFlow(false)
    // Handshake confirmed before the UI marked the tunnel UP (fast connect);
    // applied as soon as the UP transition is processed. Main-thread only.
    private var pendingConnectedStatus = false
    // Last handshake status written to the log, to avoid duplicate lines.
    private var lastLoggedConnected = false
    @Volatile
    private var haveLoaded = false
    // Handshake watcher for the tunnel currently coming up (one at a time).
    private var handshakeJob: Job? = null
    private val decoyTestRunning = AtomicBoolean(false)
    // Per-tunnel handshake watchdog jobs (see runHandshakeWatchdog).
    private val watchdogJobs = mutableMapOf<String, Job>()
    // When each tunnel last came up; the watchdog's grace period for a
    // handshake is measured from here after a (re)start.
    private val lastTunnelUpAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val tunnelIntentLock = Any()

    fun onUiStarted() {
        if (foregroundUiCount.incrementAndGet() > 0)
            isUiForeground.value = true
    }

    fun onUiStopped() {
        val remaining = foregroundUiCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            foregroundUiCount.set(0)
            isUiForeground.value = false
        }
    }

    /**
     * Statistics are polled only while the tunnel list page is visible.
     * TunnelListFragment must call this from onStart() and
     * [onTunnelListStopped] from onStop().
     */
    fun onTunnelListStarted() {
        if (tunnelListUiCount.incrementAndGet() > 0)
            isTunnelListVisible.value = true
    }

    fun onTunnelListStopped() {
        val remaining = tunnelListUiCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            tunnelListUiCount.set(0)
            isTunnelListVisible.value = false
        }
    }

    private fun addToList(name: String, config: Config?, state: Tunnel.State): ObservableTunnel {
        val tunnel = ObservableTunnel(this, name, config, state)
        tunnelMap.add(tunnel)
        applyCachedCountry(tunnel, null)
        tunnel.onLastConnectedChanged(name == lastConnectedName)
        return tunnel
    }

    private fun loadTunnelOrder(): MutableList<String> = try {
        val raw = context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TUNNEL_ORDER, null)
        if (raw == null) mutableListOf()
        else {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }.toMutableList()
        }
    } catch (_: Throwable) {
        mutableListOf()
    }

    private fun persistTunnelOrder() {
        try {
            context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TUNNEL_ORDER, JSONArray(tunnelOrder).toString()).apply()
        } catch (_: Throwable) { }
    }

    private fun loadLastConnectedName(): String? = try {
        context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CONNECTED, null)
    } catch (_: Throwable) {
        null
    }

    /** Drag reorder from the list UI. Main thread only. The new order is
     *  persisted immediately, so it survives process death. */
    fun moveTunnel(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex || fromIndex !in tunnelMap.indices || toIndex !in tunnelMap.indices)
            return
        val names = tunnelMap.map { it.name }.toMutableList()
        val moved = names.removeAt(fromIndex)
        names.add(toIndex, moved)
        tunnelOrder.clear()
        tunnelOrder.addAll(names)
        persistTunnelOrder()
        // Rebuild so the sorted list follows the new comparator order.
        val copy = tunnelMap.toList()
        tunnelMap.clear()
        for (tunnel in copy)
            tunnelMap.add(tunnel)
    }

    private fun markLastConnected(tunnel: ObservableTunnel) {
        if (lastConnectedName == tunnel.name) {
            tunnel.onLastConnectedChanged(true)
            return
        }
        lastConnectedName = tunnel.name
        try {
            context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST_CONNECTED, tunnel.name).apply()
        } catch (_: Throwable) { }
        for (t in tunnelMap)
            t.onLastConnectedChanged(t === tunnel)
    }

    suspend fun getTunnels(): ObservableSortedKeyedArrayList<String, ObservableTunnel> = tunnels.await()

    suspend fun create(name: String, config: Config?): ObservableTunnel = withContext(Dispatchers.Main.immediate) {
        // Wait for the initial load and take the operation lock, so a
        // create racing startup/rename cannot duplicate the tunnel in the
        // list or wedge getTunnels(). NonCancellable: a rotation mid-create
        // must not leave a config file without a list entry.
        getTunnels()
        operationMutex.withLock {
            withContext(NonCancellable) {
                if (Tunnel.isNameInvalid(name))
                    throw IllegalArgumentException(context.getString(R.string.tunnel_error_invalid_name))
                if (tunnelMap.containsKey(name))
                    throw IllegalArgumentException(context.getString(R.string.tunnel_error_already_exists, name))
                if (name !in tunnelOrder) {
                    tunnelOrder.add(name)
                    persistTunnelOrder()
                }
                addToList(name, withContext(Dispatchers.IO) { configStore.create(name, config!!) }, Tunnel.State.DOWN).also {
                    AppLog.info(AppLog.Category.TUNNEL, context.getString(R.string.log_event_tunnel_created, name))
                }
            }
        }
    }

    suspend fun delete(tunnel: ObservableTunnel) = withContext(Dispatchers.Main.immediate) {
        // Cancel a pending resume before waiting for the operation lock, so
        // the delete is not stuck behind its DNS retries and the deleted
        // tunnel cannot come up afterwards. Notification actions take the
        // same operationMutex (see runNotificationAction), so a resume that
        // already finished is stopped below and one still queued resolves
        // to a deleted tunnel afterwards.
        (getBackend() as? GoBackend)?.requestCancelPendingUp(tunnel.name)
        operationMutex.withLock {
            val originalState = tunnel.state
            val wasLastUsed = tunnel == lastUsedTunnel
            // Make sure nothing touches the tunnel.
            if (wasLastUsed)
                lastUsedTunnel = null
            tunnelMap.remove(tunnel)
            try {
                val backend = withContext(Dispatchers.IO) { getBackend() }
                // Fetch the config before stopping: after a restart it may
                // not be loaded yet, and a failed delete must be able to
                // bring the tunnel back up with it.
                val restoreConfig = if (originalState == Tunnel.State.UP)
                    try { tunnel.getConfigAsync() } catch (_: Throwable) { tunnel.config }
                else null
                if (originalState == Tunnel.State.UP)
                    withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                try {
                    withContext(Dispatchers.IO) { configStore.delete(tunnel.name) }
                } catch (e: Throwable) {
                    if (originalState == Tunnel.State.UP && restoreConfig != null)
                        withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.UP, restoreConfig) }
                    throw e
                }
                handshakeJob?.cancel()
                tunnel.onStateChanged(Tunnel.State.DOWN)
                // Only clear paused/backend state once the file is really
                // gone; a failed delete leaves a paused tunnel paused.
                try {
                    withContext(Dispatchers.IO) { backend.onTunnelDeleted(tunnel) }
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to clear backend state for deleted tunnel ${tunnel.name}", e)
                }
                saveState()
                if (tunnelOrder.remove(tunnel.name))
                    persistTunnelOrder()
                if (lastConnectedName == tunnel.name) {
                    lastConnectedName = null
                    try {
                        context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                            .remove(KEY_LAST_CONNECTED).apply()
                    } catch (_: Throwable) { }
                }
                clearTunnelIntent(tunnel.name)
                stopHandshakeWatchdog(tunnel.name)
                lastTunnelUpAt.remove(tunnel.name)
                AppLog.info(
                    AppLog.Category.TUNNEL,
                    context.getString(R.string.log_event_tunnel_deleted, tunnel.name)
                )
            } catch (e: Throwable) {
                AppLog.error(
                    AppLog.Category.TUNNEL,
                    context.getString(
                        R.string.log_event_tunnel_failed,
                        tunnel.name,
                        ErrorMessages[e]
                    )
                )
                // Failure, put the tunnel back.
                tunnelMap.add(tunnel)
                if (wasLastUsed)
                    lastUsedTunnel = tunnel
                throw e
            }
        }
    }

    @get:Bindable
    var lastUsedTunnel: ObservableTunnel? = null
        private set(value) {
            if (value == field) return
            field = value
            notifyPropertyChanged(BR.lastUsedTunnel)
            applicationScope.launch { UserKnobs.setLastUsedTunnel(value?.name) }
        }

    suspend fun getTunnelConfig(tunnel: ObservableTunnel): Config = withContext(Dispatchers.Main.immediate) {
        tunnel.onConfigChanged(withContext(Dispatchers.IO) { configStore.load(tunnel.name) })!!
    }

    fun onCreate() {
        GoBackend.setTunnelControlDelegate(object : GoBackend.TunnelControlDelegate {
            override fun resolveTunnel(name: String): GoBackend.ResolvedTunnel? {
                return try {
                    runBlocking {
                        // Do not await getTunnels() here: completing it can
                        // wait for a restore that needs the operation lock
                        // this notification action already holds. Until the
                        // list is loaded this is a transient failure and the
                        // paused state is kept.
                        if (!haveLoaded)
                            throw GoBackend.TunnelResolutionException(false, null)
                        // Not in the list: really deleted, paused state may go.
                        val tunnel = tunnelMap[name]
                            ?: throw GoBackend.TunnelResolutionException(true, null)
                        val config = try {
                            tunnel.getConfigAsync()
                        } catch (e: FileNotFoundException) {
                            // Config file is gone: really deleted.
                            throw GoBackend.TunnelResolutionException(true, e)
                        }
                        GoBackend.ResolvedTunnel(tunnel, config)
                    }
                } catch (e: GoBackend.TunnelResolutionException) {
                    throw e
                } catch (e: Throwable) {
                    // Any other read failure is transient: the caller must
                    // keep the paused state instead of treating it as deleted.
                    Log.e(TAG, "Failed to resolve tunnel \"$name\"", e)
                    throw GoBackend.TunnelResolutionException(false, e)
                }
            }

            override fun runNotificationAction(action: Runnable) {
                // Same lock as delete/edit/state changes from the UI, so a
                // notification resume/pause/disconnect cannot race them.
                runBlocking {
                    operationMutex.withLock { action.run() }
                }
            }

            override fun isStatisticsUiActive(): Boolean = isTunnelListVisible.value

            override fun tunnelFlag(tunnelName: String): String =
                tunnelMap[tunnelName]?.countryFlag ?: ObservableTunnel.UNKNOWN_FLAG

            override fun onNotificationActionFailed(tunnelName: String, action: String, error: Throwable) {
                AppLog.error(
                    AppLog.Category.NOTIFICATION,
                    context.getString(
                        R.string.log_event_notification_failed,
                        action,
                        tunnelName,
                        ErrorMessages[error]
                    )
                )
            }

            override fun onTunnelStateChangedFromNotification(tunnel: Tunnel, newState: Tunnel.State) {
                // Pause/disconnect/revoke from the notification (or the
                // VpnService going away) is an explicit off: no pending
                // auto-up and no watchdog. Resume is an explicit on.
                if (newState == Tunnel.State.DOWN) {
                    clearTunnelIntent(tunnel.name)
                    stopHandshakeWatchdog(tunnel.name)
                } else if (newState == Tunnel.State.UP) {
                    lastTunnelUpAt[tunnel.name] = System.currentTimeMillis()
                    if (!decoyTestRunning.get()) {
                        rememberTunnelIntent(tunnel.name)
                        tunnelMap[tunnel.name]?.let { startHandshakeWatchdog(it) }
                    }
                }
                val paused = newState == Tunnel.State.DOWN &&
                    (try {
                        (runBlocking { getBackend() } as? GoBackend)?.isTunnelPaused(tunnel.name)
                    } catch (_: Throwable) {
                        null
                    } == true)
                AppLog.info(
                    AppLog.Category.NOTIFICATION,
                    context.getString(
                        when {
                            paused -> R.string.log_event_notification_paused
                            newState == Tunnel.State.UP -> R.string.log_event_notification_up
                            else -> R.string.log_event_notification_down
                        },
                        tunnel.name
                    )
                )
                applicationScope.launch(Dispatchers.Main.immediate) {
                    anyTunnelUp.value = tunnelMap.any { it.state == Tunnel.State.UP } ||
                        newState == Tunnel.State.UP
                    if (newState == Tunnel.State.DOWN)
                        countryAttempted.remove(tunnel.name)
                    if (newState == Tunnel.State.UP && tunnel is ObservableTunnel) {
                        lastUsedTunnel = tunnel
                        if (pendingConnectedStatus) {
                            pendingConnectedStatus = false
                            tunnel.onConnectionStatusChanged(ObservableTunnel.ConnectionStatus.CONNECTED)
                        }
                    } else if (newState == Tunnel.State.DOWN) {
                        pendingConnectedStatus = false
                    }
                    saveState()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        try {
                            TileService.requestListeningState(
                                context,
                                ComponentName(context, QuickTileService::class.java)
                            )
                        } catch (_: Throwable) { }
                    }
                }
            }
        })

        // Poll statistics only while the tunnel list page is visible (and
        // the app UI is in the foreground and the screen is interactive).
        // GoBackend caches the traffic notification's native read, so this
        // does not read the statistics a second time.
        applicationScope.launch {
            val powerManager = context.getSystemService(PowerManager::class.java)
            // No periodic timer at all while no tunnel is up: the flow
            // combination only becomes active once a tunnel turns on.
            combine(isUiForeground, isTunnelListVisible, anyTunnelUp) { foreground, listVisible, anyUp ->
                foreground && listVisible && anyUp
            }.collectLatest { active ->
                if (!active) return@collectLatest
                var intervalMs = STATS_POLL_INTERVAL_MS
                var lastRx = -1L
                var lastTx = -1L
                while (isActive) {
                    try {
                        if (powerManager == null || powerManager.isInteractive) {
                            val activeTunnel = tunnelMap.firstOrNull { it.state == Tunnel.State.UP }
                            if (activeTunnel != null) {
                                val stats = getTunnelStatistics(activeTunnel)
                                // Adaptive: fast while traffic moves,
                                // backing off while totals stay frozen.
                                if (stats.totalRx() == lastRx && stats.totalTx() == lastTx) {
                                    intervalMs = minOf(intervalMs * 2, STATS_POLL_MAX_INTERVAL_MS)
                                } else {
                                    intervalMs = STATS_POLL_INTERVAL_MS
                                    lastRx = stats.totalRx()
                                    lastTx = stats.totalTx()
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, Log.getStackTraceString(e))
                    }
                    delay(intervalMs)
                }
            }
        }

        applicationScope.launch {
            try {
                onTunnelsLoaded(withContext(Dispatchers.IO) { configStore.enumerate() }, withContext(Dispatchers.IO) { getBackend().runningTunnelNames })
                setupStatusCallbacks()
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }
    }

    private fun setupStatusCallbacks() {
        applicationScope.launch {
            try {
                val backend = getBackend()
                val statusCallback = object : StatusCallback {
                    override fun onStatusChanged(connected: Boolean) {
                        applicationScope.launch(Dispatchers.Main) {
                            val activeForLog = tunnelMap.firstOrNull { it.state == Tunnel.State.UP }
                            if (activeForLog != null) {
                                if (connected && !lastLoggedConnected) {
                                    AppLog.info(
                                        AppLog.Category.CONNECTION,
                                        context.getString(
                                            R.string.log_event_tunnel_connected,
                                            activeForLog.name
                                        )
                                    )
                                } else if (!connected && lastLoggedConnected) {
                                    AppLog.warn(
                                        AppLog.Category.CONNECTION,
                                        context.getString(
                                            R.string.log_event_tunnel_connection_lost,
                                            activeForLog.name
                                        )
                                    )
                                }
                            }
                            lastLoggedConnected = connected
                            // Find the currently active tunnel
                            val activeTunnel = tunnelMap.firstOrNull { it.state == Tunnel.State.UP }
                            if (activeTunnel != null && connected) {
                                markLastConnected(activeTunnel)
                                detectCountryOnce(activeTunnel)
                            }
                            if (activeTunnel != null) {
                                val newStatus = if (connected) {
                                    ObservableTunnel.ConnectionStatus.CONNECTED
                                } else {
                                    ObservableTunnel.ConnectionStatus.CONNECTING
                                }
                                activeTunnel.onConnectionStatusChanged(newStatus)
                            } else if (connected) {
                                // Fast connect: handshake confirmed before
                                // the UI processed the UP transition. Keep it
                                // and apply it when UP is processed instead
                                // of dropping the connected status.
                                pendingConnectedStatus = true
                            }
                        }
                    }
                }

                backend.setStatusCallback(statusCallback)
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to setup status callbacks", e)
            }
        }
    }

    private fun onTunnelsLoaded(present: Iterable<String>, running: Collection<String>) {
        AppLog.info(
            AppLog.Category.SYSTEM,
            context.getString(R.string.log_event_tunnels_loaded, present.count())
        )
        for (name in present)
            if (!tunnelMap.containsKey(name))
                addToList(name, null, if (running.contains(name)) Tunnel.State.UP else Tunnel.State.DOWN)
        anyTunnelUp.value = running.isNotEmpty()
        applicationScope.launch {
            try {
                val lastUsedName = UserKnobs.lastUsedTunnel.first()
                if (lastUsedName != null)
                    lastUsedTunnel = tunnelMap[lastUsedName]
                haveLoaded = true
                restoreDecoyTestOriginalIfNeeded()
                restoreState(true)
                // Tunnels already up (survived process death or just
                // restored): watch their handshakes too.
                for (tunnel in tunnelMap.filter { it.state == Tunnel.State.UP }) {
                    lastTunnelUpAt.putIfAbsent(tunnel.name, System.currentTimeMillis())
                    if (!decoyTestRunning.get()) {
                        rememberTunnelIntent(tunnel.name)
                        startHandshakeWatchdog(tunnel)
                    }
                }
                // A tunnel left down only because the network went away
                // (same boot, not manually turned off/paused) comes
                // back if a validated network is already here; if not,
                // the network callback retries when one returns.
                restoreIntendedTunnelsIfNetworkAvailable()
            } finally {
                haveLoaded = true
                tunnels.complete(tunnelMap)
            }
        }
    }

    private fun refreshTunnelStates() {
        applicationScope.launch {
            try {
                // Under the operation lock, so a stale running-list cannot
                // overwrite a state change the user just made.
                operationMutex.withLock {
                    val running = withContext(Dispatchers.IO) { getBackend().runningTunnelNames }
                    for (tunnel in tunnelMap)
                        tunnel.onStateChanged(if (running.contains(tunnel.name)) Tunnel.State.UP else Tunnel.State.DOWN)
                }
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }
    }

    suspend fun restoreState(force: Boolean) {
        if (!haveLoaded || (!force && !UserKnobs.restoreOnBoot.first()))
            return
        val previouslyRunning = UserKnobs.runningTunnels.first()
        if (previouslyRunning.isEmpty()) return
        AppLog.info(AppLog.Category.SYSTEM, context.getString(R.string.log_event_restore))
        withContext(Dispatchers.IO) {
            try {
                tunnelMap.filter { previouslyRunning.contains(it.name) && !((getBackend() as? GoBackend)?.isTunnelPaused(it.name) == true) }.map { async(Dispatchers.IO + SupervisorJob()) { setTunnelState(it, Tunnel.State.UP) } }
                    .awaitAll()
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }
    }

    suspend fun saveState() {
        UserKnobs.setRunningTunnels(tunnelMap.filter { it.state == Tunnel.State.UP }.map { it.name }.toSet())
    }

    suspend fun setTunnelConfig(tunnel: ObservableTunnel, config: Config): Config = withContext(Dispatchers.Main.immediate) {
        operationMutex.withLock {
            val savedConfig = tunnel.onConfigChanged(withContext(Dispatchers.IO) {
                val backend = getBackend()
                if (backend.getState(tunnel) == Tunnel.State.UP) {
                    backend.setState(tunnel, Tunnel.State.UP, config)
                    val saved = configStore.save(tunnel.name, config)
                    backend.onTunnelConfigUpdated(tunnel, saved)
                    saved
                } else {
                    // Down or paused: never call setState(DOWN) here, that
                    // would silently cancel a pause. Save first, then let
                    // the backend adopt the fresh config for the paused
                    // tunnel while its notification stays up.
                    val saved = configStore.save(tunnel.name, config)
                    backend.onTunnelConfigUpdated(tunnel, saved)
                    saved
                }
            })!!
            AppLog.info(
                AppLog.Category.EDITOR,
                context.getString(R.string.log_event_tunnel_config_saved, tunnel.name)
            )
            savedConfig
        }
    }

    suspend fun setTunnelName(tunnel: ObservableTunnel, name: String): String = withContext(Dispatchers.Main.immediate) {
        operationMutex.withLock { withContext(NonCancellable) {
            if (Tunnel.isNameInvalid(name))
                throw IllegalArgumentException(context.getString(R.string.tunnel_error_invalid_name))
            if (tunnelMap.containsKey(name)) {
                throw IllegalArgumentException(context.getString(R.string.tunnel_error_already_exists, name))
            }
            val oldName = tunnel.name
            val originalState = tunnel.state
            val wasLastUsed = tunnel == lastUsedTunnel
            // Make sure nothing touches the tunnel.
            if (wasLastUsed)
                lastUsedTunnel = null
            tunnelMap.remove(tunnel)
            var throwable: Throwable? = null
            var newName: String? = null
            try {
                val backend = withContext(Dispatchers.IO) { getBackend() }
                if (originalState == Tunnel.State.UP)
                    withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                withContext(Dispatchers.IO) { configStore.rename(oldName, name) }
                newName = tunnel.onNameChanged(name)
                withContext(Dispatchers.IO) { backend.onTunnelRenamed(tunnel, oldName) }
                if (originalState == Tunnel.State.UP)
                    withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.UP, tunnel.config) }
            } catch (e: Throwable) {
                throwable = e
                // On failure, we don't know what state the tunnel might be in. Fix that.
                getTunnelState(tunnel)
            }
            // Add the tunnel back to the manager, under whatever name it thinks it has.
            if (throwable == null && newName != null) {
                val idx = tunnelOrder.indexOf(oldName)
                if (idx >= 0) {
                    tunnelOrder[idx] = newName
                    persistTunnelOrder()
                }
                // Pending auto-up and the watchdog follow the new name.
                if (hasTunnelIntent(oldName)) {
                    clearTunnelIntent(oldName)
                    rememberTunnelIntent(newName)
                }
                stopHandshakeWatchdog(oldName)
                lastTunnelUpAt.remove(oldName)?.let { lastTunnelUpAt[newName] = it }
                if (tunnel.state == Tunnel.State.UP && !decoyTestRunning.get())
                    startHandshakeWatchdog(tunnel)
            }
            tunnelMap.add(tunnel)
            if (wasLastUsed)
                lastUsedTunnel = tunnel
            if (throwable != null) {
                AppLog.error(
                    AppLog.Category.TUNNEL,
                    context.getString(
                        R.string.log_event_tunnel_failed,
                        oldName,
                        ErrorMessages[throwable]
                    )
                )
                throw throwable
            }
            AppLog.info(
                AppLog.Category.TUNNEL,
                context.getString(R.string.log_event_tunnel_renamed, oldName, newName)
            )
            newName!!
        } }
    }

    suspend fun setTunnelState(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State = withContext(Dispatchers.Main.immediate) {
        val effectiveState = if (state == Tunnel.State.TOGGLE) {
            if (tunnel.state == Tunnel.State.UP) Tunnel.State.DOWN else Tunnel.State.UP
        } else state
        if (effectiveState == Tunnel.State.DOWN) {
            // Explicit off (UI, tile, remote intent, decoy test): the
            // tunnel must not come back by itself, and its handshake
            // watchdog stops. Cleared before the lock so a queued
            // automatic restart cannot resurrect it afterwards.
            clearTunnelIntent(tunnel.name)
            stopHandshakeWatchdog(tunnel.name)
        }
        // An explicit user on/off invalidates stale queued notification
        // actions (e.g. a disconnect tapped before this turn-on) and must
        // not wait behind a pending resume's DNS retries.
        (getBackend() as? GoBackend)?.requestCancelPendingUp(tunnel.name)
        val result = operationMutex.withLock {
            setTunnelStateLocked(tunnel, state)
        }
        if (result == Tunnel.State.UP && !decoyTestRunning.get()) {
            // Explicit on: remember the intent (so a network-loss
            // downing can undo itself) and watch the handshake. During
            // the decoy auto-test neither happens per candidate; the
            // test restores intent/watchdog when it finishes.
            rememberTunnelIntent(tunnel.name)
            startHandshakeWatchdog(tunnel)
        } else if (effectiveState == Tunnel.State.DOWN && tunnel.state == Tunnel.State.UP
            && !decoyTestRunning.get()
        ) {
            // Turning off failed and the tunnel is still up: keep
            // watching it (the intent stays cleared; the user said off).
            startHandshakeWatchdog(tunnel)
        }
        result
    }

    // Caller must hold operationMutex. NonCancellable: if the caller's
    // scope is cancelled (rotation) while the backend is switching, the
    // backend still finishes, so the UI state and saved running-state
    // must be synced with reality instead of the pre-change state.
    private suspend fun setTunnelStateLocked(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State =
        withContext(NonCancellable) { setTunnelStateLockedInner(tunnel, state) }

    private suspend fun setTunnelStateLockedInner(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State {
        AppLog.info(
            AppLog.Category.CONNECTION,
            context.getString(
                if (state == Tunnel.State.UP) R.string.log_event_tunnel_up_request
                else R.string.log_event_tunnel_down_request,
                tunnel.name
            )
        )
        var newState = tunnel.state
        var throwable: Throwable? = null
        try {
            val config = tunnel.getConfigAsync()
            if (state == Tunnel.State.UP && tunnel.state != Tunnel.State.UP)
                logConnectionDetails(tunnel, config)
            if (state == Tunnel.State.DOWN && tunnel.state == Tunnel.State.UP) {
                handshakeJob?.cancel()
                logFinalTraffic(tunnel)
            }
            newState = withContext(Dispatchers.IO) { getBackend().setState(tunnel, state, config) }
            if (newState == Tunnel.State.UP)
                lastUsedTunnel = tunnel
        } catch (e: Throwable) {
            throwable = e
        }
        tunnel.onStateChanged(newState)
        anyTunnelUp.value = tunnelMap.any { it.state == Tunnel.State.UP }
        if (newState == Tunnel.State.DOWN)
            countryAttempted.remove(tunnel.name)
        if (newState == Tunnel.State.UP && pendingConnectedStatus) {
            pendingConnectedStatus = false
            tunnel.onConnectionStatusChanged(ObservableTunnel.ConnectionStatus.CONNECTED)
        } else if (newState == Tunnel.State.DOWN) {
            pendingConnectedStatus = false
        }
        saveState()
        if (throwable != null) {
            AppLog.error(
                AppLog.Category.CONNECTION,
                context.getString(
                    R.string.log_event_tunnel_failed,
                    tunnel.name,
                    ErrorMessages[throwable]
                )
            )
            throw throwable
        }
        AppLog.info(
            AppLog.Category.CONNECTION,
            context.getString(
                if (newState == Tunnel.State.UP) R.string.log_event_tunnel_up
                else R.string.log_event_tunnel_down,
                tunnel.name
            )
        )
        if (newState == Tunnel.State.DOWN)
            lastLoggedConnected = false
        if (newState == Tunnel.State.UP)
            lastTunnelUpAt[tunnel.name] = System.currentTimeMillis()
        if (newState == Tunnel.State.UP && state == Tunnel.State.UP)
            watchHandshake(tunnel)
        return newState
    }


    private fun networkTypeName(): String {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> context.getString(R.string.log_network_unknown)
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                    context.getString(R.string.log_network_wifi)
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    context.getString(R.string.log_network_cellular)
                else -> context.getString(R.string.log_network_unknown)
            }
        } catch (_: Throwable) {
            context.getString(R.string.log_network_unknown)
        }
    }

    private fun obfuscationSummary(config: Config): String {
        val i = config.getInterface()
        val parts = mutableListOf<String>()
        if (i.junkPacketCount.isPresent) parts += "Jc"
        if (i.junkPacketMinSize.isPresent) parts += "Jmin"
        if (i.junkPacketMaxSize.isPresent) parts += "Jmax"
        if (i.initPacketJunkSize.isPresent) parts += "S1"
        if (i.responsePacketJunkSize.isPresent) parts += "S2"
        if (i.cookieReplyPacketJunkSize.isPresent) parts += "S3"
        if (i.transportPacketJunkSize.isPresent) parts += "S4"
        if (i.initPacketMagicHeader.isPresent) parts += "H1"
        if (i.responsePacketMagicHeader.isPresent) parts += "H2"
        if (i.underloadPacketMagicHeader.isPresent) parts += "H3"
        if (i.transportPacketMagicHeader.isPresent) parts += "H4"
        if (i.specialJunkI1.isPresent) parts += "I1"
        if (i.specialJunkI2.isPresent) parts += "I2"
        if (i.specialJunkI3.isPresent) parts += "I3"
        if (i.specialJunkI4.isPresent) parts += "I4"
        if (i.specialJunkI5.isPresent) parts += "I5"
        return if (parts.isEmpty()) context.getString(R.string.log_detail_none)
        else parts.joinToString(" ")
    }

    /** Endpoint/network/MTU/obfuscation + DNS result, logged before turning on. */
    private suspend fun logConnectionDetails(tunnel: ObservableTunnel, config: Config) {
        val peer = config.peers.firstOrNull()
        val endpoint = peer?.endpoint?.orElse(null)
        AppLog.info(
            AppLog.Category.CONNECTION,
            context.getString(
                R.string.log_detail_endpoint,
                endpoint?.let { "${it.host}:${it.port}" } ?: "—",
                networkTypeName(),
                config.getInterface().mtu.map { it.toString() }.orElse("1280")
            )
        )
        AppLog.info(
            AppLog.Category.CONNECTION,
            context.getString(R.string.log_detail_obfuscation, obfuscationSummary(config))
        )
        if (endpoint == null) return
        val host = endpoint.host
        // Bounded wait: a slow DNS must not hold the operation lock (and
        // every queued pause/disconnect) hostage for a log line. The
        // lookup itself may linger in the background; we stop waiting.
        val lookup = applicationScope.async(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            try {
                val addresses = InetAddress.getAllByName(host)
                val elapsed = System.currentTimeMillis() - started
                val first = addresses.firstOrNull()?.hostAddress ?: host
                if (first == host) {
                    AppLog.info(
                        AppLog.Category.CONNECTION,
                        context.getString(R.string.log_dns_ip, host)
                    )
                } else {
                    AppLog.info(
                        AppLog.Category.CONNECTION,
                        context.getString(R.string.log_dns_ok, host, first, elapsed)
                    )
                }
            } catch (e: Throwable) {
                AppLog.error(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_dns_failed, host,
                        e.message ?: e.javaClass.simpleName
                    )
                )
            }
        }
        withTimeoutOrNull(3000) { lookup.await() }
    }

    private fun handshakeAgeText(stats: Statistics): String {
        val latest = stats.peers().maxOfOrNull {
            stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
        } ?: 0L
        if (latest <= 0L)
            return context.getString(R.string.log_handshake_age_never)
        val ageSec = ((System.currentTimeMillis() - latest) / 1000).coerceAtLeast(0)
        return context.getString(R.string.log_handshake_age, ageSec)
    }

    private suspend fun logFinalTraffic(tunnel: ObservableTunnel) {
        try {
            val stats = withContext(Dispatchers.IO) { getBackend().getStatistics(tunnel) }
            if (stats.totalRx() > 0 || stats.totalTx() > 0) {
                AppLog.info(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_traffic_final, tunnel.name,
                        QuantityFormatter.formatBytes(stats.totalRx()),
                        QuantityFormatter.formatBytes(stats.totalTx()),
                        handshakeAgeText(stats)
                    )
                )
            }
        } catch (_: Throwable) { }
    }

    /**
     * Watches native statistics after turn-on: logs handshake completion
     * time, and warns (at 15/45/90 s, not spamming) when no handshake
     * arrives, with the likely causes.
     */
    private fun watchHandshake(tunnel: ObservableTunnel) {
        handshakeJob?.cancel()
        AppLog.info(
            AppLog.Category.CONNECTION,
            context.getString(R.string.log_handshake_waiting, tunnel.name)
        )
        val startedAt = System.currentTimeMillis()
        handshakeJob = applicationScope.launch {
            val warnAtSec = listOf(15L, 45L, 90L)
            var nextWarn = 0
            var zeroRxWarned = false
            while (isActive) {
                // Fast at first, slower once the wait drags on; the
                // watcher stops for good on success or after the last
                // warning, so nothing keeps polling a stable tunnel.
                val waitedSec = (System.currentTimeMillis() - startedAt) / 1000
                delay(if (waitedSec < 15) 1000 else 3000)
                if (tunnel.state != Tunnel.State.UP) return@launch
                val stats = try {
                    withContext(Dispatchers.IO) { getBackend().getStatistics(tunnel) }
                } catch (_: Throwable) {
                    return@launch
                }
                val elapsedSec = (System.currentTimeMillis() - startedAt) / 1000
                val latest = stats.peers().maxOfOrNull {
                    stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
                } ?: 0L
                if (latest > 0L) {
                    val tookSec = String.format(
                        java.util.Locale.US, "%.1f",
                        (latest - startedAt).coerceAtLeast(0) / 1000.0
                    )
                    AppLog.info(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_handshake_ok, tunnel.name, tookSec,
                            QuantityFormatter.formatBytes(stats.totalRx()),
                            QuantityFormatter.formatBytes(stats.totalTx())
                        )
                    )
                    withContext(Dispatchers.Main.immediate) {
                        markLastConnected(tunnel)
                        detectCountryOnce(tunnel)
                    }
                    return@launch
                }
                if (!zeroRxWarned && elapsedSec >= 30 &&
                    stats.totalTx() > 0 && stats.totalRx() == 0L
                ) {
                    zeroRxWarned = true
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_zero_rx, tunnel.name,
                            QuantityFormatter.formatBytes(stats.totalTx())
                        )
                    )
                }
                if (nextWarn < warnAtSec.size && elapsedSec >= warnAtSec[nextWarn]) {
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_handshake_timeout, tunnel.name, elapsedSec
                        )
                    )
                    nextWarn++
                    if (nextWarn >= warnAtSec.size) return@launch
                }
            }
        }
    }


    // ---- Exit-IP country flag ----
    // Detected once after a successful handshake, then cached per
    // tunnel+server. No periodic checks (battery). Priority:
    // 1) HTTPS country service through the tunnel, 2) a second service,
    // 3) a guess from the config name / endpoint host. Unknown -> globe.

    private fun flagEmoji(countryCode: String): String {
        val cc = countryCode.uppercase()
        if (cc.length != 2 || cc.any { it !in 'A'..'Z' })
            return ObservableTunnel.UNKNOWN_FLAG
        return String(Character.toChars(0x1F1E6 + (cc[0] - 'A'))) +
            String(Character.toChars(0x1F1E6 + (cc[1] - 'A')))
    }

    private fun endpointKey(config: Config?): String? {
        val endpoint = config?.peers?.firstOrNull()?.endpoint?.orElse(null) ?: return null
        return "${endpoint.host}:${endpoint.port}"
    }

    /** Applies the cached flag; when the endpoint is known and differs
     *  from the cached server, the stale flag is dropped to globe. */
    private fun applyCachedCountry(tunnel: ObservableTunnel, config: Config?) {
        try {
            val raw = context.getSharedPreferences(COUNTRY_PREFS, Context.MODE_PRIVATE)
                .getString(tunnel.name, null) ?: return
            val parts = raw.split("|")
            if (parts.size != 2) return
            val currentEndpoint = endpointKey(config)
            if (currentEndpoint != null && currentEndpoint != parts[0]) {
                tunnel.onCountryFlagChanged(ObservableTunnel.UNKNOWN_FLAG)
                return
            }
            tunnel.onCountryFlagChanged(flagEmoji(parts[1]))
        } catch (_: Throwable) { }
    }

    private fun fetchCountryCode(url: String, json: Boolean): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "AmneziaWG")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = if (json) JSONObject(body).optString("country") else body
            code.uppercase().takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
        } catch (_: Throwable) {
            null
        } finally {
            try { connection?.disconnect() } catch (_: Throwable) { }
        }
    }

    private fun guessCountryCode(tunnelName: String, endpointHost: String?): String? {
        val known = setOf(
            "US", "CA", "DE", "NL", "GB", "FR", "SE", "CH", "JP", "SG", "AU",
            "IT", "ES", "PL", "FI", "NO", "DK", "AT", "BE", "IE", "CZ", "RO",
            "BG", "HR", "RS", "UA", "TR", "AE", "IN", "KR", "HK", "TW", "BR",
            "MX", "AR", "CL", "ZA", "EG", "IL", "SA", "QA", "KW", "OM", "PK",
            "BD", "ID", "MY", "TH", "VN", "PH", "NZ", "PT", "GR", "HU", "SK",
            "SI", "LT", "LV", "EE", "IS", "LU", "MT", "CY", "AL", "MK", "ME",
            "BA", "MD", "GE", "AM", "AZ", "KZ", "UZ", "RU", "CN"
        )
        for (token in tunnelName.uppercase().split(Regex("[^A-Z]+"))) {
            if (token in known) return token
        }
        val tld = endpointHost?.substringAfterLast('.', "")?.uppercase()
        if (tld != null && tld in known) return tld
        return null
    }

    /**
     * One-shot country detection after handshake. Never blocks or breaks
     * the connection: failures just leave the globe. The full exit IP is
     * never logged or stored, only the country code.
     */
    private fun detectCountryOnce(tunnel: ObservableTunnel) {
        if (!countryAttempted.add(tunnel.name)) return
        if (!countryDetecting.add(tunnel.name)) return
        applicationScope.launch {
            try {
                val config = try {
                    tunnel.getConfigAsync()
                } catch (_: Throwable) {
                    null
                }
                val endpoint = endpointKey(config)
                // Cached for this exact server: no network at all.
                val cached = try {
                    context.getSharedPreferences(COUNTRY_PREFS, Context.MODE_PRIVATE)
                        .getString(tunnel.name, null)
                } catch (_: Throwable) {
                    null
                }
                if (cached != null && endpoint != null) {
                    val parts = cached.split("|")
                    if (parts.size == 2 && parts[0] == endpoint) {
                        withContext(Dispatchers.Main.immediate) {
                            tunnel.onCountryFlagChanged(flagEmoji(parts[1]))
                        }
                        return@launch
                    }
                }
                val endpointHost = config?.peers?.firstOrNull()?.endpoint?.orElse(null)?.host
                var code: String? = null
                var path = 0
                withContext(Dispatchers.IO) {
                    code = fetchCountryCode("https://ipapi.co/country/", json = false)
                    if (code != null) path = 1
                    if (code == null) {
                        code = fetchCountryCode("https://api.country.is/", json = true)
                        if (code != null) path = 2
                    }
                    if (code == null) {
                        code = guessCountryCode(tunnel.name, endpointHost)
                        if (code != null) path = 3
                    }
                }
                val detected = code
                if (detected == null) {
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(R.string.log_country_unknown, tunnel.name)
                    )
                    return@launch
                }
                if (endpoint != null) {
                    try {
                        context.getSharedPreferences(COUNTRY_PREFS, Context.MODE_PRIVATE)
                            .edit().putString(tunnel.name, "$endpoint|$detected").apply()
                    } catch (_: Throwable) { }
                }
                AppLog.info(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_country_detected, tunnel.name,
                        flagEmoji(detected), detected, path
                    )
                )
                withContext(Dispatchers.Main.immediate) {
                    // Late result still updates list + notification title
                    // (the traffic thread republishes when the flag changes).
                    if (tunnelMap.containsKey(tunnel.name))
                        tunnel.onCountryFlagChanged(flagEmoji(detected))
                }
            } finally {
                countryDetecting.remove(tunnel.name)
            }
        }
    }

    data class DiagnoseStep(val ok: Boolean?, val text: String)

    /** Step-by-step connection diagnosis; honest about untestable steps. */
    suspend fun diagnose(tunnel: ObservableTunnel): List<DiagnoseStep> {
        val steps = mutableListOf<DiagnoseStep>()
        val config = try {
            tunnel.getConfigAsync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            steps += DiagnoseStep(false, context.getString(R.string.diag_config_failed, ErrorMessages[e]))
            return steps
        }
        val endpoint = config.peers.firstOrNull()?.endpoint?.orElse(null)
        if (endpoint == null) {
            steps += DiagnoseStep(false, context.getString(R.string.diag_no_endpoint))
            return steps
        }
        steps += DiagnoseStep(
            true,
            context.getString(R.string.diag_config_ok, "${endpoint.host}:${endpoint.port}")
        )
        var resolved: InetAddress? = null
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            try {
                resolved = InetAddress.getAllByName(endpoint.host).firstOrNull()
                steps += DiagnoseStep(
                    true,
                    context.getString(
                        R.string.diag_dns_ok,
                        resolved?.hostAddress ?: endpoint.host,
                        System.currentTimeMillis() - started
                    )
                )
            } catch (e: Throwable) {
                steps += DiagnoseStep(
                    false,
                    context.getString(
                        R.string.diag_dns_failed,
                        e.message ?: e.javaClass.simpleName
                    )
                )
            }
            val target = resolved
            if (target != null) {
                try {
                    DatagramSocket().use { socket ->
                        socket.soTimeout = 2000
                        val payload = byteArrayOf(0)
                        socket.send(DatagramPacket(payload, payload.size, target, endpoint.port))
                    }
                    steps += DiagnoseStep(
                        null,
                        context.getString(
                            R.string.diag_udp_sent, "${endpoint.host}:${endpoint.port}"
                        )
                    )
                } catch (e: Throwable) {
                    steps += DiagnoseStep(
                        false,
                        context.getString(
                            R.string.diag_udp_failed,
                            e.message ?: e.javaClass.simpleName
                        )
                    )
                }
            }
        }
        if (tunnel.state != Tunnel.State.UP) {
            steps += DiagnoseStep(null, context.getString(R.string.diag_not_testable))
            return steps
        }
        val stats = try {
            withContext(Dispatchers.IO) { getBackend().getStatistics(tunnel) }
        } catch (_: Throwable) {
            null
        }
        if (stats == null) {
            steps += DiagnoseStep(null, context.getString(R.string.diag_not_testable))
            return steps
        }
        val latest = stats.peers().maxOfOrNull {
            stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
        } ?: 0L
        val handshakeAgeSec = if (latest > 0L)
            (System.currentTimeMillis() - latest) / 1000 else Long.MAX_VALUE
        if (latest > 0L && handshakeAgeSec <= 180) {
            steps += DiagnoseStep(
                true,
                context.getString(
                    R.string.diag_handshake_ok, handshakeAgeText(stats),
                    QuantityFormatter.formatBytes(stats.totalRx()),
                    QuantityFormatter.formatBytes(stats.totalTx())
                )
            )
        } else if (latest > 0L) {
            // An old handshake plus cumulative counters do not prove the
            // tunnel is alive now.
            steps += DiagnoseStep(
                false,
                context.getString(R.string.diag_handshake_stale, handshakeAgeText(stats))
            )
        } else {
            steps += DiagnoseStep(false, context.getString(R.string.diag_handshake_none))
        }
        if (stats.totalRx() > 0) {
            steps += DiagnoseStep(
                true,
                context.getString(
                    R.string.diag_traffic_ok,
                    QuantityFormatter.formatBytes(stats.totalRx()),
                    QuantityFormatter.formatBytes(stats.totalTx())
                )
            )
        } else if (stats.totalTx() > 0) {
            steps += DiagnoseStep(
                false,
                context.getString(
                    R.string.diag_traffic_zero_rx,
                    QuantityFormatter.formatBytes(stats.totalTx())
                )
            )
        }
        return steps
    }

    // ---- "Tunnel should be on" intent ----
    // Remembered (SharedPreferences, commit() so process death cannot
    // lose it) whenever a tunnel is turned on, and cleared by every
    // explicit off: manual disconnect, pause, delete, VpnService
    // revoke. If an automatic reconnect/watchdog restart downs the
    // tunnel and the network is gone, the intent is what brings it
    // back when a validated network returns. An intent from before a
    // reboot (BOOT_COUNT changed) or older than a day is discarded:
    // after a reboot only the existing restoreState mechanism may
    // turn tunnels on, never this.

    private fun currentBootCount(): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: Throwable) {
        -1
    }

    private fun loadTunnelIntentsLocked(): JSONObject = try {
        val raw = context.getSharedPreferences(INTENT_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TUNNEL_INTENTS, null)
        if (raw == null) JSONObject() else JSONObject(raw)
    } catch (_: Throwable) {
        JSONObject()
    }

    private fun storeTunnelIntentsLocked(intents: JSONObject) {
        try {
            context.getSharedPreferences(INTENT_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TUNNEL_INTENTS, intents.toString()).commit()
        } catch (_: Throwable) { }
    }

    private fun rememberTunnelIntent(name: String) {
        synchronized(tunnelIntentLock) {
            val intents = loadTunnelIntentsLocked()
            intents.put(
                name,
                JSONObject()
                    .put("t", System.currentTimeMillis())
                    .put("b", currentBootCount())
            )
            storeTunnelIntentsLocked(intents)
        }
    }

    /** Explicit off: forget any pending automatic turn-on. */
    fun clearTunnelIntent(name: String) {
        synchronized(tunnelIntentLock) {
            val intents = loadTunnelIntentsLocked()
            if (intents.has(name)) {
                intents.remove(name)
                storeTunnelIntentsLocked(intents)
            }
        }
    }

    /** Valid intent names, pruning rebooted/expired entries. */
    fun intendedTunnelNames(): Set<String> {
        synchronized(tunnelIntentLock) {
            val intents = loadTunnelIntentsLocked()
            val bootCount = currentBootCount()
            val now = System.currentTimeMillis()
            val valid = mutableSetOf<String>()
            var pruned = false
            val keys = intents.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val entry = intents.optJSONObject(name)
                val savedAt = entry?.optLong("t", 0L) ?: 0L
                val savedBoot = entry?.optInt("b", -1) ?: -1
                val rebooted = bootCount > 0 && savedBoot > 0 && savedBoot != bootCount
                val expired = savedAt <= 0L || now - savedAt > INTENT_MAX_AGE_MS
                if (rebooted || expired) {
                    pruned = true
                } else {
                    valid += name
                }
            }
            if (pruned) {
                val kept = JSONObject()
                for (name in valid)
                    kept.put(name, intents.optJSONObject(name))
                storeTunnelIntentsLocked(kept)
            }
            return valid
        }
    }

    fun hasTunnelIntent(name: String): Boolean = name in intendedTunnelNames()

    private fun hasValidatedUnderlyingNetwork(): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.allNetworks?.any { network ->
            val caps = cm.getNetworkCapabilities(network)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        } == true
    } catch (_: Throwable) {
        false
    }

    /**
     * Brings back a tunnel that is down only because the network went
     * away (intent remembered, not paused, decoy test not running).
     * Returns false when skipped; the intent is kept unless the tunnel
     * turned out to be paused, which is an explicit off.
     */
    suspend fun restoreIntendedTunnel(
        tunnel: ObservableTunnel,
        isNetworkAvailable: () -> Boolean
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        operationMutex.withLock {
            if (decoyTestRunning.get() || tunnel.state == Tunnel.State.UP)
                return@withLock false
            if (!hasTunnelIntent(tunnel.name))
                return@withLock false
            val backend = getBackend()
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name)) {
                clearTunnelIntent(tunnel.name)
                return@withLock false
            }
            if (!isNetworkAvailable())
                return@withLock false
            setTunnelStateLocked(tunnel, Tunnel.State.UP)
            rememberTunnelIntent(tunnel.name)
            startHandshakeWatchdog(tunnel)
            AppLog.info(
                AppLog.Category.CONNECTION,
                context.getString(R.string.log_event_tunnel_intent_restored, tunnel.name)
            )
            true
        }
    }

    /** After process (re)start / always-on re-enable: restore intended
     *  tunnels if a validated network is already present. Without one,
     *  the network callback retries when it returns. */
    suspend fun restoreIntendedTunnelsIfNetworkAvailable() {
        val names = intendedTunnelNames()
        if (names.isEmpty() || decoyTestRunning.get())
            return
        if (!hasValidatedUnderlyingNetwork())
            return
        for (tunnel in tunnelMap.filter { it.name in names && it.state != Tunnel.State.UP }) {
            try {
                restoreIntendedTunnel(tunnel) { hasValidatedUnderlyingNetwork() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to restore intended tunnel ${tunnel.name}", e)
                AppLog.error(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_event_reconnect_failed, tunnel.name, ErrorMessages[e]
                    )
                )
            }
        }
    }

    // ---- Handshake watchdog ----
    // While a tunnel is up, sample backend statistics every
    // WATCHDOG_POLL_MS. If the last handshake is older than
    // WATCHDOG_STALE_SEC and tx grew since the previous sample while
    // rx stayed flat, the tunnel is sending into a void: restart it
    // (down/up under the operation lock), at most
    // WATCHDOG_MAX_RESTARTS times per incident with doubling backoff.
    // A fresh handshake resets the attempt count. No wake lock: the
    // delay simply stretches while the device sleeps, which is fine
    // because a sleeping device is not sending either. The watchdog
    // stops when the tunnel goes down or is paused, is cancelled on
    // manual disconnect, and never touches a tunnel while the decoy
    // auto-test runs.

    private fun startHandshakeWatchdog(tunnel: ObservableTunnel) {
        if (decoyTestRunning.get())
            return
        synchronized(watchdogJobs) {
            if (watchdogJobs[tunnel.name]?.isActive == true)
                return
            val job = applicationScope.launch { runHandshakeWatchdog(tunnel) }
            watchdogJobs[tunnel.name] = job
            job.invokeOnCompletion {
                synchronized(watchdogJobs) {
                    if (watchdogJobs[tunnel.name] === job)
                        watchdogJobs.remove(tunnel.name)
                }
            }
        }
    }

    private fun stopHandshakeWatchdog(name: String) {
        synchronized(watchdogJobs) {
            watchdogJobs.remove(name)?.cancel()
        }
    }

    private suspend fun runHandshakeWatchdog(tunnel: ObservableTunnel) {
        var prevRx = -1L
        var prevTx = -1L
        var attempts = 0
        var gaveUpLogged = false
        var recoveryPending = false
        while (true) {
            delay(WATCHDOG_POLL_MS)
            if (decoyTestRunning.get()) {
                prevRx = -1L
                prevTx = -1L
                continue
            }
            if (tunnel.state != Tunnel.State.UP)
                return
            val backend = try {
                getBackend()
            } catch (_: Throwable) {
                continue
            }
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                return
            val stats = try {
                withContext(Dispatchers.IO) { backend.getStatistics(tunnel) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            if (tunnel.state != Tunnel.State.UP)
                return
            val latestHandshake = stats.peers().maxOfOrNull {
                stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
            } ?: 0L
            val now = System.currentTimeMillis()
            // Grace from the last (re)start: a handshake from before
            // it does not count, and a fresh tunnel gets the full
            // stale window to handshake for the first time.
            val upSince = lastTunnelUpAt[tunnel.name] ?: now
            val handshakeAgeSec =
                ((now - maxOf(latestHandshake, upSince)) / 1000).coerceAtLeast(0)
            val rx = stats.totalRx()
            val tx = stats.totalTx()
            if (handshakeAgeSec <= WATCHDOG_STALE_SEC) {
                if (recoveryPending) {
                    recoveryPending = false
                    AppLog.info(
                        AppLog.Category.CONNECTION,
                        context.getString(R.string.log_event_watchdog_recovered, tunnel.name)
                    )
                }
                attempts = 0
                gaveUpLogged = false
                prevRx = rx
                prevTx = tx
                continue
            }
            val sendingButNotReceiving = prevTx >= 0 && tx > prevTx && rx == prevRx
            prevRx = rx
            prevTx = tx
            if (!sendingButNotReceiving)
                continue
            if (attempts >= WATCHDOG_MAX_RESTARTS) {
                if (!gaveUpLogged) {
                    gaveUpLogged = true
                    recoveryPending = true
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_event_watchdog_gave_up,
                            tunnel.name, WATCHDOG_MAX_RESTARTS
                        )
                    )
                }
                continue
            }
            attempts++
            recoveryPending = true
            AppLog.warn(
                AppLog.Category.CONNECTION,
                context.getString(
                    R.string.log_event_watchdog_restart,
                    tunnel.name, handshakeAgeSec, attempts, WATCHDOG_MAX_RESTARTS
                )
            )
            val restarted = try {
                restartTunnelFromWatchdog(tunnel)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.error(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_event_watchdog_restart_failed,
                        tunnel.name, ErrorMessages[e]
                    )
                )
                false
            }
            if (!restarted) {
                if (tunnel.state == Tunnel.State.UP) {
                    // Still up (e.g. decoy test started): keep
                    // watching with a fresh baseline.
                    prevRx = -1L
                    prevTx = -1L
                    continue
                }
                // Down. If the intent is still remembered (the up
                // half failed, or the network vanished mid-restart),
                // retry once after backoff while a validated network
                // is present; otherwise the intent waits for the
                // network's return and this watchdog is done. A
                // manual off/pause clears the intent, so it is never
                // overridden here.
                if (!hasTunnelIntent(tunnel.name) || decoyTestRunning.get())
                    return
                delay(WATCHDOG_BACKOFF_MS shl (attempts - 1))
                val restored = try {
                    restoreIntendedTunnel(tunnel) { hasValidatedUnderlyingNetwork() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLog.error(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_event_watchdog_restart_failed,
                            tunnel.name, ErrorMessages[e]
                        )
                    )
                    false
                }
                if (!restored)
                    return
                prevRx = -1L
                prevTx = -1L
                continue
            }
            // Counters reset on restart: fresh baseline, and back off
            // (60 s, 120 s, 240 s) before judging it again.
            prevRx = -1L
            prevTx = -1L
            delay(WATCHDOG_BACKOFF_MS shl (attempts - 1))
        }
    }

    private suspend fun restartTunnelFromWatchdog(
        tunnel: ObservableTunnel
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        operationMutex.withLock {
            if (decoyTestRunning.get() || tunnel.state != Tunnel.State.UP)
                return@withLock false
            val backend = getBackend()
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                return@withLock false
            val generation = (backend as? GoBackend)?.getTunnelStateGeneration(tunnel.name)
            rememberTunnelIntent(tunnel.name)
            setTunnelStateLocked(tunnel, Tunnel.State.DOWN)
            delay(500)
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name)) {
                clearTunnelIntent(tunnel.name)
                return@withLock false
            }
            // A stop/delete/disconnect tapped during the wait bumps
            // the generation; do not bring the tunnel back up ahead
            // of it (that action clears the intent itself).
            if (generation != null && backend is GoBackend
                    && backend.getTunnelStateGeneration(tunnel.name) != generation)
                return@withLock false
            if (decoyTestRunning.get())
                return@withLock false
            setTunnelStateLocked(tunnel, Tunnel.State.UP)
            rememberTunnelIntent(tunnel.name)
            true
        }
    }

    /**
     * Automatic reconnect after a network change. The whole down/wait/up
     * sequence holds the operation lock, so a Pause tapped meanwhile is
     * applied right after the reconnect instead of being dropped while the
     * tunnel is momentarily down, and a tunnel already paused is never
     * brought back up. Returns false when the reconnect was skipped.
     */
    suspend fun reconnectTunnelAfterNetworkChange(
        tunnel: ObservableTunnel,
        isNetworkAvailable: () -> Boolean
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        operationMutex.withLock {
            if (decoyTestRunning.get())
                return@withLock false
            val backend = getBackend()
            if (tunnel.state != Tunnel.State.UP)
                return@withLock false
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                return@withLock false
            val generation = (backend as? GoBackend)?.getTunnelStateGeneration(tunnel.name)
            // The tunnel should stay on: remember that before downing
            // it, so if the network vanishes mid-reconnect the intent
            // brings it back when a network returns instead of the
            // tunnel staying off for good.
            rememberTunnelIntent(tunnel.name)
            setTunnelStateLocked(tunnel, Tunnel.State.DOWN)
            delay(500)
            if (!isNetworkAvailable()) {
                AppLog.warn(
                    AppLog.Category.CONNECTION,
                    context.getString(R.string.log_event_tunnel_intent_deferred, tunnel.name)
                )
                return@withLock false
            }
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name)) {
                clearTunnelIntent(tunnel.name)
                return@withLock false
            }
            // A stop/delete/disconnect tapped during the wait bumps the
            // generation; do not bring the tunnel back up ahead of it.
            if (generation != null && backend is GoBackend
                    && backend.getTunnelStateGeneration(tunnel.name) != generation)
                return@withLock false
            // If this up throws, the intent stays remembered and the
            // next network return retries via restoreIntendedTunnel.
            setTunnelStateLocked(tunnel, Tunnel.State.UP)
            rememberTunnelIntent(tunnel.name)
            startHandshakeWatchdog(tunnel)
            true
        }
    }


    data class DecoyAutoTestResult(
        val successLabel: String?,
        val handshakeSeconds: String?,
        val winningPackets: List<String>?,
        val cancelled: Boolean,
        val lines: List<String>
    )

    private data class DecoyCandidate(val label: String, val packets: List<String>)

    /** Original config with only I1-I5 replaced; every other field is kept
     *  byte-for-byte by round-tripping the awg-quick text. */
    private fun configWithDecoyPackets(original: Config, packets: List<String>): Config {
        val kept = original.toAwgQuickString().lines().filterNot { line ->
            val key = line.substringBefore('=').trim()
            key in setOf("I1", "I2", "I3", "I4", "I5")
        }
        val out = StringBuilder()
        var inserted = false
        for (line in kept) {
            out.append(line).append('\n')
            if (!inserted && line.trim().equals("[Interface]", ignoreCase = true)) {
                packets.forEachIndexed { i, packet ->
                    if (packet.isNotBlank())
                        out.append("I${i + 1} = ").append(packet).append('\n')
                }
                inserted = true
            }
        }
        return Config.parse(ByteArrayInputStream(out.toString().toByteArray(Charsets.UTF_8)))
    }

    private fun decoyWinnerKey(tunnel: ObservableTunnel, config: Config): String {
        val endpoint = config.peers.firstOrNull()?.endpoint?.orElse(null)
        val server = endpoint?.let { "${it.host}:${it.port}" } ?: tunnel.name
        return "${tunnel.name}|$server"
    }

    private fun rememberedDecoyWinner(key: String): DecoyCandidate? {
        return try {
            val prefs = context.getSharedPreferences(DECOY_TEST_PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(key, null) ?: return null
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("packets") ?: return null
            val packets = List(5) { arr.optString(it) }
            val label = obj.optString("label").ifEmpty { return null }
            DecoyCandidate(
                context.getString(R.string.decoy_auto_test_remembered, label), packets
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun rememberDecoyWinner(key: String, label: String, packets: List<String>) {
        try {
            val obj = JSONObject()
                .put("label", label)
                .put("packets", JSONArray(packets))
            context.getSharedPreferences(DECOY_TEST_PREFS, Context.MODE_PRIVATE)
                .edit().putString(key, obj.toString()).apply()
        } catch (_: Throwable) { }
    }

    /** Persists the pre-test I1-I5 so a process death mid-test can be
     *  undone on next launch instead of keeping an unproven candidate. */
    private fun persistDecoyTestOriginal(tunnelName: String, packets: List<String>) {
        try {
            val obj = JSONObject().put("tunnel", tunnelName)
                .put("packets", JSONArray(packets))
            context.getSharedPreferences(DECOY_TEST_PREFS, Context.MODE_PRIVATE)
                .edit().putString(DECOY_TEST_PENDING_KEY, obj.toString()).commit()
        } catch (_: Throwable) { }
    }

    private fun clearDecoyTestOriginal() {
        try {
            context.getSharedPreferences(DECOY_TEST_PREFS, Context.MODE_PRIVATE)
                .edit().remove(DECOY_TEST_PENDING_KEY).commit()
        } catch (_: Throwable) { }
    }

    /** Called on load, before restoreState: if the process died during a
     *  decoy auto-test, put the original I1-I5 back first. */
    private suspend fun restoreDecoyTestOriginalIfNeeded() {
        try {
            val raw = context.getSharedPreferences(DECOY_TEST_PREFS, Context.MODE_PRIVATE)
                .getString(DECOY_TEST_PENDING_KEY, null) ?: return
            val obj = JSONObject(raw)
            val tunnel = tunnelMap[obj.optString("tunnel")] ?: run {
                clearDecoyTestOriginal(); return
            }
            val arr = obj.optJSONArray("packets") ?: run {
                clearDecoyTestOriginal(); return
            }
            val packets = List(5) { arr.optString(it) }
            val current = tunnel.getConfigAsync()
            setTunnelConfig(tunnel, configWithDecoyPackets(current, packets))
            clearDecoyTestOriginal()
            AppLog.warn(
                AppLog.Category.CONNECTION,
                context.getString(R.string.log_decoy_test_restored_after_death, tunnel.name)
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to restore decoy test original", e)
        }
    }

    /**
     * Tries decoy packet sets against the real server: remembered winner,
     * current config, no decoy packets, then each generator family. Each
     * set is saved to the tunnel, the tunnel is brought up, and a native
     * handshake within ~10 s counts as success. On success the winning set
     * stays and the tunnel stays up; otherwise (or on cancellation) the
     * original config is restored and the tunnel is turned off. A paused
     * tunnel is never disturbed: the test refuses to start instead.
     */
    suspend fun runDecoyAutoTest(
        tunnel: ObservableTunnel,
        onProgress: (String) -> Unit
    ): DecoyAutoTestResult {
        if (!decoyTestRunning.compareAndSet(false, true)) {
            return DecoyAutoTestResult(
                null, null, null, false,
                listOf(context.getString(R.string.decoy_auto_test_already_running))
            )
        }
        val lines = mutableListOf<String>()
        var originalConfig: Config? = null
        var restored = false
        var otherWasUp: ObservableTunnel? = null
        // The test's own on/off cycling must not erase a pre-existing
        // "should be on" intent; restored in the finally below.
        var intentBeforeTest = false
        var otherIntentBeforeTest = false
        suspend fun restoreOriginal() {
            if (restored) return
            restored = true
            val original = originalConfig ?: return
            try {
                if (tunnel.state == Tunnel.State.UP)
                    setTunnelState(tunnel, Tunnel.State.DOWN)
            } catch (_: Throwable) { }
            try {
                setTunnelConfig(tunnel, original)
            } catch (_: Throwable) { }
            clearDecoyTestOriginal()
            // The tunnel that was up before the test goes back up.
            val other = otherWasUp
            if (other != null && other !== tunnel && tunnelMap.containsKey(other.name)) {
                try { setTunnelState(other, Tunnel.State.UP) } catch (_: Throwable) { }
            }
        }
        try {
            val backend = getBackend()
            val paused = tunnelMap.firstOrNull {
                backend is GoBackend && backend.isTunnelPaused(it.name)
            }
            if (paused != null) {
                return DecoyAutoTestResult(
                    null, null, null, false,
                    listOf(context.getString(R.string.decoy_auto_test_paused, paused.name))
                )
            }
            val original = tunnel.getConfigAsync()
            originalConfig = original
            val iface = original.getInterface()
            val currentPackets = listOf(
                iface.specialJunkI1.orElse(""), iface.specialJunkI2.orElse(""),
                iface.specialJunkI3.orElse(""), iface.specialJunkI4.orElse(""),
                iface.specialJunkI5.orElse("")
            )
            persistDecoyTestOriginal(tunnel.name, currentPackets)
            val winnerKey = decoyWinnerKey(tunnel, original)
            val candidates = mutableListOf<DecoyCandidate>()
            rememberedDecoyWinner(winnerKey)?.let { candidates += it }
            candidates += DecoyCandidate(
                context.getString(R.string.decoy_auto_test_current), currentPackets
            )
            candidates += DecoyCandidate(
                context.getString(R.string.decoy_auto_test_none), List(5) { "" }
            )
            for (family in DecoyPacketGenerator.Family.entries)
                candidates += DecoyCandidate(family.name, DecoyPacketGenerator.generate(family))
            val distinct = candidates.distinctBy { it.packets }

            intentBeforeTest = hasTunnelIntent(tunnel.name)
            // Only one tunnel can be up; turn any other (or this) tunnel off.
            for (other in tunnelMap.filter { it.state == Tunnel.State.UP }) {
                if (other !== tunnel) {
                    otherWasUp = other
                    otherIntentBeforeTest = hasTunnelIntent(other.name)
                }
                setTunnelState(other, Tunnel.State.DOWN)
                if (other !== tunnel) {
                    val line = context.getString(R.string.decoy_auto_test_other_down, other.name)
                    lines += line
                    AppLog.info(AppLog.Category.CONNECTION, line)
                }
            }

            AppLog.info(
                AppLog.Category.CONNECTION,
                context.getString(R.string.log_decoy_test_start, tunnel.name, distinct.size)
            )
            distinct.forEachIndexed { index, candidate ->
                // User interference (delete/pause) stops the test instead
                // of resurrecting or overwriting what the user just did.
                if (!tunnelMap.containsKey(tunnel.name) ||
                    (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                ) {
                    lines += context.getString(R.string.decoy_auto_test_interrupted)
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(R.string.log_decoy_test_interrupted, tunnel.name)
                    )
                    restoreOriginal()
                    return DecoyAutoTestResult(null, null, null, true, lines)
                }
                onProgress(
                    context.getString(
                        R.string.decoy_auto_test_progress,
                        candidate.label, index + 1, distinct.size
                    )
                )
                AppLog.info(
                    AppLog.Category.CONNECTION,
                    context.getString(
                        R.string.log_decoy_test_trying,
                        candidate.label, index + 1, distinct.size
                    )
                )
                try {
                    if (candidate.packets != currentPackets || index > 0)
                        setTunnelConfig(tunnel, configWithDecoyPackets(original, candidate.packets))
                    val startedAt = System.currentTimeMillis()
                    setTunnelState(tunnel, Tunnel.State.UP)
                    var handshakeAt = 0L
                    // The 10 s budget is for the handshake itself, counted
                    // from when the tunnel actually came up, not from
                    // before DNS/activation ate into it.
                    val deadline = System.currentTimeMillis() + DECOY_TEST_TIMEOUT_MS
                    while (System.currentTimeMillis() < deadline) {
                        delay(500)
                        val stats = try {
                            withContext(Dispatchers.IO) { getBackend().getStatistics(tunnel) }
                        } catch (_: Throwable) {
                            null
                        }
                        val latest = stats?.peers()?.maxOfOrNull {
                            stats.peer(it)?.latestHandshakeEpochMillis ?: 0L
                        } ?: 0L
                        if (latest > startedAt) {
                            handshakeAt = latest
                            break
                        }
                    }
                    if (handshakeAt > 0L) {
                        val seconds = String.format(
                            java.util.Locale.US, "%.1f",
                            (handshakeAt - startedAt).coerceAtLeast(0) / 1000.0
                        )
                        lines += context.getString(
                            R.string.decoy_auto_test_line_ok, candidate.label, seconds
                        )
                        AppLog.info(
                            AppLog.Category.CONNECTION,
                            context.getString(R.string.log_decoy_test_ok, candidate.label, seconds)
                        )
                        rememberDecoyWinner(winnerKey, candidate.label, candidate.packets)
                        clearDecoyTestOriginal()
                        restored = true // winning config stays; nothing to restore
                        return DecoyAutoTestResult(
                            candidate.label, seconds, candidate.packets, false, lines
                        )
                    }
                    lines += context.getString(
                        R.string.decoy_auto_test_line_fail, candidate.label
                    )
                    AppLog.warn(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_decoy_test_fail,
                            candidate.label, (DECOY_TEST_TIMEOUT_MS / 1000).toInt()
                        )
                    )
                    setTunnelState(tunnel, Tunnel.State.DOWN)
                    delay(500)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lines += context.getString(
                        R.string.decoy_auto_test_line_error, candidate.label, ErrorMessages[e]
                    )
                    AppLog.error(
                        AppLog.Category.CONNECTION,
                        context.getString(
                            R.string.log_decoy_test_error, candidate.label, ErrorMessages[e]
                        )
                    )
                    try {
                        if (tunnel.state == Tunnel.State.UP)
                            setTunnelState(tunnel, Tunnel.State.DOWN)
                    } catch (_: Throwable) { }
                    delay(500)
                }
            }
            restoreOriginal()
            AppLog.warn(
                AppLog.Category.CONNECTION,
                context.getString(R.string.log_decoy_test_none_connected, tunnel.name)
            )
            return DecoyAutoTestResult(null, null, null, false, lines)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { restoreOriginal() }
            clearDecoyTestOriginal()
            AppLog.warn(
                AppLog.Category.CONNECTION,
                context.getString(R.string.log_decoy_test_cancelled, tunnel.name)
            )
            return DecoyAutoTestResult(null, null, null, true, lines)
        } finally {
            decoyTestRunning.set(false)
            // Candidate on/off cycling skipped intent/watchdog; settle
            // both from the final state, preserving a pre-test intent
            // for a tunnel the test left down.
            if (tunnel.state == Tunnel.State.UP) {
                rememberTunnelIntent(tunnel.name)
                startHandshakeWatchdog(tunnel)
            } else if (intentBeforeTest) {
                rememberTunnelIntent(tunnel.name)
            }
            val other = otherWasUp
            if (other != null && other !== tunnel) {
                if (other.state == Tunnel.State.UP) {
                    rememberTunnelIntent(other.name)
                    startHandshakeWatchdog(other)
                } else if (otherIntentBeforeTest) {
                    rememberTunnelIntent(other.name)
                }
            }
        }
    }

    class IntentReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val pendingResult = goAsync()
            applicationScope.launch {
                try {
                    val manager = getTunnelManager()
                    if (intent == null) return@launch
                    val action = intent.action ?: return@launch
                    if ("org.amnezia.awg.action.REFRESH_TUNNEL_STATES" == action) {
                        manager.refreshTunnelStates()
                        return@launch
                    }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || !UserKnobs.allowRemoteControlIntents.first())
                        return@launch
                    val state: Tunnel.State = when (action) {
                        "org.amnezia.awg.action.SET_TUNNEL_UP" -> Tunnel.State.UP
                        "org.amnezia.awg.action.SET_TUNNEL_DOWN" -> Tunnel.State.DOWN
                        else -> return@launch
                    }
                    val tunnelName = intent.getStringExtra("tunnel") ?: return@launch
                    val tunnels = manager.getTunnels()
                    val tunnel = tunnels[tunnelName] ?: return@launch
                    try {
                        manager.setTunnelState(tunnel, state)
                    } catch (e: Throwable) {
                        Toast.makeText(context, ErrorMessages[e], Toast.LENGTH_LONG).show()
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    suspend fun getTunnelState(tunnel: ObservableTunnel): Tunnel.State = withContext(Dispatchers.Main.immediate) {
        tunnel.onStateChanged(withContext(Dispatchers.IO) { getBackend().getState(tunnel) })
    }

    suspend fun getTunnelStatistics(tunnel: ObservableTunnel): Statistics = withContext(Dispatchers.Main.immediate) {
        tunnel.onStatisticsChanged(withContext(Dispatchers.IO) { getBackend().getStatistics(tunnel) })!!
    }

    companion object {
        private const val TAG = "AmneziaWG/TunnelManager"
        private const val STATS_POLL_INTERVAL_MS = 2000L
        private const val STATS_POLL_MAX_INTERVAL_MS = 10000L
        private const val UI_PREFS = "tunnel_ui"
        private const val KEY_TUNNEL_ORDER = "tunnel_order"
        private const val KEY_LAST_CONNECTED = "last_connected"
        private const val COUNTRY_PREFS = "tunnel_country"
        private const val DECOY_TEST_TIMEOUT_MS = 10000L
        private const val DECOY_TEST_PREFS = "decoy_auto_test"
        private const val DECOY_TEST_PENDING_KEY = "pending_original"
        private const val INTENT_PREFS = "tunnel_intent"
        private const val KEY_TUNNEL_INTENTS = "intents"
        private const val INTENT_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        private const val WATCHDOG_POLL_MS = 45_000L
        private const val WATCHDOG_STALE_SEC = 180L
        private const val WATCHDOG_MAX_RESTARTS = 3
        private const val WATCHDOG_BACKOFF_MS = 60_000L
    }
}
