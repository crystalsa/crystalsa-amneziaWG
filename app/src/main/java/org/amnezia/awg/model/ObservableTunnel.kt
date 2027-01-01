/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.model

import android.util.Log
import androidx.databinding.BaseObservable
import androidx.databinding.Bindable
import org.amnezia.awg.BR
import org.amnezia.awg.backend.Statistics
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.databinding.Keyed
import org.amnezia.awg.util.QuantityFormatter
import org.amnezia.awg.util.applicationScope
import org.amnezia.awg.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Encapsulates the volatile and nonvolatile state of an AmneziaWG tunnel.
 */
class ObservableTunnel internal constructor(
    private val manager: TunnelManager,
    private var name: String,
    config: Config?,
    state: Tunnel.State
) : BaseObservable(), Keyed<String>, Tunnel {
    override val key
        get() = name

    @Bindable
    override fun getName() = name

    suspend fun setNameAsync(name: String): String = withContext(Dispatchers.Main.immediate) {
        if (name != this@ObservableTunnel.name)
            manager.setTunnelName(this@ObservableTunnel, name)
        else
            this@ObservableTunnel.name
    }

    fun onNameChanged(name: String): String {
        this.name = name
        notifyPropertyChanged(BR.name)
        return name
    }


    @get:Bindable
    var state = state
        private set

    // A tunnel that is already UP when first observed (e.g. restored after
    // process restart) is shown as connected; the backend status callback
    // corrects this to CONNECTING if no handshake has completed yet.
    @get:Bindable
    var connectionStatus: ConnectionStatus =
        if (state == Tunnel.State.UP) ConnectionStatus.CONNECTED else ConnectionStatus.DISCONNECTED
        private set

    override fun onStateChange(newState: Tunnel.State) {
        onStateChanged(newState)
    }

    fun onStateChanged(state: Tunnel.State): Tunnel.State {
        if (state != Tunnel.State.UP) {
            onStatisticsChanged(null)
            onConnectionStatusChanged(ConnectionStatus.DISCONNECTED)
        } else if (connectionStatus == ConnectionStatus.DISCONNECTED) {
            // When state changes to UP, set to CONNECTING until handshake confirms
            onConnectionStatusChanged(ConnectionStatus.CONNECTING)
        }
        this.state = state
        notifyPropertyChanged(BR.state)
        return state
    }

    fun onConnectionStatusChanged(status: ConnectionStatus): ConnectionStatus {
        if (status != this.connectionStatus) {
            this.connectionStatus = status
            notifyPropertyChanged(BR.connectionStatus)
            Log.d(TAG, "Connection status changed for $name: $status")
        }
        return status
    }

    enum class ConnectionStatus {
        DISCONNECTED,
        CONNECTING,
        CONNECTED
    }

    suspend fun setStateAsync(state: Tunnel.State): Tunnel.State = withContext(Dispatchers.Main.immediate) {
        if (state != this@ObservableTunnel.state)
            manager.setTunnelState(this@ObservableTunnel, state)
        else {
            // Already down, but an explicit off still cancels a
            // pending automatic turn-on (network-loss intent). The
            // backend is not touched, so a pause stays a pause.
            if (state == Tunnel.State.DOWN)
                manager.clearTunnelIntent(name)
            this@ObservableTunnel.state
        }
    }


    @get:Bindable
    var config = config
        get() {
            if (field == null)
            // Opportunistically fetch this if we don't have a cached one, and rely on data bindings to update it eventually
                applicationScope.launch {
                    try {
                        manager.getTunnelConfig(this@ObservableTunnel)
                    } catch (e: Throwable) {
                        Log.e(TAG, Log.getStackTraceString(e))
                    }
                }
            return field
        }
        private set

    suspend fun getConfigAsync(): Config = withContext(Dispatchers.Main.immediate) {
        config ?: manager.getTunnelConfig(this@ObservableTunnel)
    }

    suspend fun setConfigAsync(config: Config): Config = withContext(Dispatchers.Main.immediate) {
        this@ObservableTunnel.config.let {
            if (config != it)
                manager.setTunnelConfig(this@ObservableTunnel, config)
            else
                it
        }
    }

    fun onConfigChanged(config: Config?): Config? {
        this.config = config
        notifyPropertyChanged(BR.config)
        return config
    }


    @get:Bindable
    var statistics: Statistics? = null
        get() {
            if (field == null || field?.isStale != false)
            // Opportunistically fetch this if we don't have a cached one, and rely on data bindings to update it eventually
                applicationScope.launch {
                    try {
                        manager.getTunnelStatistics(this@ObservableTunnel)
                    } catch (e: Throwable) {
                        Log.e(TAG, Log.getStackTraceString(e))
                    }
                }
            return field
        }
        private set

    suspend fun getStatisticsAsync(): Statistics = withContext(Dispatchers.Main.immediate) {
        statistics.let {
            if (it == null || it.isStale)
                manager.getTunnelStatistics(this@ObservableTunnel)
            else
                it
        }
    }

    @get:Bindable
    var trafficText: String = ""
        private set

    /** Flag emoji of the exit-IP country; globe while unknown. Fixed-width
     *  slot in the list/notification so the layout never jumps. */
    @get:Bindable
    var countryFlag: String = UNKNOWN_FLAG
        private set

    fun onCountryFlagChanged(flag: String) {
        if (flag != countryFlag) {
            countryFlag = flag
            notifyPropertyChanged(BR.countryFlag)
        }
    }

    /** True for the tunnel whose handshake succeeded most recently. */
    @get:Bindable
    var lastConnected: Boolean = false
        private set

    fun onLastConnectedChanged(last: Boolean) {
        if (last != lastConnected) {
            lastConnected = last
            notifyPropertyChanged(BR.lastConnected)
        }
    }

    private var prevRx = -1L
    private var prevTx = -1L
    private var prevStatsTime = 0L

    fun onStatisticsChanged(statistics: Statistics?): Statistics? {
        this.statistics = statistics
        notifyPropertyChanged(BR.statistics)
        if (statistics == null || state != Tunnel.State.UP) {
            prevRx = -1L
            prevTx = -1L
            prevStatsTime = 0L
            if (trafficText.isNotEmpty()) {
                trafficText = ""
                notifyPropertyChanged(BR.trafficText)
            }
        } else {
            val rx = statistics.totalRx()
            val tx = statistics.totalTx()
            val now = android.os.SystemClock.elapsedRealtime()
            val elapsedMs = now - prevStatsTime
            if (prevRx >= 0 && prevTx >= 0 && prevStatsTime != 0L && elapsedMs < MIN_STATS_INTERVAL_MS) {
                // Sample too close to the previous one: a rate computed over
                // such a short window would spike. Keep the old baseline so
                // the next sample covers the accumulated interval.
                return statistics
            }
            // First sample, or first after a long gap (e.g. returning from
            // the background): only reset the baseline, report no rate yet.
            val isBaselineSample = prevRx < 0 || prevTx < 0 || prevStatsTime == 0L ||
                elapsedMs > MAX_STATS_INTERVAL_MS
            val seconds = elapsedMs / 1000.0
            val rxRate = if (isBaselineSample) 0L else maxOf(0L, Math.round((rx - prevRx) / seconds))
            val txRate = if (isBaselineSample) 0L else maxOf(0L, Math.round((tx - prevTx) / seconds))
            prevRx = rx
            prevTx = tx
            prevStatsTime = now
            trafficText = QuantityFormatter.formatTraffic(rxRate, txRate, rx, tx)
            notifyPropertyChanged(BR.trafficText)
        }
        return statistics
    }


    suspend fun deleteAsync() = manager.delete(this)


    companion object {
        private const val TAG = "AmneziaWG/ObservableTunnel"
        private const val MIN_STATS_INTERVAL_MS = 500L
        private const val MAX_STATS_INTERVAL_MS = 10_000L
        const val UNKNOWN_FLAG = "\uD83C\uDF10"
    }
}
