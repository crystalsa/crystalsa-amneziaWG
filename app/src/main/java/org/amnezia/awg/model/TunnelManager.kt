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
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Maintains and mediates changes to the set of available AmneziaWG tunnels,
 */
class TunnelManager(private val configStore: ConfigStore) : BaseObservable() {
    private val tunnels = CompletableDeferred<ObservableSortedKeyedArrayList<String, ObservableTunnel>>()
    private val context: Context = get()
    private val tunnelMap: ObservableSortedKeyedArrayList<String, ObservableTunnel> = ObservableSortedKeyedArrayList(TunnelComparator)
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
        return tunnel
    }

    suspend fun getTunnels(): ObservableSortedKeyedArrayList<String, ObservableTunnel> = tunnels.await()

    suspend fun create(name: String, config: Config?): ObservableTunnel = withContext(Dispatchers.Main.immediate) {
        if (Tunnel.isNameInvalid(name))
            throw IllegalArgumentException(context.getString(R.string.tunnel_error_invalid_name))
        if (tunnelMap.containsKey(name))
            throw IllegalArgumentException(context.getString(R.string.tunnel_error_already_exists, name))
        addToList(name, withContext(Dispatchers.IO) { configStore.create(name, config!!) }, Tunnel.State.DOWN).also {
            AppLog.info(AppLog.Category.TUNNEL, context.getString(R.string.log_event_tunnel_created, name))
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
                if (originalState == Tunnel.State.UP)
                    withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                try {
                    withContext(Dispatchers.IO) { configStore.delete(tunnel.name) }
                } catch (e: Throwable) {
                    if (originalState == Tunnel.State.UP)
                        withContext(Dispatchers.IO) { backend.setState(tunnel, Tunnel.State.UP, tunnel.config) }
                    throw e
                }
                // Only clear paused/backend state once the file is really
                // gone; a failed delete leaves a paused tunnel paused.
                try {
                    withContext(Dispatchers.IO) { backend.onTunnelDeleted(tunnel) }
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to clear backend state for deleted tunnel ${tunnel.name}", e)
                }
                saveState()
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
            combine(isUiForeground, isTunnelListVisible) { foreground, listVisible ->
                foreground && listVisible
            }.collectLatest { active ->
                if (!active) return@collectLatest
                while (isActive) {
                    try {
                        if (powerManager == null || powerManager.isInteractive) {
                            val active = tunnelMap.firstOrNull { it.state == Tunnel.State.UP }
                            if (active != null)
                                getTunnelStatistics(active)
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, Log.getStackTraceString(e))
                    }
                    delay(STATS_POLL_INTERVAL_MS)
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
            addToList(name, null, if (running.contains(name)) Tunnel.State.UP else Tunnel.State.DOWN)
        applicationScope.launch {
            val lastUsedName = UserKnobs.lastUsedTunnel.first()
            if (lastUsedName != null)
                lastUsedTunnel = tunnelMap[lastUsedName]
            haveLoaded = true
            restoreState(true)
            tunnels.complete(tunnelMap)
        }
    }

    private fun refreshTunnelStates() {
        applicationScope.launch {
            try {
                val running = withContext(Dispatchers.IO) { getBackend().runningTunnelNames }
                for (tunnel in tunnelMap)
                    tunnel.onStateChanged(if (running.contains(tunnel.name)) Tunnel.State.UP else Tunnel.State.DOWN)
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
                tunnelMap.filter { previouslyRunning.contains(it.name) }.map { async(Dispatchers.IO + SupervisorJob()) { setTunnelState(it, Tunnel.State.UP) } }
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
        operationMutex.withLock {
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
        }
    }

    suspend fun setTunnelState(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State = withContext(Dispatchers.Main.immediate) {
        if (state == Tunnel.State.DOWN) {
            // Stop must not wait behind a pending resume's DNS retries.
            (getBackend() as? GoBackend)?.requestCancelPendingUp(tunnel.name)
        }
        operationMutex.withLock {
            setTunnelStateLocked(tunnel, state)
        }
    }

    // Caller must hold operationMutex.
    private suspend fun setTunnelStateLocked(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State {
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
        withContext(Dispatchers.IO) {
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
                delay(2000)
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

    data class DiagnoseStep(val ok: Boolean?, val text: String)

    /** Step-by-step connection diagnosis; honest about untestable steps. */
    suspend fun diagnose(tunnel: ObservableTunnel): List<DiagnoseStep> {
        val steps = mutableListOf<DiagnoseStep>()
        val config = try {
            tunnel.getConfigAsync()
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
        if (latest > 0L) {
            steps += DiagnoseStep(
                true,
                context.getString(
                    R.string.diag_handshake_ok, handshakeAgeText(stats),
                    QuantityFormatter.formatBytes(stats.totalRx()),
                    QuantityFormatter.formatBytes(stats.totalTx())
                )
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
            val backend = getBackend()
            if (tunnel.state != Tunnel.State.UP)
                return@withLock false
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                return@withLock false
            val generation = (backend as? GoBackend)?.getTunnelStateGeneration(tunnel.name)
            setTunnelStateLocked(tunnel, Tunnel.State.DOWN)
            delay(500)
            if (!isNetworkAvailable())
                return@withLock false
            if (backend is GoBackend && backend.isTunnelPaused(tunnel.name))
                return@withLock false
            // A stop/delete/disconnect tapped during the wait bumps the
            // generation; do not bring the tunnel back up ahead of it.
            if (generation != null && backend is GoBackend
                    && backend.getTunnelStateGeneration(tunnel.name) != generation)
                return@withLock false
            setTunnelStateLocked(tunnel, Tunnel.State.UP)
            true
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
    }
}
