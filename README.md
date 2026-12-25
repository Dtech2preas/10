# Jarvis (`x24` v2) — Personal Android AI Phone Controller

A transparent, user-consented Android AI assistant built on Kotlin + a Cloudflare Worker (Workers AI) backend. No hidden monitoring, no background uploads, no Firebase relay.

## What Jarvis v2 Can Do
- **See & understand your screen layout:** Reads the live UI hierarchy via `AccessibilityService`, indexing every visible interactive element (`#1`, `#2`, ...) with role, label, view ID, and bounds.
- **On-demand visual screenshots:** Toggle **Attach Screenshot** (or let the agent call `take_screenshot`) on Android 11+ when a screen has custom canvas/graphics.
- **Act across apps:** Tap by element `#id`, tap by text, long-press, scroll/swipe, type into non-password input fields, press Enter/Submit, and trigger Home/Back/Recents/Quick Settings/Lock Screen.
- **Termux integration (`RUN_COMMAND`):** Open Termux or run approved shell commands and receive `stdout`, `stderr`, and `exit_code` back into the multi-step agent loop. Every Termux command displays an **Approve / Deny** card before running.
- **Notifications:** Read active/recent notifications and send direct replies (with confirmation).
- **Hardware & utilities:** Flashlight, volume, brightness, DND, auto-rotate, settings panels, alarms, timers, calendar events, media controls, clipboard, app launching, in-app search, URL opening, battery/device info, optional calls/SMS (always confirmed), and local editable memory notes.
- **Voice in & out:** Tap **Mic** for speech recognition; toggle **Voice Out** for spoken replies.

## Safety & Transparency
- Always shows a visible **foreground task notification** with a **Stop** button while executing multi-step tasks.
- Always asks explicit **Approve / Deny** confirmation before:
  - Running any Termux command
  - Sending SMS or placing phone calls
  - Replying to notifications
  - Tapping high-impact buttons (`Send`, `Delete`, `Pay`, `Buy`, `Transfer`, `Uninstall`, `Reset`, etc.)
- Blocks reading and auto-typing into password fields.
- Zero Firebase, zero remote command listener, zero decoy launcher.

## Setup

### 1. Choose Your AI Provider (No Worker Required!)
- **Google AI Studio (Default):** Grab an API key from Google AI Studio and paste it in **Jarvis → Config**. Default model is `gemini-2.5-flash` (cheap, fast, native screenshot vision, JSON mode), with quick presets for `gemini-2.5-flash-lite` and `gemini-2.5-pro`.
- **Azure AI / Azure OpenAI (Optional):** Select **Azure AI** in **Config**, paste your endpoint URL, API key, and deployment name.
- **Cloudflare Worker (Optional):** Paste `worker.js` into a Cloudflare Worker with a Workers AI binding named `AI` (and optional `API_TOKEN` secret), then select **Cloudflare Worker** in **Config**.

### 2. Build the APK
Push branch `jarvis-v2` (or trigger **Actions -> Android Build** via `workflow_dispatch`) to download the `x24-jarvis-v2-debug` APK artifact.

### 3. Configure on Your Phone
1. Open **Jarvis -> Config** and paste your Google AI Studio API key (or configure Azure / Worker).
2. Open **Jarvis -> Perms** and enable only the capabilities you want:
   - Accessibility Service (screen layout, taps, typing, on-demand screenshots)
   - Notification Reader (optional)
   - Termux `RUN_COMMAND` (optional)
   - Microphone / Modify System Settings / DND / Phone / SMS (optional)

### 4. One-Time Termux Setup (Optional)
Run inside Termux once (also copyable inside **Jarvis -> Perms**):
```bash
mkdir -p ~/.termux && grep -qxF 'allow-external-apps = true' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps = true' >> ~/.termux/termux.properties && termux-reload-settings
```

## Architecture
- `agent/AgentModels.kt` — Typed models for tool calls, results, screen snapshots, config, and timeline cards
- `agent/AgentClient.kt` — OkHttp client for `/v1/agent` and `/v1/tts`
- `agent/AgentOrchestrator.kt` — Multi-step **Observe -> Think -> Confirm -> Act -> Re-observe** loop
- `agent/SafetyGate.kt` — Confirmation gate for Termux, calls, SMS, replies, and high-impact taps
- `agent/ToolRegistry.kt` — Typed tool dispatcher across Android APIs and Termux
- `agent/TermuxBridge.kt` / `TermuxResultReceiver.kt` — Official Termux `RUN_COMMAND` integration
- `agent/LocalMemoryStore.kt` — On-device config & editable memory notes
- `services/x24AccessibilityService.kt` — Indexed layout capture, gestures, and on-demand screenshots
- `services/x24NotificationService.kt` — Notification reading and `RemoteInput` replies
- `services/AgentForegroundService.kt` — Visible ongoing task indicator with Stop button
- `commands/CommandManager.kt` — Hardware, settings, app launching, media, alarm/timer, clipboard, comms
- `MainActivity.kt`, `SettingsActivity.kt`, `PermissionsActivity.kt`, `ui/TimelineAdapter.kt` — Material 3 dark UI
