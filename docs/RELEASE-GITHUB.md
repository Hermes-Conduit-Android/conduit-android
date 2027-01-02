# Signed releases on GitHub (first), Google Play later

GitHub Releases carry the sideloadable signed APK; the same build also
attaches the signed `.aab` ready for a later Play upload. One upload key
signs both — Play App Signing will wrap it, and this key stays your upload
key there too. `.github/workflows/release.yml` does the build from a
`v*` tag.

## One-time: create the upload key (YOU)

Run this once on your PC. Pick long passwords and save them in a password
manager plus a backup copy of the keystore file — losing this key means
you can never update the app under the same identity again.

```sh
keytool -genkeypair -v \
  -keystore conduit-upload.jks \
  -alias conduit-upload \
  -keyalg RSA -keysize 4096 -validity 10000
```

Then encode it for GitHub secrets (repo Settings → Secrets and variables →
Actions):

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | `base64 -w0 conduit-upload.jks` |
| `KEYSTORE_PASSWORD` | the keystore password |
| `KEY_ALIAS` | `conduit-upload` (or your choice — must match your keystore; existing keystores with other aliases stay valid) |
| `KEY_PASSWORD` | the key password |
| `GOOGLE_SERVICES_JSON_B64` | optional: `base64 -w0 app/google-services.json` |

Without the last one the release build simply has no Firebase config:
chat and Direct Connection work, and FCM needs a config entered on the
phone (Settings > Notifications), which wins over a baked one either way.
Add the secret only together with a relay that sends through the same
Firebase project, because no other relay can push to its tokens. Check
first that the project's API key can call the Firebase Installations API:
with a blocked key, a phone that has a relay URL but no config of its own
can't get a notification token (#439).

`conduit-upload.jks` and `keystore.properties` are git-excluded. Never
commit them, never paste the passwords anywhere but the secret store.

## Cut a release

1. Bump `versionCode` / `versionName` in `app/build.gradle.kts` (monotonic
   `versionCode` forever — Play will require it later too).
2. `git tag v0.1.0 && git push origin v0.1.0`. Tags with a pre-release
   suffix such as `v0.3.0-rc1` are published as GitHub pre-releases.
3. The workflow runs the full unit suite, builds the signed APK + AAB,
   checksums them (`checksums-sha256.txt`), and publishes a GitHub
   release with generated notes. A manual *Run workflow* run builds the
   same artifacts without publishing. The *Firebase config* step's log
   gives the id and number of the Firebase project in the build, or says
   there is none. GitHub shows `conduit` as `***` in that log, so go by
   the number.

The launch film lives in-repo at `docs/media/conduit-launch.mp4` and the
README links there (GitHub blob page, inline playback), so release cuts
no longer need a README film-link bump or a manual film upload for README
purposes. Attaching `docs/media/conduit-launch.mp4` (the in-repo file) as
a release asset may still be done per-release for direct download.

## Nightly builds

`.github/workflows/nightly.yml` builds a signed pre-release APK + AAB every
day at 02:17 Taipei time (18:17 UTC) from `master`. Run it by hand with
**Actions → Nightly → Run workflow** on `master`.

It skips the run (leaving a notice in the log) when a `v*` tag already points
at `HEAD`, when the newest CI push run for `HEAD` is not a completed success,
or when the tag for that night's version already exists.

Versions come from the default `versionName` in `app/build.gradle.kts`: a
pre-release default `X.Y.Z-pre` becomes `X.Y.Z-pre.YYYYMMDD` (for example
`0.3.3-rc1.20270103`), while a stable default `X.Y.Z` becomes
`X.Y.(Z+1)-nightly.YYYYMMDD` (for example `0.3.3` → `0.3.4-nightly.20270103`)
so a nightly always sorts above the stable it follows. Files are named
`conduit-android-v<version>.apk` / `.aab`, and the build uses the same
`versionCode` as the last bump in `app/build.gradle.kts`. Only the newest 7
nightly releases are kept; older ones are deleted with their tags.

To turn nightlies off, disable the Nightly workflow in the Actions tab.

## Verifying downloads

Every GitHub release attaches `checksums-sha256.txt` with the SHA-256
hashes of the `.apk` and `.aab`. Verify a download before installing it
or uploading the `.aab` to Play:

```sh
sha256sum -c checksums-sha256.txt
# macOS: shasum -a 256 -c checksums-sha256.txt
```

Run this in the folder holding the downloaded files and
`checksums-sha256.txt`; every line must report `OK`. If a check fails,
delete the file and download it again.

## Local signed build (same key)

Drop `conduit-upload.jks` in the repo root, write `keystore.properties`
(`storeFile=conduit-upload.jks`, `storePassword=…`, `keyAlias=…`,
`keyPassword=…`), then:

```sh
./gradlew :app:assembleRelease :app:bundleRelease
```

APK: `app/build/outputs/apk/release/`. AAB:
`app/build/outputs/bundle/release/`.

## Later: Google Play

Upload the `.aab` from the GitHub release to Play Console as the first
closed-track build — no re-signing needed. The remaining launch work
(package-name decision, privacy/declaration filings, store assets,
closed test) is tracked in `docs/PLAY-RELEASE.md`.
