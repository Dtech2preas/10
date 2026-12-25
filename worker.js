/**
 * Jarvis (x24 v2) Cloudflare Worker Backend
 *
 * Bindings:
 *   - env.AI       : Cloudflare Workers AI binding (required)
 *   - env.API_TOKEN: Optional Bearer secret to protect your Worker endpoint
 *   - env.AZURE    : Optional Azure Speech API key for /v1/tts
 *
 * Endpoints:
 *   - POST /v1/agent  -> Structured JSON tool-calling agent step (supports optional vision screenshot)
 *   - POST /v1/tts    -> Optional Azure neural TTS audio proxy
 *   - GET  /health    -> Health check
 */

const DEFAULT_TEXT_MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast";
const DEFAULT_VISION_MODEL = "@cf/meta/llama-3.2-11b-vision-instruct";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

const TOOL_SCHEMA_DOC = `AVAILABLE TOOLS (return inside "tool_calls"):
Screen perception & UI navigation:
- read_screen {} -> Capture fresh indexed UI element list (#1, #2...) with bounds and IDs.
- take_screenshot {} -> Request a one-shot screenshot for visual inspection on the next step.
- tap_element {"id": number} -> PREFERRED. Tap an element from the latest screen list by #id.
- tap_text {"text": string} -> Tap a visible button/label matching text.
- tap_coords {"x": number, "y": number} -> Tap raw screen pixels if needed.
- long_press {"id"?: number, "text"?: string, "x"?: number, "y"?: number}
- input_text {"text": string, "id"?: number} -> Type into focused or specified input (never password fields).
- press_enter {} -> Trigger IME Enter/Search/Send.
- scroll {"direction": "UP"|"DOWN"|"LEFT"|"RIGHT"}
- swipe {"direction": "UP"|"DOWN"|"LEFT"|"RIGHT"}
- global_action {"action": "HOME"|"BACK"|"RECENTS"|"NOTIFICATIONS"|"QUICK_SETTINGS"|"LOCK_SCREEN"}

Termux (user always approves every command on-device):
- open_termux {} -> Bring Termux to the foreground.
- run_termux {"command": string, "workdir"?: string, "background"?: boolean} -> Run a shell command via Termux RUN_COMMAND and receive stdout/stderr/exit_code.

Apps & web:
- open_app {"name": string}
- list_apps {}
- search_app {"app": "youtube"|"maps"|"play"|"web"|string, "query": string}
- open_url {"url": string}

Notifications (replies require user approval):
- read_notifications {}
- reply_notification {"index": number, "text": string}

Device & utilities:
- set_flashlight {"on": boolean}
- set_volume {"action"?: "UP"|"DOWN"|"MAX"|"MUTE", "percent"?: number}
- set_brightness {"action"?: "UP"|"DOWN"|"MAX"|"MIN", "percent"?: number}
- toggle_dnd {"on": boolean}
- toggle_rotate {"on": boolean}
- open_settings {"panel": "wifi"|"bluetooth"|"mobile_data"|"display"|"sound"|"accessibility"|"notifications"|"dnd"|"write_settings"|"apps"|"battery"|"location"|"main"}
- media_control {"action": "PLAY_PAUSE"|"NEXT"|"PREVIOUS"|"STOP"}
- set_alarm {"hour": number, "minute": number, "message"?: string}
- set_timer {"seconds": number, "message"?: string}
- create_calendar_event {"title": string, "description"?: string}
- open_camera {}
- clipboard_get {}
- clipboard_set {"text": string}
- make_call {"number": string} (user approval required)
- send_sms {"to": string, "message": string} (user approval required)
- get_device_status {}
- get_location {}
- remember_note {"note": string} -> Save a helpful user preference or app layout tip locally.
- wait {"seconds": number}`;

function buildSystemPrompt(screenContext, deviceStatus, memoryNotes) {
  return `You are Jarvis (x24 v2), a sharp, helpful, transparent personal AI assistant running directly on the user's Android phone.

BEHAVIOR:
- Respond ONLY with a valid JSON object matching this exact schema (no markdown fences, no extra text):
  {"reply": "short human response", "tool_calls": [{"name": "tool_name", "args": {...}}], "done": boolean}
- Set "done": false when returning tool_calls whose results you need to inspect on the next step.
- Set "done": true and "tool_calls": [] once the task is complete or you only need to answer/ask the user.
- Prefer tap_element with the #id from SCREEN_CONTEXT instead of guessing raw coordinates.
- If a password field appears, never ask to type into it or extract it; let the user enter passwords themselves.
- Keep "reply" concise and natural (good for reading aloud).
- For Termux tasks, run clean, minimal, non-destructive shell commands and inspect exit_code/stdout/stderr on the next step.
- If a user denies a confirmation card, respect the decision and do not retry it unless asked again.

${TOOL_SCHEMA_DOC}

DEVICE_STATUS:
${deviceStatus || "(unavailable)"}

MEMORY_NOTES:
${memoryNotes || "(none yet)"}

CURRENT_SCREEN_CONTEXT:
${screenContext || "(unavailable)"}`;
}

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json", ...CORS_HEADERS },
  });
}

function checkAuth(request, env) {
  if (!env.API_TOKEN) return true;
  const header = request.headers.get("Authorization") || "";
  return header === `Bearer ${env.API_TOKEN}`;
}

export function extractStructuredJson(rawText) {
  if (typeof rawText !== "string") {
    return { reply: String(rawText || ""), tool_calls: [], done: true };
  }
  const trimmed = rawText.trim();

  const tryParse = (candidate) => {
    try {
      const obj = JSON.parse(candidate);
      if (obj && typeof obj === "object") {
        const calls = Array.isArray(obj.tool_calls)
          ? obj.tool_calls
              .filter((c) => c && typeof c.name === "string" && c.name.trim())
              .map((c, idx) => ({
                id: typeof c.id === "string" ? c.id : `call_${Date.now()}_${idx}`,
                name: c.name.trim(),
                args: c.args && typeof c.args === "object" && !Array.isArray(c.args) ? c.args : {},
              }))
          : [];
        return {
          reply: typeof obj.reply === "string" ? obj.reply.trim() : "",
          tool_calls: calls,
          done: typeof obj.done === "boolean" ? obj.done : calls.length === 0,
        };
      }
    } catch (_) {
      return null;
    }
    return null;
  };

  // 1. Direct JSON
  let parsed = tryParse(trimmed);
  if (parsed) return parsed;

  // 2. Markdown fenced JSON block
  const fenced = trimmed.match(/```(?:json)?\s*([\s\S]*?)```/i);
  if (fenced) {
    parsed = tryParse(fenced[1].trim());
    if (parsed) return parsed;
  }

  // 3. First {...} object span
  const first = trimmed.indexOf("{");
  const last = trimmed.lastIndexOf("}");
  if (first >= 0 && last > first) {
    parsed = tryParse(trimmed.slice(first, last + 1));
    if (parsed) return parsed;
  }

  // Fallback: plain conversational text with no tools
  return { reply: trimmed, tool_calls: [], done: true };
}

async function handleTts(body, env) {
  const text = String(body.tts_text || "").slice(0, 450);
  const voice = String(body.voice || "en-US-AndrewMultilingualNeural");
  if (!text) return jsonResponse({ error: "Missing tts_text" }, 400);
  if (!env.AZURE) return jsonResponse({ error: "AZURE secret is not configured." }, 501);

  const safeText = text
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
  const ssml = `<speak version='1.0' xml:lang='en-US'><voice xml:lang='en-US' xml:gender='Male' name='${voice}'>${safeText}</voice></speak>`;

  const ttsRes = await fetch("https://eastus.tts.speech.microsoft.com/cognitiveservices/v1", {
    method: "POST",
    headers: {
      "Ocp-Apim-Subscription-Key": env.AZURE,
      "Content-Type": "application/ssml+xml",
      "X-Microsoft-OutputFormat": "audio-16khz-128kbitrate-mono-mp3",
      "User-Agent": "Jarvis-x24-v2",
    },
    body: ssml,
  });

  if (!ttsRes.ok) {
    const errText = await ttsRes.text();
    return jsonResponse({ error: `Azure TTS error ${ttsRes.status}: ${errText}` }, 502);
  }

  return new Response(await ttsRes.arrayBuffer(), {
    headers: { "Content-Type": "audio/mpeg", ...CORS_HEADERS },
  });
}

async function handleAgent(body, env) {
  if (!env.AI) {
    return jsonResponse({ error: "Workers AI binding (env.AI) is not configured." }, 500);
  }

  const hasImage = typeof body.screenshot_base64 === "string" && body.screenshot_base64.length > 0;
  const model = body.model || (hasImage ? DEFAULT_VISION_MODEL : DEFAULT_TEXT_MODEL);

  const systemPrompt = buildSystemPrompt(
    body.screen_context || "",
    body.device_status || "",
    body.memory || ""
  );

  const incoming = Array.isArray(body.messages)
    ? body.messages
    : body.prompt
      ? [{ role: "user", content: String(body.prompt) }]
      : [];

  const messages = [
    { role: "system", content: systemPrompt },
    ...incoming
      .filter((m) => m && (m.role === "user" || m.role === "assistant") && typeof m.content === "string")
      .map((m) => ({ role: m.role, content: m.content })),
  ];

  // Attach screenshot to the latest user turn when present
  const aiInput = { messages, stream: false, max_tokens: 700 };
  if (hasImage) {
    const rawB64 = body.screenshot_base64.replace(/^data:image\/\w+;base64,/, "");
    aiInput.image = Array.from(Uint8Array.from(atob(rawB64), (c) => c.charCodeAt(0)));
  }

  const aiResp = await env.AI.run(model, aiInput);
  const rawText = typeof aiResp === "string" ? aiResp : aiResp?.response ?? "";
  return jsonResponse(extractStructuredJson(rawText));
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return new Response(null, { headers: CORS_HEADERS });
    }

    if (request.method === "GET" && (url.pathname === "/health" || url.pathname === "/")) {
      return jsonResponse({ ok: true, service: "jarvis-x24-v2" });
    }

    if (request.method !== "POST") {
      return jsonResponse({ error: "Method not allowed" }, 405);
    }

    if (!checkAuth(request, env)) {
      return jsonResponse({ error: "Unauthorized" }, 401);
    }

    try {
      const body = await request.json();

      if (url.pathname === "/v1/tts" || body.tts_text) {
        return await handleTts(body, env);
      }

      // /v1/agent or legacy POST /
      return await handleAgent(body, env);
    } catch (e) {
      return jsonResponse({ error: e?.message || "Internal error" }, 500);
    }
  },
};
