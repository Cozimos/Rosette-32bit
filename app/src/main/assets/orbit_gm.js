/*
 * Orbit userscript API (GM_* / GM.*). Template: UserScripts.kt replaces the three
 * placeholders, then passes the returned functions to the script as parameters.
 * Calls go to the native `OrbitGM` bridge with a secret token. ES5 only.
 */
(function (T, ID, INFO) {
  var w = window;
  var R = w.__orbitGM;
  if (!R) {
    R = { cmds: {}, req: {}, seq: 0, vl: {} };
    try { Object.defineProperty(w, "__orbitGM", { value: R }); } catch (e) { w.__orbitGM = R; }
  }
  if (!R.done) {
    R.done = function (id, res) {
      var q = R.req[id];
      if (!q) { return; }
      delete R.req[id];
      var d = q.d, ev = res.ev, body = res.body, response = body;
      var rt = d.responseType || "";
      try {
        if (res.b64) {
          var bin = atob(body), u8 = new Uint8Array(bin.length), i;
          for (i = 0; i < bin.length; i++) { u8[i] = bin.charCodeAt(i); }
          response = rt === "blob" ? new Blob([u8]) : u8.buffer;
        } else if (rt === "json") { response = JSON.parse(body); }
        else if (rt === "document") { response = new DOMParser().parseFromString(body, "text/html"); }
      } catch (e) { response = body; }
      var r = {
        readyState: 4, status: res.status | 0, statusText: res.statusText || "",
        responseHeaders: res.headers || "", responseText: res.b64 ? "" : body,
        response: response, finalUrl: res.finalUrl || d.url, context: d.context
      };
      if (d.onreadystatechange) { try { d.onreadystatechange(r); } catch (e) {} }
      var cb = ev === "load" ? d.onload : ev === "timeout" ? d.ontimeout : ev === "abort" ? d.onabort : d.onerror;
      if (cb) { try { cb(r); } catch (e) { console.error(e); } }
    };
  }
  if (!R.cmds[ID]) { R.cmds[ID] = {}; }
  if (!R.vl[ID]) { R.vl[ID] = {}; }

  function B() { return w.OrbitGM; }
  function abs(u) { var a = document.createElement("a"); a.href = u; return a.href; }
  function gv(n, d) {
    var b = B(); if (!b) { return d; }
    var r = b.getValue(T, ID, String(n));
    if (r === "" || r == null) { return d; }
    try { return JSON.parse(r); } catch (e) { return d; }
  }
  function sv(n, v) {
    var b = B(); if (!b) { return; }
    var old = gv(n);
    if (v === undefined) { b.deleteValue(T, ID, String(n)); }
    else {
      var j = JSON.stringify(v);
      if (j === undefined) { b.deleteValue(T, ID, String(n)); } else { b.setValue(T, ID, String(n), j); }
    }
    var l = R.vl[ID], k;
    for (k in l) { if (l[k].name === String(n)) { try { l[k].cb(String(n), old, v, false); } catch (e) {} } }
  }
  function dv(n) { var b = B(); if (b) { b.deleteValue(T, ID, String(n)); } }
  function lv() { var b = B(); if (!b) { return []; } try { return JSON.parse(b.listValues(T, ID)); } catch (e) { return []; } }
  function css(text) {
    var s = document.createElement("style");
    s.textContent = text;
    (document.head || document.documentElement).appendChild(s);
    return s;
  }
  function el(parent, tag, attrs) {
    if (typeof parent === "string") { attrs = tag; tag = parent; parent = null; }
    var e = document.createElement(tag), k;
    for (k in (attrs || {})) {
      if (k === "textContent") { e.textContent = attrs[k]; } else { try { e.setAttribute(k, attrs[k]); } catch (x) {} }
    }
    (parent || document.head || document.documentElement).appendChild(e);
    return e;
  }
  function xhr(d) {
    var b = B();
    if (!d || !d.url || !b) { throw new Error("GM_xmlhttpRequest: no url"); }
    var id = ++R.seq;
    R.req[id] = { d: d };
    var data = null;
    if (d.data !== undefined && d.data !== null) { data = typeof d.data === "string" ? d.data : String(d.data); }
    b.xhr(T, ID, id, JSON.stringify({
      method: d.method || "GET", url: abs(d.url), headers: d.headers || {}, data: data,
      timeout: d.timeout | 0, rt: d.responseType || "", anon: !!d.anonymous
    }));
    return { abort: function () { var x = B(); if (x) { x.xhrAbort(T, ID, id); } } };
  }
  function download(u, n) {
    var opts = (u && typeof u === "object") ? u : { url: u, name: n };
    var url = String(opts.url || "");
    var name = String(opts.name || "");
    var onload = typeof opts.onload === "function" ? opts.onload : null;
    var onerror = typeof opts.onerror === "function" ? opts.onerror : null;
    var b = B();
    if (!b) { if (onerror) { try { onerror({ error: "no bridge" }); } catch (e) {} } return; }
    if (url.indexOf("blob:") === 0) {
      fetch(url).then(function (r) { return r.blob(); }).then(function (blob) {
        var fr = new FileReader();
        fr.onload = function () {
          var s = String(fr.result || ""), i = s.indexOf(",");
          var b64 = i >= 0 ? s.slice(i + 1) : "";
          b.downloadData(T, ID, name || "download.bin",
                         blob.type || "application/octet-stream", b64);
          if (onload) { try { onload(); } catch (e) {} }
        };
        fr.onerror = function () { if (onerror) { try { onerror({ error: "read failed" }); } catch (e) {} } };
        fr.readAsDataURL(blob);
      }).catch(function (e) {
        if (onerror) { try { onerror({ error: String(e) }); } catch (x) {} }
      });
      return;
    }
    if (url.indexOf("data:") === 0) {
      var c = url.indexOf(",");
      var meta = url.slice(5, c).split(";");
      var mime = meta[0] && meta[0].indexOf("/") >= 0 ? meta[0] : "application/octet-stream";
      var b64 = c >= 0 ? url.slice(c + 1) : "";
      b.downloadData(T, ID, name || "download.bin", mime, b64);
      if (onload) { try { onload(); } catch (e) {} }
      return;
    }
    b.download(T, ID, abs(url), name || "");
    if (onload) { try { onload(); } catch (e) {} }
  }
  function clip(t) { var b = B(); if (b) { b.copy(T, ID, String(t)); } }
  function notify(t, title) {
    var b = B(); if (!b) { return; }
    if (t && typeof t === "object") { title = t.title; t = t.text; }
    b.notify(T, ID, String(t || ""), String(title || ""));
  }
  function openTab(u, o) {
    var b = B(); if (!b) { return; }
    var bg = o === true || (o && typeof o === "object" && (o.active === false || o.background === true));
    b.openTab(T, ID, abs(u), !!bg);
    return { closed: false, close: function () {} };
  }
  function reg(n, f) { if (typeof f === "function") { R.cmds[ID][n] = f; } return n; }
  function unreg(n) { delete R.cmds[ID][n]; }
  function rtext(n) { var b = B(); return b ? b.resourceText(T, ID, String(n)) : null; }
  function rurl(n) { var b = B(); return b ? b.resourceUrl(T, ID, String(n)) : null; }
  function addVL(n, cb) { if (typeof cb !== "function") { return 0; } var i = ++R.seq; R.vl[ID][i] = { name: String(n), cb: cb }; return i; }
  function remVL(i) { delete R.vl[ID][i]; }
  function P(f) { return function () { var a = arguments; return new Promise(function (ok, no) { try { ok(f.apply(null, a)); } catch (e) { no(e); } }); }; }

  var info = {
    script: {
      name: INFO.name, namespace: INFO.namespace, version: INFO.version, description: INFO.description,
      matches: INFO.matches, includes: INFO.includes, excludes: INFO.excludes, "run-at": INFO.runAt,
      grant: INFO.grants, resources: INFO.resources
    },
    scriptHandler: "Orbit", version: "1.0", scriptMetaStr: "", scriptWillUpdate: false
  };
  /** Pia's GM_saveImage: an <img> element or its URL; the picture the page shows goes to the gallery (not downloaded). */
  function saveImage(src, n) {
    var opts = (src && typeof src === "object" && src.nodeType !== 1) ? src : { url: src, name: n };
    var el = (src && typeof src === "object" && src.nodeType === 1) ? src
      : (opts.url && typeof opts.url === "object" && opts.url.nodeType === 1) ? opts.url : null;
    var url = String(el ? (el.currentSrc || el.src || "") : (opts.url || ""));
    var onload = typeof opts.onload === "function" ? opts.onload : null;
    var onerror = typeof opts.onerror === "function" ? opts.onerror : null;
    var b = B();
    if (!b) { if (onerror) { try { onerror({ error: "no bridge" }); } catch (e) {} } return; }
    b.saveImage(T, ID, /^data:/i.test(url) ? url : abs(url));
    if (onload) { try { onload(); } catch (e) {} }
  }
  var GM = {
    info: info, getValue: P(gv), setValue: P(sv), deleteValue: P(dv), listValues: P(lv),
    xmlHttpRequest: xhr, openInTab: openTab, setClipboard: clip, notification: notify,
    addStyle: P(css), registerMenuCommand: reg, unregisterMenuCommand: unreg,
    getResourceUrl: P(rurl), getResourceText: P(rtext), download: download, saveImage: saveImage
  };
  return {
    GM_info: info, GM_getValue: gv, GM_setValue: sv, GM_deleteValue: dv, GM_listValues: lv,
    GM_getValues: function (o) {
      var r = {}, k;
      if (Array.isArray(o)) { for (k = 0; k < o.length; k++) { r[o[k]] = gv(o[k]); } }
      else { for (k in (o || {})) { r[k] = gv(k, o[k]); } }
      return r;
    },
    GM_setValues: function (o) { var k; for (k in (o || {})) { sv(k, o[k]); } },
    GM_deleteValues: function (a) { var i; for (i = 0; a && i < a.length; i++) { dv(a[i]); } },
    GM_addStyle: css, GM_addElement: el, GM_xmlhttpRequest: xhr, GM_download: download, GM_saveImage: saveImage,
    GM_setClipboard: clip, GM_notification: notify, GM_openInTab: openTab,
    GM_registerMenuCommand: reg, GM_unregisterMenuCommand: unreg,
    GM_getResourceText: rtext, GM_getResourceURL: rurl,
    GM_log: function () { console.log.apply(console, arguments); },
    GM_addValueChangeListener: addVL, GM_removeValueChangeListener: remVL, GM: GM
  };
})(__ORBIT_TOKEN__, __ORBIT_ID__, __ORBIT_INFO__)
