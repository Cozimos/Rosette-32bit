# Pia build and cleanup notes

## Build dependency fix
- Changed the NewPipe Extractor version in `gradle/libs.versions.toml` from the full commit hash to the published JitPack coordinate `13a655fe53e0` (same commit prefix).
- Kept NewPipe Extractor and NanoJSON dependencies; no extractor feature was removed.

## Removed
- Per-page and lifetime blocked-request counters, persistence, callbacks, and counter UI.
- The webpage Print page / Save as PDF menu action and its print-dialog implementation and strings.

Ad blocking, redirect/popup blocking, allowlisting, and the Shield protection toggle remain. Removing counters does not remove or bypass blocking decisions.

## Hardware acceleration
- The application manifest already had `android:hardwareAccelerated="true"`.
- Added an explicit `LAYER_TYPE_HARDWARE` to browser WebViews in `WebViewFactory`.

## Build verification
The project was not compiled in this environment: the Gradle wrapper attempted to download Gradle 9.1.0, but network DNS access to `services.gradle.org` was unavailable. Run `./gradlew :app:assembleRelease` in GitHub Actions or another network-enabled build environment to verify dependency resolution and the release build.

## Compile fix and decoder fallback
- `streams/OggFromWebMWriter.java` no longer imports NewPipe's `MainActivity.DEBUG`; it has its own `DEBUG = false`.
- The player's `DefaultRenderersFactory` now enables decoder fallback (a failing hardware decoder falls back to another one instead of ending playback) and asynchronous MediaCodec queueing. Video still decodes on the hardware MediaCodec first; the stream choice prefers H.264 (hardware on every phone) over AV1.

## Player / downloads round
- YouTube (extractor) downloads are jobs in the Downloads list: progress, pause, resume, remove; they ride on the existing download service (no second notification). After an app restart a job waits and restarts from the start when resumed.
- Quality: video list per height (default 360p), audio list per bitrate (default middle); chosen in the download dialog and the player's quality button, remembered in `PlayerSettings` (read from storage once, then memory). Nothing is asked or shown when a site offers a single quality.
- Player: no next / previous, subtitles (CC button, off by default), position remembered per video id (saved every 5 s, forgotten near the end), media notification with play / pause, foreground service started immediately, network errors retried.
- Media found on a page are dropped when the address changes without a page load.

## Request policy, signed-in YouTube, tap latency
- `net/NegativeCache.kt`: names that do not resolve (or are blocked) and pages the extractor could not read are not asked again for a while (20 s / 10 s, doubling up to 5 min / 2 min). A refresh, the refresh button or loading the same address again lifts every wait. DNS and extractor results that worked are cached as before.
- `newpipe/YoutubeAuth.kt`: web-client extractor requests carry the YouTube cookies and SAPISID authorization of the account signed in inside Orbit. The cache fingerprint includes signed-in / anonymous.
- `NewPipeBackend.isResolvable` no longer touches the extractor's service tables on the UI thread.
- The popup guard sends one bridge call per tap instead of up to four.

## View source, tracking parameters, network log (ported from Pia's ideas)
- Menu: View source (the address fetched again), Page HTML (the DOM as it is now), Network log (only while the setting is on). All three open `SourceActivity`, which escapes everything it shows.
- Settings -> Privacy: Remove tracking parameters (`util/UrlCleaner`, on by default; applied to links, redirects and typed addresses) and Network log (off by default; per-tab list of the last 400 requests with blocked ones marked, cleared on each new page).

## Filter pages, source colours, downloads list, home
- Custom rules and Custom filter URLs open as a page (`CustomFilterActivity`), not a popup. The field is multi-line with no Enter action, so Enter is always a new line; the Save button saves.
- View source / Page HTML are coloured by `HtmlHighlighter` (tags, attribute names, values, links, comments, doctype, entities, script/style bodies) and have a draggable scroll bar.
- Downloads menu: Clear finished, Clear all (the list only; saved files stay).
- Home page: no middle search box, no protection status. It shows only the wallpaper; the Home button brings the shortcuts and most visited up (tap it again, or the empty area, to hide them). Settings -> Appearance -> Home wallpaper picks or removes the picture.

## Save image, GM_saveImage, wallpaper, hold to speed up
- Long-press an image has two separate actions, as in Pia: **Download image** (http only; the normal download: Downloads list, Downloads folder, pause / resume) and **Save image** (http, blob: and data:; the bytes are fetched once and written straight to the gallery, Pictures/Orbit, with a View action; no Downloads entry).
- Userscripts: `GM_saveImage(urlOrImgElement)` and `GM.saveImage` (Pia's API) do the Save image action; needs `@grant GM_saveImage`. blob: pictures come from the page, data: / http from the app (no cookies are sent from scripts).
- Home wallpaper is shown as it is (no dim layer); labels get a soft shadow instead.
- Orbit Player: hold a finger on the picture for 400 ms to play at 2x, release to go back (as in Litube). The boost is not remembered as the player speed. The seek bar area and the buttons are excluded.

## YouTube download crash guard, quality / subtitle fallbacks, menu
- All extractor work and token generation run one at a time (`extractLock`): the token generator's WebView is closed and rebuilt when it expires, and a second thread using it then could crash the app. A background download worker can no longer end the app with an uncaught error.
- Quality list = every height from any kind of stream (video-only with a sound stream to join, or a stream that already has sound where that is all there is), lowest first; AV1 left out when anything else exists; the height is read from the label when the extractor did not parse it. When no list can be read, the HLS playlist is played and its levels come from the player's own settings button.
- YouTube subtitles are requested as WebVTT with the video's token (`fmt=vtt&pot=...&c=WEB`).
- Menu: New tab / Private tab removed (the bar has them); Home wallpaper moved here from Settings.

## Save image vs Download image; screen-on in the player
- **Download image** = the picture's address is downloaded (Downloads list, Downloads folder, pause / resume).
- **Save image** = the picture the page has already decoded is written to the gallery (Pictures/Orbit): it is drawn from the `<img>` in memory (blob:, data: and same-site pictures need no network); a picture from another site that blocks reading is requested again with CORS (usually answered from the cache); if that fails too, the visible part of it is cut from the screen. Only when the page has no such `<img>` (e.g. a CSS background) is the address fetched. `GM_saveImage` takes the same path.
- Orbit Player keeps the screen on only while the video is playing or buffering; paused, ended or after the sleep timer the system turns the screen off as usual.
