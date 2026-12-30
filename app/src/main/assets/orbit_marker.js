/*
 * Orbit ad marker: lets the user tap an element and turns it into a cosmetic filter
 * (`host##selector`). Evaluated by AdMarker.kt when the marker starts; talks to the app
 * through the `OrbitMarker` bridge and a one-time token, so the page cannot drive it.
 * ES5 only: it must run on old WebViews.
 */
(function () {
  var TOKEN = "__ORBIT_MARKER_TOKEN__";
  var w = window;
  if (w.__orbitMarker) { w.__orbitMarker.start(TOKEN); return; }
  var bridge = w.OrbitMarker;
  if (!bridge || !bridge.select) { return; }

  var token = "";
  var enabled = false;
  var chain = [];
  var idx = -1;
  var STYLE_ID = "__orbit_marker_style__";
  var EVENTS = ["mousedown", "mouseup", "pointerdown", "pointerup", "touchstart", "touchend"];

  function esc(v) {
    v = String(v);
    var out = v.replace(/[^a-zA-Z0-9_\-]/g, function (c) { return "\\" + c; });
    if (/^[0-9]/.test(out)) { out = "\\3" + out.charAt(0) + " " + out.slice(1); }
    else if (/^-[0-9]/.test(out)) { out = "-\\3" + out.charAt(1) + " " + out.slice(2); }
    return out;
  }

  function quote(v) {
    return String(v).replace(/\\/g, "\\\\").replace(/"/g, "\\\"").replace(/[\r\n]/g, " ");
  }

  function count(sel) {
    try { return document.querySelectorAll(sel).length; } catch (e) { return -1; }
  }

  function setStyle(text) {
    var el = document.getElementById(STYLE_ID);
    if (!text) {
      if (el && el.parentNode) { el.parentNode.removeChild(el); }
      return;
    }
    if (!el) {
      el = document.createElement("style");
      el.id = STYLE_ID;
      (document.head || document.documentElement).appendChild(el);
    }
    el.textContent = text;
  }

  /** One selector part for [el]; `done` means it is specific enough to stop climbing. */
  function part(el) {
    var id = el.getAttribute("id");
    if (id && document.getElementById(id) === el) { return { s: "#" + esc(id), done: true }; }

    var cls = (el.getAttribute("class") || "").split(/\s+/);
    var best = null, bestN = 1e9, i, n;
    for (i = 0; i < cls.length; i++) {
      if (!cls[i]) { continue; }
      n = count("." + esc(cls[i]));
      if (n > 0 && n < bestN) { bestN = n; best = cls[i]; }
    }
    if (best) { return { s: "." + esc(best), done: true }; }

    var tag = el.localName, attrs = el.attributes, bestSel = null;
    bestN = 1e9;
    for (i = 0; i < attrs.length; i++) {
      var a = attrs[i];
      if (!a.name || !a.value || a.name === "style" || a.name === "class" || a.name === "id") { continue; }
      if (!/^[a-zA-Z_][a-zA-Z0-9_\-]*$/.test(a.name)) { continue; }
      var q = a.value.indexOf("?");
      var sel = q > 5
        ? tag + "[" + a.name + "^=\"" + quote(a.value.slice(0, q)) + "\"]"
        : tag + "[" + a.name + "=\"" + quote(a.value) + "\"]";
      n = count(sel);
      if (n > 0 && n < bestN) { bestN = n; bestSel = sel; }
    }
    if (bestSel) { return { s: bestSel, done: true }; }
    return { s: tag, done: false };
  }

  function build(el) {
    var parts = [], node = el, depth = 0;
    while (node && node.nodeType === 1 && depth < 3) {
      if (node.nodeName === "BODY" || node.nodeName === "HTML") { parts.unshift("body"); break; }
      var p = part(node);
      parts.unshift(p.s);
      depth++;
      if (p.done) { break; }
      node = node.parentElement;
    }
    return parts.join(" > ");
  }

  function current() { return idx >= 0 && idx < chain.length ? chain[idx] : null; }

  function show() {
    var el = current();
    if (!el) { return; }
    var sel = build(el);
    var n = count(sel);
    if (n <= 0) { return; }
    setStyle("iframe,embed,object,video{pointer-events:none!important}" +
      sel + "{outline:3px solid red!important;outline-offset:-3px!important}");
    bridge.select(token, sel, n);
  }

  function pick(el) { chain = [el]; idx = 0; show(); }

  function onClick(e) {
    if (!enabled) { return; }
    e.preventDefault();
    e.stopPropagation();
    if (e.stopImmediatePropagation) { e.stopImmediatePropagation(); }
    var t = e.target;
    if (t && t.nodeType === 1 && t !== document.body && t !== document.documentElement) { pick(t); }
  }

  function mute(e) {
    if (!enabled) { return; }
    e.stopPropagation();
    if (e.stopImmediatePropagation) { e.stopImmediatePropagation(); }
  }

  document.addEventListener("click", onClick, true);
  for (var i = 0; i < EVENTS.length; i++) { document.addEventListener(EVENTS[i], mute, true); }

  w.__orbitMarker = {
    start: function (t) {
      token = t; enabled = true; chain = []; idx = -1;
      setStyle("iframe,embed,object,video{pointer-events:none!important}");
    },
    stop: function () { enabled = false; token = ""; chain = []; idx = -1; setStyle(""); },
    parent: function () {
      var el = current();
      if (!el) { return; }
      if (idx > 0) { idx--; }
      else {
        var p = el.parentElement;
        if (p && p !== document.body && p !== document.documentElement) { chain.unshift(p); idx = 0; }
      }
      show();
    },
    child: function () {
      var el = current();
      if (!el) { return; }
      if (idx < chain.length - 1) { idx++; }
      else if (el.firstElementChild) { chain.push(el.firstElementChild); idx = chain.length - 1; }
      show();
    },
    confirm: function () {
      var el = current();
      if (!el || !enabled) { return; }
      var sel = build(el);
      if (count(sel) > 0) { bridge.confirm(token, location.hostname, sel); }
    }
  };
  w.__orbitMarker.start(TOKEN);
})();
