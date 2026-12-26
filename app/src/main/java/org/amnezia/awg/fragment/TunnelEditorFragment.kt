/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.fragment

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Toast
import androidx.core.os.BundleCompat
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.databinding.TunnelEditorFragmentBinding
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.util.AdminKnobs
import org.amnezia.awg.util.AppLog
import org.amnezia.awg.util.BiometricAuthenticator
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.viewmodel.ConfigProxy
import org.amnezia.awg.config.Config
import kotlinx.coroutines.launch

/**
 * Fragment for editing an AmneziaWG configuration.
 */
class TunnelEditorFragment : BaseFragment(), MenuProvider {
    private var haveShownKeys = false
    private var binding: TunnelEditorFragmentBinding? = null
    private var tunnel: ObservableTunnel? = null
    private var configLoaded = false
    // Decoy packets applied before the existing config finished loading;
    // held here and applied on top of the loaded config instead of being
    // overwritten by it.
    private var pendingDecoyPackets: Array<String>? = null

    private fun applyDecoyPackets(packets: Array<String>) {
        context?.let { ctx ->
            AppLog.info(
                AppLog.Category.EDITOR,
                ctx.getString(
                    R.string.log_event_decoy_applied,
                    packets.count { it.isNotBlank() }
                )
            )
        }
        binding?.config?.`interface`?.apply {
            specialJunkI1 = packets.getOrElse(0) { "" }
            specialJunkI2 = packets.getOrElse(1) { "" }
            specialJunkI3 = packets.getOrElse(2) { "" }
            specialJunkI4 = packets.getOrElse(3) { "" }
            specialJunkI5 = packets.getOrElse(4) { "" }
        }
    }

    private fun onConfigLoaded(config: Config) {
        binding?.config = ConfigProxy(config)
        configLoaded = true
        pendingDecoyPackets?.let {
            pendingDecoyPackets = null
            applyDecoyPackets(it)
        }
    }

    private fun onConfigSaved(savedTunnel: Tunnel, throwable: Throwable?) {
        val ctx = activity ?: Application.get()
        if (throwable == null) {
            val message = ctx.getString(R.string.config_save_success, savedTunnel.name)
            Log.d(TAG, message)
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            onFinished()
        } else {
            val error = ErrorMessages[throwable]
            val message = ctx.getString(R.string.config_save_error, savedTunnel.name, error)
            Log.e(TAG, message, throwable)
            AppLog.error(
                AppLog.Category.EDITOR,
                ctx.getString(R.string.log_event_config_save_failed, savedTunnel.name, error)
            )
            val binding = binding
            if (binding != null)
                Snackbar.make(binding.mainContainer, message, Snackbar.LENGTH_LONG).show()
            else
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menuInflater.inflate(R.menu.config_editor, menu)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        super.onCreateView(inflater, container, savedInstanceState)
        binding = TunnelEditorFragmentBinding.inflate(inflater, container, false)
        binding?.apply {
            executePendingBindings()
            privateKeyTextLayout.setEndIconOnClickListener { config?.`interface`?.generateKeyPair() }
            decoyPacketsButton.setOnClickListener {
                if (childFragmentManager.findFragmentByTag(TAG_DECOY_SHEET) != null)
                    return@setOnClickListener
                // showNow so a fast double tap sees the sheet already added.
                DecoyPacketsSheet.newInstance(tunnel?.name).showNow(childFragmentManager, TAG_DECOY_SHEET)
            }
            childFragmentManager.setFragmentResultListener(DecoyPacketsSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
                val packets = arrayOf(
                    bundle.getString(DecoyPacketsSheet.RESULT_I1) ?: "",
                    bundle.getString(DecoyPacketsSheet.RESULT_I2) ?: "",
                    bundle.getString(DecoyPacketsSheet.RESULT_I3) ?: "",
                    bundle.getString(DecoyPacketsSheet.RESULT_I4) ?: "",
                    bundle.getString(DecoyPacketsSheet.RESULT_I5) ?: ""
                )
                if (configLoaded)
                    applyDecoyPackets(packets)
                else
                    pendingDecoyPackets = packets
            }
            childFragmentManager.setFragmentResultListener(AppListDialogFragment.REQUEST_SELECTION, viewLifecycleOwner) { _, bundle ->
                val currentBinding = binding ?: return@setFragmentResultListener
                val newSelections = requireNotNull(bundle.getStringArray(AppListDialogFragment.KEY_SELECTED_APPS))
                val excluded = bundle.getBoolean(AppListDialogFragment.KEY_IS_EXCLUDED)
                if (excluded) {
                    currentBinding.config?.`interface`?.includedApplications?.clear()
                    currentBinding.config?.`interface`?.excludedApplications?.apply {
                        clear()
                        addAll(newSelections)
                    }
                } else {
                    currentBinding.config?.`interface`?.excludedApplications?.clear()
                    currentBinding.config?.`interface`?.includedApplications?.apply {
                        clear()
                        addAll(newSelections)
                    }
                }
            }
        }
        return binding?.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().addMenuProvider(this, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    override fun onDestroyView() {
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = null
        super.onDestroyView()
    }

    private fun onFinished() {
        // Hide the keyboard; it rarely goes away on its own.
        val activity = activity ?: return
        val focusedView = activity.currentFocus
        if (focusedView != null) {
            val inputManager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            inputManager?.hideSoftInputFromWindow(
                focusedView.windowToken,
                InputMethodManager.HIDE_NOT_ALWAYS
            )
        }
        parentFragmentManager.popBackStackImmediate()

        // If we just made a new one, save it to select the details page.
        if (selectedTunnel != tunnel)
            selectedTunnel = tunnel
    }

    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
        if (menuItem.itemId == R.id.menu_action_save) {
            binding ?: return false
            val newConfig = try {
                binding!!.config!!.resolve()
            } catch (e: Throwable) {
                val error = ErrorMessages[e]
                val tunnelName = if (tunnel == null) binding!!.name else tunnel!!.name
                val message = getString(R.string.config_save_error, tunnelName, error)
                Log.e(TAG, message, e)
                Snackbar.make(binding!!.mainContainer, error, Snackbar.LENGTH_LONG).show()
                return false
            }
            val activity = requireActivity()
            activity.lifecycleScope.launch {
                when {
                    tunnel == null -> {
                        Log.d(TAG, "Attempting to create new tunnel " + binding!!.name)
                        val manager = Application.getTunnelManager()
                        try {
                            onTunnelCreated(manager.create(binding!!.name!!, newConfig), null)
                        } catch (e: Throwable) {
                            onTunnelCreated(null, e)
                        }
                    }

                    tunnel!!.name != binding!!.name -> {
                        Log.d(TAG, "Attempting to rename tunnel to " + binding!!.name)
                        try {
                            tunnel!!.setNameAsync(binding!!.name!!)
                            onTunnelRenamed(tunnel!!, newConfig, null)
                        } catch (e: Throwable) {
                            onTunnelRenamed(tunnel!!, newConfig, e)
                        }
                    }

                    else -> {
                        Log.d(TAG, "Attempting to save config of " + tunnel!!.name)
                        try {
                            tunnel!!.setConfigAsync(newConfig)
                            onConfigSaved(tunnel!!, null)
                        } catch (e: Throwable) {
                            onConfigSaved(tunnel!!, e)
                        }
                    }
                }
            }
            return true
        }
        return false
    }

    @Suppress("UNUSED_PARAMETER")
    fun onRequestSetExcludedIncludedApplications(view: View?) {
        if (binding != null) {
            var isExcluded = true
            var selectedApps = ArrayList(binding!!.config!!.`interface`.excludedApplications)
            if (selectedApps.isEmpty()) {
                selectedApps = ArrayList(binding!!.config!!.`interface`.includedApplications)
                if (selectedApps.isNotEmpty())
                    isExcluded = false
            }
            val fragment = AppListDialogFragment.newInstance(selectedApps, isExcluded)
            fragment.show(childFragmentManager, null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Only save a fully loaded config. Saving the empty placeholder
        // while loading is still in flight would restore an empty editor
        // after rotation and never reload the real config.
        if (binding != null && configLoaded) outState.putParcelable(KEY_LOCAL_CONFIG, binding!!.config)
        outState.putString(KEY_ORIGINAL_NAME, if (tunnel == null) null else tunnel!!.name)
        pendingDecoyPackets?.let { outState.putStringArray(KEY_PENDING_DECOY, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onSelectedTunnelChanged(
        oldTunnel: ObservableTunnel?,
        newTunnel: ObservableTunnel?
    ) {
        if (newTunnel !== tunnel)
            pendingDecoyPackets = null
        tunnel = newTunnel
        if (binding == null) return
        binding!!.config = ConfigProxy()
        if (tunnel != null) {
            configLoaded = false
            binding!!.name = tunnel!!.name
            val loadingTunnel = tunnel!!
            lifecycleScope.launch {
                try {
                    val config = loadingTunnel.getConfigAsync()
                    // Ignore a stale load if the selection moved on meanwhile.
                    if (tunnel === loadingTunnel)
                        onConfigLoaded(config)
                } catch (_: Throwable) {
                }
            }
        } else {
            // A new tunnel edits the fresh proxy directly; nothing to load.
            configLoaded = true
            binding!!.name = ""
            pendingDecoyPackets?.let {
                pendingDecoyPackets = null
                applyDecoyPackets(it)
            }
        }
    }

    private fun onTunnelCreated(newTunnel: ObservableTunnel?, throwable: Throwable?) {
        val ctx = activity ?: Application.get()
        if (throwable == null) {
            tunnel = newTunnel
            val message = ctx.getString(R.string.tunnel_create_success, tunnel!!.name)
            Log.d(TAG, message)
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            onFinished()
        } else {
            val error = ErrorMessages[throwable]
            val message = ctx.getString(R.string.tunnel_create_error, error)
            Log.e(TAG, message, throwable)
            val binding = binding
            if (binding != null)
                Snackbar.make(binding.mainContainer, message, Snackbar.LENGTH_LONG).show()
            else
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun onTunnelRenamed(
        renamedTunnel: ObservableTunnel, newConfig: Config,
        throwable: Throwable?
    ) {
        val ctx = activity ?: Application.get()
        if (throwable == null) {
            val message = ctx.getString(R.string.tunnel_rename_success, renamedTunnel.name)
            Log.d(TAG, message)
            // Now save the rest of configuration changes.
            Log.d(TAG, "Attempting to save config of renamed tunnel " + tunnel!!.name)
            try {
                renamedTunnel.setConfigAsync(newConfig)
                onConfigSaved(renamedTunnel, null)
            } catch (e: Throwable) {
                onConfigSaved(renamedTunnel, e)
            }
        } else {
            val error = ErrorMessages[throwable]
            val message = ctx.getString(R.string.tunnel_rename_error, error)
            Log.e(TAG, message, throwable)
            val binding = binding
            if (binding != null)
                Snackbar.make(binding.mainContainer, message, Snackbar.LENGTH_LONG).show()
            else
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        binding ?: return
        binding!!.fragment = this
        if (savedInstanceState == null) {
            onSelectedTunnelChanged(null, selectedTunnel)
        } else {
            tunnel = selectedTunnel
            pendingDecoyPackets = savedInstanceState.getStringArray(KEY_PENDING_DECOY)
            val config = BundleCompat.getParcelable(savedInstanceState, KEY_LOCAL_CONFIG, ConfigProxy::class.java)
            val originalName = savedInstanceState.getString(KEY_ORIGINAL_NAME)
            if (config == null || (tunnel != null && tunnel!!.name != originalName)) {
                // No loaded config was saved (e.g. rotation during loading):
                // load it now instead of showing an empty editor.
                onSelectedTunnelChanged(null, tunnel)
            } else {
                binding!!.config = config
                configLoaded = true
                pendingDecoyPackets?.let {
                    pendingDecoyPackets = null
                    applyDecoyPackets(it)
                }
            }
        }
        super.onViewStateRestored(savedInstanceState)
    }

    private var showingAuthenticator = false

    fun onKeyClick(view: View) = onKeyFocusChange(view, true)

    fun onKeyFocusChange(view: View, isFocused: Boolean) {
        if (!isFocused || showingAuthenticator) return
        val edit = view as? EditText ?: return
        if (edit.inputType == InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) return
        if (!haveShownKeys && edit.text.isNotEmpty()) {
            if (AdminKnobs.disableConfigExport) return
            showingAuthenticator = true
            BiometricAuthenticator.authenticate(R.string.biometric_prompt_private_key_title, this) {
                showingAuthenticator = false
                when (it) {
                    is BiometricAuthenticator.Result.Success, is BiometricAuthenticator.Result.HardwareUnavailableOrDisabled -> {
                        haveShownKeys = true
                        showPrivateKey(edit)
                    }

                    is BiometricAuthenticator.Result.Failure -> {
                        binding?.mainContainer?.let { container ->
                            Snackbar.make(
                                container,
                                it.message,
                                Snackbar.LENGTH_SHORT
                            ).show()
                        }
                    }

                    is BiometricAuthenticator.Result.Cancelled -> {}
                }
            }
        } else {
            showPrivateKey(edit)
        }
    }

    private fun showPrivateKey(edit: EditText) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        edit.inputType = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    companion object {
        private const val KEY_LOCAL_CONFIG = "local_config"
        private const val KEY_ORIGINAL_NAME = "original_name"
        private const val KEY_PENDING_DECOY = "pending_decoy"
        private const val TAG_DECOY_SHEET = "decoy_packets"
        private const val TAG = "AmneziaWG/TunnelEditorFragment"
    }
}
