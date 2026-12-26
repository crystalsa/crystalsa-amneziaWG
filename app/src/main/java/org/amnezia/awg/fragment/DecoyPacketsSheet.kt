/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.fragment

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
import androidx.fragment.app.setFragmentResult
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.amnezia.awg.R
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
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STATE_FAMILY, family.name)
        outState.putStringArrayList(KEY_STATE_SET, ArrayList(currentSet))
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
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

        return view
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

    private fun persistSets(sets: JSONArray) {
        prefs().edit().putString(KEY_SETS, sets.toString()).apply()
    }

    private fun promptAndSaveCurrentSet() {
        val ctx = requireContext()
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        val defaultName = "${family.name} $time"
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(ctx).apply {
            hint = getString(R.string.decoy_save_name_hint)
            setText(defaultName)
            setSelection(defaultName.length)
            setSingleLine(true)
        }
        val container = android.widget.FrameLayout(ctx).apply {
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.decoy_save_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val chosenName = input.text.toString().trim().ifEmpty { defaultName }
                saveCurrentSet(chosenName)
                Toast.makeText(ctx, R.string.decoy_set_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveCurrentSet(name: String) {
        val sets = savedSets()
        val entry = JSONObject()
            .put("name", name)
            .put("family", family.name)
            .put("packets", JSONArray(currentSet))
        sets.put(entry)
        persistSets(sets)
    }

    private fun showSavedSets(onLoaded: () -> Unit) {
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

                row.findViewById<ImageButton>(R.id.decoy_set_delete).setOnClickListener {
                    if (position !in items.indices) return@setOnClickListener
                    items.removeAt(position)
                    val updated = JSONArray()
                    items.forEach { updated.put(it) }
                    persistSets(updated)
                    notifyDataSetChanged()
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
                        prefs().edit().remove(KEY_SETS).apply()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .create()
        dialog.show()
    }

    companion object {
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
    }
}
