/*
 * Runs in every frame at document start, right after orbit_cosmetic.js. Asks the app (one
 * synchronous call each) for the hide-rules and the scriptlets of this address and applies
 * them before the page is drawn, so an ad is never painted first and removed afterwards.
 * ES5 only; every step is guarded so that an old WebView simply skips what it cannot do.
 */
(function () {
  try {
    var b = window.OrbitCosmetic;
    if (!b || !b.start) { return; }
    var h = location.href;
    if (h.indexOf("http") !== 0) { return; }

    function addStyle(css) {
      // A constructed stylesheet works before <head> exists and under strict CSP.
      try {
        if (typeof CSSStyleSheet === "function" && CSSStyleSheet.prototype.replaceSync &&
            "adoptedStyleSheets" in document) {
          var sheet = new CSSStyleSheet();
          sheet.replaceSync(css);
          document.adoptedStyleSheets = Array.prototype.slice.call(document.adoptedStyleSheets).concat([sheet]);
          return;
        }
      } catch (e) {}
      // Older WebView: a <style> element, as soon as the document has a place for it.
      function put() {
        var p = document.head || document.documentElement;
        if (!p) { return false; }
        var s = document.createElement("style");
        s.textContent = css;
        p.appendChild(s);
        return true;
      }
      try {
        if (!put() && typeof MutationObserver === "function") {
          var o = new MutationObserver(function () { if (put()) { o.disconnect(); } });
          o.observe(document, { childList: true });
        }
      } catch (e) {}
    }

    if (b.css) {
      var css = b.css(h);
      if (css) { addStyle(css); }
    }
    var code = b.start(h);
    if (code) { try { (0, eval)(code); } catch (e) {} }
  } catch (e) {}
})();
