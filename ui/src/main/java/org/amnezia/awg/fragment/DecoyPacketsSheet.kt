/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.fragment

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
 * I1-I5 set, preview it, save it, and apply it to the config being edited.
 */
class DecoyPacketsSheet : BottomSheetDialogFragment() {

    private var family = DecoyPacketGenerator.Family.QUIC
    private var currentSet: List<String> = DecoyPacketGenerator.generate(family)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.decoy_packets_bottom_sheet, container, false)
        val preview = view.findViewById<TextView>(R.id.decoy_preview)
        fun showPreview() {
            preview.text = currentSet.mapIndexed { i, s -> "I${i + 1}  $s" }.joinToString("\n")
        }
        showPreview()

        view.findViewById<ChipGroup>(R.id.decoy_family_group).setOnCheckedStateChangeListener { _, checkedIds ->
            family = when (checkedIds.firstOrNull()) {
                R.id.decoy_family_dns -> DecoyPacketGenerator.Family.DNS
                R.id.decoy_family_stun -> DecoyPacketGenerator.Family.STUN
                R.id.decoy_family_dtls -> DecoyPacketGenerator.Family.DTLS
                R.id.decoy_family_sip -> DecoyPacketGenerator.Family.SIP
                R.id.decoy_family_random -> DecoyPacketGenerator.Family.RANDOM
                else -> DecoyPacketGenerator.Family.QUIC
            }
            currentSet = DecoyPacketGenerator.generate(family)
            showPreview()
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
            saveCurrentSet()
            Toast.makeText(requireContext(), R.string.decoy_set_saved, Toast.LENGTH_SHORT).show()
        }

        view.findViewById<View>(R.id.decoy_my_sets).setOnClickListener {
            showSavedSets { showPreview() }
        }

        return view
    }

    private fun prefs() = requireContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun savedSets(): JSONArray =
        try { JSONArray(prefs().getString(KEY_SETS, "[]")) } catch (e: Exception) { JSONArray() }

    private fun saveCurrentSet() {
        val sets = savedSets()
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        val entry = JSONObject()
            .put("name", "${family.name} $time")
            .put("packets", JSONArray(currentSet))
        sets.put(entry)
        prefs().edit().putString(KEY_SETS, sets.toString()).apply()
    }

    private fun showSavedSets(onLoaded: () -> Unit) {
        val sets = savedSets()
        if (sets.length() == 0) {
            Toast.makeText(requireContext(), R.string.decoy_no_saved_sets, Toast.LENGTH_SHORT).show()
            return
        }
        val names = Array(sets.length()) { sets.getJSONObject(it).optString("name") }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.decoy_my_sets)
            .setItems(names) { _, which ->
                val packets = sets.getJSONObject(which).optJSONArray("packets") ?: JSONArray()
                currentSet = List(packets.length()) { packets.optString(it) }
                onLoaded()
            }
            .setNeutralButton(R.string.decoy_delete_all) { _, _ ->
                prefs().edit().remove(KEY_SETS).apply()
            }
            .show()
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
    }
}
