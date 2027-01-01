/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.StrictMode
import android.os.StrictMode.ThreadPolicy
import android.os.StrictMode.VmPolicy
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.android.material.color.DynamicColors
import org.amnezia.awg.backend.Backend
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.AwgQuickBackend
import org.amnezia.awg.configStore.FileConfigStore
import org.amnezia.awg.model.TunnelManager
import org.amnezia.awg.util.AppLog
import org.amnezia.awg.util.NetworkState
import org.amnezia.awg.util.NetworkType
import org.amnezia.awg.util.RootShell
import org.amnezia.awg.util.ToolsInstaller
import org.amnezia.awg.util.UserKnobs
import org.amnezia.awg.util.applicationScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.ref.WeakReference
import java.util.Locale

class Application : android.app.Application() {
    private val futureBackend = CompletableDeferred<Backend>()
    private val coroutineScope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private var backend: Backend? = null
    private lateinit var rootShell: RootShell
    private lateinit var preferencesDataStore: DataStore<Preferences>
    private lateinit var toolsInstaller: ToolsInstaller
    private lateinit var tunnelManager: TunnelManager
    private lateinit var networkState: NetworkState

    override fun attachBaseContext(context: Context) {
        super.attachBaseContext(context)
        if (BuildConfig.MIN_SDK_VERSION > Build.VERSION.SDK_INT) {
            @Suppress("UnsafeImplicitIntentLaunch")
            val intent = Intent(Intent.ACTION_MAIN)
            intent.addCategory(Intent.CATEGORY_HOME)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            System.exit(0)
        }
    }

    private suspend fun determineBackend(): Backend {
        var backend: Backend? = null
        if (UserKnobs.enableKernelModule.first() && AwgQuickBackend.hasKernelSupport()) {
            try {
                rootShell.start()
                val awgQuickBackend = AwgQuickBackend(applicationContext, rootShell, toolsInstaller)
                awgQuickBackend.setMultipleTunnels(UserKnobs.multipleTunnels.first())
                backend = awgQuickBackend
                UserKnobs.multipleTunnels.onEach {
                    awgQuickBackend.setMultipleTunnels(it)
                }.launchIn(coroutineScope)
            } catch (ignored: Exception) {
            }
        }
        if (backend == null) {
            backend = GoBackend(applicationContext)
            GoBackend.setAlwaysOnCallback {
                get().applicationScope.launch {
                    get().tunnelManager.restoreState(true)
                    get().tunnelManager.restoreIntendedTunnelsIfNetworkAvailable()
                }
            }
        }
        return backend
    }

    override fun onCreate() {
        Log.i(TAG, USER_AGENT)
        super.onCreate()
        AppLog.init(applicationContext)
        AppLog.info(
            AppLog.Category.SYSTEM,
            getString(R.string.log_event_app_started, BuildConfig.VERSION_NAME)
        )
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                AppLog.error(
                    AppLog.Category.SYSTEM,
                    getString(
                        R.string.log_event_crash,
                        throwable.javaClass.simpleName + ": " + (throwable.message ?: "")
                    )
                )
                AppLog.flushSync()
            } catch (_: Throwable) {
            }
            previousCrashHandler?.uncaughtException(thread, throwable)
        }
        DynamicColors.applyToActivitiesIfAvailable(this)
        rootShell = RootShell(applicationContext)
        toolsInstaller = ToolsInstaller(applicationContext, rootShell)
        preferencesDataStore = PreferenceDataStoreFactory.create { applicationContext.preferencesDataStoreFile("settings") }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runBlocking {
                AppCompatDelegate.setDefaultNightMode(if (UserKnobs.darkTheme.first()) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)
            }
            UserKnobs.darkTheme.onEach {
                val newMode = if (it) {
                    AppCompatDelegate.MODE_NIGHT_YES
                } else {
                    AppCompatDelegate.MODE_NIGHT_NO
                }
                if (AppCompatDelegate.getDefaultNightMode() != newMode) {
                    AppCompatDelegate.setDefaultNightMode(newMode)
                }
            }.launchIn(coroutineScope)
        } else {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
        tunnelManager = TunnelManager(FileConfigStore(applicationContext))
        tunnelManager.onCreate()
        GoBackend.setBackendProvider {
            try {
                runBlocking { futureBackend.await() as? GoBackend }
            } catch (_: Throwable) {
                null
            }
        }

        // Initialize network state monitor for auto-reconnection
        networkState = NetworkState(
            applicationContext,
            onNetworkChange = { oldType, newType ->
                Log.i(TAG, "NetworkState callback: Network changed: $oldType -> $newType")
                onNetworkChange(oldType, newType)
            },
            onInitialNetworkValidated = { type ->
                // Network was already here at startup and only now
                // validated: tunnels restored at startup are already
                // on it (no reconnect), but a tunnel left down waiting
                // for a network may come up now.
                Log.i(TAG, "Initial network validated: $type")
                onNetworkAvailable(reconnectUpTunnels = false)
            }
        )

        coroutineScope.launch(Dispatchers.IO) {
            try {
                backend = determineBackend()
                futureBackend.complete(backend!!)
                try {
                    tunnelManager.getTunnels()
                } catch (_: Throwable) { }
                GoBackend.clearStaleNotificationIfIdle(applicationContext)
                networkState.bindNetworkListener()
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }

        if (BuildConfig.DEBUG) {
            StrictMode.setVmPolicy(VmPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setThreadPolicy(ThreadPolicy.Builder().detectAll().penaltyLog().build())
        }
    }

    override fun onTerminate() {
        networkState.unbindNetworkListener()
        coroutineScope.cancel()
        super.onTerminate()
    }

    private var networkReconnectJob: Job? = null

    /**
     * Called when network changes (e.g., WiFi to Mobile or vice versa).
     * Reconnects active tunnels to ensure VPN connection works on new network.
     */
    private fun onNetworkChange(oldType: NetworkType, newType: NetworkType) {
        Log.i(TAG, "onNetworkChange called: $oldType -> $newType")

        if (newType == NetworkType.NONE) {
            networkReconnectJob?.cancel()
            networkReconnectJob = null
            Log.i(TAG, "Network lost, waiting for new connection...")
            AppLog.warn(AppLog.Category.CONNECTION, getString(R.string.log_event_network_lost))
            return
        }
        AppLog.info(
            AppLog.Category.CONNECTION,
            getString(R.string.log_event_network_changed, oldType.name, newType.name)
        )
        onNetworkAvailable(reconnectUpTunnels = true)
    }

    /**
     * A validated network is available. Up tunnels reconnect onto it
     * (only on a real change, not initial validation), and tunnels
     * that are down only because the network went away — remembered
     * intent, not manually turned off or paused — come back up.
     */
    private fun onNetworkAvailable(reconnectUpTunnels: Boolean) {
        networkReconnectJob?.cancel()
        networkReconnectJob = coroutineScope.launch {
            try {
                kotlinx.coroutines.delay(250)
                if (networkState.getCurrentNetworkType() == NetworkType.NONE) return@launch
                val tunnels = tunnelManager.getTunnels()
                val activeTunnels = if (reconnectUpTunnels) {
                    tunnels.filter {
                        it.state == org.amnezia.awg.backend.Tunnel.State.UP
                    }
                } else {
                    emptyList()
                }
                val intendedNames = tunnelManager.intendedTunnelNames()
                val intendedDownTunnels = tunnels.filter {
                    it.state != org.amnezia.awg.backend.Tunnel.State.UP &&
                        it.name in intendedNames
                }

                if (activeTunnels.isEmpty() && intendedDownTunnels.isEmpty()) {
                    Log.d(TAG, "No active or intended tunnels, skipping reconnection")
                    return@launch
                }

                Log.i(TAG, "Network available: reconnecting ${activeTunnels.size} up tunnel(s), restoring ${intendedDownTunnels.size} intended tunnel(s)")

                for (tunnel in activeTunnels) {
                    try {
                        // Locked down/wait/up in TunnelManager: a Pause
                        // tapped during the reconnect is applied afterwards
                        // instead of being ignored, and an already paused
                        // tunnel is not brought back up.
                        Log.d(TAG, "Reconnecting tunnel after network change: ${tunnel.name}")
                        AppLog.info(
                            AppLog.Category.CONNECTION,
                            getString(R.string.log_event_reconnect_started, tunnel.name)
                        )
                        val reconnected = tunnelManager.reconnectTunnelAfterNetworkChange(tunnel) {
                            networkState.getCurrentNetworkType() != NetworkType.NONE
                        }
                        if (reconnected) {
                            Log.i(TAG, "Successfully reconnected tunnel: ${tunnel.name}")
                            AppLog.info(
                                AppLog.Category.CONNECTION,
                                getString(R.string.log_event_reconnect_success, tunnel.name)
                            )
                        } else {
                            AppLog.warn(
                                AppLog.Category.CONNECTION,
                                getString(R.string.log_event_reconnect_skipped, tunnel.name)
                            )
                            Log.i(TAG, "Skipped reconnecting tunnel (paused, down, or network lost): ${tunnel.name}")
                            if (networkState.getCurrentNetworkType() == NetworkType.NONE) break
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to reconnect tunnel ${tunnel.name}", e)
                        AppLog.error(
                            AppLog.Category.CONNECTION,
                            getString(
                                R.string.log_event_reconnect_failed,
                                tunnel.name,
                                org.amnezia.awg.util.ErrorMessages[e]
                            )
                        )
                    }
                }

                for (tunnel in intendedDownTunnels) {
                    // A reconnect above may have downed a tunnel whose
                    // network then vanished; it is in neither list's
                    // snapshot as down, so it waits for the next return.
                    if (networkState.getCurrentNetworkType() == NetworkType.NONE) break
                    try {
                        Log.d(TAG, "Restoring intended tunnel after network return: ${tunnel.name}")
                        val restored = tunnelManager.restoreIntendedTunnel(tunnel) {
                            networkState.getCurrentNetworkType() != NetworkType.NONE
                        }
                        if (!restored)
                            Log.i(TAG, "Skipped restoring intended tunnel (paused, off, or network lost): ${tunnel.name}")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to restore intended tunnel ${tunnel.name}", e)
                        AppLog.error(
                            AppLog.Category.CONNECTION,
                            getString(
                                R.string.log_event_reconnect_failed,
                                tunnel.name,
                                org.amnezia.awg.util.ErrorMessages[e]
                            )
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error during network change handling", e)
            }
        }
    }

    companion object {
        val USER_AGENT = String.format(Locale.ENGLISH, "AmneziaWG/%s (Android %d; %s; %s; %s %s; %s)", BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, if (Build.SUPPORTED_ABIS.isNotEmpty()) Build.SUPPORTED_ABIS[0] else "unknown ABI", Build.BOARD, Build.MANUFACTURER, Build.MODEL, Build.FINGERPRINT)
        private const val TAG = "AmneziaWG/Application"
        private lateinit var weakSelf: WeakReference<Application>

        fun get(): Application {
            return weakSelf.get()!!
        }

        suspend fun getBackend() = get().futureBackend.await()

        fun getRootShell() = get().rootShell

        fun getPreferencesDataStore() = get().preferencesDataStore

        fun getToolsInstaller() = get().toolsInstaller

        fun getTunnelManager() = get().tunnelManager

        fun getCoroutineScope() = get().coroutineScope

        fun getNetworkState() = get().networkState
    }

    init {
        weakSelf = WeakReference(this)
    }
}
