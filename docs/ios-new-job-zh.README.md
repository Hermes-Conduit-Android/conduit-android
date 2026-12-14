# iOS Chinese wording for "New job" (`ios-new-job-zh.patch`)

## What it changes

One hunk in the iOS string catalog, for the English key `New job` only:

| Locale | Before | After |
| --- | --- | --- |
| `zh-Hans` | `新建任务` | `新建排程` |
| `zh-Hant` | `新增任務` | `新增排程` |

The neighbouring `New task` entry is not changed. It keeps
`新建任务` / `新增任務`, because a kanban task is not a scheduled job.

## Target

- Repo: `hermes-conduit` (the iOS app; local checkout:
  `/home/domino/Documents/conduit-android/hermes-conduit`)
- Path: `Conduit/Strings/Tasks.xcstrings`

## Why this repo carries it

Commit `a2c7aa5` (2026-12-10, "feat: task composer sheet like iOS;
Android-only zh wording for New job; iOS patch") added an Android-only
override in `tools/l10n/l10n.py` (`OVERRIDES["New job"]`), because iOS
uses the same Chinese wording for two different buttons ("New job" for
a scheduled job, "New task" for a kanban task) and Android separates
them. This patch is the matching iOS-side change, kept here alongside
the Android port until it lands upstream. Nothing else in either repo
referenced it.

## Status: not applied upstream (checked 2026-12-13)

Against `hermes-conduit` HEAD `a2da273c8` (2026-12-10):

- `Conduit/Strings/Tasks.xcstrings` still has the old values under
  `New job` (lines 15621 and 15627); neither new value appears there.
- `git log -S 新建排程` over that file's history is empty, so the new
  wording has never landed upstream.
- The patch still applies cleanly (one hunk, offset 82 lines) and, in a
  throwaway copy, changes only the `New job` entry.

## How to apply

The patch headers have no `a/` or `b/` prefixes, so plain `git apply`
(`-p1`) fails. Apply with `-p0` from the `hermes-conduit` checkout:

```sh
git -C /home/domino/Documents/conduit-android/hermes-conduit \
  apply -p0 --check \
  /home/domino/Documents/conduit-android/twbluenaxela-conduit-android/docs/ios-new-job-zh.patch
git -C /home/domino/Documents/conduit-android/hermes-conduit \
  apply -p0 \
  /home/domino/Documents/conduit-android/twbluenaxela-conduit-android/docs/ios-new-job-zh.patch
```

Adjust the paths if either checkout lives elsewhere. Once the change
has landed in `hermes-conduit`, this patch and this note can be deleted.
