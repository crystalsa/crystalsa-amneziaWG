/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.activity

import android.content.ClipData
import android.content.ClipDescription.compareMimeTypes
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.getSystemService
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textview.MaterialTextView
import org.amnezia.awg.R
import org.amnezia.awg.databinding.LogViewerActivityBinding
import org.amnezia.awg.util.AppLog
import org.amnezia.awg.util.DownloadsFileSaver
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.Application.Companion.getTunnelManager
import org.amnezia.awg.backend.Tunnel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clean in-app log page backed by [AppLog]: newest first, filterable by
 * level, auto-refreshing while open, with copy/share/save/clear actions.
 */
class LogViewerActivity : AppCompatActivity() {
    private lateinit var binding: LogViewerActivityBinding
    private lateinit var logAdapter: LogEntryAdapter
    private var saveButton: MenuItem? = null
    private var filter: AppLog.Level? = null
    private var technicalOnly = false
    private var technicalLoaded = false

    private val infoColor by lazy { ResourcesCompat.getColor(resources, R.color.info_tag_color, theme) }
    private val warningColor by lazy { ResourcesCompat.getColor(resources, R.color.warning_tag_color, theme) }
    private val errorColor by lazy { ResourcesCompat.getColor(resources, R.color.error_tag_color, theme) }

    private val logListener = AppLog.Listener {
        // Entries may be added from any thread; refresh on the UI thread.
        runOnUiThread { if (!isFinishing && !isDestroyed) refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        binding = LogViewerActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.log_viewer_title)

        logAdapter = LogEntryAdapter()
        binding.recyclerView.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = logAdapter
        }

        binding.logFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            technicalOnly = checkedIds.firstOrNull() == R.id.log_filter_technical
            filter = when (checkedIds.firstOrNull()) {
                R.id.log_filter_errors -> AppLog.Level.ERROR
                R.id.log_filter_warnings -> AppLog.Level.WARN
                else -> null
            }
            if (technicalOnly && !technicalLoaded) {
                technicalLoaded = true
                lifecycleScope.launch { loadTechnicalLog() }
            }
            refresh()
        }
        binding.logDiagnoseButton.setOnClickListener { runDiagnose() }
        binding.logCopyButton.setOnClickListener { copyLog() }
        binding.logShareButton.setOnClickListener { shareLog() }
        binding.logClearButton.setOnClickListener { confirmClear() }

        refresh()
    }

    override fun onStart() {
        super.onStart()
        AppLog.addListener(logListener)
        refresh()
    }

    override fun onStop() {
        AppLog.removeListener(logListener)
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.log_viewer, menu)
        saveButton = menu.findItem(R.id.save_log)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }

            R.id.save_log -> {
                saveButton?.isEnabled = false
                lifecycleScope.launch { saveLog() }
                true
            }

            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun filteredEntries(): List<AppLog.Entry> {
        val all = AppLog.snapshot()
        val selected = filter
        val visible = when {
            technicalOnly -> all.filter { it.category == AppLog.Category.TECHNICAL }
            selected == null -> all.filter { it.category != AppLog.Category.TECHNICAL }
            else -> all.filter { it.level == selected && it.category != AppLog.Category.TECHNICAL }
        }
        return visible.asReversed()
    }

    private fun refresh() {
        val entries = filteredEntries()
        logAdapter.submit(entries)
        binding.logCount.text = getString(R.string.log_count, entries.size)
        binding.logEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        binding.recyclerView.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun exportText(maxEntries: Int = Int.MAX_VALUE): String = AppLog.exportText(
        levelName = { levelName(it) },
        categoryName = { categoryName(it) },
        maxEntries = maxEntries
    )

    private fun copyLog() {
        val clipboard = getSystemService<ClipboardManager>() ?: return
        // Capped: a full 2000-line log exceeds the Binder transaction limit.
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.log_viewer_title), exportText(400)))
        Snackbar.make(binding.root, R.string.log_copied, Snackbar.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_export_subject))
            putExtra(Intent.EXTRA_TEXT, exportText(400))
        }
        startActivity(Intent.createChooser(intent, getString(R.string.log_export_title)))
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.log_clear_confirm_title)
            .setMessage(R.string.log_clear_confirm_message)
            .setPositiveButton(R.string.log_clear) { _, _ -> technicalLoaded = false; AppLog.clear() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private val downloadsFileSaver = DownloadsFileSaver(this)

    private suspend fun saveLog() {
        var exception: Throwable? = null
        var outputFile: DownloadsFileSaver.DownloadsFile? = null
        withContext(Dispatchers.IO) {
            try {
                outputFile = downloadsFileSaver.save("amneziawg-log.txt", "text/plain", true)
                val file = outputFile
                if (file != null) {
                    file.outputStream.use { it.write(exportText().toByteArray(Charsets.UTF_8)) }
                }
            } catch (e: Throwable) {
                try {
                    outputFile?.delete()
                } catch (_: Throwable) { }
                exception = e
            }
        }
        saveButton?.isEnabled = true
        if (outputFile == null && exception == null)
            return
        Snackbar.make(
            binding.root,
            if (exception == null) getString(R.string.log_export_success, outputFile?.fileName)
            else getString(R.string.log_export_error, ErrorMessages[exception]),
            if (exception == null) Snackbar.LENGTH_SHORT else Snackbar.LENGTH_LONG
        ).show()
    }

    /**
     * Raw native/engine lines from this app's own logcat (own pid only,
     * which Android allows without extra permissions), shown under the
     * technical filter and hidden by default.
     */
    private suspend fun loadTechnicalLog() {
        withContext(Dispatchers.IO) {
            try {
                val process = ProcessBuilder(
                    "logcat", "-d", "--pid=${android.os.Process.myPid()}", "-t", "300"
                ).redirectErrorStream(true).start()
                val lines = process.inputStream.bufferedReader().readLines()
                process.waitFor()
                AppLog.replaceTechnical(
                    lines.filter { it.isNotBlank() && !it.contains("AmneziaWG/AppLog") }
                        .map { it.trim() }
                )
            } catch (_: Throwable) { }
        }
        refresh()
    }

    private var diagnoseJob: kotlinx.coroutines.Job? = null

    private fun runDiagnose() {
        if (diagnoseJob?.isActive == true) return
        diagnoseJob = lifecycleScope.launch {
            val manager = getTunnelManager()
            val tunnels = manager.getTunnels()
            val tunnel = tunnels.firstOrNull { it.state == Tunnel.State.UP }
                ?: manager.lastUsedTunnel
                ?: tunnels.firstOrNull()
            if (tunnel == null) {
                Snackbar.make(binding.root, R.string.log_diagnose_no_tunnel, Snackbar.LENGTH_SHORT).show()
                return@launch
            }
            val steps = manager.diagnose(tunnel)
            for (step in steps) {
                AppLog.info(
                    AppLog.Category.CONNECTION,
                    (when (step.ok) { true -> "✓ "; false -> "✗ "; null -> "– " }) + step.text
                )
            }
            val message = steps.joinToString("\n") { step ->
                (when (step.ok) { true -> "✓ "; false -> "✗ "; null -> "– " }) + step.text
            }
            MaterialAlertDialogBuilder(this@LogViewerActivity)
                .setTitle(getString(R.string.log_diagnose_title, tunnel.name))
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun levelName(level: AppLog.Level): String = getString(
        when (level) {
            AppLog.Level.INFO -> R.string.log_level_info
            AppLog.Level.WARN -> R.string.log_level_warn
            AppLog.Level.ERROR -> R.string.log_level_error
        }
    )

    private fun categoryName(category: AppLog.Category): String = getString(
        when (category) {
            AppLog.Category.CONNECTION -> R.string.log_category_connection
            AppLog.Category.TUNNEL -> R.string.log_category_tunnel
            AppLog.Category.NOTIFICATION -> R.string.log_category_notification
            AppLog.Category.EDITOR -> R.string.log_category_editor
            AppLog.Category.SYSTEM -> R.string.log_category_system
            AppLog.Category.TECHNICAL -> R.string.log_category_technical
        }
    )

    private fun levelColor(level: AppLog.Level): Int = when (level) {
        AppLog.Level.INFO -> infoColor
        AppLog.Level.WARN -> warningColor
        AppLog.Level.ERROR -> errorColor
    }

    private inner class LogEntryAdapter : RecyclerView.Adapter<LogEntryAdapter.ViewHolder>() {
        private var entries: List<AppLog.Entry> = emptyList()
        private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.US)
        private val dateFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        fun submit(newEntries: List<AppLog.Entry>) {
            entries = newEntries
            notifyDataSetChanged()
        }

        private inner class ViewHolder(val layout: View) : RecyclerView.ViewHolder(layout)

        override fun getItemCount() = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.log_viewer_entry, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val entry = entries[position]
            val color = levelColor(entry.level)
            val date = Date(entry.timeMillis)
            holder.layout.apply {
                findViewById<View>(R.id.log_level_dot).background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                }
                findViewById<MaterialTextView>(R.id.log_level).apply {
                    text = levelName(entry.level)
                    setTextColor(color)
                }
                findViewById<MaterialTextView>(R.id.log_category).text = categoryName(entry.category)
                findViewById<MaterialTextView>(R.id.log_date).text =
                    "${dateFormatter.format(date)}  ${timeFormatter.format(date)}"
                findViewById<MaterialTextView>(R.id.log_msg).text = entry.message
            }
        }
    }

    /**
     * Kept for the manifest-declared exported-log provider; serves the
     * current [AppLog] contents as plain text.
     */
    class ExportedLogContentProvider : ContentProvider() {
        private fun logBytes(): ByteArray {
            val ctx = context ?: return ByteArray(0)
            AppLog.init(ctx)
            return AppLog.exportText(
                levelName = { it.name },
                categoryName = { it.name }
            ).toByteArray(Charsets.UTF_8)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            val bytes = logBytes()
            val m = MatrixCursor(arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), 1)
            m.addRow(arrayOf("amneziawg-log.txt", bytes.size.toLong()))
            return m
        }

        override fun onCreate(): Boolean = true

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun getType(uri: Uri): String? = "text/plain"

        override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
            getType(uri)?.let { if (compareMimeTypes(it, mimeTypeFilter)) arrayOf(it) else null }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            if (mode != "r") return null
            val log = logBytes()
            return openPipeHelper(uri, "text/plain", null, log) { output, _, _, _, l ->
                try {
                    FileOutputStream(output.fileDescriptor).write(l!!)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
