package com.jonas.x24

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.jonas.x24.agent.TermuxBridge
import com.jonas.x24.services.x24AccessibilityService
import com.jonas.x24.services.x24NotificationService

class PermissionsActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var termux: TermuxBridge

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { renderRows() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)

        container = findViewById(R.id.containerPerms)
        termux = TermuxBridge(this)

        val snippetView = findViewById<TextView>(R.id.tvTermuxSnippet)
        snippetView.text = TermuxBridge.SETUP_SNIPPET

        findViewById<MaterialButton>(R.id.btnCopyTermuxSnippet).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Termux Setup", TermuxBridge.SETUP_SNIPPET))
            Toast.makeText(this, "Copied Termux setup command.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        renderRows()
    }

    private fun renderRows() {
        container.removeAllViews()

        addRow(
            title = "Accessibility Service",
            desc = "Reads current screen layout, takes on-demand screenshots, and taps/types when asked.",
            granted = x24AccessibilityService.instance != null,
            actionLabel = "Open Settings"
        ) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        addRow(
            title = "Floating Bubble (Draw Over Apps)",
            desc = "Lets Jarvis float a draggable voice orb over any app so you aren't limited to the main screen.",
            granted = Settings.canDrawOverlays(this),
            actionLabel = "Allow"
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(Uri.parse("package:$packageName"))
            )
        }

        addRow(
            title = "Notification Reader",
            desc = "Lets Jarvis read and reply to notifications (replies require your confirmation).",
            granted = x24NotificationService.instance != null,
            actionLabel = "Open Settings"
        ) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        val termuxReady = termux.isTermuxInstalled() && termux.hasRunCommandPermission()
        addRow(
            title = "Termux RUN_COMMAND",
            desc = if (termux.isTermuxInstalled())
                "Lets Jarvis run approved Termux commands and read stdout/stderr back."
            else "Install Termux first to enable command execution.",
            granted = termuxReady,
            actionLabel = if (termux.hasRunCommandPermission()) "Ready" else "Grant"
        ) {
            permLauncher.launch(arrayOf(TermuxBridge.TERMUX_PERMISSION))
        }

        addRow(
            title = "Microphone (Voice Input)",
            desc = "Used only when you tap the Mic button.",
            granted = hasPerm(Manifest.permission.RECORD_AUDIO),
            actionLabel = "Grant"
        ) {
            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }

        addRow(
            title = "Modify System Settings",
            desc = "Needed for direct brightness and auto-rotate changes.",
            granted = Settings.System.canWrite(this),
            actionLabel = "Open Settings"
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                    .setData(Uri.parse("package:$packageName"))
            )
        }

        val pm = getSystemService(PowerManager::class.java)
        val batteryUnrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        addRow(
            title = "Keep Alive (Battery Unrestricted)",
            desc = "Stops Android / OEM battery savers from killing Jarvis and disabling Accessibility in the background.",
            granted = batteryUnrestricted,
            actionLabel = "Allow"
        ) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        addRow(
            title = "Xiaomi / HyperOS Keep-Alive Checklist",
            desc = "In App Info: enable Autostart, set Battery Saver to 'No restrictions', and Lock Jarvis in Recents so HyperOS never disconnects Accessibility.",
            granted = batteryUnrestricted && x24AccessibilityService.instance != null,
            actionLabel = "App Info"
        ) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        val nm = getSystemService(NotificationManager::class.java)
        addRow(
            title = "Do Not Disturb Control",
            desc = "Allows toggling Do Not Disturb mode on request.",
            granted = nm?.isNotificationPolicyAccessGranted == true,
            actionLabel = "Open Settings"
        ) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addRow(
                title = "Show Active Task Notice",
                desc = "Displays the visible progress bar and Stop button while Jarvis runs.",
                granted = hasPerm(Manifest.permission.POST_NOTIFICATIONS),
                actionLabel = "Grant"
            ) {
                permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        }

        addRow(
            title = "Calendar (Schedule & Alerts)",
            desc = "Lets Jarvis read today's/tomorrow's schedule and alert you 10 minutes before events.",
            granted = hasPerm(Manifest.permission.READ_CALENDAR),
            actionLabel = "Grant"
        ) {
            permLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
        }

        addRow(
            title = "Optional: Phone, Calls, Contacts, SMS & Location",
            desc = "Needed for caller announcements, voice answer/decline, busy SMS replies, and location lookup.",
            granted = hasPerm(Manifest.permission.CALL_PHONE) &&
                hasPerm(Manifest.permission.SEND_SMS) &&
                hasPerm(Manifest.permission.READ_PHONE_STATE) &&
                hasPerm(Manifest.permission.ANSWER_PHONE_CALLS) &&
                hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION),
            actionLabel = "Grant"
        ) {
            permLauncher.launch(
                arrayOf(
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.SEND_SMS,
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.ANSWER_PHONE_CALLS,
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
        }
    }

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun addRow(
        title: String,
        desc: String,
        granted: Boolean,
        actionLabel: String,
        onClick: () -> Unit
    ) {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
            radius = 24f
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.surface_dark))
            strokeWidth = 2
            strokeColor = ContextCompat.getColor(
                context,
                if (granted) R.color.accent_green else R.color.divider
            )
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 26, 32, 26)
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 16
            }
        }

        val tvTitle = TextView(this).apply {
            text = (if (granted) "ON  " else "OFF  ") + title
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (granted) R.color.accent_green else R.color.text_primary
                )
            )
        }

        val tvDesc = TextView(this).apply {
            text = desc
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        }

        info.addView(tvTitle)
        info.addView(tvDesc)

        val btn = MaterialButton(this).apply {
            text = if (granted) "Manage" else actionLabel
            textSize = 11f
            setOnClickListener { onClick() }
        }

        row.addView(info)
        row.addView(btn)
        card.addView(row)
        container.addView(card)
    }
}
