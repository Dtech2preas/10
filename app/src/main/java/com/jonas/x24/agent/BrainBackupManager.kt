package com.jonas.x24.agent

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * Exports and imports Jarvis's memory notes, per-app UI layouts, flow macros,
 * routines, and Termux workflow names as portable JSON (excludes API keys!).
 */
object BrainBackupManager {

    const val BACKUP_FILENAME = "jarvis_brain_backup.json"
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun buildBackupJson(context: Context, memory: LocalMemoryStore, appMemory: AppMemoryStore): String {
        val payload = mapOf(
            "version" to 6,
            "exported_at" to System.currentTimeMillis(),
            "memory_notes" to memory.getMemoryNotes(),
            "app_layouts" to appMemory.getAllSnapshot(),
            "app_flows" to appMemory.getAllFlowsSnapshot(),
            "app_aliases" to appMemory.getAllAliasesSnapshot(),
            "routines" to RoutinesManager(context).loadAll(),
            "termux_workflows" to memory.getTermuxWorkflows(),
            "brain_db" to BrainStore.get(context).exportToJsonObject()
        )
        return gson.toJson(payload)
    }

    @Volatile
    private var lastAutoBackupMs: Long = 0L

    /** Lightweight background mirror of Jarvis's learned brain to Documents/Jarvis/. */
    fun autoBackup(context: Context, memory: LocalMemoryStore, appMemory: AppMemoryStore) {
        val now = System.currentTimeMillis()
        if (now - lastAutoBackupMs < 5000L) return
        lastAutoBackupMs = now
        val appCtx = context.applicationContext
        Thread {
            try {
                exportToPublicDocuments(appCtx, memory, appMemory)
            } catch (_: Exception) {
            }
        }.start()
    }

    /** #15 Weekly timestamped archive backup (keeps last 5 snapshots). */
    fun maybeWeeklyBackup(context: Context, memory: LocalMemoryStore, appMemory: AppMemoryStore): Pair<Boolean, String>? {
        val prefs = context.applicationContext.getSharedPreferences("jarvis_backup_sched", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last_weekly_ms", 0L)
        if ((now - last) < 7L * 24L * 3600_000L) return null
        return exportTimestamped(context, memory, appMemory).also { (ok, _) ->
            if (ok) prefs.edit().putLong("last_weekly_ms", now).apply()
        }
    }

    fun exportTimestamped(
        context: Context,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        val json = buildBackupJson(context, memory, appMemory)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val name = "jarvis_brain_$stamp.json"
        return try {
            // Always keep rolling 5 snapshots in app-private storage (zero permission friction)
            val dir = File(context.applicationContext.filesDir, "brain_backups").apply { mkdirs() }
            File(dir, name).writeText(json, Charsets.UTF_8)
            val old = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            if (old.size > 5) old.drop(5).forEach { it.delete() }
            // Also mirror latest file to Documents/Jarvis/jarvis_brain_backup.json
            exportToPublicDocuments(context, memory, appMemory)
            DiagnosticLog.log("MEM", "Weekly backup saved: $name")
            true to "Saved backup $name (plus Documents/Jarvis/$BACKUP_FILENAME)."
        } catch (e: Exception) {
            false to "Weekly backup failed: ${e.message}"
        }
    }

    fun exportToPublicDocuments(
        context: Context,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        val json = buildBackupJson(context, memory, appMemory)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOCUMENTS}/Jarvis"
                val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
                resolver.delete(MediaStore.Files.getContentUri("external"), sel, arrayOf(BACKUP_FILENAME, "$relPath/"))
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILENAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                }
                val uri = resolver.insert(MediaStore.Files.getContentUri("external"), cv)
                    ?: return false to "Could not create file in Documents/Jarvis."
                resolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                true to "Saved to Documents/Jarvis/$BACKUP_FILENAME"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Jarvis")
                dir.mkdirs()
                val file = File(dir, BACKUP_FILENAME)
                file.writeText(json, Charsets.UTF_8)
                true to "Saved to ${file.absolutePath}"
            }
        } catch (e: Exception) {
            false to "Export failed: ${e.message}"
        }
    }

    fun importFromUri(
        context: Context,
        uri: Uri,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        return try {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: return false to "Could not read selected file."
            importFromJson(context, text, memory, appMemory)
        } catch (e: Exception) {
            false to "Import failed: ${e.message}"
        }
    }

    fun importFromJson(
        context: Context,
        json: String,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        return try {
            val root = JsonParser.parseString(json).asJsonObject
            var notesAdded = 0
            if (root.has("memory_notes") && root.get("memory_notes").isJsonArray) {
                for (el in root.getAsJsonArray("memory_notes")) {
                    if (memory.addMemoryNote(el.asString)) notesAdded++
                }
            }
            var layoutsMerged = 0
            if (root.has("app_layouts") && root.get("app_layouts").isJsonObject) {
                val type = object : TypeToken<Map<String, LearnedAppLayout>>() {}.type
                val incoming: Map<String, LearnedAppLayout> =
                    gson.fromJson(root.get("app_layouts"), type) ?: emptyMap()
                layoutsMerged = appMemory.mergeAll(incoming)
            }
            var flowsMerged = 0
            if (root.has("app_flows") && root.get("app_flows").isJsonObject) {
                val fType = object : TypeToken<Map<String, LearnedFlow>>() {}.type
                val incomingFlows: Map<String, LearnedFlow> =
                    gson.fromJson(root.get("app_flows"), fType) ?: emptyMap()
                flowsMerged = appMemory.mergeFlows(incomingFlows)
            }
            if (root.has("app_aliases") && root.get("app_aliases").isJsonObject) {
                val aType = object : TypeToken<Map<String, String>>() {}.type
                val incomingAliases: Map<String, String> =
                    gson.fromJson(root.get("app_aliases"), aType) ?: emptyMap()
                appMemory.mergeAliases(incomingAliases)
            }
            if (root.has("routines") && root.get("routines").isJsonObject) {
                val rType = object : TypeToken<Map<String, RoutineScene>>() {}.type
                val incomingRoutines: Map<String, RoutineScene> =
                    gson.fromJson(root.get("routines"), rType) ?: emptyMap()
                val rm = RoutinesManager(context)
                val merged = rm.loadAll()
                merged.putAll(incomingRoutines)
                rm.saveAll(merged)
            }
            if (root.has("termux_workflows") && root.get("termux_workflows").isJsonObject) {
                for ((k, v) in root.getAsJsonObject("termux_workflows").entrySet()) {
                    memory.saveTermuxWorkflow(k, v.asString)
                }
            }
            var brainAdded = 0
            if (root.has("brain_db") && root.get("brain_db").isJsonObject) {
                brainAdded = BrainStore.get(context).importFromJsonObject(root.getAsJsonObject("brain_db"))
            }
            DiagnosticLog.log("MEM", "Imported backup: $notesAdded notes, $layoutsMerged layouts, $flowsMerged flows, $brainAdded brain entries")
            true to "Restored $notesAdded notes, $layoutsMerged layouts, $flowsMerged flows, $brainAdded brain entries."
        } catch (e: Exception) {
            false to "Invalid backup JSON: ${e.message}"
        }
    }
}
