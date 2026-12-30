# Changelog

## Unreleased

### DNS over HTTPS
- Settings → Privacy → Secure DNS (DoH): Cloudflare, Quad9, AdGuard or a custom URL. Off by default.
- Pages use a loopback proxy (WebView has no DNS hook); downloads and the app's own requests use it too.
- Falls back to system DNS if the DoH server is unreachable.

### Pipeline (Pia parity)
- **Default lists are Pia's seven** (EasyList/EasyList Privacy/Fanboy Annoyance "optimized", uBlock filters-min, Brave
  first-party, Brave unbreak, Fanboy mobile). Brave first-party carries most Reddit/YouTube rules. The other lists stay
  in the catalog, off. Existing installs are switched once (migration v4) and refresh the lists.
- **Scriptlets run at document start**, in every frame: the document-start script asks `OrbitCosmetic.start(url)`
  and runs the answer before the page's scripts (previously they were evaluated after the page had started). The
  page-started injection stays as fallback; a once-per-window guard prevents a double run.
- **Basic / Complete mode:** Settings → "Scriptlets (complete mode)"; off = no `##+js`, as Pia's basic mode.
- **Userscripts:** scripts are matched inside the page (like Clint) and also run from the page-started hook, so a
  failed document-start registration or a redirect no longer drops them; `.user.js` links are caught in
  `shouldOverrideUrlLoading` too; Menu → Userscripts opens the manager directly (page commands are listed at its top).
- **Own downloader on OkHttp** (the system DownloadManager is no longer used): foreground service, pause/resume/retry,
  survives restarts, saves to the Downloads folder (MediaStore on Android 10+, storage permission on 6-9, app folder
  otherwise). Files of known size on servers with `Range` support are fetched in parts over several connections
  (Settings → Downloads: *Parallel downloads*, on by default, 2-8 connections, default 4). When a server throttles
  (429/503/403/timeouts) the number of connections goes down by itself, to one, and the remaining parts are fetched with
  fewer. Menu → Downloads lists them; finished APKs offer installation (`REQUEST_INSTALL_PACKAGES`).
- **Hide-rules before first paint:** the document-start script applies the page's cosmetic CSS (`OrbitCosmetic.css`) as a
  constructed stylesheet, with a `<style>` fallback for older WebViews (`assets/orbit_start.js`); rule sets over 300 KB
  are left to the later injection.

### Fixes
- **Long press on a link/image** opens a menu: open in new/background tab, copy link, copy link text, share link,
  and for images open, download, copy address.
- **Marked ads and custom `host##selector` rules stay hidden after a refresh.** They are now applied straight from
  the rule text (`adblock/UserCosmetic.kt`) in addition to the engine, and the page's cosmetic script is no
  longer reused from before the engine was rebuilt.
- **Userscripts:** `//==UserScript==` headers without a space are accepted; the manager shows per script
  "ran on <host>" or the error it threw, and whether document-start scripts are supported.
- **Downloads on Android 6-9:** the public Downloads folder needs `WRITE_EXTERNAL_STORAGE`, which was never
  requested, so `DownloadManager` threw and the error was swallowed. The permission is now requested on
  the first download; until granted the file goes to the app's download folder. Downloads also send the
  page's cookies, and a failure is reported instead of "download started".
- **Image drag and drop is cancelled** (`dragstart` is prevented in the page; `View.startDragAndDrop` is final), which stuck the touch screen
  on some devices. Long-press menus still work.

### Pia parity (ad blocking, ad marker, userscripts)
- **Ad marker.** Menu → *Mark ad*: tap an element, widen/narrow with Parent/Child, *Add filter* saves
  `host##selector` to the custom rules, hides it at once and rebuilds the engine in the background
  (`tools/AdMarker.kt`, `assets/orbit_marker.js`).
- **Userscript engine.** `.user.js` links offer installation; manager under Menu → Userscripts and
  Settings. Metadata (`@match/@include/@exclude/@exclude-match/@run-at/@require/@resource/@grant/@noframes`),
  GM_* and GM.* API (values, addStyle, addElement, xmlhttpRequest, download, setClipboard, notification,
  openInTab, registerMenuCommand, getResource*, value-change listeners). `document-start` scripts use
  WebView document-start support (all frames); others run when the page has loaded. See `docs/USERSCRIPTS.md`.
- **`$redirect` rules serve their stub** (empty script, 1x1 image, ...) instead of an error, as Pia does.
- **`$removeparam`** is applied to links the user follows.
- **Hosts-format lists** (`0.0.0.0 host`) are parsed with the hosts parser.
- **Lint errors fixed:** `orbit.db / orbit_session.xml / filters/ / engine.bin "is not in an included path"`
  came from `<exclude>` entries outside the only `<include>` in `backup_rules.xml` and
  `data_extraction_rules.xml`; they are removed (unlisted files are never backed up).
- Rebuild `libadblock_jni.so` (new `nativeNetworkDetail`); an old `.so` keeps working without redirects.

### Ad-block engine
- **uBlock Origin resources and tooling moved in from Pia.** `rust/adblock-jni/src/bundled_resources.rs`
  (redirect stubs and `##+js(...)` scriptlets, generated from uBlock Origin) is loaded into the engine
  at install time (`nativeLoadBundledResources`). The generator (`rust/adblock-jni/tools/`: `generate_resources.py`,
  `extract-redirects.mjs`, `extract-scriptlets.mjs`) and the uBlock Origin tree it reads
  (`third_party/uBlock0.chromium`) live next to the engine; the tree is only needed to regenerate.
- **Scriptlets are injected.** The page script returned by the engine is now run with the cosmetic JS.
  Trusted (`requiresTrust`) scriptlets stay disabled because lists are parsed without extra permissions.
- **Existing prebuilt `libadblock_jni.so` files are stale** and have to be rebuilt (`./gradlew buildNativeAdblock`
  with cargo-ndk, or `cargo ndk` in `rust/adblock-jni`). Until then the app keeps working without scriptlets.
- All Turkish and Russian comments, log messages, filter-list titles and the duplicate Russian 2.0.0 notes
  in the engine layer (Rust crate, `adblock` package, native build task) were translated to English.

## 2.7 — 23 November 2026

Version bumped from 2.6 to 2.7 (version code 2700).

### Tablets
- **Tab strip above the address bar**, as in Samsung Internet, on screens
  600 dp and wider with the address bar on top. Each tab shows its favicon,
  title and a close button; the selected tab merges into the toolbar.
  Favicons come from the same cache as the start page, and no extra WebView
  or thumbnail is kept per tab.
- The **+** button sits right after the last tab. When tabs no longer fit
  they shrink to a minimum width and the strip scrolls, with **+** pinned at
  the right edge. Long-press **+** for a private tab.
- After rotation the tabs are resized and the selected tab is scrolled into
  view (before, portrait kept the landscape widths and could hide it).
- **The ⋮ menu drops down from its button** when the address bar is on top,
  instead of rising from the bottom of the screen.
- **Settings and About are capped at 720 dp** and centred; on a landscape
  tablet the switches used to sit 2,500 px away from their labels.
- Settings shows **"Start screen"** instead of the internal `orbit://home`
  address, and saving an empty home page returns to the start screen
  (it used to save an empty address).

### Translation
- **Pages are translated in place.** Orbit used to open
  `translate.google.com/translate?u=…`, so Google's servers fetched the page:
  Wikipedia and others refuse that traffic, and Google sometimes answered
  with a CAPTCHA. Now the page loads from the device as usual and only its
  text goes to Google's translation service.
- Paragraphs are rebuilt in the translated word order with the original
  links and inline elements moved, not copied, so they keep working. Text
  that looks like an address, domain or e-mail is left alone.
- Only text on screen is translated; the rest follows as you scroll.
- **Show original** restores the page. **Open in Google Translate** remains
  as a fallback.
- The page's declared language is used as the source, so short fragments
  are no longer misdetected ("Talk" → "Talc"). The last target language is
  remembered.
- Works on Android 5's original WebView (Chromium 37).

### Private tabs
- **Private tabs no longer share site data with normal tabs.** Each private
  session gets its own WebView profile (WebView 123+): cookies, local
  storage, IndexedDB, service workers and cache are separate, are wiped when
  the last private tab closes, and leftover profiles are deleted at the next
  launch. DOM storage is enabled again in private tabs, which fixes sites
  that needed it.
- On older WebView versions the previous behaviour stays, and Orbit says
  that cookies are shared.

### Look
- **True black dark theme:** black background and neutral grey surfaces
  instead of navy. Material's tint on raised surfaces (which turned the
  toolbar #060B11) is turned off, so every surface uses the palette colour.
- The tab manager header updates when a tab is closed (it stayed at the
  old count), the tab that takes over is highlighted, and the start tab is
  listed as "New tab" instead of `orbit://home`.
- About links to the source code on GitHub.

### Ad blocking engine
- **Brave `adblock-rust` 0.13.5 → 0.13.6**, which adds support for `$to=`
  rules (none of the default lists use them yet; custom rules and opt-in
  lists can). The cache format changed; the engine is rebuilt once after
  updating.
- **The engine cache is memory-mapped instead of copied.** adblock-rust
  copied the 12 MB FlatBuffer into the heap on every load; a small patch
  (`rust/adblock-jni/vendor/adblock`, marked `ORBIT PATCH`) lets it use a
  read-only map of `engine.bin`. The kernel can drop those pages under
  pressure, and only about 5 MB of them stay resident while browsing.
  Measured on a 1 GB phone (SM-G530FZ): dirty memory at start 46 → 34 MB.
  The engine is switched to the mapped copy right after a rebuild too, not
  only at the next launch (tablet: native heap 56 → 18 MB after a rebuild).
- **Filter lists no longer pass through the Java heap.** List files and the
  cache are read and written by the native side, and list downloads stream
  straight to disk. Java heap peak during the engine compile: 68 → 13 MB.

### Stability and memory
- **A killed page no longer takes the browser down.** On Android 8+ the
  WebView renderer runs in its own process, and the low-memory killer often
  picks it on 1 GB devices; Orbit did not handle that and was killed with
  it. Now the tab is kept, the current page reloads, and a page that keeps
  crashing is not reloaded in a loop.
- When Orbit goes to the background with nothing playing, the page and its
  timers are paused (CNN: renderer CPU about 115 % → 4 %).
- Leaving a home-screen webapp no longer leaves the browser's JavaScript
  timers stopped.
- Under memory pressure the favicon cache is released, and under critical
  pressure sleeping tabs drop their back/forward state and keep only their
  address.

### Android 5–6
- **The Translate sheet no longer crashes.** The translate icon's path used
  a compact number syntax that Android 6 and older cannot parse, and the
  sheet read the system language with an Android 7 API. Vector icons in
  layouts are now loaded with `app:srcCompat`.
- **A page whose certificate cannot be verified now says so** instead of
  staying blank. Android 7.0 and older do not trust newer roots such as
  ISRG Root X1 (Let's Encrypt), so many HTTPS sites cannot open in their
  WebView and filter list downloads fail on them too.

## 2.6 — 2 November 2026

Version bumped from 2.5 to 2.6 (version code 2600).

### Out-of-memory crashes fixed
- **The browser no longer climbs past 1 GB and gets killed.** 2.5 turned on
  AdGuard Base and AdGuard Tracking Protection by default (and its settings
  migration added them for existing users). Compiling the resulting 14-list
  set needed ~450 MB of native memory on top of the browser, which pushed
  1 GB devices into the low-memory killer. The compile never finished, so
  the next launch tried again and crashed again.
- Both lists are **off by default** again and are removed once from existing
  installs. They largely duplicate EasyList and EasyPrivacy; you can turn
  them back on in Settings.
- **No more crash loops.** If the process dies while compiling filter lists,
  the next launch skips the compile and keeps the fast host-based blocking.
  Changing the list selection or updating manually retries it.
- Memory freed after a compile is now returned to the system. Before, about
  260 MB stayed held by the allocator for the life of the process.

### Ad blocking engine
- **Brave `adblock-rust` 0.10.4 → 0.13.5.** Rules are stored in a single
  FlatBuffer: with the default lists the compile needs about half the
  memory (108 → 55 MB), the loaded engine is smaller (32 → 17 MB), the
  cache file is smaller (14.4 → 11.6 MB), and reloading it is nearly
  instant. The old cache is rebuilt once after updating.
- `$method=` rules now match: the request's HTTP method is passed to the
  engine.
- `$important` rules now win over exceptions, as in uBlock Origin.
- **Cosmetic filtering works.** A syntax error in the content script had kept
  element hiding off on every page since the first release.
- Fixed a native crash the cosmetic filter would have caused on Android 7
  and older (JNI local reference table overflow on pages with many classes).

### Pop-ups
- **`window.open` no longer crashes the browser.** The pop-up's WebView was
  given a blank page before Chromium attached it, which WebView rejects.
- Pop-ups open in front, count toward the live-tab limit, keep their opener
  alive so sign-in pop-ups can report back, and close themselves with
  `window.close()`.

## 2.5 — 7 September 2026

Version bumped from 2.0.0 to 2.5 (version code 2500).

### Background audio
- **Radio and video keep playing when you leave Orbit.** The browser no
  longer pauses WebView when it goes to the background — those calls were
  cutting Chromium's audio pipeline.
- A small foreground notification keeps the process alive while sound is
  playing, with **Play / Pause / Stop** buttons. It also registers a
  `MediaSession`, so lock-screen controls and headset/Bluetooth buttons work.
- The notification only appears when a page is **actually playing audible
  sound**. A watcher script in each frame reports playback state, so leaving
  a silent page no longer claims "Orbit is playing media". Stop ends
  playback for real, not just the notification.

### Tablets, foldables and landscape
- **The address bar can sit at the top or the bottom.** Settings →
  Appearance → Address bar position: Automatic (top on tablets, bottom on
  phones), Always top, Always bottom. Both layouts share the same view ids,
  so one binding drives either one.
- Shortcut grid columns follow screen width: 4 on phones, 6 on wide screens,
  8 on large tablets.
- Touch targets, address bar height and text size grow on wide screens.
- Bottom sheets (menu, tabs, shield, translate) open fully expanded instead
  of a short peek that had to be dragged open on every use.

### Old Samsung / low-end devices
- **The About screen no longer crashes on Android 6 (TouchWiz).**
  `@mipmap/ic_launcher` is an adaptive icon, which cannot be inflated as XML
  below API 26; the screen and the home-screen pin dialog now use a classic
  layer-list drawable instead.
- Legacy PNG launcher icons added for API < 26.
- **New tabs no longer show the previous tab's URL.** On skins where WebView
  hands focus to the address bar while loading, the bar refused updates and
  kept the old address. Focus is now released before the switch and the bar
  is synced to the new tab even while focused.

### Ad blocking
- **The filter catalog grew from 14 to 30 lists, with global coverage.**
  Added AdGuard Base, Tracking Protection, Mobile Ads, Annoyances and
  Social; Fanboy Annoyance; and per-language lists for German, French,
  Spanish/Portuguese, Japanese, Dutch, Italian, Chinese, Polish, Indonesian
  and Korean, next to the existing Turkish and Russian ones.
- Defaults stay conservative: the core global lists plus Turkish and Russian
  are on, the rest are opt-in.

### New in the browser
- **Print page / save as PDF** from the menu, through the system print
  dialog. Devices without a print service show a short error instead.
- **The home screen shortcut grid is editable.** A "+" tile at the end opens
  an Add shortcut dialog (name optional, address required). Long-press a
  shortcut you added to edit or remove it; long-press one that came from
  history to remove it — your history is kept, the site simply stops
  appearing. Removed sites stay removed even after you visit them again.
  Settings → Appearance → **Reset home shortcuts** restores everything.
- **Favicons on the home grid.** Icons already saved while browsing are
  shown on the tiles; sites without one keep the letter tile and fill in on
  the next visit. Icons are decoded downsampled (36 KB each instead of
  147 KB) on a background thread and cached, so on a 1 GB device the whole
  grid costs about 0.3 MB and cold start is unchanged (666 ms with icons vs
  673 ms without, measured on a Galaxy J2 Prime).

### Dark theme fixes
- **Bottom sheets, dialogs and the About screen were stock Material black.**
  The palette lived in two files and the sheet/dialog themes never got it,
  so the menu, tab list, shield, translate sheet and every alert dialog
  painted themselves `#1D1B20` (or AppCompat's `#424242` grey) instead of
  Orbit's navy. The palette is now defined once and applied to the app
  theme, the bottom sheet theme, alert dialogs and the window background.
- **Pages are no longer dark-on-dark.** In dark mode the WebView base colour
  was always navy, so any site that does not paint its own background drew
  its black text onto it and became unreadable (LinkedIn, forums). The base
  is white for normal pages; it stays dark only for the start page and when
  "Darken sites" is enabled.

### Performance
- **Address bar suggestions no longer fire per keystroke.** Queries wait for
  a 150 ms pause, and online suggestions moved off the database thread —
  local history results appear immediately instead of queueing behind a
  network request that could take seconds on a slow link.
- History writes use SQLite WAL, so a page finishing no longer costs two
  fsyncs on slow eMMC.
- Favicon saving (scale + PNG compress) moved off the main thread, and is
  skipped entirely when a fresh file already exists.
- WebView feature checks are resolved once instead of on every navigation,
  and the document-start performance script is only re-registered when its
  contents actually change.
- The request path parses each URL once: no lowercase copies, shared header
  maps, and the local library cache is skipped behind a single flag when it
  is off. Per-site optimization profiles are parsed once into memory instead
  of on every request.
- The reload icon, search hint and status line are only redrawn when their
  value changes; Kotlin's null-check intrinsics are compiled out.
- Under memory pressure the ad blocker's decision cache is released along
  with background tabs.
- The thin progress bar over the page was removed; loading state is tracked
  in code, and the reload button still turns into a stop button while a page
  is loading.

## 2.0.0 — 22 August 2026

- **Privacy**: browsing history, bookmarks and open tabs are no longer uploaded
  to Google cloud backup or device transfer (only the settings file is backed
  up); the "Private" tab honestly notes that cookies and logins are shared with
  regular tabs.
- **Security**: the signing key has actually been rotated — a new RSA-4096 key
  (`CN=Ege Uzun, O=Orbit`) was issued and the transition is carried by a
  SigningCertificateLineage (APK Signature Scheme v3.1). As a result the build
  installs over 1.228 as a normal update with no reinstall: on Android 13+ the
  APK verifies against the new key, on older releases against the previous
  certificate. Key and lineage live outside the repo. External links
  (`tel:/mailto:/...`) only open for known schemes.
- **Russian filters on by default**: two filter lists added — AdGuard Russian
  (https://filters.adtidy.org/extension/ublock/filters/1.txt) and RU AdList
  (https://easylist-downloads.adblockplus.org/advblock.txt); both enabled by
  default (list catalog is now 14 items); existing installs get them via
  automatic migration, no manual action needed (UI shows "Updated today").
- **Ad popup blocking**: window.open on domains blocked by the engine with the
  "popup" type no longer opens a window — the event is consumed in onNewWindow
  in both MainActivity and WebappActivity, and the user gets a short
  "Advertising popup blocked" toast. Fixes a bug in 1.228 where
  popups opened without filtering; pages with an invalid source (data:
  etc.) use a fake source.
- **Webapp mode** via home-screen shortcut: fullscreen site window with no
  address bar or panels, own task; adblock and downloads work; re-launch
  reuses the window.
- **Pin-to-home via the system dialog** (`requestPinShortcut`) — launcher3
  ignores plain dynamic shortcuts; icon = site favicon (per-host cache, 192px)
  or the app icon as fallback.
- **Back gesture in webapp works on the first swipe**: only the status bar is
  hidden, the navigation bar stays visible.
- **Downloads**: shared `DownloadHelper` (DownloadManager, Downloads folder,
  notification) in both browser and webapp; verified with real F-Droid.apk.
- **Live adblock status line**: engine state listener — shows
  "Total N requests blocked" right after launch, no user action needed.
- **Jelly-style UI**: Home/Url/Reload/Tabs/Menu bottom bar (back/forward
  removed), thin 3dp progress bar over the page, suggestions above the bar.
- **Reload = stop**: during loading the button turns into ✕, first back
  cancels loading.
- **Edge-to-edge**: content draws under the status bar; insets for status
  bar/camera cutout/navigation/IME; insets frozen during fullscreen video.
- **Fullscreen video**: black overlay on top of the page (no page redraw),
  scroll position saved/restored, system bars hidden.
- **Shield moved into the menu** (status item), toolbar button removed.
- **Fixes**: URL stays in the address bar when tabs are closed; stable scroll
  (no jitter); dark `about:blank` follows dark mode; favicons are actually
  saved now (onIcon used to be a no-op).

## Aurex port: popup/redirect blocker, HTTPS-only, Orbit Player
- Popup & redirect blocker (PopupGuard, OrbitPG bridge, orbit_popup_guard.js, window/redirect checks); setting on by default.
- HTTPS-only mode: http:// main-frame navigations upgraded, mixed content blocked; localhost/LAN exempt; setting off by default.
- Download Cookie header no longer follows redirects to another site (CookieGuard).
- Orbit Player (Media3: HLS/DASH, speed/quality, resume, PiP), page video detection with a play button, optional "open web videos in Orbit Player".

## Lean player build (minSdk 24)
- minSdk raised 21 -> 24 (build.gradle, cargo-ndk platform, release workflow, dead API checks removed).
- yt-dlp / ffmpeg / QuickJS removed (no native Python, no extracted libs). Page-URL resolving goes through
  `StreamResolver.Backend`; `MscBackend` (MediaServiceCore, the engine Litube uses; direct-URL clients, no
  signature solver / PO token, no native code) resolves YouTube. Adaptive streams read in `range=` windows.
- Float button: Play / Audio only / Download. Player lives in PlaybackService (Media3 session): background
  audio with notification, PiP, Home keeps the sound.
- Player: 10 s skip, speed/quality/subtitles, sleep timer (15-90 min or end of video), audio-only toggle, repeat.
- Blocked popup / redirect: "Popup blocked - host" snackbar with an Open button (allows the site for the session).

## Blob downloads
- Userscripts and pages that save through `<a download href="blob:...">` (e.g. Ranobes Novel Saver) now work: orbit_blob.js hands the blob to the app (OrbitBlob bridge) and it is saved as a normal download. A `blob:` address reaching the download listener is fetched the same way.
- Page media watcher now also counts a started Web Audio source on a running AudioContext as sound, so scripts that keep themselves alive with silent audio (Ranobes Novel Saver) are not frozen when Orbit goes to the background.
- Fix: the page-video bridge is now `OrbitVideo`; it had reused the name `OrbitMedia` that the background-audio watcher owns, which broke that watcher.
- YouTube: real player-script provider (iframe_api -> base.js) so the engine no longer stops at "player_script_unavailable".

## NewPipeExtractor engine (replaces MediaServiceCore)
- YouTube and every other site the extractor recognises (SoundCloud, Bandcamp, ...) resolve through NewPipeExtractor; a video file the page itself showed is the fallback. YouTube bot checks are met with NewPipe's web-client PO token (hidden WebView).
- Playback uses NewPipe's YouTube data source and DASH-manifest sources (ported, migrated to Media3).
- Downloads: ranged fetch + NewPipe's own muxers (DASH m4a -> m4a, WebM opus -> Ogg opus, mp4+m4a -> mp4, WebM+WebM -> WebM), saved into the Downloads list.
- Player: Close button (top left); the right-hand buttons no longer add a second dim layer.
- Popup guard stops its page watcher after 15 s; resolver results are cached and the token generator is warmed while the page is open.
