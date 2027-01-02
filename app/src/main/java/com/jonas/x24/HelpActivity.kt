package com.jonas.x24

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.TextInputEditText

/**
 * Searchable cheat sheet of every Jarvis feature, voice trigger, $0 shortcut, and mode.
 */
class HelpActivity : AppCompatActivity() {

    private data class HelpSection(val title: String, val items: List<String>)

    private val sections = listOf(
        HelpSection(
            "Wake & Voice Triggers",
            listOf(
                "• \"Hey Jarvis\" / \"Jarvis\" — ultra-light offline wake word (enable in Config with free Picovoice AccessKey).",
                "• Double-tap Volume Up — opens mic from any app (0% battery, works even with Bubble OFF).",
                "• Shake phone — opens mic ONLY when the floating Bubble is visible on screen.",
                "• \"stop\" / \"cancel\" / \"quiet\" — immediately halts the current task ($0).",
                "• \"help\" / \"what can you do\" — opens this guide."
            )
        ),
        HelpSection(
            "D-TECH Music (100% Headless, Zero Screen Takeover)",
            listOf(
                "• \"play [song/artist]\" — searches offline library first, then streams.",
                "• \"play my favorites\" / \"play liked songs\" / \"play any song in my favorite\" — plays your liked tracks.",
                "• \"list my playlists\" / \"what playlists do I have\" — reads all saved playlists.",
                "• \"play playlist [name]\" / \"play my [name] playlist\" — plays a specific playlist.",
                "• \"create playlist [name]\" / \"add this to playlist [name]\" — manages playlists.",
                "• \"play songs by [artist]\" / \"play [artist] radio\" / \"artist radio\" — starts Artist Radio.",
                "• \"play my [name] mix\" / \"play offline\" / \"play most played\" / \"music history\".",
                "• \"like this song\" / \"unlike this song\" / \"lyrics\" / \"whats playing\".",
                "• \"queue [song]\" / \"show queue\" / \"clear queue\" / \"toggle shuffle\" / \"repeat one/all/off\".",
                "• \"sleep timer 20 minutes\" / \"cancel sleep timer\" / \"skip ahead 30 seconds\" / \"rewind 15 seconds\".",
                "• \"download this song\" / \"shared queue status\" / \"add this to shared queue\"."
            )
        ),
        HelpSection(
            "Instant $0 Device Controls",
            listOf(
                "• \"volume up/down/mute/max\" or \"volume 50\" / \"set volume to 50%\".",
                "• \"brightness up/down/max/min\", \"dim screen\", or \"brightness 40\".",
                "• \"dnd on/off\", \"auto rotate on/off\", \"flashlight on/off\", \"battery saver\".",
                "• \"lock screen\", \"go home\", \"go back\", \"recents\", \"quick settings\", \"open notifications\".",
                "• \"wifi settings\", \"bluetooth settings\", \"display/sound/battery/location settings\".",
                "• \"set timer 5 minutes\", \"30 second timer\", \"set alarm for 6:30 am\".",
                "• \"best time to wake up\" / \"wake me up in 5 cycles\" (90-min sleep cycles).",
                "• \"study mode\", \"night mode\", \"morning reset\", \"run routine [name]\"."
            )
        ),
        HelpSection(
            "Daily Awareness & Iron Man Companion (24/7 in Accessibility)",
            listOf(
                "• \"brief me\" / \"daily briefing\" — time, date, battery, weather, calendar, notifications, goal.",
                "• Unplug-to-Brief — unplugging between 05:00–11:00 speaks your morning briefing automatically.",
                "• \"weather\" / \"will it rain?\" — live Open-Meteo forecast (zero API key).",
                "• \"my schedule\" / \"schedule tomorrow\" + automatic 10-min pre-event alerts.",
                "• \"phone temp\" / \"vitals\" / \"storage\" / \"ram\" + automatic ≥40°C / ≥44°C heat warnings.",
                "• \"read my notifications\" / \"any messages\" / \"clear notifications\".",
                "• Screen Co-Pilot modes (Off / Subtle / Active / Chatty) — Chatty speaks directly (no popup toast!).",
                "• Personality tones: \"be witty\", \"be warm\", \"be tactical\", \"short mode\".",
                "• Auto Headphone Companion & Smart Clipboard (\"open copied link\", \"save copied link\", \"call it\").",
                "• \"screen time\" / \"my vibe\" + Jarvis → Brain → Vibe & Habits tab (mute Co-Pilot per app)."
            )
        ),
        HelpSection(
            "Calls, Escalating Alarms & Focus Mode",
            listOf(
                "• Incoming calls announced aloud (VIP-aware, respects DND unless VIP).",
                "• \"answer\" / \"decline\" / \"decline and text [message]\" / \"busy text\" / \"call back\".",
                "• \"missed calls\" / \"callback list\" / \"vip [name or number]\".",
                "• Escalating Alarm Guardian — steps up volume/vibrate at 45s / 90s / 150s (+ optional backup SMS).",
                "• \"I'm up\" / \"stop alarm\" — disarms Alarm Guardian immediately.",
                "• \"focus for 45 minutes\" / \"stop focus\" / \"focus status\" — DND + auto-text + catch-up summary."
            )
        ),
        HelpSection(
            "Notes, Expense Vault & Screen Reading",
            listOf(
                "• \"note that [text]\" / \"remember that [text]\" / \"my notes\" (+ automatic 2h loop check-in!).",
                "• \"spent 120 on food\" / \"how much did I spend today\" / \"how much did I spend this week\".",
                "• \"saved links\" / \"find link [query]\".",
                "• \"summarize this\" / \"TL;DR\" / \"read this page\" — 2–3 spoken sentence summary of current screen.",
                "• \"read clipboard\" / \"clear clipboard\"."
            )
        ),
        HelpSection(
            "Smart Web Agent v3 (3-Tab Pool + Search + PDF + Proof)",
            listOf(
                "• Built-in web_search (DuckDuckGo/Bing) — instant clean top 8 hits + URLs (~500ms, no Google JS stall!).",
                "• Multi-tab headless WebView pool (3 slots) — inspects 3 results simultaneously in parallel.",
                "• Reader Mode + Auto-Follow subpages — strips ads/menus and checks /contact, /about, /hours automatically.",
                "• PDF Reader (web_pdf) — downloads & extracts readable text from PDF links.",
                "• Saved Web Recipes & Proof Screenshots — auto-saves timestamped PNG receipts to Documents/JarvisProofs/.",
                "• \"watch [url] for changes\" / \"stop watching [url]\" — $0 background webpage update alerts."
            )
        ),
        HelpSection(
            "Voice, Reliability & Termux/Agy v4.2",
            listOf(
                "• Streaming Azure OpenAI SSE -> Azure Neural TTS + expressive SSML styles + 0ms local PCM reply cache!",
                "• True barge-in — double-tap Volume Up or say \"Hey Jarvis\" to cut speech off instantly and listen.",
                "• WorkManager Daily Scheduler + Reboot-safe Reminders (HyperOS-proof!).",
                "• Battery/Thermal auto-throttle — turns Real-Time OFF & slows web watches when <20% or >=40°C.",
                "• Weekly rolling Brain backups (\"backup brain\" anytime, keeps last 5 snapshots).",
                "• \"morning dev\", \"end of day\", \"deep work\" — Voice Macro Chains (\"list macros\").",
                "• Agy Sessions screen now shows live ACTIVE (PID) / IDLE chips + Git, /usage & Stop buttons.",
                "• Chess Board Parser (FEN + turn + auto game-over completion & Real-Time shutoff!)."
            )
        ),
        HelpSection(
            "TTS → MP3 Studio (v4.3)",
            listOf(
                "• Tap the 🎙 TTS→MP3 pill on the home screen (or say \"open tts studio\" / \"text to mp3\").",
                "• Paste plain text OR SRT subtitles (00:00:00,000 --> 00:00:05,500) — or import a .txt/.srt file.",
                "• Pick any Azure Neural voice (your current Jarvis voice is the default) and a speed.",
                "• \"Match subtitle timing\" inserts silence so every line starts on its timestamp, and auto speeds up a line that is too long for its slot.",
                "• The finished .mp3 is saved straight into your Downloads folder."
            )
        ),
        HelpSection(
            "Daily Life & Productivity Pack (v4.2)",
            listOf(
                "• \"summarize my chats\" / \"chat digest\" — grouped unread WhatsApp/Telegram/SMS summary.",
                "• \"idea: [text]\" / \"dump thought: [text]\" / \"review my ideas\" — voice journal & idea inbox.",
                "• \"add milk to shopping list\" / \"show shopping list\" / \"check off milk\" / todo lists.",
                "• \"water reminder every 2 hours\" / \"log workout\" / \"streak status\" — habits & streaks.",
                "• \"set this wifi as study\" / \"set this wifi as home\" / \"wifi rules\" — auto DND/volume by Wi-Fi.",
                "• \"save Mom as 0821234567\" / \"call Mom\" / \"my contacts\" — contact nicknames.",
                "• \"set budget 2500\" — categorized expenses (food/transport/data/bills) + 80%/100% alerts.",
                "• \"in termux be tactical\" / \"app tones\" — per-app & headphones personality/SSML overrides."
            )
        ),
        HelpSection(
            "Termux & Agy Project Sessions",
            listOf(
                "• \"RUN J\" (jarvis), \"RUN T\" (test), \"RUN QA\" / \"RUN Q&A\" / \"open qna\" (quiz n api).",
                "• Opens plain Termux in a NEW tab without overwriting active sessions (re-attaches if already running).",
                "• Agy Session Mode automatically relays messages via agy_send and waits via agy_read_output.",
                "• \"exit agy mode\" / \"stop agy\" / \"leave session\" — exits supervision mode.",
                "• Add more sessions or slash commands (/usage, /goal) in Config → Termux / Agy."
            )
        )
    )

    private lateinit var llSections: LinearLayout
    private lateinit var etSearch: TextInputEditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        llSections = findViewById(R.id.llHelpSections)
        etSearch = findViewById(R.id.etHelpSearch)
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = render(s?.toString().orEmpty())
        })
        render("")
    }

    private fun render(query: String) {
        val q = query.trim().lowercase()
        llSections.removeAllViews()
        var shown = 0
        for (sec in sections) {
            val matched = if (q.isEmpty()) sec.items else sec.items.filter {
                it.lowercase().contains(q) || sec.title.lowercase().contains(q)
            }
            if (matched.isEmpty()) continue
            shown++
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(28, 22, 28, 22)
                setBackgroundColor(Color.parseColor("#1E293B"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }
            card.addView(TextView(this).apply {
                text = sec.title
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#22D3EE"))
                setPadding(0, 0, 0, 10)
            })
            card.addView(TextView(this).apply {
                text = matched.joinToString("\n")
                textSize = 13f
                setLineSpacing(4f, 1.15f)
                setTextColor(Color.parseColor("#E2E8F0"))
            })
            llSections.addView(card)
        }
        if (shown == 0) {
            llSections.addView(TextView(this).apply {
                text = "No commands matched \"$query\"."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(8, 24, 8, 24)
            })
        }
    }
}
