# Contributing

Thanks for helping with Conduit for Android. This guide is short on purpose; it only lists the
steps the repo already uses.

## Before you start

- JDK 17 and the Android SDK, with `ANDROID_HOME` set (see the [README build
  section](README.md#build-from-source))
- Python 3 (`tools/check.sh`, `tools/l10n/l10n.py`, and `tools/conduit-pair` all invoke
  `python3`)
- Node.js 22 for the relay tests and `tools/capture-fixtures.mjs` (CI uses Node 22)

## Build and checks

Build and install commands live in the [README build section](README.md#build-from-source). Run
the checks before you open a pull request:

```sh
./tools/check.sh            # all checks CI runs
./tools/check.sh --help     # subsets: --quick, --repo, --relay, --android
```

`--quick` skips Gradle; the other flags run only their group. Do not commit
`google-services.json`, `keystore.properties`, `local.properties`, or keystore files; the repo
checks fail if git tracks them.

## Open a pull request

1. Run `./tools/check.sh`, or only the part your change touches.
2. Fill in the pull request template. Write what changed and why in **Summary**. Tick the boxes
   you ran in **Testing**.
3. If you changed UI or platform behaviour, do an on-device smoke check and tick that box too.

CI (`.github/workflows/ci.yml`) picks jobs by changed paths; docs-only, `relay/`-only, and
tooling PRs skip the Android build. One stable `CI` check reports the result.

## Port, don't invent

Match the iOS layout, strings, flows, and icons. Draw your own outline icons; do not copy Apple
art. If iOS has no string or screen for your change, say so in the pull request and keep the
Android wording in English until iOS has text to match. Do not guess a translation (the one
exception is the maintainer zh table under Localization).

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
at `docs/superpowers/L10N-untranslated.md` (the `l10n.py` header still calls it `L10N.md`);
review that diff too.

Do not re-run `wrap` or `rest` blindly. They are one-off codemods; read the full diff first. A
wrapped string that is also compared or stored as an id will break.

## Fixtures and the pairing tool

- `tools/capture-fixtures.mjs` captures real Hermes dashboard traffic as fixtures (Node 22
  built-ins only, no npm packages; redaction before writing). See its header for the
  `HERMES_URL` / `HERMES_TOKEN` / `HERMES_USER` / `HERMES_PASS` settings. Default mode writes
  `app/src/test/resources/fixtures/`; `--plan2` captures Plan 2 traffic into `fixtures/plan2/`;
  `--reapply` re-redacts the existing files in `fixtures/plan2/` in place without capturing
  anything.
- **Warning:** `tools/conduit-pair` defaults to a personal tailnet URL and a personal username
  (`tools/conduit-pair:4-5`), so `--url` and `--user` are effectively mandatory — always pass
  yours. It prints a `conduit://connect` QR code (password prompted or from
  `CONDUIT_PAIR_PASSWORD`; needs Python 3 with `qrcode`, or `qrencode`). The link holds your
  password, so treat the QR code as a secret.

Small, well-tested changes with clear summaries help most. Thank you.
