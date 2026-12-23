# Conduit Protocol — Plan 2 (Chat complete)

> **Live-capture protocol reference.** Recorded during Plan 2 from a live Hermes dashboard, with fixtures in `app/src/test/resources/fixtures/plan2/`. Use this as a wire-format reference; see `docs/DEVELOPMENT.md` for current setup.

Recorded against Hermes dashboard `http://127.0.0.1:9119` (ticket auth via `HERMES_USER`/`HERMES_PASS`).  
Fixtures: `app/src/test/resources/fixtures/plan2/`.  
Research source: `<hermes-conduit checkout>` (a local checkout of the upstream hermes-conduit iOS repo), read-only. Every claim cites `file:line`.

## Table of contents

1. [Attachments](#1-attachments)
2. [Message reactions](#2-message-reactions)
3. [Slash commands](#3-slash-commands)
4. [Steer / queue](#4-steer--queue)
5. [session.mutate](#5-sessionmutate)
6. [session.title (rename)](#6-sessiontitle-rename)
7. [Clarify (questions & forms)](#7-clarify-questions--forms)
8. [Context breakdown](#8-context-breakdown)
9. [Compression](#9-compression)
10. [Usage events](#10-usage-events)
11. [Projects](#11-projects)
12. [Read state](#12-read-state)
13. [Chat cards arrival](#13-chat-cards-arrival)
14. [::preview HTML](#14-preview-html)
15. [Diff cards](#15-diff-cards)
16. [Review cards](#16-review-cards)
17. [Picture URLs in transcripts](#17-picture-urls-in-transcripts)

---

## 1. Attachments

- `image.attach_bytes` RPC (stages an image; returns a server-side `path` + `mime`).
  - iOS: `Conduit/Services/HermesClient.swift:5337` (`attachImage`).
  - Params: `{ session_id, content_base64, filename }`; timeout scales with payload size (`uploadTimeout`, line 1453).
  - Result: `{ attached, path, mime, name, bytes, width, height, token_estimate, count, remainder, text }` (fixture `image_attach_bytes.json`).
- `image.detach` RPC (retracts a staged image before a prompt uses it).
  - iOS: `Conduit/Services/HermesClient.swift:5375` (`detachImage`).
  - Params: `{ session_id, path }` (fixture `image_detach.json`).
- `prompt.submit` carries staged images as `attachments: [{ path, mime }]` only when the authority is spoken (line 3869-3871). Non-authority path stages via `image.attach_bytes` and the prompt names them. Android: `Connection.promptSubmit` sends `attachments` (mime from the staged path's extension) and retries without it, with `submission_id`, on a 4000 refusal from an older gateway that holds the staged picture itself.
  - iOS: `Conduit/Services/HermesClient.swift:3793`+ (sendPrompt attachments block).
- Non-image files: `file.attach` RPC `{ session_id, data_url, name, path }` returns a `@file:` ref (`fileAttachmentReference`, line 5387).
  - Android sends a file over 11 MB by `path` instead of `data_url`, after `POST /api/files/upload-stream` (multipart `path`, `file`; both exist since Hermes v2026.6.19). `uploaded` in the answer: `true` for a copy, `false` when the file is referred to where it is.
- Live fixture: `image_attach_bytes.json`, `image_detach.json`. `prompt.submit` fixture: `turn_events.jsonl`.

## 2. Message reactions

- RPC `message.react`.
  - iOS: `Conduit/Services/HermesClient.swift:4424` (`reactToMessage`).
  - Params: `{ session_id, author, emoji (string or null to clear), row_id | newest_role }`.
  - Result: `{ row_id, reactions: [{ emoji, author, at }] }` (fixture `message_react.json`).
  - `emoji: null` retracts; same emoji replaces.
- Live fixture: `message_react.json`.

## 3. Slash commands

- List: RPC `commands.catalog` (params `{ session_id? }`) → `{ pairs: [[command, description], ...] }`.
  - iOS: `Conduit/Services/HermesClient.swift:5058` (`commandsCatalog`).
  - Fixture: `commands_catalog.json`.
- Execute: RPC `slash.exec` params `{ session_id, command }` (leading slash stripped) → `{ output }` or `{ type, ... }`.
  - iOS: `Conduit/Services/HermesClient.swift:5060` (`executeSlash`).
  - Fixture: `slash_exec.json`.
- Note: `reload.mcp`, `skills.reload`, `rollback.*`, `process.stop` are separate RPCs that `slash.exec` refuses (lines 5066-5168).
- Live fixture: `commands_catalog.json`, `slash_exec.json`.

## 4. Steer / queue

- Steer: RPC `session.steer` params `{ session_id, text, profile? }` → gateway status.
  - iOS: `Conduit/Services/HermesClient.swift:4112` (`steer`).
- Redirect (steer variant): RPC `session.redirect` params `{ session_id, text, execution_generation? }` → `{ status, text }`.
  - iOS: `Conduit/Services/HermesClient.swift:4119` (`redirect`); authority control names the turn by generation (line 2848 `authorityControl`).
- Queue: `prompt.submit` with `queued: true` keeps the message as the next turn instead of steering/interrupting.
  - iOS: `Conduit/Services/HermesClient.swift:3793`+ (`queued` handling, line ~3871); `QueueUnsupportedError` when gateway refuses the key.
- Live fixture: `session_steer.json`, `session_redirect.json`, `prompt_submit_queued_idle.json`, `prompt_submit_queued_busy.json`.

## 5. session.mutate

- RPC `session.mutate` params `{ session_id, request_id, operation, payload, expected_revision, expected_generation?, profile? }`, fenced by revision/generation with retry on `revision_conflict`/`stale_generation`.
  - iOS: `Conduit/Services/HermesClient.swift:2805` (`authorityMutation`).
- Operations observed in iOS client:
  - `branch` (line 3671) — payload `{ title, through_message_id }` → `{ branched_session_id }`.
  - `rename` (line 3701) — payload `{ title }`.
  - `compress` (line 5255) — payload `{ focus }`.
  - `model` (line 4992) — payload `{ model, provider, confirm? }`.
  - `workspace` (line 3240) — payload `{ cwd }`.
  - `rewind` (line 5136) — payload `{ target_message_id }`.
- Pin/unpin/archive/delete/Done are NOT `session.mutate` ops on this backend; they go through HTTP `PATCH/DELETE /api/sessions/{id}` (iOS `sendSessionMutation`, `Conduit/Services/AppState+OneChatTwoDevices.swift:1241`) with mutation identity from `/mutation-snapshot`. Mark-done is a plugin route (`/api/plugins/conduit_push/chats/done`, `ChatDoneMarks.swift`).
- Live fixture: no live fixture for `session.mutate` — this dashboard backend answers `unknown method: session.mutate` (hermes dashboard, not the authority gateway). HTTP equivalents captured: `http_pin.json`, `http_archive.json`, `http_restore.json`, `http_rename.json`, `http_unpin.json`, `http_delete.json`, `mutation_snapshot.json`.

## 6. session.title (rename)

- RPC `session.title` params `{ session_id, title, profile? }` (legacy dashboard path; authority path uses `session.mutate` rename).
  - iOS: `Conduit/Services/HermesClient.swift:3682` (`setSessionTitle`).
- Live fixture: `session_title.json`.

## 7. Clarify (questions & forms)

- Server→client request method `clarify`; params `{ session_id, questions: [{ qid, question, choices, multi_select }] }`, answered through `clarify.lock` params `{ request_id, question_id, answer }` (`answer: ""` = skipped). The last lock resolves the request server-side and its reply is `{ status: "ok", remaining: [qid…] }`; a wait that already ended answers `{ status: "expired" }`.
  - Backend authority (read 2026-12-07): `~/.hermes/hermes-agent/tui_gateway/server.py:970` (`_clarify_block` wires `questions`), `tui_gateway/methods_prompt.py:1311` (`clarify.lock`), `tui_gateway/server_requests.py:349` (`lock_answer`), `tui_gateway/rpc_dispatch.py:62` (the single-question legacy card is answered with the request's own response frame, `{ answer }`).
  - There is **no `clarify.respond` method** on this gateway (it exists only on the separate `gateway/` session authority, for `prompt_id`-keyed prompts). Earlier note here named `clarify.respond`: the app sends `clarify.lock` instead, per the source.
  - A client only receives `clarify` after it advertises `client.capabilities { server_requests: true }` on `gateway.ready` (`tui_gateway/server_requests.py:168`, `server_transports` `_session_client_answers_requests`); Conduit sends that once per connection.
  - Expiry: `request.cancel` event `{ id, method: "clarify", reason }` (`reason` = `timeout` / `resolved` / `superseded` / …), or the legacy `clarify.expire` event `{ request_id }`.
  - iOS: `Conduit/Services/HermesClient.swift:2259` (handleServerRequest clarify), `:4299` (`respondToClarification`), `:4344` (`clarify.lock`), `Conduit/Services/AppState+Clarify.swift:18`.
- Live fixture: no live fixture — requires an agent-initiated clarify prompt; not triggered in the throwaway chat. The parser tests use payloads written from the gateway source above: `clarify_single.json`, `clarify_form.json`, `clarify_legacy_single.json`, `clarify_malformed.json`.

## 8. Context breakdown

- RPC `session.context_breakdown` params `{ session_id }` → `{ categories: [{ id, label, tokens, color }], context_used, context_max, context_percent, ... }`.
  - iOS: `Conduit/Services/HermesClient.swift:5043` (`contextBreakdown`).
- Live fixture: `context_breakdown.json`.

## 9. Compression

- RPC `session.compress` params `{ session_id, focus_topic? }` → `{ status, removed, before_messages, after_messages, before_tokens, after_tokens, summary, usage }`.
  - iOS: `Conduit/Services/HermesClient.swift:5248` (`compress` via `session.mutate` compress on authority; `session.compress` on dashboard).
- Live fixture: `session_compress.json`.

## 10. Usage events

- Event type `session.usage` (usage tick on each model call and idle keep-alive) → client emits `usageTick(sessionId, context, promptCache)`.
  - iOS: `Conduit/Services/HermesClient.swift:472` (comment), `:575` (`PromptCache`).
- Event type `contextUpdate` → `contextUpdate(sessionId, percent, used, max)`.
  - iOS: `Conduit/Services/HermesClient.swift:459`.
- Live fixture: `turn_events.jsonl` (contains `session.info` with usage; `session.usage` ticks may appear).

## 11. Projects

- RPC `projects.tree` params `{ preview_limit, profile? }` → `{ projects: [{ id, label, path, repos, groups, previewSessions, sessionCount, ... }] }`.
  - iOS: `Conduit/Services/HermesClient.swift:3185`.
- RPC `projects.project_sessions` params `{ project_id, profile? }` → `{ project, repos, groups, sessions }`.
  - iOS: `Conduit/Services/HermesClient.swift:3192`.
- RPC `projects.create` params `{ name, folders, primary_path, use }` → `{ project }`.
  - iOS: `Conduit/Services/HermesClient.swift:3199`.
- RPC `projects.update` params `{ id, name }`; `projects.delete` params `{ id }`.
  - iOS: `Conduit/Services/HermesClient.swift:3210`, `:3216`.
- Live fixture: `projects_tree.json`, `projects_create.json`, `projects_project_sessions.json`, `projects_update.json`, `projects_delete.json`.

## 12. Read state

- Read state is the `unread` flag + `last_read_at` watermark on session rows (`sessions.last_read_at`), written via HTTP `PATCH /api/sessions/{id}` body `{ unread }` (iOS `ChatReadState.swift`, `AppState+ChatList.swift:1299`).
  - Not a WS RPC; the session list carries it (`session_list.json`).
- Live fixture: `session_list.json`.

## 13. Chat cards arrival

- Cards arrive as transcript rows with `display_metadata` (object or JSON string) on `session.resume`/`session.list` messages; event types `reviewSummary`, `toolStart`/`toolComplete`, `clarify`, `approval`.
  - iOS: `Conduit/Services/HermesClient.swift:6527` (`display_metadata`), `:6675` (`messageReactions` from metadata), `:449` (`reviewSummary` event), `:734` (`isUntypedNote`).
  - Rich card types: `Conduit/Cards/RichCard*.swift`, `RichDiffCard.swift`, `RichReviewCard.swift`, `RichInfoCard.swift`, `RichMediaCard.swift`, `RichPlaceLookup` (map/place/travel).
- Live fixture: `session_resume.json`, `turn_events.jsonl`.

## 14. ::preview HTML

- `::preview{file="...", height?}` directive in assistant Markdown renders an HTML page card (up to 900 dp) with a fade; tap for full screen; no JS bridge.
  - iOS: `ConduitTests/MarkdownLargeDocumentTests+HTMLPreview.swift` (directive parsing), `Conduit/Views` WebRender.
- No RPC; content fetched via HTTP `/api/fs/read-data-url?path=...` (iOS `gatewayMediaRead`, `AppState+ChatSupport.swift:151`).
- Live fixture: no live fixture — requires an agent-emitted `::preview` directive.

## 15. Diff cards

- Rich diff card type (`RichDiffCard.swift`) shows file list with +/- counts → sheet with colored lines, line numbers, changed words.
  - iOS: `Conduit/Cards/RichDiffCard.swift`, `RichDiffCardViews.swift`.
- Arrives via tool result / `display_metadata` in transcript; no dedicated RPC.
- Live fixture: no live fixture — requires a tool that emits a diff card.

## 16. Review cards

- Rich review card type (`RichReviewCard.swift`) with Approve/Change/Skip + notes, multi-round.
  - iOS: `Conduit/Cards/RichReviewCard.swift`, `RichReviewCardViews.swift`; event `reviewSummary` (line 449).
- Live fixture: no live fixture — requires a review-producing tool.

## 17. Picture URLs in transcripts

- Pictures are stored inside persisted messages; `session.resume` accepts `inline_images` (bool) to include/exclude base64 copies (iOS line 3373).
- Fetch one picture: HTTP `GET /api/sessions/{id}/messages/around?row_id=&limit=1` (iOS `inlineImageRowPath`, `AppState+ChatSupport.swift:133`); data extracted via `MessageNormalizer.inlineImageDataURLs`.
- Gateway media: HTTP `/api/fs/read-data-url?path=...` (iOS `gatewayMediaRead`, line 151); downloads via `/api/fs/download`.
- Live fixture: `session_resume.json` (inline_images=false path).
---

## Fixture files (plan2)

See `app/src/test/resources/fixtures/plan2/`.
