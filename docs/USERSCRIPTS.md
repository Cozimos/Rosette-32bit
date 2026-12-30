# Userscripts and ad marker

## Userscripts
- Install: open a `*.user.js` address (GreasyFork "Install" works), or Userscripts → Manage → Install from URL / New script.
- Scripts run in the page's own JavaScript world (WebView has no isolated worlds). `@grant` is enforced
  for `GM_xmlhttpRequest`, `GM_download`, `GM_setClipboard`, `GM_openInTab`, `GM_notification`.
- `@run-at document-start` needs WebView document-start script support (frames included, `@noframes` honoured);
  without it those scripts run from `onPageStarted`, best effort. Other scripts run in the top frame after load.
- Data: `filesDir/userscripts` (not backed up). `GM_registerMenuCommand` entries appear in Menu → Userscripts.
- Not supported: `@connect` prompts, `GM_xmlhttpRequest` progress events, cross-tab value-change events.

## Ad marker
Menu → Mark ad → tap element → Parent/Child → Add filter. Taps inside cross-origin iframes select the
iframe's container. The rule `host##selector` is stored in Settings → Custom rules.
