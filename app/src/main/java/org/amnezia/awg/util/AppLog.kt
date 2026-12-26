/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Central, clean application log.
 *
 * Keeps the last [MAX_ENTRIES] entries in memory and appends every entry to
 * an internal file, so the log survives the app being closed or crashing.
 * Entries are one readable line each: exact time, level, category, message.
 *
 * Callers must never pass secrets (private keys, full configs); [sanitize]
 * additionally redacts anything that still looks like a key.
 */
object AppLog {
    enum class Level { INFO, WARN, ERROR }

    enum class Category { CONNECTION, TUNNEL, NOTIFICATION, EDITOR, SYSTEM, TECHNICAL }

    data class Entry(
        val timeMillis: Long,
        val level: Level,
        val category: Category,
        val message: String
    )

    fun interface Listener {
        fun onLogChanged()
    }

    private const val TAG = "AmneziaWG/AppLog"
    private const val MAX_ENTRIES = 2000
    private const val MAX_TECHNICAL_ENTRIES = 300
    private const val MAX_MESSAGE_LENGTH = 500
    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val FILE_NAME = "app-log.txt"

    private val lock = Any()
    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val fileExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppLog-writer").apply { isDaemon = true }
    }

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var initialized = false

    // Bumped on clear(); queued file writes from before the clear are
    // dropped instead of resurrecting cleared lines after a restart.
    @Volatile
    private var generation = 0L

    /** Loads the persisted tail of the log. Safe to call more than once. */
    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            logFile = file
            try {
                if (file.exists()) {
                    val loaded = file.readLines(Charsets.UTF_8)
                        .mapNotNull { parseStoredLine(it) }
                        .takeLast(MAX_ENTRIES)
                    entries.addAll(loaded)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to load persisted log", e)
            }
        }
    }

    fun info(category: Category, message: String) = add(Level.INFO, category, message)

    /**
     * Raw native/logcat lines, replaced as a batch: not persisted, not
     * echoed to logcat, capped, and one listener notification for the
     * whole batch. Re-loading replaces the previous batch instead of
     * duplicating it and evicting the real log.
     */
    fun replaceTechnical(messages: List<String>) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            entries.removeAll { it.category == Category.TECHNICAL }
            for (message in messages.takeLast(MAX_TECHNICAL_ENTRIES)) {
                if (entries.size >= MAX_ENTRIES)
                    entries.pollFirst()
                entries.addLast(Entry(now, Level.INFO, Category.TECHNICAL, sanitize(message)))
            }
        }
        notifyListeners()
    }

    fun warn(category: Category, message: String) = add(Level.WARN, category, message)

    fun error(category: Category, message: String) = add(Level.ERROR, category, message)

    fun add(level: Level, category: Category, rawMessage: String) {
        val entry = Entry(System.currentTimeMillis(), level, category, sanitize(rawMessage))
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES)
                entries.pollFirst()
            entries.addLast(entry)
        }
        when (level) {
            Level.INFO -> Log.i(TAG, entry.message)
            Level.WARN -> Log.w(TAG, entry.message)
            Level.ERROR -> Log.e(TAG, entry.message)
        }
        appendToFile(entry)
        notifyListeners()
    }

    /** Oldest first, newest last. */
    fun snapshot(): List<Entry> = synchronized(lock) { ArrayList(entries) }

    fun clear() {
        generation++
        synchronized(lock) { entries.clear() }
        val file = logFile
        if (file != null) {
            fileExecutor.execute {
                try {
                    file.writeText("", Charsets.UTF_8)
                } catch (e: Throwable) {
                    Log.w(TAG, "Unable to clear persisted log", e)
                }
            }
        }
        notifyListeners()
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            try {
                listener.onLogChanged()
            } catch (e: Throwable) {
                Log.w(TAG, "Log listener failed", e)
            }
        }
    }

    /**
     * Human-readable plain text of the whole log (oldest first), for copy,
     * share and save. [levelName] and [categoryName] localize the labels.
     */
    fun exportText(
        levelName: (Level) -> String,
        categoryName: (Category) -> String,
        maxEntries: Int = Int.MAX_VALUE
    ): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val builder = StringBuilder()
        // Technical raw lines are view-only; exports stay the clean log.
        val visible = snapshot().filter { it.category != Category.TECHNICAL }
        for (entry in visible.takeLast(maxEntries)) {
            builder.append(formatter.format(Date(entry.timeMillis)))
                .append("  [").append(levelName(entry.level)).append("]  [")
                .append(categoryName(entry.category)).append("]  ")
                .append(entry.message).append('\n')
        }
        return builder.toString()
    }

    private fun appendToFile(entry: Entry) {
        val file = logFile ?: return
        val entryGeneration = generation
        fileExecutor.execute {
            if (entryGeneration != generation) return@execute
            try {
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    // Rotate: keep only the newest half of the in-memory log.
                    val tail = snapshot().takeLast(MAX_ENTRIES / 2)
                    file.writeText(
                        tail.joinToString("\n", postfix = "\n") { storedLine(it) },
                        Charsets.UTF_8
                    )
                } else {
                    file.appendText(storedLine(entry) + "\n", Charsets.UTF_8)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to persist log entry", e)
            }
        }
    }

    /** Blocks briefly until queued file writes are done (used before a crash). */
    fun flushSync() {
        try {
            fileExecutor.submit { }.get()
        } catch (_: Throwable) {
        }
    }

    private fun storedLine(entry: Entry): String =
        "${entry.timeMillis}|${entry.level.name}|${entry.category.name}|${entry.message}"

    private fun parseStoredLine(line: String): Entry? {
        val parts = line.split("|", limit = 4)
        if (parts.size != 4) return null
        val time = parts[0].toLongOrNull() ?: return null
        val level = try {
            Level.valueOf(parts[1])
        } catch (_: IllegalArgumentException) {
            return null
        }
        val category = try {
            Category.valueOf(parts[2])
        } catch (_: IllegalArgumentException) {
            return null
        }
        return Entry(time, level, category, parts[3])
    }

    private val KEY_ASSIGNMENT = Regex(
        "(?i)(privatekey|presharedkey|publickey|password|secret|token)\\s*=\\s*\\S+"
    )
    private val LONG_BASE64 = Regex("[A-Za-z0-9+/]{40,}={0,2}")

    private fun sanitize(raw: String): String {
        var message = raw.replace('\n', ' ').replace('\r', ' ').replace('|', ' ').trim()
        message = KEY_ASSIGNMENT.replace(message) { "${it.groupValues[1]}=***" }
        message = LONG_BASE64.replace(message, "***")
        if (message.length > MAX_MESSAGE_LENGTH)
            message = message.substring(0, MAX_MESSAGE_LENGTH) + "…"
        return message
    }
}
