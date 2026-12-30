// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import org.json.JSONException
import org.json.JSONObject

/**
 * An HTML page's own way to agterm: `data-agterm` buttons and forms, and `window.agterm.request`. A request goes as
 * the page wrote it, and agterm fills in the rest from where the page is.
 *
 * Only a file's page has it: its author wrote that HTML. A link, Markdown or text comes from somebody else's output.
 */
object PageBridge {
    /** The object the WebView puts into the page (`WebViewCompat.addWebMessageListener`). The script takes it away again. */
    const val LISTENER = "agtermBridge"

    /** The message that answers request [id], from agterm's [reply]. */
    fun answer(id: Int, reply: String): String {
        val r = try { JSONObject(reply) } catch (_: JSONException) { return refusal(id, "invalid reply") }
        if (!r.optBoolean("ok")) return refusal(id, r.optString("error").ifEmpty { "request failed" })
        return JSONObject().put("id", id).put("result", r.opt("result")?.takeIf { it != JSONObject.NULL } ?: JSONObject()).toString()
    }

    fun refusal(id: Int, error: String): String = JSONObject().put("id", id).put("error", error).toString()

    /**
     * For a page without `--js`. The bridge needs JavaScript, so it is on, and this lets only the scripts with
     * [nonce] run. `frame-src 'self'`: a frame from elsewhere does not inherit the policy and would run its own.
     */
    fun noScriptPolicy(nonce: String) = "script-src 'nonce-$nonce'; object-src 'none'; frame-src 'self'"

    /** The adapter for `data-agterm`, and with [javascript] `window.agterm.request` too. */
    fun script(javascript: Boolean): String = PRELUDE + ADAPTER + (if (javascript) HELPER else "") + "})();"

    private const val PRELUDE = """(() => {
  const port = window.$LISTENER;
  if (!port) return;
  delete window.$LISTENER;
  let next = 1;
  const waiting = new Map();
  port.addEventListener('message', (event) => {
    let reply;
    try { reply = JSON.parse(event.data); } catch (_) { return; }
    const done = waiting.get(reply.id);
    if (!done) return;
    waiting.delete(reply.id);
    if (typeof reply.error === 'string') done.reject(new Error(reply.error)); else done.resolve(reply.result);
  });
  const post = (body) => new Promise((resolve, reject) => {
    const id = next++;
    waiting.set(id, {resolve, reject});
    port.postMessage(JSON.stringify({id, body}));
  });
"""

    private const val ADAPTER = """
  const show = (el, text) => {
    const selector = el.getAttribute('data-agterm-into');
    const into = selector ? document.querySelector(selector) : null;
    if (into) into.textContent = text;
  };
  const shown = (result) => {
    if (result && typeof result.text === 'string') return result.text;
    return JSON.stringify(result ?? {});
  };
  const formArgs = (form, args, submitter) => {
    const seen = new Set();
    for (const control of form.elements) {
      const name = control.name;
      if (!name || control.matches(':disabled')) continue;
      const type = (control.type || '').toLowerCase();
      if (['submit', 'button', 'reset', 'image'].includes(type) && control !== submitter) continue;
      if (type === 'file') throw new Error(`file inputs are not supported: ${'$'}{name}`);
      if (type === 'radio' && !control.checked) continue;
      let value;
      if (type === 'checkbox') {
        value = control.checked;
      } else if (type === 'number') {
        if (control.value === '') continue;
        value = control.valueAsNumber;
        if (!Number.isFinite(value)) throw new Error(`not a number: ${'$'}{name}`);
      } else if (control instanceof HTMLSelectElement && control.multiple) {
        const picked = Array.from(control.selectedOptions);
        if (picked.length > 1) throw new Error(`more than one value for ${'$'}{name}`);
        if (picked.length === 0) continue;
        value = picked[0].value;
      } else {
        value = control.value;
      }
      if (seen.has(name)) throw new Error(`more than one value for ${'$'}{name}`);
      seen.add(name);
      args[name] = value;
    }
    return args;
  };
  const send = (el, form, submitter) => {
    const body = {cmd: el.getAttribute('data-agterm')};
    const target = el.getAttribute('data-agterm-target');
    if (target !== null) body.target = target;
    try {
      const base = el.getAttribute('data-agterm-args');
      let args = base === null ? undefined : JSON.parse(base);
      if (form) args = formArgs(form, args ?? {}, submitter);
      if (args !== undefined) body.args = args;
    } catch (error) {
      show(el, error.message);
      return;
    }
    post(body).then((result) => show(el, shown(result)), (error) => show(el, error.message));
  };
  document.addEventListener('submit', (event) => {
    const form = event.target;
    if (!(form instanceof HTMLFormElement) || !form.hasAttribute('data-agterm')) return;
    event.preventDefault();
    send(form, form, event.submitter);
  }, true);
  document.addEventListener('click', (event) => {
    const el = event.target instanceof Element ? event.target.closest('[data-agterm]') : null;
    if (!el || el instanceof HTMLFormElement || el.closest('form[data-agterm]')) return;
    if (el instanceof HTMLButtonElement && el.type !== 'button') return;
    event.preventDefault();
    send(el, null, null);
  }, true);
"""

    // the second argument is the envelope of the request, not its arguments, as on the Mac
    private const val HELPER = """
  const request = (cmd, {target, args} = {}) => {
    const body = {cmd};
    if (target !== undefined) body.target = target;
    if (args !== undefined) body.args = args;
    return post(body);
  };
  Object.defineProperty(window, 'agterm', {value: Object.freeze({request}), enumerable: false});
"""
}
