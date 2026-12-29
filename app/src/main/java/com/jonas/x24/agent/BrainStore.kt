package com.jonas.x24.agent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.JsonArray
import com.google.gson.JsonObject

data class BrainPlaybook(
    val packageName: String,
    val appLabel: String,
    val rules: String,
    val updatedAt: Long
)

data class BrainFact(
    val id: Long,
    val category: String,
    val content: String,
    val tags: String,
    val updatedAt: Long
)

data class BrainRecipe(
    val id: Long,
    val name: String,
    val triggerText: String,
    val steps: String,
    val appPkg: String,
    val updatedAt: Long
)

data class BrainLesson(
    val id: Long,
    val appPkg: String,
    val mistake: String,
    val fix: String,
    val updatedAt: Long
)

data class AppHabit(
    val packageName: String,
    val appLabel: String,
    val opensCount: Int,
    val totalSecs: Int,
    val peakHour: Int,
    val copilotEngaged: Int,
    val copilotIgnored: Int,
    val lastSeen: Long
)

data class AgySession(
    val id: Long,
    val name: String,
    val command: String,
    val repoPath: String,
    val statusJsonPath: String,
    val description: String,
    val autoUpdateRule: String,
    val updatedAt: Long
) {
    fun tmuxName(): String = "jarvis_agy_" + name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "default" }
}

data class TermuxFastCommand(
    val id: Long,
    val command: String,
    val title: String,
    val whenToUse: String,
    val updatedAt: Long
)

/**
 * Dedicated local SQLite Brain for Jarvis (100% offline, selective recall).
 * Splits knowledge into 4 focused compartments so Jarvis only loads the exact
 * rules/facts/recipes/lessons relevant to the current app and request — keeping
 * token cost tiny and making app-specific instructions impossible to ignore.
 */
class BrainStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appCtx = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_playbooks (
                package_name TEXT PRIMARY KEY,
                app_label TEXT NOT NULL,
                rules TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS facts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                category TEXT NOT NULL,
                content TEXT NOT NULL,
                tags TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS recipes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                trigger_text TEXT NOT NULL,
                steps TEXT NOT NULL,
                app_pkg TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS lessons (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                app_pkg TEXT NOT NULL,
                mistake TEXT NOT NULL,
                fix TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS agy_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                command TEXT NOT NULL,
                repo_path TEXT NOT NULL,
                status_json_path TEXT NOT NULL,
                description TEXT NOT NULL,
                auto_update_rule TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS termux_fast_commands (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                when_to_use TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        ensureVibeTables(db)
        seedDefaultPlaybooks(db)
        seedDefaultAgySessions(db)
        seedDefaultFastCommands(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS agy_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                command TEXT NOT NULL,
                repo_path TEXT NOT NULL,
                status_json_path TEXT NOT NULL,
                description TEXT NOT NULL,
                auto_update_rule TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS termux_fast_commands (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                when_to_use TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        ensureVibeTables(db)
        seedDefaultPlaybooks(db)
        seedDefaultAgySessions(db)
        seedDefaultFastCommands(db)
    }

    private fun ensureVibeTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vibe_profile (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL,
                confidence REAL NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_habits (
                package_name TEXT PRIMARY KEY,
                app_label TEXT NOT NULL,
                opens_count INTEGER NOT NULL,
                total_secs INTEGER NOT NULL,
                peak_hour INTEGER NOT NULL,
                copilot_engaged INTEGER NOT NULL,
                copilot_ignored INTEGER NOT NULL,
                last_seen INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun updateFactTags(id: Long, newTags: String): Boolean {
        val cv = ContentValues().apply {
            put("tags", newTags.trim())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.update("facts", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun setVibeValue(key: String, value: String, confidence: Float) {
        val cv = ContentValues().apply {
            put("key", key.trim())
            put("value", value.trim())
            put("confidence", confidence.coerceIn(0f, 1f))
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("vibe_profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getVibeProfileMap(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        readableDatabase.rawQuery("SELECT key, value FROM vibe_profile ORDER BY key", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        return out
    }

    fun recordAppHabit(pkg: String, label: String, deltaSecs: Int, isNewOpen: Boolean, hour: Int) {
        val existing = getAppHabit(pkg)
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("package_name", pkg)
            put("app_label", label.ifBlank { existing?.appLabel ?: pkg })
            put("opens_count", (existing?.opensCount ?: 0) + if (isNewOpen) 1 else 0)
            put("total_secs", (existing?.totalSecs ?: 0) + deltaSecs.coerceAtLeast(0))
            put("peak_hour", if (isNewOpen || existing == null) hour else existing.peakHour)
            put("copilot_engaged", existing?.copilotEngaged ?: 0)
            put("copilot_ignored", existing?.copilotIgnored ?: 0)
            put("last_seen", now)
        }
        writableDatabase.insertWithOnConflict("app_habits", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun recordCopilotFeedback(pkg: String, engaged: Boolean) {
        val existing = getAppHabit(pkg) ?: return
        val cv = ContentValues().apply {
            put("copilot_engaged", existing.copilotEngaged + if (engaged) 1 else 0)
            put("copilot_ignored", existing.copilotIgnored + if (!engaged) 1 else 0)
        }
        writableDatabase.update("app_habits", cv, "package_name = ?", arrayOf(pkg))
    }

    fun setAppCopilotMuted(pkg: String, muted: Boolean) {
        val existing = getAppHabit(pkg) ?: return
        val cv = ContentValues().apply {
            put("copilot_ignored", if (muted) 99 else 0)
            put("copilot_engaged", if (muted) 0 else existing.copilotEngaged)
        }
        writableDatabase.update("app_habits", cv, "package_name = ?", arrayOf(pkg))
    }

    fun getAppHabit(pkg: String): AppHabit? {
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, opens_count, total_secs, peak_hour, copilot_engaged, copilot_ignored, last_seen FROM app_habits WHERE package_name = ?",
            arrayOf(pkg)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return AppHabit(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getLong(7))
        }
    }

    fun listTopAppHabits(limit: Int = 5): List<AppHabit> {
        val out = mutableListOf<AppHabit>()
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, opens_count, total_secs, peak_hour, copilot_engaged, copilot_ignored, last_seen FROM app_habits ORDER BY total_secs DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(AppHabit(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getLong(7)))
            }
        }
        return out
    }

    private fun seedDefaultFastCommands(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        val defaults = listOf(
            Triple(
                "/usage",
                "Check remaining AI usage & refresh time",
                "Checks remaining AI credits/quota, how long usage lasts, and when it refreshes inside agy. Use this whenever the user asks about usage, credits, quota, or refresh time."
            ),
            Triple(
                "/goal",
                "Multi-agent big task goal (BIG tasks ONLY)",
                "ONLY for large, complex, long-running tasks or multi-step projects so agy can spawn multiple agents and run until completely finished. DO NOT use /goal for small or medium fixes!"
            )
        )
        for ((cmd, title, whenUse) in defaults) {
            val cv = ContentValues().apply {
                put("command", cmd)
                put("title", title)
                put("when_to_use", whenUse)
                put("updated_at", now)
            }
            db.insertWithOnConflict("termux_fast_commands", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun seedDefaultAgySessions(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        val defaults = listOf(
            arrayOf(
                "jarvis",
                "agy --conversation=4171104a-786c-48a6-86eb-0bd80e889fef --dangerously-skip-permissions",
                "/data/data/com.termux/files/home/10",
                "/data/data/com.termux/files/home/10/.jarvis_status.json",
                "Main Jarvis (x24) Android AI assistant project (Dtech2preas/10)."
            ),
            arrayOf(
                "test",
                "agy --conversation=c045492e-dc36-4cf4-be01-38873be9162e --dangerously-skip-permissions",
                "/data/data/com.termux/files/home/agy_test",
                "/data/data/com.termux/files/home/agy_test/.jarvis_status.json",
                "Safe sandbox agy session for testing live Jarvis interaction without touching real projects."
            ),
            arrayOf(
                "quiz n api",
                "agy --conversation=808f1654-7c87-4b3d-becb-605055c708ea --dangerously-skip-permissions",
                "/data/data/com.termux/files/home/dtech-question-api",
                "/data/data/com.termux/files/home/dtech-question-api/.jarvis_status.json",
                "D-TECH Question API (~/dtech-question-api) & Quiz app (~/quiz-) CAPS curriculum and API project."
            )
        )
        for ((name, cmd, repo, jsonPath, desc) in defaults) {
            val cv = ContentValues().apply {
                put("name", name)
                put("command", cmd)
                put("repo_path", repo)
                put("status_json_path", jsonPath)
                put("description", desc)
                put("auto_update_rule", DEFAULT_AGY_STATUS_RULE)
                put("updated_at", now)
            }
            db.insertWithOnConflict("agy_sessions", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun seedDefaultPlaybooks(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        val prefs = appCtx.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
        val prevVer = prefs.getInt(KEY_PLAYBOOK_VER, 1)
        val termuxRules = "CRITICAL: Termux renders a custom canvas (terminal_view), NOT an Android EditText! " +
            "NEVER call input_text, press_enter, or tap_element on terminal_view, and NEVER tell the user to tap the terminal. " +
            "BASH vs AGY (VERY IMPORTANT!): " +
            "• To RUN a shell command (ls, git, pkg, python, gh, speedtest): call run_termux {\"command\":\"...\",\"background\":true} (silent, 90s timeout, returns stdout/stderr/exit_code). " +
            "• When launching plain agy (no specific session requested), ALWAYS run: agy --dangerously-skip-permissions (never bare 'agy' so permission prompts never block!). " +
            "• STT ALIASES: User speech often transcribes 'agy' as 'antigravity', 'auntie gravity', 'anti gravity', 'a g y', or 'aggie'; and 'repo' as 'ripple'/'report'. Treat them as agy/repo! " +
            "• TALKING TO AGY (when agy is open or user says 'tell antigravity/agy to ...'): NEVER run natural language through run_termux or termux_type(execute=true)! ALWAYS call agy_send {\"name\":\"plain\" (or session name),\"message\":\"...\"} then agy_read_output {\"name\":\"...\",\"wait_seconds\":90}. " +
            "• THINK BACKWARDS (AUTO-INSTALL): When a command fails with exit_code 127 / 'command not found' and CONFIRM_MODE=AUTO, install the missing package automatically (e.g. pkg install -y speedtest-cli && speedtest-cli) and finish the goal! " +
            "• LONG TASKS: For installs, builds, speedtests, or agy supervision, turn ON set_realtime_mode(true) and start_goal — NEVER stop early saying 'I'll let it finish'!"
        val defaults = listOf(
            Triple("com.termux", "Termux", termuxRules),
            Triple(
                "com.dtech.ourmusic",
                "D-TECH Music",
                "100% HEADLESS control — NEVER call open_app(\"com.dtech.ourmusic\") before, with, or after music_* tools! " +
                    "ALL Music mappings: 'favorites'/'favourite'/'liked songs' -> music_control{\"action\":\"play_favorites\"}; " +
                    "'list/show my playlists' -> music_playlist{\"action\":\"list\"}; " +
                    "'play playlist X' / 'play from X' -> music_playlist{\"action\":\"play\",\"name\":\"X\"}; " +
                    "'create playlist X' -> music_playlist{\"action\":\"create\",\"name\":\"X\"}; " +
                    "'add this to playlist X' -> music_playlist{\"action\":\"add_current\",\"name\":\"X\"}; " +
                    "'play songs by <artist>' / '<artist> radio' -> music_radio{\"artist\":\"<artist>\"}; " +
                    "'play mix X' -> music_custom_mix{\"title\":\"X\"}; " +
                    "'offline'/'downloaded songs' -> music_control{\"action\":\"play_offline\"}; " +
                    "'most played'/'top songs' -> music_control{\"action\":\"play_most_played\"}; " +
                    "'history'/'recent songs' -> music_control{\"action\":\"history\"}; " +
                    "'like this' -> like_current; 'unlike' -> unlike_current; 'shuffle' -> toggle_shuffle; 'lyrics' -> music_lyrics; " +
                    "'download' -> music_download; 'sleep timer N min' -> music_sleep_timer; 'rewind/skip Ns' -> music_seek; " +
                    "'queue X' -> music_queue; 'play X' -> music_play; 'shared queue' -> music_shared_queue."
            ),
            Triple(
                "com.chess",
                "Chess",
                "Always enable set_realtime_mode {\"enabled\":true} for live games (turn OFF when done). " +
                    "COLOR LOCK: Memorize which color the user assigned you (White or Black) and NEVER move the opponent's pieces! " +
                    "Check whiteMoveText vs blackMoveText to verify whose turn it is before moving. " +
                    "For EVERY move, use tap_sequence([\"Piece on sq\", \"target sq\"]) — tap source piece then destination square (works for captures too!). " +
                    "Verify the new move appeared in [Post-tap diff] / move list BEFORE claiming it succeeded. " +
                    "If waiting for the opponent's turn, ALWAYS call wait_for_change {\"timeout_seconds\":60,\"ignore_clocks\":true} ($0 while waiting) — NEVER return done=true with tools=[] while the game Goal is active!"
            ),
            Triple(
                "com.dtech.quizzes",
                "D-TECH QUIZZES",
                "Screenshots may appear black (WebView/FLAG_SECURE); rely on read_screen(full=true). " +
                    "CAREFUL MATH: Always double-check calculations (e.g. log3(27)=3, NOT 2!) before tapping an option. " +
                    "TAP VERIFICATION: Tap the answer button first and verify it succeeded BEFORE tapping Next Question! " +
                    "NEVER rely blindly on stale next_question coordinates — if next_question misses or isn't visible, call scroll(DOWN) then read_screen(full=true)! " +
                    "Keep moving smoothly through every question until Quiz Completed appears — NEVER stop idle mid-quiz!"
            ),
            Triple(
                "com.google.android.apps.messaging",
                "Messages",
                "Google Messages often returns '(No readable UI nodes)' via Accessibility. Whenever Messages looks empty or you need the latest SMS (OTP, data balance, bank alert), IMMEDIATELY call read_notifications {} FIRST instead of looping take_screenshot()!"
            ),
            Triple(
                "com.google.android.dialer",
                "Phone",
                "For USSD codes like *100#, tap the Keypad button then use tap_sequence([\"*\",\"1\",\"0\",\"0\",\"#\"], gap_ms=120) and tap the Call button. After dialing a balance USSD, check read_notifications {} for the incoming carrier SMS!"
            ),
            Triple(
                "com.android.chrome",
                "Chrome",
                "Use tap_element/tap_text on address bar + input_text + press_enter to navigate, or open_url directly! " +
                    "Dismiss cookie/accept popups cleanly. NEVER tap suspicious download/ad banners. " +
                    "For long articles, read visible text and summarize concisely (2-3 sentences) instead of dumping raw HTML/UI lists. " +
                    "On forms, fill inputs one field at a time and ask before final payment/submission."
            ),
            Triple(
                "com.whatsapp",
                "WhatsApp",
                "For quick replies, prefer notification triage/reply_notification. " +
                    "Inside WhatsApp: tap the chat by contact name, verify the header matches the intended recipient, type with input_text, and ALWAYS confirm before tapping Send if CONFIRM_MODE=ASK. Never send messages to the wrong group/contact."
            ),
            Triple(
                "com.google.android.youtube",
                "YouTube",
                "Search via top Search icon or search_app(\"youtube\", query). Tap \"Skip\" / \"Skip Ad\" when visible. " +
                    "Use media_control or player buttons for pause/resume/seek. Do NOT loop wait_for_change while a video is simply playing."
            ),
            Triple(
                "com.linkedin.android",
                "LinkedIn",
                "Skip promoted/ad cards when scrolling the feed. To check the user's own posts, tap profile avatar -> View profile -> scroll to Activity. " +
                    "To draft a post, tap 'Create a post' and enter text — ALWAYS let the user review before tapping Post/Publish!"
            ),
            Triple(
                "com.android.settings",
                "Android Settings",
                "Prefer open_settings(panel) tool directly instead of scrolling the main Settings list. " +
                    "Toggle switches cleanly by tap_element/tap_text and verify the new ON/OFF state in [Post-tap diff]."
            )
        )
        for ((pkg, label, rules) in defaults) {
            val cv = ContentValues().apply {
                put("package_name", pkg)
                put("app_label", label)
                put("rules", rules)
                put("updated_at", now)
            }
            val strategy = if (prevVer < CURRENT_PLAYBOOK_VER) {
                SQLiteDatabase.CONFLICT_REPLACE
            } else {
                SQLiteDatabase.CONFLICT_IGNORE
            }
            db.insertWithOnConflict("app_playbooks", null, cv, strategy)
        }
        if (prevVer < CURRENT_PLAYBOOK_VER) {
            prefs.edit().putInt(KEY_PLAYBOOK_VER, CURRENT_PLAYBOOK_VER).apply()
        }
    }

    fun migrateLegacyNotesIfNeeded(memory: LocalMemoryStore) {
        val prefs = appCtx.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_MIGRATED_NOTES, false)) return
        val existing = memory.getMemoryNotes()
        for (n in existing) {
            if (n.isNotBlank()) addFact(n, "user", "migrated")
        }
        prefs.edit().putBoolean(KEY_MIGRATED_NOTES, true).apply()
    }

    // --- Playbooks ---

    fun getPlaybook(packageName: String): BrainPlaybook? {
        if (packageName.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, rules, updated_at FROM app_playbooks WHERE package_name = ?",
            arrayOf(packageName.trim())
        ).use { c ->
            if (c.moveToFirst()) {
                return BrainPlaybook(c.getString(0), c.getString(1), c.getString(2), c.getLong(3))
            }
        }
        return null
    }

    fun listPlaybooks(): List<BrainPlaybook> {
        val out = mutableListOf<BrainPlaybook>()
        readableDatabase.rawQuery(
            "SELECT package_name, app_label, rules, updated_at FROM app_playbooks ORDER BY app_label COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainPlaybook(c.getString(0), c.getString(1), c.getString(2), c.getLong(3)))
            }
        }
        return out
    }

    fun upsertPlaybook(packageName: String, appLabel: String, rules: String): Boolean {
        val pkg = packageName.trim()
        val r = rules.trim()
        if (pkg.isEmpty() || r.isEmpty()) return false
        val cv = ContentValues().apply {
            put("package_name", pkg)
            put("app_label", appLabel.trim().ifBlank { pkg })
            put("rules", r)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict("app_playbooks", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    fun deletePlaybook(packageName: String): Boolean =
        writableDatabase.delete("app_playbooks", "package_name = ?", arrayOf(packageName.trim())) > 0

    // --- Facts ---

    fun addFact(content: String, category: String = "general", tags: String = ""): Long {
        val clean = content.trim()
        if (clean.isEmpty()) return -1L
        readableDatabase.rawQuery(
            "SELECT id FROM facts WHERE lower(content) = lower(?) LIMIT 1",
            arrayOf(clean)
        ).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        val cv = ContentValues().apply {
            put("category", category.trim().lowercase().ifBlank { "general" })
            put("content", clean)
            put("tags", tags.trim().lowercase())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("facts", null, cv)
    }

    fun updateFact(id: Long, content: String, category: String, tags: String): Boolean {
        val cv = ContentValues().apply {
            put("category", category.trim().lowercase().ifBlank { "general" })
            put("content", content.trim())
            put("tags", tags.trim().lowercase())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.update("facts", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun listFacts(limit: Int = 200): List<BrainFact> {
        val out = mutableListOf<BrainFact>()
        readableDatabase.rawQuery(
            "SELECT id, category, content, tags, updated_at FROM facts ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainFact(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }

    fun deleteFact(id: Long): Boolean =
        writableDatabase.delete("facts", "id = ?", arrayOf(id.toString())) > 0

    // --- Recipes ---

    fun addRecipe(name: String, triggerText: String, steps: String, appPkg: String = ""): Long {
        val n = name.trim()
        val s = steps.trim()
        if (n.isEmpty() || s.isEmpty()) return -1L
        val cv = ContentValues().apply {
            put("name", n)
            put("trigger_text", triggerText.trim())
            put("steps", s)
            put("app_pkg", appPkg.trim())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("recipes", null, cv)
    }

    fun updateRecipe(id: Long, name: String, triggerText: String, steps: String, appPkg: String): Boolean {
        val cv = ContentValues().apply {
            put("name", name.trim())
            put("trigger_text", triggerText.trim())
            put("steps", steps.trim())
            put("app_pkg", appPkg.trim())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.update("recipes", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun listRecipes(limit: Int = 100): List<BrainRecipe> {
        val out = mutableListOf<BrainRecipe>()
        readableDatabase.rawQuery(
            "SELECT id, name, trigger_text, steps, app_pkg, updated_at FROM recipes ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainRecipe(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5)))
            }
        }
        return out
    }

    fun deleteRecipe(id: Long): Boolean =
        writableDatabase.delete("recipes", "id = ?", arrayOf(id.toString())) > 0

    // --- Lessons ---

    fun addLesson(appPkg: String, mistake: String, fix: String): Long {
        val m = mistake.trim()
        val fx = fix.trim()
        if (m.isEmpty() || fx.isEmpty()) return -1L
        readableDatabase.rawQuery(
            "SELECT id FROM lessons WHERE lower(app_pkg) = lower(?) AND lower(mistake) = lower(?) LIMIT 1",
            arrayOf(appPkg.trim(), m)
        ).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        val cv = ContentValues().apply {
            put("app_pkg", appPkg.trim())
            put("mistake", m)
            put("fix", fx)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("lessons", null, cv)
    }

    fun listLessons(limit: Int = 100): List<BrainLesson> {
        val out = mutableListOf<BrainLesson>()
        readableDatabase.rawQuery(
            "SELECT id, app_pkg, mistake, fix, updated_at FROM lessons ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(BrainLesson(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }

    fun deleteLesson(id: Long): Boolean =
        writableDatabase.delete("lessons", "id = ?", arrayOf(id.toString())) > 0

    // --- Termux / Agy Project Sessions ---

    fun listAgySessions(): List<AgySession> {
        val out = mutableListOf<AgySession>()
        readableDatabase.rawQuery(
            "SELECT id, name, command, repo_path, status_json_path, description, auto_update_rule, updated_at FROM agy_sessions ORDER BY name COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(AgySession(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), c.getLong(7)))
            }
        }
        return out
    }

    private fun normalizeSessionToken(raw: String): String {
        return raw.trim().lowercase()
            .replace(Regex("\\s+(and|&|n)\\s+"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    fun findAgySession(query: String): AgySession? {
        val rawLow = query.trim().lowercase().replace(Regex("[.!?,'\"]+"), "").replace(Regex("\\s+"), " ").trim()
        val aliasTarget = when (rawLow) {
            "j", "jay" -> "jarvis"
            "t", "tee" -> "test"
            "qa", "q a", "qna", "q n a" -> "quiz n api"
            else -> rawLow
        }
        val qRaw = aliasTarget
        val qNorm = normalizeSessionToken(qRaw)
        if (qNorm.isEmpty()) return null
        val qTokens = qNorm.split(" ").filter { it.length >= 2 }.toSet()
        val all = listAgySessions()
        // 1. Exact raw or normalized match
        all.firstOrNull { it.name.equals(qRaw, ignoreCase = true) }?.let { return it }
        all.firstOrNull { normalizeSessionToken(it.name) == qNorm }?.let { return it }
        // 2. Substring match on normalized names ("quiz and api" -> "quiz n api", "quiz" -> "quiz n api")
        all.firstOrNull {
            val n = normalizeSessionToken(it.name)
            n.contains(qNorm) || qNorm.contains(n)
        }?.let { return it }
        // 3. Token overlap match (ignore tiny filler words)
        if (qTokens.isNotEmpty()) {
            val scored = all.map { s ->
                val sTokens = normalizeSessionToken(s.name).split(" ").filter { it.length >= 2 }.toSet()
                s to qTokens.intersect(sTokens).size
            }.filter { it.second > 0 }.sortedByDescending { it.second }
            if (scored.isNotEmpty() && (scored.size == 1 || scored[0].second > scored[1].second)) {
                return scored[0].first
            }
        }
        return null
    }

    fun upsertAgySession(
        name: String,
        command: String,
        repoPath: String,
        statusJsonPath: String,
        description: String,
        autoUpdateRule: String = DEFAULT_AGY_STATUS_RULE
    ): Boolean {
        val n = name.trim()
        val cmd = command.trim()
        if (n.isEmpty() || cmd.isEmpty()) return false
        val cv = ContentValues().apply {
            put("name", n)
            put("command", cmd)
            put("repo_path", repoPath.trim())
            put("status_json_path", statusJsonPath.trim())
            put("description", description.trim())
            put("auto_update_rule", autoUpdateRule.trim().ifBlank { DEFAULT_AGY_STATUS_RULE })
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict("agy_sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    fun deleteAgySession(name: String): Boolean =
        writableDatabase.delete("agy_sessions", "lower(name) = lower(?)", arrayOf(name.trim())) > 0

    // --- Termux Fast Commands (e.g. /usage, /goal) ---

    fun listFastCommands(): List<TermuxFastCommand> {
        val out = mutableListOf<TermuxFastCommand>()
        readableDatabase.rawQuery(
            "SELECT id, command, title, when_to_use, updated_at FROM termux_fast_commands ORDER BY command COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(TermuxFastCommand(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }

    fun upsertFastCommand(command: String, title: String, whenToUse: String): Boolean {
        val cmd = command.trim()
        if (cmd.isEmpty()) return false
        val cv = ContentValues().apply {
            put("command", cmd)
            put("title", title.trim().ifBlank { cmd })
            put("when_to_use", whenToUse.trim())
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict("termux_fast_commands", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    fun deleteFastCommand(command: String): Boolean =
        writableDatabase.delete("termux_fast_commands", "lower(command) = lower(?)", arrayOf(command.trim())) > 0

    // --- Selective Context Recall ---

    private fun extractKeywords(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), " ")
            .split(" ")
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .toSet()

    private fun scoreMatch(haystack: String, keywords: Set<String>, activePkg: String, itemPkg: String): Int {
        var score = 0
        val low = haystack.lowercase()
        if (activePkg.isNotBlank() && itemPkg.isNotBlank() && activePkg.equals(itemPkg, ignoreCase = true)) {
            score += 10
        }
        for (kw in keywords) {
            if (low.contains(kw)) score += 3
        }
        return score
    }

    /**
     * Builds a tiny, laser-focused context block for the CURRENT turn only:
     * active app playbook + top matching facts/recipes/lessons.
     */
    fun buildContextForTurn(activePkg: String, userText: String): String {
        val sb = StringBuilder()
        val keywords = extractKeywords(userText)

        // 1. Active app playbook (ALWAYS included when matching app is open, named in userText, OR music keywords appear!)
        val matchedPlaybooks = LinkedHashMap<String, BrainPlaybook>()
        getPlaybook(activePkg)?.let { matchedPlaybooks[it.packageName] = it }
        val musicKeywords = setOf(
            "play", "song", "songs", "music", "track", "tracks", "playlist", "playlists",
            "favorite", "favorites", "favourite", "favourites", "liked", "like", "unlike",
            "artist", "album", "mix", "radio", "queue", "lyrics", "shuffle", "repeat",
            "offline", "downloaded", "download", "history", "recent", "sleep", "skip", "rewind"
        )
        if (keywords.any { it in musicKeywords }) {
            getPlaybook("com.dtech.ourmusic")?.let { matchedPlaybooks[it.packageName] = it }
        }
        if (keywords.isNotEmpty()) {
            for (pb in listPlaybooks()) {
                if (pb.packageName in matchedPlaybooks) continue
                val lblLow = pb.appLabel.lowercase()
                val shortPkg = pb.packageName.substringAfterLast('.').lowercase()
                if (keywords.any { kw -> kw.length >= 4 && (lblLow.contains(kw) || shortPkg.contains(kw)) }) {
                    matchedPlaybooks[pb.packageName] = pb
                }
            }
        }
        if (matchedPlaybooks.isNotEmpty()) {
            sb.append("ACTIVE_APP_PLAYBOOK:\n")
            for (pb in matchedPlaybooks.values.take(2)) {
                sb.append("• [${pb.appLabel} / ${pb.packageName}]: ${pb.rules}\n")
            }
        }

        // 2. Top relevant facts (max 8; always include identity, preference, user, core — newest first!)
        val topFacts = listFacts(200)
            .map { f ->
                val sc = scoreMatch("${f.category} ${f.tags} ${f.content}", keywords, activePkg, f.tags)
                f to sc
            }
            .filter { it.second > 0 || it.first.category in setOf("user", "core", "identity", "preference") }
            .sortedWith(compareByDescending<Pair<BrainFact, Int>> { it.first.category in setOf("identity", "user") }.thenByDescending { it.first.updatedAt }.thenByDescending { it.second })
            .take(8)
            .map { it.first }
        if (topFacts.isNotEmpty()) {
            sb.append("RELEVANT_FACTS (newest overrides older!):\n")
            topFacts.forEach { f -> sb.append("• #${f.id} [${f.category}] ${f.content}\n") }
        }

        // 3. Top relevant recipes (max 3)
        val topRecipes = listRecipes(100)
            .map { r -> r to scoreMatch("${r.name} ${r.triggerText} ${r.steps} ${r.appPkg}", keywords, activePkg, r.appPkg) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(3)
            .map { it.first }
        if (topRecipes.isNotEmpty()) {
            sb.append("RELEVANT_RECIPES:\n")
            topRecipes.forEach { r -> sb.append("• ${r.name}: ${r.steps}\n") }
        }

        // 4. Top relevant lessons (max 4)
        val topLessons = listLessons(100)
            .map { l -> l to scoreMatch("${l.appPkg} ${l.mistake} ${l.fix}", keywords, activePkg, l.appPkg) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(4)
            .map { it.first }
        if (topLessons.isNotEmpty()) {
            sb.append("LESSONS_LEARNED:\n")
            topLessons.forEach { l -> sb.append("• Avoid: ${l.mistake} -> Do: ${l.fix}\n") }
        }

        // 5. Relevant Termux / Agy project sessions
        val sessions = listAgySessions()
        val userNorm = normalizeSessionToken(userText)
        if (sessions.isNotEmpty() && (activePkg == "com.termux" || keywords.any { it in setOf("agy", "session", "build", "commit", "project", "quiz", "api") } ||
                sessions.any { s ->
                    val sn = normalizeSessionToken(s.name)
                    sn.isNotEmpty() && userNorm.contains(sn)
                })) {
            sb.append("AGY_SESSIONS:\n")
            sessions.take(6).forEach { s ->
                sb.append("• ${s.name}: repo=${s.repoPath} status_json=${s.statusJsonPath} (${s.description.take(90)})\n")
            }
        }

        // 6. Termux fast slash commands (/usage, /goal, etc.)
        val fastCmds = listFastCommands()
        if (fastCmds.isNotEmpty() && (activePkg == "com.termux" || keywords.any {
                it in setOf("usage", "credit", "credits", "quota", "refresh", "goal", "slash", "agy", "termux", "command", "commands")
            })) {
            sb.append("TERMUX_FAST_COMMANDS:\n")
            fastCmds.forEach { fc ->
                sb.append("• ${fc.command} (${fc.title}): ${fc.whenToUse}\n")
            }
        }

        // 7. Compact learned User Vibe & top habit context
        val vibe = getVibeProfileMap()
        if (vibe.isNotEmpty()) {
            sb.append("USER_VIBE: ")
            sb.append(vibe.entries.joinToString(" | ") { "${it.key}=${it.value}" })
            sb.append('\n')
        }

        return sb.toString().trim()
    }

    fun search(query: String): String {
        val kws = extractKeywords(query)
        val qLow = query.trim().lowercase()
        val sb = StringBuilder()
        fun matches(hay: String): Boolean {
            val h = hay.lowercase()
            return qLow.isBlank() || h.contains(qLow) || (kws.isNotEmpty() && kws.any { h.contains(it) })
        }
        val pbs = listPlaybooks().filter { matches("${it.packageName} ${it.appLabel} ${it.rules}") }
        if (pbs.isNotEmpty()) {
            sb.append("Playbooks:\n")
            pbs.take(5).forEach { sb.append("- [${it.packageName}] ${it.appLabel}: ${it.rules}\n") }
        }
        val fs = listFacts(200).filter { matches("${it.category} ${it.tags} ${it.content}") }
        if (fs.isNotEmpty()) {
            sb.append("Facts:\n")
            fs.take(10).forEach { sb.append("- #${it.id} [${it.category}] ${it.content}\n") }
        }
        val rs = listRecipes(100).filter { matches("${it.name} ${it.triggerText} ${it.steps} ${it.appPkg}") }
        if (rs.isNotEmpty()) {
            sb.append("Recipes:\n")
            rs.take(6).forEach { sb.append("- #${it.id} ${it.name}: ${it.steps}\n") }
        }
        val ls = listLessons(100).filter { matches("${it.appPkg} ${it.mistake} ${it.fix}") }
        if (ls.isNotEmpty()) {
            sb.append("Lessons:\n")
            ls.take(6).forEach { sb.append("- #${it.id} [${it.appPkg}] ${it.mistake} -> ${it.fix}\n") }
        }
        return sb.toString().trim().ifEmpty { "No brain entries matched \"$query\"." }
    }

    fun getCountsSummary(): String =
        "${listPlaybooks().size} playbooks · ${listFacts(500).size} facts · ${listRecipes(200).size} recipes · ${listLessons(200).size} lessons"

    // --- Backup / Restore ---

    fun exportToJsonObject(): JsonObject = JsonObject().apply {
        add("playbooks", JsonArray().apply {
            listPlaybooks().forEach { p ->
                add(JsonObject().apply {
                    addProperty("package_name", p.packageName)
                    addProperty("app_label", p.appLabel)
                    addProperty("rules", p.rules)
                })
            }
        })
        add("facts", JsonArray().apply {
            listFacts(1000).forEach { f ->
                add(JsonObject().apply {
                    addProperty("category", f.category)
                    addProperty("content", f.content)
                    addProperty("tags", f.tags)
                })
            }
        })
        add("recipes", JsonArray().apply {
            listRecipes(500).forEach { r ->
                add(JsonObject().apply {
                    addProperty("name", r.name)
                    addProperty("trigger_text", r.triggerText)
                    addProperty("steps", r.steps)
                    addProperty("app_pkg", r.appPkg)
                })
            }
        })
        add("lessons", JsonArray().apply {
            listLessons(500).forEach { l ->
                add(JsonObject().apply {
                    addProperty("app_pkg", l.appPkg)
                    addProperty("mistake", l.mistake)
                    addProperty("fix", l.fix)
                })
            }
        })
        add("agy_sessions", JsonArray().apply {
            listAgySessions().forEach { s ->
                add(JsonObject().apply {
                    addProperty("name", s.name)
                    addProperty("command", s.command)
                    addProperty("repo_path", s.repoPath)
                    addProperty("status_json_path", s.statusJsonPath)
                    addProperty("description", s.description)
                    addProperty("auto_update_rule", s.autoUpdateRule)
                })
            }
        })
        add("termux_fast_commands", JsonArray().apply {
            listFastCommands().forEach { fc ->
                add(JsonObject().apply {
                    addProperty("command", fc.command)
                    addProperty("title", fc.title)
                    addProperty("when_to_use", fc.whenToUse)
                })
            }
        })
    }

    fun importFromJsonObject(obj: JsonObject): Int {
        var added = 0
        if (obj.has("playbooks") && obj.get("playbooks").isJsonArray) {
            for (el in obj.getAsJsonArray("playbooks")) {
                val o = el.asJsonObject
                if (upsertPlaybook(
                        o.get("package_name")?.asString.orEmpty(),
                        o.get("app_label")?.asString.orEmpty(),
                        o.get("rules")?.asString.orEmpty()
                    )
                ) added++
            }
        }
        if (obj.has("facts") && obj.get("facts").isJsonArray) {
            for (el in obj.getAsJsonArray("facts")) {
                val o = el.asJsonObject
                if (addFact(
                        o.get("content")?.asString.orEmpty(),
                        o.get("category")?.asString ?: "general",
                        o.get("tags")?.asString.orEmpty()
                    ) != -1L
                ) added++
            }
        }
        if (obj.has("recipes") && obj.get("recipes").isJsonArray) {
            for (el in obj.getAsJsonArray("recipes")) {
                val o = el.asJsonObject
                if (addRecipe(
                        o.get("name")?.asString.orEmpty(),
                        o.get("trigger_text")?.asString.orEmpty(),
                        o.get("steps")?.asString.orEmpty(),
                        o.get("app_pkg")?.asString.orEmpty()
                    ) != -1L
                ) added++
            }
        }
        if (obj.has("lessons") && obj.get("lessons").isJsonArray) {
            for (el in obj.getAsJsonArray("lessons")) {
                val o = el.asJsonObject
                if (addLesson(
                        o.get("app_pkg")?.asString.orEmpty(),
                        o.get("mistake")?.asString.orEmpty(),
                        o.get("fix")?.asString.orEmpty()
                    ) != -1L
                ) added++
            }
        }
        if (obj.has("agy_sessions") && obj.get("agy_sessions").isJsonArray) {
            for (el in obj.getAsJsonArray("agy_sessions")) {
                val o = el.asJsonObject
                if (upsertAgySession(
                        o.get("name")?.asString.orEmpty(),
                        o.get("command")?.asString.orEmpty(),
                        o.get("repo_path")?.asString.orEmpty(),
                        o.get("status_json_path")?.asString.orEmpty(),
                        o.get("description")?.asString.orEmpty(),
                        o.get("auto_update_rule")?.asString ?: DEFAULT_AGY_STATUS_RULE
                    )
                ) added++
            }
        }
        if (obj.has("termux_fast_commands") && obj.get("termux_fast_commands").isJsonArray) {
            for (el in obj.getAsJsonArray("termux_fast_commands")) {
                val o = el.asJsonObject
                if (upsertFastCommand(
                        o.get("command")?.asString.orEmpty(),
                        o.get("title")?.asString.orEmpty(),
                        o.get("when_to_use")?.asString.orEmpty()
                    )
                ) added++
            }
        }
        return added
    }

    companion object {
        private const val DB_NAME = "jarvis_brain.db"
        private const val DB_VERSION = 1
        private const val META_PREFS = "jarvis_brain_meta"
        private const val KEY_MIGRATED_NOTES = "migrated_legacy_notes_v1"
        private const val KEY_PLAYBOOK_VER = "default_playbook_ver"
        private const val CURRENT_PLAYBOOK_VER = 7

        const val DEFAULT_AGY_STATUS_RULE =
            "After every commit, build, or milestone, update {STATUS_JSON} with JSON keys: project, version, latest_commit, ci_status, current_goal, next_steps, known_bugs, apk_path, updated_at."

        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "have", "what", "when",
            "where", "your", "just", "into", "can", "you", "now", "are", "was", "but",
            "not", "all", "any", "how", "why", "will", "should", "could", "would"
        )

        @Volatile
        private var instance: BrainStore? = null

        fun get(context: Context): BrainStore {
            return instance ?: synchronized(this) {
                instance ?: BrainStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
