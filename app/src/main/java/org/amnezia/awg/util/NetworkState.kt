/*
 * Copyright © 2025 AmneziaWG. All Rights conneserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.delay

private const val TAG = "AmneziaWG/NetworkState"
private const val BIND_NETWORK_RETRY_ATTEMPTS = 5

enum class NetworkType {
    NONE, WIFI, CELLULAR, OTHER
}

class NetworkState(
    private val context: Context,
    private val onNetworkChange: (NetworkType, NetworkType) -> Unit,
    // The network that was already there when listening started became
    // validated. That is not a network *change* (tunnels restored at
    // startup are already on it, so no reconnect), but a tunnel that was
    // left down waiting for a network may come up now.
    private val onInitialNetworkValidated: (NetworkType) -> Unit = {}
) {
    @Volatile
    private var currentNetwork: Network? = null
    @Volatile
    private var currentNetworkType: NetworkType = NetworkType.NONE
    @Volatile
    private var validated: Boolean = false
    private var isListenerBound = false
    // First network seen after binding: adopted silently (see above),
    // unless there was no network at all when listening started, in
    // which case its arrival is a genuine NONE -> network return.
    private var hasSeenInitialNetwork: Boolean = false
    private var networkAbsentAtBind: Boolean = false
    private var initialValidationPending: Boolean = false
    // A reconnect is owed once the current network validates: the
    // network changed (or came back) while not yet validated, so the
    // callback could not fire yet. Holds the type before the change.
    private var pendingReconnectFrom: NetworkType? = null

    private val handler: Handler by lazy {
        Handler(Looper.getMainLooper())
    }

    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService<ConnectivityManager>()!!
    }

    private val networkRequest: NetworkRequest by lazy {
        NetworkRequest.Builder()
            .addCapability(NET_CAPABILITY_INTERNET)
            .addTransportType(TRANSPORT_WIFI)
            .addTransportType(TRANSPORT_CELLULAR)
            .build()
    }

    private val networkCallback: NetworkCallback by lazy {
        object : NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "onAvailable: $network")
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val networkType = getNetworkType(networkCapabilities)
                val isValidated = networkCapabilities.hasCapability(NET_CAPABILITY_VALIDATED)
                Log.d(TAG, "onCapabilitiesChanged: network=$network, type=$networkType, validated=$isValidated")
                checkNetworkState(network, networkCapabilities)
            }

            private fun fireNetworkChange(from: NetworkType, to: NetworkType) {
                Log.d(TAG, "Network change callback: $from -> $to")
                handler.post { onNetworkChange(from, to) }
            }

            private fun checkNetworkState(network: Network, networkCapabilities: NetworkCapabilities) {
                val newNetworkType = getNetworkType(networkCapabilities)
                val isValidated = networkCapabilities.hasCapability(NET_CAPABILITY_VALIDATED)

                if (currentNetwork == null) {
                    val prevType = currentNetworkType
                    currentNetwork = network
                    currentNetworkType = newNetworkType
                    validated = isValidated
                    if (!hasSeenInitialNetwork) {
                        hasSeenInitialNetwork = true
                        Log.d(TAG, "Initial network: $newNetworkType, validated: $validated")
                        when {
                            // No network when listening started: this
                            // arrival is a real return, tunnels must
                            // reconnect onto it.
                            networkAbsentAtBind ->
                                if (isValidated) fireNetworkChange(prevType, newNetworkType)
                                else pendingReconnectFrom = prevType
                            isValidated ->
                                handler.post { onInitialNetworkValidated(newNetworkType) }
                            else -> initialValidationPending = true
                        }
                    } else if (isValidated) {
                        fireNetworkChange(prevType, newNetworkType)
                    } else {
                        // Came back but not validated yet: owe the
                        // callback until validation arrives (below),
                        // instead of dropping the reconnect entirely.
                        pendingReconnectFrom = prevType
                    }
                } else if (currentNetwork != network || currentNetworkType != newNetworkType) {
                    // Never abandon a validated network for an
                    // unvalidated challenger (pre-S callbacks report
                    // every matching network, not just the best one).
                    if (validated && !isValidated) {
                        Log.d(TAG, "Ignoring unvalidated network $network while $currentNetwork is validated")
                        return
                    }
                    // Network changed (e.g., WiFi to Cellular or vice versa)
                    val oldNetworkType = currentNetworkType
                    currentNetwork = network
                    currentNetworkType = newNetworkType
                    validated = isValidated
                    Log.d(TAG, "Network changed: $oldNetworkType -> $newNetworkType, validated: $isValidated")
                    if (isValidated) {
                        val from = pendingReconnectFrom ?: oldNetworkType
                        pendingReconnectFrom = null
                        initialValidationPending = false
                        fireNetworkChange(from, newNetworkType)
                    } else if (pendingReconnectFrom == null) {
                        // Not validated yet: owe the callback until
                        // this same network validates (below).
                        pendingReconnectFrom = oldNetworkType
                        initialValidationPending = false
                    }
                } else if (isValidated && !validated) {
                    // Same network became validated.
                    validated = true
                    Log.d(TAG, "Network validated: $newNetworkType")
                    val pendingFrom = pendingReconnectFrom
                    when {
                        pendingFrom != null -> {
                            pendingReconnectFrom = null
                            fireNetworkChange(pendingFrom, newNetworkType)
                        }
                        initialValidationPending -> {
                            initialValidationPending = false
                            handler.post { onInitialNetworkValidated(newNetworkType) }
                        }
                        // Validation merely regained on the same
                        // network with nothing owed: no callback, so
                        // a captive-portal flap cannot churn tunnels.
                    }
                } else if (!isValidated && validated) {
                    // Track the loss so a later regain is observable;
                    // nothing is owed for the same network.
                    validated = false
                    Log.d(TAG, "Network validation lost: $newNetworkType")
                }
            }

            private fun getNetworkType(capabilities: NetworkCapabilities): NetworkType {
                return when {
                    capabilities.hasTransport(TRANSPORT_WIFI) -> NetworkType.WIFI
                    capabilities.hasTransport(TRANSPORT_CELLULAR) -> NetworkType.CELLULAR
                    else -> NetworkType.OTHER
                }
            }

            override fun onLost(network: Network) {
                Log.d(TAG, "onLost: $network, currentNetwork: $currentNetwork")
                if (currentNetwork == network) {
                    val oldType = currentNetworkType
                    currentNetwork = null
                    currentNetworkType = NetworkType.NONE
                    validated = false
                    // Any owed reconnect is superseded: the next
                    // network's arrival fires NONE -> new instead.
                    pendingReconnectFrom = null
                    initialValidationPending = false
                    Log.d(TAG, "Network lost: $oldType -> NONE")
                    handler.post {
                        onNetworkChange(oldType, NetworkType.NONE)
                    }
                }
            }
        }
    }

    suspend fun bindNetworkListener() {
        if (isListenerBound) {
            Log.d(TAG, "Network listener already bound")
            return
        }

        // Check if we have the required permission
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "ACCESS_NETWORK_STATE permission not granted, cannot bind network listener")
            return
        }

        // Was there a usable (Wi-Fi/cellular, internet) network before
        // we started listening? The VPN network itself does not count.
        // If not, the first network to appear is a genuine return and
        // must reconnect tunnels, not be swallowed as "initial".
        networkAbsentAtBind = try {
            connectivityManager.allNetworks.none { network ->
                val caps = connectivityManager.getNetworkCapabilities(network)
                caps != null && caps.hasCapability(NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(TRANSPORT_WIFI) || caps.hasTransport(TRANSPORT_CELLULAR))
            }
        } catch (_: Throwable) {
            false
        }
        Log.i(TAG, "Binding network listener (SDK ${Build.VERSION.SDK_INT}), networkAbsentAtBind=$networkAbsentAtBind")

        var attemptCount = 0
        while (true) {
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        connectivityManager.registerBestMatchingNetworkCallback(networkRequest, networkCallback, handler)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                        connectivityManager.registerNetworkCallback(networkRequest, networkCallback, handler)
                    }
                    else -> {
                        connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
                    }
                }
                isListenerBound = true
                Log.i(TAG, "Network listener bound successfully")
                break
            } catch (e: SecurityException) {
                Log.e(TAG, "Failed to bind network listener: $e")
                // Android 11 bug: https://issuetracker.google.com/issues/175055271
                if (e.message?.startsWith("Package android does not belong to") == true) {
                    if (++attemptCount >= BIND_NETWORK_RETRY_ATTEMPTS) {
                        throw e
                    }
                    delay(1000)
                    continue
                } else {
                    throw e
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind network listener", e)
                throw e
            }
        }
    }

    fun unbindNetworkListener() {
        if (!isListenerBound) {
            Log.d(TAG, "Network listener not bound, nothing to unbind")
            return
        }
        Log.d(TAG, "Unbind network listener")

        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            Log.d(TAG, "Network listener unbound successfully")
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException while unbinding network listener", e)
        } catch (e: IllegalArgumentException) {
            // Callback was not registered, ignore
            Log.w(TAG, "Callback was not registered", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unbind network listener", e)
        }

        isListenerBound = false
        currentNetwork = null
        currentNetworkType = NetworkType.NONE
        validated = false
        // A later rebind starts over: its first network is initial
        // again, not a spurious reconnect.
        hasSeenInitialNetwork = false
        networkAbsentAtBind = false
        initialValidationPending = false
        pendingReconnectFrom = null
    }

    fun getCurrentNetworkType(): NetworkType = currentNetworkType

    fun isConnected(): Boolean = validated && currentNetworkType != NetworkType.NONE
}

