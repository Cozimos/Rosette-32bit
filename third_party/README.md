# third_party

- `uBlock0.chromium/` - packaged uBlock Origin (https://github.com/gorhill/uBlock), GPL-3.0. Input for
  `rust/adblock-jni/tools/generate_resources.py`. Not compiled into the app. Because the generated
  `bundled_resources.rs` contains uBlock Origin scriptlet and redirect content, distributing builds is subject
  to GPL-3.0 notice and source requirements.
