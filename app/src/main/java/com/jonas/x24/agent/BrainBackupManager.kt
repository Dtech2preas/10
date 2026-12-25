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
 * Exports and imports Jarvis's learned memory notes and per-app UI layouts
 * as portable JSON (excludes API keys!) so learning survives reinstalls and new phones.
 */
object BrainBackupManager {

    const val BACKUP_FILENAME = "jarvis_brain_backup.json"
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun buildBackupJson(memory: LocalMemoryStore, appMemory: AppMemoryStore): String {
        val payload = mapOf(
            "version" to 1,
            "exported_at" to System.currentTimeMillis(),
            "memory_notes" to memory.getMemoryNotes(),
            "app_layouts" to appMemory.getAllSnapshot()
        )
        return gson.toJson(payload)
    }

    /**
     * Saves a copy to Downloads/Jarvis/jarvis_brain_backup.json (zero extra permission on Android 10+).
     */
    fun exportToPublicDocuments(
        context: Context,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        val json = buildBackupJson(memory, appMemory)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOCUMENTS}/Jarvis"
                // Delete existing backup with same name so we keep one clean file
                val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
                resolver.delete(
                    MediaStore.Files.getContentUri("external"),
                    sel,
                    arrayOf(BACKUP_FILENAME, "$relPath/")
                )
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

    fun exportToUri(
        context: Context,
        uri: Uri,
        memory: LocalMemoryStore,
        appMemory: AppMemoryStore
    ): Pair<Boolean, String> {
        return try {
            val json = buildBackupJson(memory, appMemory)
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(json.toByteArray(Charsets.UTF_8))
            } ?: return false to "Could not open output stream."
            true to "Exported Jarvis brain backup."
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
            importFromJson(text, memory, appMemory)
        } catch (e: Exception) {
            false to "Import failed: ${e.message}"
        }
    }

    fun importFromJson(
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
            DiagnosticLog.log("MEM", "Imported backup: $notesAdded notes, $layoutsMerged app layouts")
            true to "Restored $notesAdded notes and $layoutsMerged app layouts."
        } catch (e: Exception) {
            false to "Invalid backup JSON: ${e.message}"
        }
    }
}
