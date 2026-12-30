# Resource generator (uBlock Origin -> `src/bundled_resources.rs`)

`src/bundled_resources.rs` holds the uBlock Origin redirect stubs and `##+js(...)` scriptlets that are
loaded into the engine at install time (`nativeLoadBundledResources`). It is generated, not hand-written.

```sh
# needs python3 and node on PATH
python3 rust/adblock-jni/tools/generate_resources.py third_party/uBlock0.chromium
```

- `generate_resources.py` - writes `src/bundled_resources.rs`.
- `extract-redirects.mjs` / `extract-scriptlets.mjs` - run by the script under Node; they execute uBO's own
  resource-registry modules so the content matches upstream exactly.
- `third_party/uBlock0.chromium` - packaged uBlock Origin tree (GPL-3.0, see its `LICENSE.txt`). It is only an
  input of the generator; nothing from it is packaged into the APK except what ends up in `bundled_resources.rs`.

Trusted scriptlets (`requiresTrust`) are not granted: lists are parsed with the default permission mask.
After regenerating, rebuild the native library (`./gradlew buildNativeAdblock`).
