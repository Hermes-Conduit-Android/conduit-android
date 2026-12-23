# NOTICE

This project adapts layout, strings and styling from

**Hermes Conduit for iOS**, © 2026 kaishi00, MIT License.

Source: https://github.com/kaishi00/hermes-conduit

The MIT License applies to the adapted portions:

```
MIT License

Copyright (c) 2026 kaishi00

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Icons

The thin-outline glyphs in
`app/src/main/java/app/conduit/android/ui/ConduitIcons.kt` are drawn for this
port on a 24 pt grid in the stroke style of **Lucide**
(https://lucide.dev), several of them (copy, pencil, speaker, quote) following
Lucide's geometry. Their comments name the SF Symbol each one stands in for,
only to say which iOS glyph it replaces: no Apple artwork is copied or traced.

The Lucide icons are used under the ISC License:

```
ISC License

Copyright (c) 2026, Lucide Contributors

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```

## Libraries

Conduit for Android ships the following direct runtime dependencies (versions
from `gradle/libs.versions.toml`; Compose and Firebase versions are governed
by their BOMs):

- **AndroidX / Jetpack Compose** — Compose BOM 2026.06.01, Material3,
  Material Icons Extended, Compose UI, UI tooling preview; Activity Compose
  1.10.1, Navigation Compose 2.9.8, Lifecycle ViewModel Compose and
  Lifecycle Runtime Compose 2.10.0, Security Crypto 1.1.0, Biometric 1.1.0,
  Health Connect (`androidx.health.connect:connect-client`) 1.1.0, WebKit
  1.12.1, Browser (Custom Tabs) 1.8.0, and CameraX 1.4.2 (`camera-core`,
  `camera-camera2`, `camera-lifecycle`, `camera-view`).
- **Kotlin and kotlinx** — Kotlin 2.4.21, kotlinx-coroutines-android 1.11.0,
  kotlinx-serialization-json 1.13.0.
- **OkHttp** 4.12.0, **Coil** 3.3.0 (`coil-compose`, `coil-network-okhttp`),
  **Tink** 1.8.0 (`tink-android`), **multiplatform-markdown-renderer-m3**
  0.39.0 (mikepenz), and **Guava** 32.1.2-android.
- **Google SDKs** — Firebase BOM 35.2.0 and Firebase Cloud Messaging,
  Google Play Services Location 21.3.0 (`play-services-location`), and
  ML Kit barcode scanning 17.3.0 (`com.google.mlkit:barcode-scanning`).

- **WebRTC** 150.7871.10 (`io.github.webrtc-sdk:android-prefixed-stripped`),
  Google's WebRTC as built by the webrtc-sdk project for LiveKit, under the
  BSD 3-Clause License. Copyright (c) 2011, The WebRTC project authors.

Most of these libraries are under the Apache License 2.0; Google's Firebase,
Play services and ML Kit SDKs are under Google's terms for those SDKs. Their
license texts are available from each project's repository.

Test-only dependencies (not shipped in the app): JUnit 4.13.2, org.json
20250517, kotlinx-coroutines-test 1.11.0, MockWebServer (OkHttp 4.12.0), and
Robolectric 4.16.1.

Bundled web assets (KaTeX, Mermaid and the noVNC Bot Screen viewer) ship under
`app/src/main/assets/`; see [app/src/main/assets/THIRD_PARTY.md](app/src/main/assets/THIRD_PARTY.md)
for their versions, sources and licenses.
