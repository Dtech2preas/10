// Jarvis Smart Web Agent Bridge
// Derived from Dtech2preas/webview-apps (recorder.js, replayer.js, verifier.js):
//   - Shadow DOM piercer
//   - Stable selector priority (id -> data-testid -> unique name -> aria-label -> placeholder -> CSS path)
//   - Structured DOM extraction & page state verifier (ready / loading / login / challenge / rate_limit)
(function () {
    function findAllShadowRoots(root, roots) {
        roots = roots || [];
        if (!root) return roots;
        if (root.shadowRoot) {
            roots.push(root.shadowRoot);
            findAllShadowRoots(root.shadowRoot, roots);
        }
        var children = root.children || [];
        for (var i = 0; i < children.length; i++) {
            findAllShadowRoots(children[i], roots);
        }
        return roots;
    }

    function allRoots() {
        return [document].concat(findAllShadowRoots(document.documentElement, []));
    }

    function queryAllDeep(selector) {
        var roots = allRoots();
        var out = [];
        for (var i = 0; i < roots.length; i++) {
            try {
                var list = roots[i].querySelectorAll(selector);
                for (var j = 0; j < list.length; j++) out.push(list[j]);
            } catch (e) {}
        }
        return out;
    }

    function getStableSelector(el) {
        if (!el || el.nodeType !== 1) return "";
        if (el.id && !/\d/.test(el.id)) return "#" + el.id;
        var dataAttrs = ["data-testid", "data-test-id", "data-qa", "data-cy", "data-automation-id", "data-component"];
        for (var i = 0; i < dataAttrs.length; i++) {
            var a = dataAttrs[i];
            if (el.hasAttribute(a)) {
                var sel = "[" + a + '="' + el.getAttribute(a).replace(/"/g, '\\"') + '"]';
                if (queryAllDeep(sel).length === 1) return sel;
            }
        }
        if (el.name && document.getElementsByName(el.name).length === 1) {
            return '[name="' + el.name.replace(/"/g, '\\"') + '"]';
        }
        if (el.getAttribute && el.hasAttribute("aria-label")) {
            var al = '[aria-label="' + el.getAttribute("aria-label").replace(/"/g, '\\"') + '"]';
            if (queryAllDeep(al).length === 1) return al;
        }
        if (el.placeholder) {
            var ph = '[placeholder="' + el.placeholder.replace(/"/g, '\\"') + '"]';
            if (queryAllDeep(ph).length === 1) return ph;
        }
        var path = [];
        var cur = el;
        while (cur && cur.nodeType === 1 && path.length < 6) {
            var tag = cur.nodeName.toLowerCase();
            if (cur.id && !/\d/.test(cur.id)) {
                path.unshift("#" + cur.id);
                break;
            }
            var sib = cur, nth = 1;
            while ((sib = sib.previousElementSibling)) {
                if (sib.nodeName.toLowerCase() === tag) nth++;
            }
            if (nth > 1) tag += ":nth-of-type(" + nth + ")";
            path.unshift(tag);
            cur = cur.parentElement;
        }
        return path.join(" > ");
    }

    function detectState() {
        var text = ((document.body && document.body.innerText) || "").toLowerCase();
        if (document.readyState !== "complete") return "loading";
        if (
            text.indexOf("verify you are human") !== -1 ||
            text.indexOf("are you a robot") !== -1 ||
            queryAllDeep('iframe[src*="recaptcha"], iframe[src*="hcaptcha"], iframe[src*="turnstile"], .cf-turnstile').length > 0
        ) {
            return "challenge";
        }
        if (text.indexOf("too many requests") !== -1 || text.indexOf("rate limit") !== -1) {
            return "rate_limit";
        }
        var pwFields = queryAllDeep('input[type="password"]');
        if (pwFields.length > 0 && (text.indexOf("sign in") !== -1 || text.indexOf("log in") !== -1 || text.indexOf("login") !== -1)) {
            return "login_required";
        }
        return "ready";
    }

    function findTarget(target) {
        if (!target) return null;
        // 1. Try CSS selector across Shadow DOMs
        var matches = queryAllDeep(target);
        if (matches.length > 0) return matches[0];
        // 2. Fallback: exact/substring visible text or aria-label/placeholder
        var tLow = target.toLowerCase().trim();
        var candidates = queryAllDeep("button, a, input, textarea, select, [role='button'], [role='link']");
        var best = null;
        for (var i = 0; i < candidates.length; i++) {
            var el = candidates[i];
            var lbl = ((el.innerText || el.value || el.getAttribute("aria-label") || el.placeholder || "") + "").toLowerCase().trim();
            if (!lbl) continue;
            if (lbl === tLow) return el;
            if (!best && lbl.indexOf(tLow) !== -1) best = el;
        }
        return best;
    }

    window.JarvisWebAgent = {
        inspect: function () {
            var state = detectState();
            var rawText = ((document.body && document.body.innerText) || "").replace(/\s+/g, " ").trim().slice(0, 4200);
            var inputs = [];
            var inputEls = queryAllDeep("input:not([type='hidden']), textarea, select");
            for (var i = 0; i < inputEls.length && inputs.length < 20; i++) {
                var inp = inputEls[i];
                var t = (inp.type || inp.tagName || "").toLowerCase();
                if (t === "password") {
                    inputs.push({ type: "password", label: inp.placeholder || inp.name || "Password", selector: getStableSelector(inp) });
                    continue;
                }
                inputs.push({
                    type: t,
                    label: (inp.placeholder || inp.getAttribute("aria-label") || inp.name || "").slice(0, 60),
                    selector: getStableSelector(inp)
                });
            }
            var actions = [];
            var actEls = queryAllDeep("button, a[href], [role='button']");
            for (var j = 0; j < actEls.length && actions.length < 28; j++) {
                var el = actEls[j];
                var txt = ((el.innerText || el.getAttribute("aria-label") || "") + "").replace(/\s+/g, " ").trim();
                if (!txt || txt.length > 70) continue;
                var item = { label: txt, selector: getStableSelector(el) };
                if (el.href && /^https?:\/\//i.test(el.href) && el.href.length <= 220) {
                    item.href = el.href;
                }
                actions.push(item);
            }
            return JSON.stringify({
                state: state,
                readyState: document.readyState,
                textLen: rawText.length,
                title: document.title || "",
                url: location.href,
                text: rawText,
                inputs: inputs,
                actions: actions
            });
        },

        act: function (target, action, value) {
            var el = findTarget(target);
            if (!el) return JSON.stringify({ ok: false, error: "Element not found: " + target });
            var type = (el.type || "").toLowerCase();
            if (action === "fill" && type === "password") {
                return JSON.stringify({ ok: false, error: "Password field blocked — use web_show so the user signs in directly." });
            }
            try {
                el.scrollIntoView({ behavior: "instant", block: "center" });
            } catch (e) {}
            if (action === "fill") {
                el.focus();
                var proto = el.tagName === "TEXTAREA" ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                var setter = Object.getOwnPropertyDescriptor(proto, "value");
                if (setter && setter.set) setter.set.call(el, value || "");
                else el.value = value || "";
                el.dispatchEvent(new Event("input", { bubbles: true }));
                el.dispatchEvent(new Event("change", { bubbles: true }));
                return JSON.stringify({ ok: true, detail: "Filled " + (el.name || el.placeholder || target) });
            }
            if (action === "submit") {
                var form = el.closest ? el.closest("form") : null;
                if (form) {
                    form.submit();
                    return JSON.stringify({ ok: true, detail: "Submitted form." });
                }
            }
            el.click();
            return JSON.stringify({ ok: true, detail: "Clicked " + ((el.innerText || target) + "").trim().slice(0, 60) });
        },

        extractPoints: function (points) {
            var out = {};
            var count = 0;
            for (var i = 0; i < (points || []).length; i++) {
                var pt = points[i];
                var els = queryAllDeep(pt.selector);
                if (els.length > 0) {
                    var txt = ((els[0].innerText || els[0].value || "") + "").trim();
                    if (pt.pattern) {
                        try {
                            var re = new RegExp(pt.pattern);
                            var m = txt.match(re);
                            if (m) txt = m[0];
                        } catch (e) {}
                    }
                    if (txt) {
                        out[pt.label || pt.selector] = txt.slice(0, 500);
                        count++;
                    }
                }
            }
            return JSON.stringify({ state: detectState(), count: count, data: out, url: location.href });
        },

        verify: function (successKeywords, failureKeywords) {
            var state = detectState();
            if (state === "loading" || state === "challenge" || state === "rate_limit" || state === "login_required") {
                return JSON.stringify({ status: state, url: location.href });
            }
            var body = ((document.body && document.body.innerText) || "").toLowerCase();
            var fails = failureKeywords || [];
            for (var i = 0; i < fails.length; i++) {
                if (body.indexOf((fails[i] || "").toLowerCase()) !== -1) {
                    return JSON.stringify({ status: "failure", detail: "Matched failure keyword: " + fails[i], url: location.href });
                }
            }
            var okList = successKeywords || [];
            for (var j = 0; j < okList.length; j++) {
                if (body.indexOf((okList[j] || "").toLowerCase()) !== -1) {
                    return JSON.stringify({ status: "success", detail: "Matched success keyword: " + okList[j], url: location.href });
                }
            }
            return JSON.stringify({ status: "ready", url: location.href, title: document.title || "" });
        },

        textHash: function () {
            var t = ((document.body && document.body.innerText) || "").replace(/\s+/g, " ").trim();
            var h = 0;
            for (var i = 0; i < t.length; i++) {
                h = ((h << 5) - h) + t.charCodeAt(i);
                h |= 0;
            }
            return JSON.stringify({ state: detectState(), hash: "" + h, len: t.length, title: document.title || "", preview: t.slice(0, 180) });
        },

        readerText: function () {
            var state = detectState();
            var main = document.querySelector("article, main, [role='main']") || document.body;
            if (!main) return JSON.stringify({ state: state, title: document.title || "", url: location.href, text: "" });
            var clone = main.cloneNode(true);
            var junk = clone.querySelectorAll("script, style, noscript, nav, header, footer, aside, iframe, svg, form, [role='navigation'], [role='banner'], [role='contentinfo'], .ad, .ads, .cookie-banner");
            for (var i = 0; i < junk.length; i++) {
                if (junk[i] && junk[i].parentNode) junk[i].parentNode.removeChild(junk[i]);
            }
            var clean = (clone.innerText || "").replace(/\n\s*\n+/g, "\n\n").replace(/[ \t]+/g, " ").trim().slice(0, 5000);
            var subLinks = [];
            var links = document.querySelectorAll("a[href]");
            var wanted = /\b(contact|about|hours|opening|pricing|price|rates|services|faq|menu|schedule|terms|support)\b/i;
            var seen = {};
            for (var j = 0; j < links.length && subLinks.length < 8; j++) {
                var a = links[j];
                var href = a.href || "";
                var lbl = ((a.innerText || a.getAttribute("aria-label") || "") + "").replace(/\s+/g, " ").trim();
                if (!/^https?:\/\//i.test(href) || seen[href]) continue;
                if (wanted.test(lbl) || wanted.test(href)) {
                    seen[href] = true;
                    subLinks.push({ label: lbl.slice(0, 40), href: href });
                }
            }
            return JSON.stringify({
                state: state,
                title: document.title || "",
                url: location.href,
                text: clean,
                textLen: clean.length,
                subLinks: subLinks
            });
        }
    };
})();
