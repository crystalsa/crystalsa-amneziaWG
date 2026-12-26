/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.fragment

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.model.TunnelManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.amnezia.awg.util.DecoyPacketGenerator
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bottom sheet to pick a decoy packet preset family or generate a fresh
 * I1-I5 set, preview it, save it with a custom name, manage saved sets,
 * and apply it to the config being edited.
 */
class DecoyPacketsSheet : BottomSheetDialogFragment() {

    private var family = DecoyPacketGenerator.Family.QUIC
    private var currentSet: List<String> = DecoyPacketGenerator.generate(family)
    // Save-name dialog state, so rotation neither loses the dialog nor the
    // name typed into it.
    private var saveNameDialogShowing = false
    private var saveNameInput: EditText? = null
    private var restoredSaveName: String? = null
    private var autoTestJob: Job? = null
    private var savedSetsDialogShowing = false
    private var vpnPermissionPending = false

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            vpnPermissionPending = false
            if (result.resultCode == Activity.RESULT_OK)
                startAutoTest()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            val savedFamily = savedInstanceState.getString(KEY_STATE_FAMILY)
            if (savedFamily != null) {
                family = runCatching { DecoyPacketGenerator.Family.valueOf(savedFamily) }
                    .getOrDefault(DecoyPacketGenerator.Family.QUIC)
            }
            val savedSet = savedInstanceState.getStringArrayList(KEY_STATE_SET)
            if (!savedSet.isNullOrEmpty()) {
                currentSet = savedSet
            }
            if (savedInstanceState.getBoolean(KEY_STATE_SAVE_DIALOG)) {
                restoredSaveName = savedInstanceState.getString(KEY_STATE_SAVE_NAME) ?: ""
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STATE_FAMILY, family.name)
        outState.putStringArrayList(KEY_STATE_SET, ArrayList(currentSet))
        outState.putBoolean(KEY_STATE_SAVE_DIALOG, saveNameDialogShowing)
        if (saveNameDialogShowing)
            outState.putString(KEY_STATE_SAVE_NAME, saveNameInput?.text?.toString())
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        // A rotation cancels the test job; the recreated sheet must not
        // stay non-cancelable with no test running.
        if (autoTestJob?.isActive != true)
            isCancelable = true
        val view = inflater.inflate(R.layout.decoy_packets_bottom_sheet, container, false)
        val preview = view.findViewById<TextView>(R.id.decoy_preview)
        fun showPreview() {
            preview.text = currentSet.mapIndexed { i, s -> "I${i + 1}  $s" }.joinToString("\n")
        }
        showPreview()

        val chipGroup = view.findViewById<ChipGroup>(R.id.decoy_family_group)
        chipGroup.check(chipIdForFamily(family))
        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val newFamily = when (checkedIds.firstOrNull()) {
                R.id.decoy_family_dns -> DecoyPacketGenerator.Family.DNS
                R.id.decoy_family_stun -> DecoyPacketGenerator.Family.STUN
                R.id.decoy_family_dtls -> DecoyPacketGenerator.Family.DTLS
                R.id.decoy_family_sip -> DecoyPacketGenerator.Family.SIP
                R.id.decoy_family_random -> DecoyPacketGenerator.Family.RANDOM
                else -> DecoyPacketGenerator.Family.QUIC
            }
            if (newFamily != family) {
                family = newFamily
                currentSet = DecoyPacketGenerator.generate(family)
                showPreview()
            }
        }

        view.findViewById<View>(R.id.decoy_regenerate).setOnClickListener {
            currentSet = DecoyPacketGenerator.generate(family)
            showPreview()
        }

        view.findViewById<View>(R.id.decoy_apply).setOnClickListener {
            setFragmentResult(
                REQUEST_KEY,
                bundleOf(
                    RESULT_I1 to currentSet.getOrElse(0) { "" },
                    RESULT_I2 to currentSet.getOrElse(1) { "" },
                    RESULT_I3 to currentSet.getOrElse(2) { "" },
                    RESULT_I4 to currentSet.getOrElse(3) { "" },
                    RESULT_I5 to currentSet.getOrElse(4) { "" }
                )
            )
            dismiss()
        }

        view.findViewById<View>(R.id.decoy_save_set).setOnClickListener {
            promptAndSaveCurrentSet()
        }

        view.findViewById<View>(R.id.decoy_my_sets).setOnClickListener {
            showSavedSets { showPreview() }
        }

        view.findViewById<View>(R.id.decoy_auto_test).setOnClickListener {
            onAutoTestClicked()
        }
        view.findViewById<View>(R.id.decoy_auto_test_cancel).setOnClickListener {
            autoTestJob?.cancel()
        }

        restoredSaveName?.let { name ->
            restoredSaveName = null
            view.post { if (isAdded) promptAndSaveCurrentSet(name) }
        }

        return view
    }


    private fun onAutoTestClicked() {
        if (autoTestJob?.isActive == true || vpnPermissionPending) return
        val tunnelName = arguments?.getString(ARG_TUNNEL_NAME)
        if (tunnelName.isNullOrEmpty()) {
            Toast.makeText(requireContext(), R.string.decoy_auto_test_no_tunnel, Toast.LENGTH_LONG).show()
            return
        }
        // VPN consent must be granted before the test can bring tunnels up.
        val prepareIntent = try {
            GoBackend.VpnService.prepare(requireContext())
        } catch (_: Throwable) {
            null
        }
        if (prepareIntent != null) {
            vpnPermissionPending = true
            vpnPermissionLauncher.launch(prepareIntent)
        }
        else
            startAutoTest()
    }

    private fun startAutoTest() {
        if (autoTestJob?.isActive == true) return
        val tunnelName = arguments?.getString(ARG_TUNNEL_NAME) ?: return
        val root = view ?: return
        val progress = root.findViewById<TextView>(R.id.decoy_auto_test_progress)
        val cancelButton = root.findViewById<View>(R.id.decoy_auto_test_cancel)
        val testButton = root.findViewById<View>(R.id.decoy_auto_test)
        progress.visibility = View.VISIBLE
        cancelButton.visibility = View.VISIBLE
        testButton.isEnabled = false
        // Nothing else may change the set or dismiss the sheet mid-test.
        setControlsEnabled(root, false)
        isCancelable = false
        autoTestJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val manager = Application.getTunnelManager()
                val tunnel = manager.getTunnels()[tunnelName]
                if (tunnel == null) {
                    Toast.makeText(
                        requireContext(), R.string.decoy_auto_test_no_tunnel, Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val result = manager.runDecoyAutoTest(tunnel) { text ->
                    progress.text = text
                }
                showAutoTestResult(result)
            } finally {
                progress.visibility = View.GONE
                cancelButton.visibility = View.GONE
                testButton.isEnabled = true
                setControlsEnabled(root, true)
                isCancelable = true
            }
        }
    }

    private fun setControlsEnabled(root: View, enabled: Boolean) {
        for (id in listOf(
            R.id.decoy_family_group, R.id.decoy_regenerate, R.id.decoy_apply,
            R.id.decoy_save_set, R.id.decoy_my_sets
        )) {
            val control = root.findViewById<View>(id) ?: continue
            control.isEnabled = enabled
            if (control is ViewGroup) {
                for (i in 0 until control.childCount)
                    control.getChildAt(i).isEnabled = enabled
            }
        }
    }

    private fun showAutoTestResult(result: TunnelManager.DecoyAutoTestResult) {
        if (!isAdded) return
        val summary = when {
            result.cancelled -> getString(R.string.decoy_auto_test_cancelled)
            result.successLabel != null -> getString(
                R.string.decoy_auto_test_success,
                result.successLabel, result.handshakeSeconds ?: "?"
            )
            else -> getString(R.string.decoy_auto_test_failed_all)
        }
        val message = (listOf(summary) + result.lines).joinToString("\n")
        // Keep the editor fields in sync with the winning set.
        result.winningPackets?.let { packets ->
            setFragmentResult(
                REQUEST_KEY,
                bundleOf(
                    RESULT_I1 to packets.getOrElse(0) { "" },
                    RESULT_I2 to packets.getOrElse(1) { "" },
                    RESULT_I3 to packets.getOrElse(2) { "" },
                    RESULT_I4 to packets.getOrElse(3) { "" },
                    RESULT_I5 to packets.getOrElse(4) { "" }
                )
            )
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.decoy_auto_test_result_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun chipIdForFamily(f: DecoyPacketGenerator.Family): Int = when (f) {
        DecoyPacketGenerator.Family.QUIC -> R.id.decoy_family_quic
        DecoyPacketGenerator.Family.DNS -> R.id.decoy_family_dns
        DecoyPacketGenerator.Family.STUN -> R.id.decoy_family_stun
        DecoyPacketGenerator.Family.DTLS -> R.id.decoy_family_dtls
        DecoyPacketGenerator.Family.SIP -> R.id.decoy_family_sip
        DecoyPacketGenerator.Family.RANDOM -> R.id.decoy_family_random
    }

    private fun prefs() = requireContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun savedSets(): JSONArray =
        try { JSONArray(prefs().getString(KEY_SETS, "[]")) } catch (_: Exception) { JSONArray() }

    private fun persistSets(sets: JSONArray): Boolean =
        // commit, not apply: a saved set must survive an immediate process kill.
        prefs().edit().putString(KEY_SETS, sets.toString()).commit()

    private fun promptAndSaveCurrentSet(restoredName: String? = null) {
        if (saveNameDialogShowing) return
        val ctx = requireContext()
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        val defaultName = "${family.name} $time"
        val initialName = restoredName ?: defaultName
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(ctx).apply {
            hint = getString(R.string.decoy_save_name_hint)
            setText(initialName)
            setSelection(initialName.length)
            setSingleLine(true)
        }
        val container = android.widget.FrameLayout(ctx).apply {
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(input)
        }
        saveNameDialogShowing = true
        saveNameInput = input
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.decoy_save_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val chosenName = input.text.toString().trim().ifEmpty { defaultName }
                if (saveCurrentSet(chosenName))
                    Toast.makeText(ctx, R.string.decoy_set_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                saveNameDialogShowing = false
                saveNameInput = null
            }
            .show()
    }

    /** Returns false when the set was not stored (cap reached or write failed). */
    private fun saveCurrentSet(name: String): Boolean {
        val sets = savedSets()
        val entry = JSONObject()
            .put("name", name)
            .put("family", family.name)
            .put("packets", JSONArray(currentSet))
        // No duplicates: an entry with the same name or the same packets is
        // replaced instead of adding another copy.
        var existingIndex = -1
        for (i in 0 until sets.length()) {
            val existing = sets.optJSONObject(i) ?: continue
            val sameName = existing.optString("name").equals(name, ignoreCase = true)
            val samePackets = existing.optJSONArray("packets")?.toString() == JSONArray(currentSet).toString()
            if (sameName || samePackets) {
                existingIndex = i
                break
            }
        }
        if (existingIndex >= 0) {
            sets.put(existingIndex, entry)
        } else {
            if (sets.length() >= MAX_SAVED_SETS) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.decoy_saved_sets_full, MAX_SAVED_SETS),
                    Toast.LENGTH_SHORT
                ).show()
                return false
            }
            sets.put(entry)
        }
        return persistSets(sets)
    }

    private fun showSavedSets(onLoaded: () -> Unit) {
        if (savedSetsDialogShowing) return
        val ctx = requireContext()
        val sets = savedSets()
        if (sets.length() == 0) {
            Toast.makeText(ctx, R.string.decoy_no_saved_sets, Toast.LENGTH_SHORT).show()
            return
        }

        val items = (0 until sets.length()).mapNotNull { sets.optJSONObject(it) }.toMutableList()
        if (items.isEmpty()) {
            Toast.makeText(ctx, R.string.decoy_no_saved_sets, Toast.LENGTH_SHORT).show()
            return
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null

        val adapter = object : ArrayAdapter<JSONObject>(ctx, R.layout.decoy_saved_set_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(ctx)
                    .inflate(R.layout.decoy_saved_set_item, parent, false)
                val obj = items[position]
                row.findViewById<TextView>(R.id.decoy_set_name).text = obj.optString("name")
                val packets = obj.optJSONArray("packets")
                val previewFirst = packets?.optString(0).orEmpty()
                row.findViewById<TextView>(R.id.decoy_set_summary).text = previewFirst

                row.setOnClickListener {
                    val p = obj.optJSONArray("packets") ?: JSONArray()
                    currentSet = List(p.length()) { idx -> p.optString(idx) }
                    val savedFamily = obj.optString("family")
                    if (savedFamily.isNotEmpty()) {
                        runCatching { DecoyPacketGenerator.Family.valueOf(savedFamily) }
                            .getOrNull()?.let { restored ->
                                family = restored
                                view?.findViewById<ChipGroup>(R.id.decoy_family_group)
                                    ?.check(chipIdForFamily(restored))
                            }
                    }
                    onLoaded()
                    dialog?.dismiss()
                }

                val deleteButton = row.findViewById<ImageButton>(R.id.decoy_set_delete)
                deleteButton.isEnabled = true
                deleteButton.setOnClickListener { button ->
                    // Delete by identity, not the captured position: a fast
                    // second tap on this row must not delete the next set.
                    val index = items.indexOf(obj)
                    if (index < 0) return@setOnClickListener
                    button.isEnabled = false
                    items.removeAt(index)
                    val updated = JSONArray()
                    items.forEach { updated.put(it) }
                    val persisted = persistSets(updated)
                    notifyDataSetChanged()
                    if (persisted)
                        Toast.makeText(ctx, R.string.decoy_set_deleted, Toast.LENGTH_SHORT).show()
                    if (items.isEmpty()) {
                        dialog?.dismiss()
                    }
                }
                return row
            }
        }

        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.decoy_my_sets)
            .setAdapter(adapter, null)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.decoy_delete_all) { _, _ ->
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.decoy_delete_all_confirm_title)
                    .setMessage(R.string.decoy_delete_all_confirm_message)
                    .setPositiveButton(R.string.delete) { _, _ ->
                        prefs().edit().remove(KEY_SETS).commit()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .create()
        savedSetsDialogShowing = true
        dialog.setOnDismissListener { savedSetsDialogShowing = false }
        dialog.show()
    }

    companion object {
        private const val ARG_TUNNEL_NAME = "tunnel_name"

        fun newInstance(tunnelName: String?): DecoyPacketsSheet =
            DecoyPacketsSheet().apply {
                arguments = bundleOf(ARG_TUNNEL_NAME to tunnelName)
            }

        const val REQUEST_KEY = "decoy_packets"
        const val RESULT_I1 = "i1"
        const val RESULT_I2 = "i2"
        const val RESULT_I3 = "i3"
        const val RESULT_I4 = "i4"
        const val RESULT_I5 = "i5"
        private const val PREFS = "decoy_packets"
        private const val KEY_SETS = "saved_sets"
        private const val KEY_STATE_FAMILY = "state_family"
        private const val KEY_STATE_SET = "state_set"
        private const val KEY_STATE_SAVE_DIALOG = "state_save_dialog"
        private const val KEY_STATE_SAVE_NAME = "state_save_name"
        private const val MAX_SAVED_SETS = 50
    }
}
