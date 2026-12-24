# Contributing

> **Coding agents and AI assistants:** read [`AGENTS.md`](AGENTS.md) first, then read this file in full and follow both.

Thanks for helping with Conduit for Android. Conduit is a native Kotlin
client for a Hermes server that you run yourself, and this repo is the
Android port of the iOS app. Bug reports, fixes, tests, and documentation
all help, whether or not you have contributed code before.

This guide covers how to report a problem, suggest a feature, and submit
a change. It stays short on purpose. For the details behind any step, see
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) (toolchain versions, checks,
testing, fixtures, and localization),
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) (app structure),
[docs/PORT-AUDIT.md](docs/PORT-AUDIT.md) (what still differs from iOS),
and [docs/STYLE.md](docs/STYLE.md) (the shared visual style guide).
Signed releases are covered in
[docs/RELEASE-GITHUB.md](docs/RELEASE-GITHUB.md).

### Contents

* [Opening an issue](#opening-an-issue)
* [Feature requests](#feature-requests)
* [Helping triage issues](#helping-triage-issues)
* [Before you start](#before-you-start)
* [Building and running checks](#building-and-running-checks)
* [Submitting a pull request](#submitting-a-pull-request)
* [Writing commit messages](#writing-commit-messages)
* [Code review](#code-review)
* [Coding style](#coding-style)
* [Port, do not invent](#port-do-not-invent)
* [Localization](#localization)
* [Fixtures and the pairing tool](#fixtures-and-the-pairing-tool)
* [License](#license)

## Opening an issue

Before you open an issue, update to the latest
[release](https://github.com/twbluenaxela/conduit-android/releases) if
you can, in case the problem is already fixed. Then search the existing
issues. If someone has already reported the same problem, comment there
with any extra detail you have. A reaction on the existing issue helps
prioritise it and keeps the list tidy, so prefer that to a "+1" comment.

### Reporting a security issue

Do not file a public issue for a security vulnerability. Contact the
maintainer privately through the project Discord server instead (see
[docs/PRIVACY.md](docs/PRIVACY.md)), so the problem can be fixed before
it is public. Never include your dashboard password, tokens, or a
`conduit://connect` pairing link in an issue, a screenshot, or a log
excerpt.

### Bug reports

Give the maintainer enough to reproduce the problem without guessing.
Include the following:

* What you expected to happen, and what happened instead.
* The steps to reproduce the problem, in order.
* The app version, your Android version, and the screen you were on.
* A screenshot or log excerpt, if it helps. Remove passwords and tokens
  first, and put log output in a fenced code block so it stays readable
  (see [GitHub-flavored Markdown](https://help.github.com/en/github/writing-on-github/basic-writing-and-formatting-syntax)).

GitHub offers a bug report template that asks for these points when
you open the issue. Fill it in and delete any guidance comments you do
not need.

## Feature requests

Search the existing issues first, and comment on the existing request if
yours is the same or very similar. Use the feature request template,
which asks for the points below. Describe the outcome you want and how
it fits what Conduit already does. Implementation ideas help, but they
are optional.

Android is a port of the iOS app, so check porting first. If the iOS
app has a feature that Android is missing, check
[docs/PORT-AUDIT.md](docs/PORT-AUDIT.md) first. Closing that kind of gap
makes a good contribution. Ideas that exist only on Android are still
welcome as issues, but they may be declined to keep the two apps in
step (see [Port, do not invent](#port-do-not-invent)). Opening an issue
does not reserve a feature or a release date. If you plan to build the
feature yourself, say so in the issue so nobody duplicates your work.

## Helping triage issues

You can help with open issues by reproducing a reported bug, adding
missing details such as a version number or reproduction steps, or
confirming that a fix works in a development build. These small
contributions move reports forward quickly.

## Before you start

You need the following tools installed:

* JDK 17 and the Android SDK at API 36. Install `platforms;android-36`
  and `build-tools;36.0.0`, then set `ANDROID_HOME` or put `sdk.dir` in
  `local.properties`. See the
  [README build section](README.md#build-from-source) and
  [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#toolchain--build-configuration)
  for the full toolchain list.
* Python 3. The check scripts, `tools/l10n/l10n.py`, and
  `tools/conduit-pair` all run `python3`.
* Node.js 22, for the relay tests and `tools/capture-fixtures.mjs`.
  CI uses Node 22.

You do not need `app/google-services.json` to build. Without it the app
compiles as usual, and push notifications simply stay unavailable.
Debug builds use the application id `app.conduit.android.debug`: if
`app/google-services.json` exists, debug builds fail unless it also has
a client for that package, and a file pasted in the debug app needs one
too. You
need `keystore.properties` and a keystore only for signed release
builds (see [docs/RELEASE-GITHUB.md](docs/RELEASE-GITHUB.md)).

For orientation, the repo has four top-level areas:

* `app/` holds the Android app.
* `relay/` holds the optional push relay.
* `tools/` holds the check scripts and helper tools.
* `docs/` holds the project documentation.

The Hermes dashboard and the `conduit_push` host plugin live outside
this repo, so do not look for them here.

## Building and running checks

Build a debug APK and install it on a device or emulator:

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Run the checks before you open a pull request:

```sh
./tools/check.sh            # all groups: repo/l10n, relay, Android
./tools/check.sh --help     # subsets: --quick, --repo, --relay, --android
```

`--quick` skips Gradle and runs only the repo and relay groups. The
other flags run only their group, and you can combine them (for example
`--repo --android`). Run `--android` yourself when you change `app/` or
Gradle files: CI on a pull request runs only the repo and relay checks,
and the Android unit tests, lint, and debug build run on `master` after
the merge. See
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#local-checks--ci-pipeline)
for the details.

Do not commit `google-services.json`, `keystore.properties`,
`local.properties`, or keystore files. The repo checks fail if git
tracks them.

## Submitting a pull request

For a non-trivial change, open an issue first and discuss your approach
with the maintainer, or comment on the existing issue. A short
discussion up front saves you from building something that does not fit.

1. [Fork the repo](https://help.github.com/en/github/getting-started-with-github/fork-a-repo)
   and branch from `master`, the default branch.
2. Keep the pull request small. Submit one pull request per bug fix or
   feature, without unrelated refactoring or reformatting. Several
   small pull requests review faster than one large one, and very large
   pull requests may be asked to split.
3. Run `./tools/check.sh`, or only the group your change touches.
4. Fill in the pull request template. Write what changed and why in
   **Summary**, and tick the boxes you ran in **Testing**. For Android
   changes, add the result of `./tools/check.sh --android`, because CI
   does not run it on pull requests.
5. If you changed UI or platform behaviour, test on a device and tick
   the on-device smoke check box too.
6. Update the documentation in the same pull request (see
   [Coding style](#coding-style)).

CI (`.github/workflows/ci.yml`) picks jobs by changed paths. Pull
requests run only the fast repo and relay checks, and one stable `CI`
check reports the result. A green `CI` on a pull request does not mean
that the Android tests passed. The Android jobs run on `master`, or on
any branch when you start the workflow by hand
(`gh workflow run ci.yml --ref <branch>`, also in your fork).

When the Android build runs, the debug APK is attached to the run as a
zipped artifact for 14 days, so you can install it without building
it. It installs beside the release app as "Conduit Debug" (package
`app.conduit.android.debug`), with its own data and pairing. Each run
signs it with a throwaway debug key, so uninstall the previous debug
build first (this clears the debug build's data only). Only install
builds from pull requests you have reviewed.

If CI fails on your pull request, push a fix to your branch. Resolve
merge conflicts on your branch as well, rather than leaving them for
the maintainer.

Push access is earned, not automatic. Contributors usually start with
an accepted pull request. After that pull request merges, the
maintainer may invite you to the project with push access. Acceptance
alone does not guarantee an invitation. The maintainer decides case by
case, based on the work and on how you work with reviewers.

**PUSH ACCESS DOES NOT EXEMPT YOUR PRs FROM REVIEW.**
Every PR must be reviewed by someone other than the author.
Having an AI agent review your PR does not count as "someone other
than the author" because you are entirely responsible for the code
submitted to the project by an AI agent under your control.

Please use GitHub's built-in milestones feature to indicate which version of
the app your PR will land on. A PR for a new feature shouldn't use the
milestone for a version of the app that is outside of the merge window,
instead, use the milestone for the next (unreleased) version of the app.

E.g. If you are working on a new feature, but v0.5.0 is about to release
and it's merge window has closed, mark your PR with the v0.5.1 milestone.
If you are unsure of which milestone to use, leave it blank, and a maintainer
will assign one.

If your PR specifically relates to a project, such as the iOS feature parity
project, please link that project to your PR, and ensure someone with permission
to edit the project marks your task's card as in-progress while you work on it,
and as done after it has completed.

## Writing commit messages

Use the conventional `type(scope): summary` shape. Examples from this
repo's history:

```text
fix(chat): collapse cron_job rows with tap-to-expand
docs: add shared visual style guide
ci: cache Robolectric SDK jars in ~/.m2/repository/org/robolectric
```

* Write the summary in the imperative mood ("collapse", not
  "collapses"), keep it to one line, and do not end it with a period.
* Separate the subject from the body with a blank line.
* Use the body to explain why the change is needed. The code shows
  what changed and how. Note any side effects, and link the issue at
  the end (for example `Resolves #123`).

## Code review

* Review the code, not the author. Point to the code in question, say
  what you would change, and explain why.
* Expect questions and change requests on your own pull requests. They
  usually mean the next reader needs the code to be clearer, not that
  the first version was careless. Respond by pushing a new commit, or
  by explaining your reasoning in the thread.
* If you used a coding agent to draft your change, have a person or a
  second agent review it once before you open the pull request. A
  second pass often catches what the first pass missed.

## Coding style

Match the style, formatting, and naming of the file you are changing
and of the surrounding code. Consistency matters more than personal
taste, and a mismatch turns review time into formatting discussions. A
linter and the check scripts enforce some of the rules. Follow their
output when they flag your change.

* Code gets written once and read often. Keep it concise and clear
  enough for a skilled reader to follow without effort. Prefer the
  simplest fix that fits the existing code, and avoid new abstractions
  for cases that do not exist yet. Add a comment when the reason for a
  piece of code is not obvious from reading it, and write comments as
  complete sentences.
* Reuse what is already here. Prefer the dependencies in
  `gradle/libs.versions.toml`, the Kotlin and JDK standard libraries,
  and Node built-ins in `relay/` and `tools/`. Add a new dependency
  only when the existing options cannot do the job, and say why in the
  pull request.
* Add or update tests when behaviour changes, and follow the existing
  test patterns. Never skip, delete, or weaken a test or an assertion
  to make a change pass. Fix lint errors instead of editing
  `app/lint-baseline.xml` by hand to hide them, and never bypass
  `tools/ci/check_repo.py` or a CI gate. If a check fails, fix the
  cause.
* Update the relevant documentation in the same change:
  [`docs/FEATURES.md`](docs/FEATURES.md) for user-facing behaviour,
  [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for structure and
  transports, [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) for build
  and tooling, [`relay/README.md`](relay/README.md) for the relay,
  [`docs/PORT-AUDIT.md`](docs/PORT-AUDIT.md) for parity gaps,
  [`README.md`](README.md) for the front page, and
  [`NOTICE.md`](NOTICE.md) for licence and credit notes.

## Port, do not invent

Android is a port of the iOS app, so the iOS app is the reference for
layout, strings, flows, and icons. Match it unless
[docs/PORT-AUDIT.md](docs/PORT-AUDIT.md) records a gap. Before you add a
screen or a flow, check the audit and
[docs/superpowers/TODO.md](docs/superpowers/TODO.md). The audit lists
what is ported, what is still missing, and what is unverified against
iOS.

Read [docs/STYLE.md](docs/STYLE.md) before you change any UI. Use the
design tokens defined there instead of raw colours or sizes in a
screen. Draw your own outline icons, and do not copy Apple art.

If iOS has no string or screen for your change, say so in the pull
request and keep the Android wording in English until iOS has text to
match. Do not guess a translation. The one exception is the maintainer
zh table under [Localization](#localization).

## Localization

New UI text must go through `tr()` or `trf()`: `tr("Pinned")`,
`trf("Next run %s", value)`. The English text is the key. When a lookup
finds no translation, the app shows the English text. Partial
translation is by design, and lint does not fail on untranslated
strings.

After you add or change wrapped text, regenerate the string resources:

```sh
python3 tools/l10n/l10n.py gen --ios <hermes-conduit checkout>
```

Replace `<hermes-conduit checkout>` with your local copy of the iOS
repo. `gen` rebuilds `res/values*/l10n_strings.xml` and the locale list
from the iOS String Catalogs and copies the iOS translations for the
other languages. Nothing is machine translated.

A string that iOS does not have stays in English in every language,
except the hand-translated zh-Hans and zh-Hant entries in the
`OVERRIDES` table in `tools/l10n/l10n.py`. That table holds
Android-only wording in the maintainer's languages. Do not add
translations of your own there.

`gen` also rewrites the untranslated-strings report at
`docs/superpowers/L10N-untranslated.md`. Review that diff together with
the resource diff before you commit. Full details:
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md#localization-pipeline-toolsl10n).

Do not re-run the `wrap` or `rest` codemods blindly. They are one-off
scripts that have already run. If you ever need one, read the full diff
first, because a wrapped string that is also compared or stored as an
id (a route, a preference key, or a wire value) will break when the
language changes.

## Fixtures and the pairing tool

Treat these two tools with care. One talks to a live dashboard, and the
other prints a password.

* `tools/capture-fixtures.mjs` captures real Hermes dashboard traffic
  as test fixtures. It uses Node 22 built-ins only, with no npm
  packages, and redacts secrets before writing. Read the header of the
  script for the `HERMES_URL`, `HERMES_TOKEN`, `HERMES_USER`, and
  `HERMES_PASS` settings. The default mode writes
  `app/src/test/resources/fixtures/`. `--plan2` captures Plan 2 traffic
  into `fixtures/plan2/`. `--reapply` re-redacts the existing files in
  `fixtures/plan2/` in place without capturing anything.
  **Warning:** both capture modes talk to a live dashboard and create a
  session there. `--plan2` also creates, renames, and deletes sessions
  and a project. Point the tool only at a throwaway dashboard, and
  review every captured diff for secrets before you commit it.
* **Warning:** `tools/conduit-pair` defaults to a personal tailnet URL
  and a personal username (`tools/conduit-pair:4-5`), so always pass
  your own `--url` and `--user`. It prints a `conduit://connect` QR
  code for scanning into the app. The password comes from a silent
  prompt or from `CONDUIT_PAIR_PASSWORD`. You need Python 3 with the
  `qrcode` module, or the `qrencode` command, to render it. The link
  holds your dashboard password, so treat the QR code as a secret.

## License

Conduit for Android is released under the [MIT License](LICENSE). By
submitting a contribution, you agree to license it under the same
terms, and you should only submit work that you have the right to
submit. The adapted portions come from Hermes Conduit for iOS by
kaishi00, also under the MIT License. See [NOTICE.md](NOTICE.md) for
the credit notes. Conduit is not affiliated with or endorsed by Nous
Research.

Small, well-tested changes with a clear summary help most. Thank you
for contributing.
