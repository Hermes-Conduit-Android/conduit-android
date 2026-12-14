# Contributing

> **Coding agents and AI assistants:** read [`AGENTS.md`](AGENTS.md) first, then read this file in full and follow both.

Thanks for helping with Conduit for Android. This guide stays short on purpose and covers the
day-to-day workflow. See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for toolchain versions, CI
internals, repo checks, testing, fixtures, and localization; [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
for the app structure; [docs/PORT-AUDIT.md](docs/PORT-AUDIT.md) for Android-vs-iOS parity gaps;
and [docs/RELEASE-GITHUB.md](docs/RELEASE-GITHUB.md) for signed releases. For the shared visual
style guide, see [docs/STYLE.md](docs/STYLE.md).

## Before you start

- JDK 17 and Android SDK 36 (`platforms;android-36` and `build-tools;36.0.0`), with
  `ANDROID_HOME` set or `sdk.dir` in `local.properties` (see the
  [README build section](README.md#build-from-source) and
  [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#toolchain--build-configuration))
- Python 3 (`tools/check.sh`, `tools/l10n/l10n.py`, and `tools/conduit-pair` all invoke
  `python3`)
- Node.js 22 for the relay tests and `tools/capture-fixtures.mjs` (CI uses Node 22)

## Build and checks

Build and install commands live in the [README build section](README.md#build-from-source). Run
the checks before you open a pull request:

```sh
./tools/check.sh            # all check groups: repo/l10n, relay, Android
./tools/check.sh --help     # subsets: --quick, --repo, --relay, --android
```

`--quick` skips Gradle (repo + relay only); the other flags run only their group, and flags can
be combined. `./tools/check.sh` runs the same check groups as CI (repo/l10n, relay, and
Android), though CI splits the Android Gradle steps and uses higher heap flags
(`-Xmx3g --max-workers=2`) instead of a single `./gradlew` call with `gradle.properties`
defaults. See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#local-checks--ci-pipeline) for the
exact differences.

Do not commit `google-services.json`, `keystore.properties`, `local.properties`, or keystore
files; the repo checks fail if git tracks them.

## Open a pull request

1. Run `./tools/check.sh`, or only the part your change touches.
2. Fill in the pull request template. Write what changed and why in **Summary**. Tick the boxes
   you ran in **Testing**.
3. If you changed UI or platform behaviour, do an on-device smoke check and tick that box too.

CI (`.github/workflows/ci.yml`) picks jobs by changed paths; docs-only, `relay/`-only, and
tooling-only PRs skip the Android build. One stable `CI` check reports the result.

## Port, don't invent

Match the iOS layout, strings, flows, and icons. Check [docs/PORT-AUDIT.md](docs/PORT-AUDIT.md)
before adding a screen or flow: it lists what is ported, what is still missing, and what is
unverified against iOS. Draw your own outline icons; do not copy Apple art. If iOS has no string
or screen for your change, say so in the pull request and keep the Android wording in English
until iOS has text to match. Do not guess a translation (the one exception is the maintainer zh
table under Localization).

## Localization

New UI text must go through `tr()` or `trf()` (`tr("Pinned")`, `trf("Next run %s", value)`). The
English text is the key; a lookup with no match shows the English text. After adding or changing
wrapped text, regenerate:

```sh
python3 tools/l10n/l10n.py gen --ios <hermes-conduit checkout>
```

`gen` rebuilds `res/values*/l10n_strings.xml` and the locale list from the iOS String Catalogs,
copying iOS translations for the other languages. Nothing is machine translated. A string iOS
does not have stays in English in every language except the hand-translated zh-Hans/zh-Hant
`OVERRIDES` table in `tools/l10n/l10n.py` (the maintainer's languages, for Android-only wording)
— do not add translations of your own there. `gen` also rewrites the untranslated-strings report
at `docs/superpowers/L10N-untranslated.md`; review that diff too. Partial translation is by
design: untranslated strings fall back to English
and lint does not fail on them. Details:
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#localization-pipeline-toolsl10n).

Do not re-run `wrap` or `rest` blindly. They are one-off codemods; read the full diff first. A
wrapped string that is also compared or stored as an id will break.

## Fixtures and the pairing tool

- `tools/capture-fixtures.mjs` captures real Hermes dashboard traffic as fixtures (Node 22
  built-ins only, no npm packages; redaction before writing). See its header for the
  `HERMES_URL` / `HERMES_TOKEN` / `HERMES_USER` / `HERMES_PASS` settings. Default mode writes
  `app/src/test/resources/fixtures/`; `--plan2` captures Plan 2 traffic into `fixtures/plan2/`;
  `--reapply` re-redacts the existing files in `fixtures/plan2/` in place without capturing
  anything. **Warning:** both capture modes talk to a live dashboard and create a session there;
  `--plan2` also creates, renames, and deletes sessions and a project. Point it only at a
  throwaway dashboard, and review every captured diff for secrets before committing.
- **Warning:** `tools/conduit-pair` defaults to a personal tailnet URL and a personal username
  (`tools/conduit-pair:4-5`), so always pass your own `--url` and `--user`. It prints a `conduit://connect` QR code (password prompted or from
  `CONDUIT_PAIR_PASSWORD`; needs Python 3 with `qrcode`, or `qrencode`). The link holds your
  password, so treat the QR code as a secret.

Small, well-tested changes with clear summaries help most. Thank you.
