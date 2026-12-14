# Conduit for Android — Plan 2: Chat complete

> **Historical snapshot:** Archived Plan 2 implementation plan (2026-12-01), kept as a record of what was built. References below and in Plan 1 (such as SDK 35, `~/conduit-android`, `/tmp/hc`, and Hermes `0.23.5`) reflect the repo at that time. For current setup and architecture, see `docs/ARCHITECTURE.md`, `CONTRIBUTING.md`, and `docs/DEVELOPMENT.md`.

> Plan 2 of 9 (`docs/superpowers/ROADMAP.md`). REQUIRED SUB-SKILL for agentic workers: superpowers:subagent-driven-development. Steps use `- [ ]`.

**Goal:** Everything the iOS README's "Chat" section lists, on top of Plan 1's sign-in / list / chat.

**Architecture:** Same layering as Plan 1: wire calls in `data/Connection.kt` (+ parsers in `proto/`), pure state in reducers, Compose in `ui/`. Rich rendering that needs JS (math, Mermaid, HTML previews) runs in one sandboxed `WebView` component with assets bundled offline. Every new RPC is first written down in `docs/protocol/plan2.md` with a recorded fixture (Task 2.0); later tasks implement against that doc, never against guesses.

**Tech Stack:** Plan 1 stack plus, only where a task names it: `io.coil-kt.coil3:coil-compose` + `coil-network-okhttp` (images), `androidx.webkit:webkit` (WebView), `androidx.activity` result APIs (pickers; already present). KaTeX and Mermaid are bundled JS files in `app/src/main/assets/` (no CDN).

**Spec:** iOS reference `/tmp/hc` (README "Chat" bullets; `Conduit/Services/HermesClient.swift`, `Conduit/Cards/`, `Conduit/Views/ChatView*.swift`). User scope 2026-12-01: everything except Watch/car.

## Global Constraints
- All Plan 1 Global Constraints still apply (package, SDKs, Gradle memory flags, `flock /tmp/conduit-gradle.lock`, `./gradlew --stop` after the final build, no secrets in repo or logs).
- Live dashboard now needs login: `https://hermes.example.ts.net:9443` (your tailnet name here), or `http://127.0.0.1:9119`; username/password come from env `HERMES_USER` / `HERMES_PASS` set by the lead. Login body includes `"provider":"basic"`. Never print the password.
- Fixtures: recorded, redacted (same rules as `tools/capture-fixtures.mjs`), and scrubbed of the user's real chat titles/text except the test chats the script itself creates.
- WebView content: JavaScript only for bundled renderers; `::preview` pages get no JS→app bridge (`window.hermes.send` answers `undelivered`, as on iOS); no file or content access; external links open in the browser.
- One task touches one area; parallel tasks never share files.

- **Copy the iOS app, don't invent.** Every screen mirrors its SwiftUI counterpart in `/tmp/hc/Conduit/Views/` (and `Conduit/Cards/` for cards): same sections and order, same controls, same menu items, same wording (copy the English strings verbatim), same colors/spacing where the SwiftUI code states them. Each task's brief names the iOS view files to copy. Only translate what Android requires: system back gesture instead of iOS back buttons, Material 3 components for their iOS equivalents, Android pickers/intents/share sheet. A task that adds a control, label or flow that the iOS view does not have fails review.
- The iOS app is MIT-licensed (© 2026 kaishi00). The first task that copies strings or assets adds `NOTICE.md` crediting it with the MIT text, and keeps it updated.

## Review Focus
1. **Attachment size/type limits** — a 40 MB video or a HEIC photo: the app refuses or converts with a clear message, never OOMs (stream from `ContentResolver`, cap like iOS `DataURLLimits.swift`). → Task 2.3 test `rejectsOversizeAttachment`.
2. **Action on a chat that changed elsewhere** (deleted/archived on desktop while open on phone) → error shown, list refreshes, no crash. → Task 2.2 test `mutateMissingSessionShowsError`.
3. **Malformed card / HTML payload** → falls back to plain text, never crashes the chat. → Task 2.6 test `badCardFallsBackToText`.
4. **Huge Markdown** (a 2 000-line code block, a 200-row table) → renders lazily, no ANR. → Task 2.5 test on a 2 000-line fixture.
5. **Steer/queue while disconnected** → queued locally, sent once on reconnect, never twice. → Task 2.1 test `queuedSendSurvivesReconnectOnce`.

---

### Task 2.0: Protocol discovery and fixtures (research; no app code)
**Files:** Create `docs/protocol/plan2.md`; extend `tools/capture-fixtures.mjs` (password mode via env) → `app/src/test/resources/fixtures/plan2/*.json`.
- [ ] For each feature below, find in `/tmp/hc` the exact RPC method(s), params, result shape, and related event types, with file:line references: attachments (`image.attach_bytes`, `image.detach`, `prompt.submit` attachments), `message.react`, slash commands (list + `slash.exec`), `session.redirect` (steer) and `prompt.submit` `queued`, `session.mutate` (pin/unpin/archive/delete/Done/branch — list every op name), `session.title` (rename), `clarify` events + `clarify.respond`, `session.context_breakdown`, `session.compress`, `session.usage` events, `projects.tree` / `projects.project_sessions` / `projects.create`, read state, how chat cards arrive (event types and transcript fields, e.g. `display_metadata`), `::preview` HTML, diff and review cards, picture URLs in transcripts.
- [ ] Record a live fixture for every read-only call and every mutation on a throwaway chat the script creates (rename, pin, react, archive, delete it at the end). Do not mutate any existing chat.
- [ ] Verify: every section of `docs/protocol/plan2.md` names its fixture file or says "no live fixture: <reason>"; `node tools/capture-fixtures.mjs --plan2` exits 0.

### Task 2.1: Message actions, steer/queue, slash commands
**Files:** `data/Connection.kt` (+ `react`, `steer`, `slashCommands`, `slashExec`, `submit(queued)`), `data/ChatReducer.kt`, `ui/ChatScreen.kt`, `ui/MessageItem.kt`, `ui/MessageActions.kt` (new). Tests in `data/`, `ui/`.
- [ ] Long-press a message: Copy, Quote (prefills composer with `> text`), React (emoji row → `message.react`).
- [ ] While busy the composer offers Steer (`session.redirect`) and Queue (`prompt.submit` with `queued:true`); Stop stays. Offline sends wait in a local queue and go out once after reconnect (`queuedSendSurvivesReconnectOnce`).
- [ ] Typing `/` shows the slash-command list; picking one runs it per `docs/protocol/plan2.md`.

### Task 2.2: Chat management
**Files:** `data/Connection.kt` (+ mutate/rename), `ui/SessionsScreen.kt`, `ui/SessionsViewModel.kt`, `ui/ChatScreen.kt` top-bar menu.
- [ ] Rename, Pin/Unpin (pinned section, user order), Archive, Delete (confirm dialog), Mark Done (dimmed with check), Branch from a message. In progress / Done filters. Errors per Review Focus 2.

### Task 2.3: Attachments and picture viewer
**Files:** `data/Attachments.kt` (new), `ui/Composer.kt` (new, split from ChatScreen), `ui/PictureViewer.kt` (new). Adds coil3.
- [ ] Attach photo (Photo Picker), camera shot (`TakePicture` into app cache via FileProvider), any file (`OpenDocument`); chips with preview and remove; upload per protocol doc. Long paste (> 2 000 chars) becomes a text attachment.
- [ ] Pictures in replies load with coil through the authenticated OkHttp client; tap → full-screen viewer with pinch/double-tap zoom, swipe between the chat's pictures, swipe down to close, Share/Save.

### Task 2.4: Questions and forms (clarify)
**Files:** `proto/` clarify models, `data/ChatReducer.kt`, `ui/ClarifyCard.kt` (new).
- [ ] Single-choice questions answer with one tap; multi-field forms with blank-allowed fields; answers via `clarify.respond`; expired questions show as expired.

### Task 2.5: Rich rendering
**Files:** `ui/MarkdownContent.kt`, `ui/WebRender.kt` (new, the one sandboxed WebView host), `app/src/main/assets/{katex,mermaid}/`. Adds androidx.webkit.
- [ ] Math inline `$…$`/`\(…\)` and block `$$…$$`/`\[…\]` via KaTeX; Mermaid blocks; task lists; syntax-highlighted code with Copy. Inline HTML (`<mark> <kbd> <sub> <sup> <details>`, colored span) as on iOS. Huge-content test per Review Focus 4.
- [ ] `::preview` pages and HTML in replies render as cards up to 900 dp tall with a fade, tap for full screen; no JS bridge.

### Task 2.6: Rich cards
**Files:** `proto/Cards.kt` (new), `ui/cards/*.kt` (new, one file per card type).
- [ ] Map/place/travel (static map image + open in Maps intent), media, contact (add-to-contacts intent), info, diff (file list with +/− counts → sheet with colored lines, line numbers, changed words), review (Approve/Change/Skip with notes, multi-round). Unknown or malformed card → plain text (`badCardFallsBackToText`).

### Task 2.7: Projects and context
**Files:** `data/Connection.kt` (+ projects, context), `ui/ProjectsScreen.kt` (new), `ui/ContextSheet.kt` (new).
- [ ] Projects heading in the list with unread dots; project page gathering every profile's chats with a profile filter; create a project from a folder. Context meter (tokens, cost, cache warmth) with Compress Now; optional per-reply tokens/second.

### Task 2.8: Offline cache and read sync
**Files:** `data/ChatCache.kt` (new; JSON files in app cache dir, no new deps), `ui/SessionsViewModel.kt`, `ui/ChatViewModel.kt`.
- [ ] Saved chats open instantly from cache, then refresh; typing works while reconnecting; read state syncs per protocol doc.

## Order
2.0 first (lead reviews the doc). `Connection.kt`/`ChatScreen.kt` are shared, so the Connection lane runs in sequence: 2.1 → 2.2 → 2.4 → 2.7 → 2.8. A second lane runs alongside it on its own files: 2.5 → 2.6, then 2.3 (2.3 waits for 2.1 to finish because it splits the composer out of ChatScreen).
