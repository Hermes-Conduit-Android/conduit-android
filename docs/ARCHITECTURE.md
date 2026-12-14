# Conduit for Android — Architecture

Conduit is a native Kotlin Android client (single-module app in `app/`, package `app.conduit.android`) for a Hermes Agent host. This repo
holds the phone app, the Node push relay in `relay/`, and tools in `tools/`. The Hermes dashboard and its `conduit_push` plugin run on the
host and are **not** in this repo; the app reaches them over the dashboard connection below. Paths are repo-relative.

## Package map

| Package | Responsibility | Key files / classes |
|---|---|---|
| app entry | Process wiring; single-activity Compose host | `ConduitApp.kt`, `MainActivity.kt` |
| `data` | Dashboard client, chat state, stores, feature APIs | `Connection.kt`, `ChatReducer.kt`, `DashboardRegistry.kt` |
| `proto` | Hermes wire JSON → models (parsers; `Parse.kt` imports `data.*`) | `Parse.kt`, `StreamEvent.kt`, `Cards.kt` |
| `net` | HTTP, WebSocket RPC, sign-in, Cloudflare Access | `DashboardHttp.kt`, `RpcSocket.kt`, `DashboardAuth.kt` |
| `push` | Pairing, 3 push transports, notifications, E2E | `PushTransport.kt`, `PushNotifier.kt`, `NotificationE2E.kt` |
| `voice` | Classic voice loop, dictation, read-aloud, wake phrase | `VoiceMode.kt`, `VoiceConversation.kt` |
| `voice/live` | Streaming live-voice provider wires | `GeminiLiveProtocol.kt`, `LocalLiveProtocol.kt` |
| `calls` | Hermes calls as Android Telecom calls | `ConduitCallManager.kt`, `ConduitConnectionService.kt` |
| `location` | Sealed location sharing, spots/geofences | `LocationController.kt`, `LocationCrypto.kt` |
| `health` | Sealed Health Connect sharing | `HealthController.kt`, `HealthConnectSource.kt` |
| `launch` | Shortcuts, widget, share sheet, deep links | `AppShortcuts.kt`, `LauncherWidget.kt`, `ShareIntentReader.kt` |
| `update` | GitHub Releases self-update | `AppUpdateController.kt`, `GitHubReleaseClient.kt` |
| `ui` | Compose screens, ViewModels, navigation | `AppNav.kt`, `ChatScreen.kt`, `ChatViewModel.kt` |
| `ui/cards` | Rich-card views (`conduit_show` output) | `CardFrame.kt`, `ComposedCard.kt`, `MapCard.kt`, `DiffCard.kt` |
| `ui/render` | Markdown parsing (parser/splitter Java-only; inline/highlighter use Compose types) | `MarkdownDocumentParser.kt`, `CodeHighlighter.kt` |
| `ui/theme` | Colors, surfaces, appearance settings | `ConduitColors.kt`, `Appearance.kt` (`AppearanceSettings`) |
| `ui/work` | Bot-work beside pane inside chat | `BotWorkPanel.kt`, `BotWorkBesidePane.kt` |
| `relay/` | Node push relay (FCM fork) | `relay/src/server.mjs`, `relay/src/fcm.mjs` |
| `tools/` | CI-parity checks, fixtures, pairing helper | `tools/check.sh`, `tools/capture-fixtures.mjs` |

## Packages

- **App entry** (`ConduitApp.kt`, `MainActivity.kt`). `ConduitApp` (`Application`) owns the one shared OkHttp client (25 s WS pings, no read
  timeout, Cloudflare Access interceptor), the one `Connection`, encrypted credential/registry stores, push, voice backends, location/health
  controllers, and the updater. `MainActivity` hosts Compose (`AppNav`), gates on the biometric lock screen, and routes intents (deep links,
  share sheet, notification taps, answered calls).
- **`data`**. App logic and state, no UI: `Connection` is the dashboard client facade (WebSocket RPC plus plugin REST, reconnect,
  profiles, sessions, prompts, approvals); `ChatReducer` is the pure chat state machine; `CredentialStore`/`DashboardRegistry` keep
  encrypted saved sign-ins for multiple dashboards. Feature APIs/stores sit beside it, e.g. `BotWorkStore`, `HermesVoiceApi`
  (`VoiceBackend`), `SpeechServerApi`, `HermesCallsApi`, `KanbanApi`, `CronApi`, `PulseApi`, `GroupsApi`, `ChatCache`.
- **`proto`**. Wire-to-model parsers: `Parse` turns dashboard JSON into session/message/bot/project models, `StreamEvent` is the parsed
  gateway event stream, and `Cards` (with `InfoCards.kt`, `BoardCards.kt`, `DiffCards.kt`, `MediaCards.kt`, `ReviewCards.kt`,
  `ComposedCards.kt`) normalizes `conduit_show` rich cards before drawing. Note that `Parse.kt` imports `data.*` helpers (`tr`/`trf`,
  `AttachmentText`, `SessionAuthority`, `SplitPrompt`), so parsing depends on `data` localization/helpers rather than standing alone.
- **`net`**. Transport and sign-in: `DashboardHttp` (dashboard REST), `RpcSocket` (JSON-RPC 2.0 over WebSocket), `DashboardAuth`
  (`AuthMode`, provider discovery, ws-tickets), `DashboardSignIn` (which sign-in a dashboard offers), `NativeOAuth` (native PKCE loopback),
  `CloudflareAccess`/`CloudflareEdge` (Access service token, interactive edge cookie).
- **`push`**. Pairing, transport resolution, notification drawing, E2E envelopes (`NotificationE2E`, `conduit_e2e`). All transports
  converge on `PushNotifier.handle`; entry points are `ConduitMessagingService` (FCM), `UnifiedPushReceiver` (UnifiedPush), and
  `DirectHostPushWatcher` (Direct). See "Push transports" below and `relay/README.md` for the relay side.
- **`voice`** + **`voice/live`**. Classic turn-based loop, dictation, read-aloud, wake phrase; `VoiceMode` names Classic, Gemini Live,
  Qwen Live, Grok Live, Local Live. Gemini/Qwen/Grok share one Gemini-shaped session via per-provider wire adapters in
  `voice/live/*Protocol.kt` (`DirectLiveProvider` covers those three); Local Live has its own session and is not a `DirectLiveProvider`.
  See "Voice providers" below.
- **`calls`**. Hermes calls as real Android calls: `ConduitCallManager` registers a self-managed `PhoneAccount` named "Hermes",
  `ConduitConnectionService` is the Telecom `ConnectionService`, `IncomingCalls` draws the full-screen ringing notification (and rings as a
  notification when Telecom refuses), `CallPlan` is the pure ring/missed/busy/notify rule.
- **`location`**. Phone-to-Hermes location sharing: `LocationController`/`LocationSyncEngine` own settings and sync, `LocationFixProvider`
  reads fixes, `GeofenceSpotMonitor` watches saved spots, and `LocationCrypto` (`SealingScheme`: X25519 + HKDF-SHA256 + ChaCha20-Poly1305)
  with `SealedHostClient` seals every batch to the bound dashboard/profile (`SharingStorage`).
- **`health`**. Health Connect sharing on the same sealed machinery: `HealthConnectSource` reads Health Connect records, `HealthSyncEngine`
  batches chosen categories, `HealthController` drives settings/sync. Sync runs when Health settings asks and at app open (15-minute floor);
  the file notes there is no background worker yet.
- **`launch`**. Entry points outside the app chrome: `AppShortcuts` (New Chat, Talk), `LauncherWidget` (`AppWidgetProvider`), `ShareIntentReader`
  (share-sheet files copied into a composer draft), deep-link parsers/buses (`ConduitBotLink`, `ConduitSessionLink`, `WidgetLaunchLink`).
- **`update`**. Self-update from GitHub Releases: `AppUpdateController` coordinates checks, cached APK downloads, Data Saver/Wi-Fi-only
  constraints; `GitHubReleaseClient` fetches over HTTPS-only hosts, honors ETags, verifies SHA-256 before `ApkInstaller` runs.
- **`ui`**. Compose UI: `AppNav` (navigation host), screens (`ChatScreen`, `BotsScreen`, `ProjectsScreen`, `SessionsScreen`, `PulseScreen`,
  `TasksScreen`, settings, sign-in, pairing), ViewModels (`ChatViewModel`, `BotsViewModel`, `SignInViewModel`, …), `MarkdownContent`, `LockScreen`.
- **`ui/cards`**. Views for `proto` rich cards, dispatched by the exhaustive `when` over `RichCard` in `CardFrame.kt` (that `when` is
  the source of truth for kinds): board, callout, composed, contact, diff, info, map/place/places, media, review, status, and the rest.
- **`ui/render`**. Markdown parsing for native Compose rendering: `MarkdownDocumentParser` (blocks) and `MarkdownSplitter` are Java-only
  (`java.util.Locale`), while `InlineMarkdownParser` and `CodeHighlighter` import `androidx.compose.ui.*` types (`Color`,
  `AnnotatedString`, `SpanStyle`). Only the parser/splitter are free of Compose types.
- **`ui/theme`**. Visual tokens/appearance: `ConduitColors` (dark default, light values), `AppearanceSettings` (persisted theme/accent,
  loaded in `ConduitApp.onCreate` immediately after `AppLanguageController.init`, which runs first), surfaces/chrome/backdrop/badge/motion
  helpers. `ConduitTheme` itself lives in `ui/`.
- **`ui/work`**. Bot-work beside pane inside chat: `BotWorkPanel`, `BotWorkBesidePane`, `BotWorkChatChrome`, question cards
  (`BotWorkQuestionCards.kt`), backed by `data/BotWorkStore` and its on-disk cache.
- **`relay/`** (Node ≥ 22, ESM). Node push relay forked from the upstream APNs notifier and retargeted to Android FCM; see
  `relay/README.md` for registration, pairing, and endpoints. Code: `relay/src/server.mjs`, `fcm.mjs`, `unifiedpush.mjs`, `apns.mjs`
  (retained upstream); tests are `node --test` in `relay/test/`.
- **`tools/`**. `tools/check.sh` runs the CI gates (see `./tools/check.sh --help` for subsets); `tools/ci/check_repo.py` and `tools/l10n/`
  hold the Python checks; `tools/capture-fixtures.mjs` records redacted dashboard traffic (see its header; `--plan2` writes
  `fixtures/plan2/`). **Warning:** `tools/conduit-pair` defaults to a personal tailnet URL and a personal username, so `--url`/`--user`
  are effectively mandatory.

## How the app talks to the Hermes dashboard

One active dashboard + profile at a time (`Connection` in `data/Connection.kt`; saved sign-ins in `data/DashboardRegistry.kt`). Chat runs
over WebSocket JSON-RPC 2.0 (`net/RpcSocket.kt` to `/api/ws?token=…` or `?ticket=…`): client requests `{jsonrpc,id,method,params}`, `event`
notifications (first frame `gateway.ready`, where the app advertises `client.capabilities {server_requests:true}`), and server requests with
string ids (approvals, clarify) answered back on the same socket. Everything else is REST via `net/DashboardHttp.kt` — core `/api/...`
routes and the host plugin's `/api/plugins/conduit_push/*` routes through `Connection.dashboardPluginRequest` (profile-parameter shape
adapts to plugin capabilities the host advertises) — plus signed audio sockets via `Connection.openAudioSocket` for Hermes speech and
live-voice relays.

Sign-in is decided once from `GET /api/auth/providers` (`net/DashboardSignIn.kt` → `DashboardSignInDecision`, seven cases: Password,
PasswordOrBrowser, Browser, LegacyBrowser, SessionTokenOnly, InteractiveRequired, NoSignInMethod — recognizable Hermes naming no usable
sign-in method, surfaced as an auth error). `AuthMode` (`net/DashboardAuth.kt`) carries it: `Token` (pre-issued, header
`X-Hermes-Session-Token`, ws `?token=`; loopback uses `mode = null` and scrapes `__HERMES_SESSION_TOKEN__` from `GET /` fresh per connect),
`Password` (`POST /auth/password-login` cookies → `POST /api/auth/ws-ticket`), or `Bearer` (native PKCE via `net/NativeOAuth.kt`, `POST
/auth/native/token`, refreshed at `/auth/native/refresh`, bearer mints the ws-ticket). Behind Cloudflare Access,
`CloudflareAccessInterceptor` (wired in `ConduitApp`) adds the per-origin service token and/or harvested `CF_Authorization` cookie to REST
and the socket upgrade alike. Credentials stay encrypted on-device; a saved sign-in may require the biometric lock (`data/AppLock.kt`).

## Push transports

`push/PushTransport.kt` (`PushTransportResolver`): under Automatic the app picks FCM only when Firebase is available **and** a relay URL is
configured, else UnifiedPush when a distributor is selected, else Direct; explicit preferences override. All three converge on
`PushNotifier.handle`, where sealed payloads (`conduit_e2e`, `push/NotificationE2E.kt`) are opened — the transport in between sees routing
fields only.

- **FCM relay**: Hermes → `relay/` (`relay/src/server.mjs`, `relay/src/fcm.mjs`) → `ConduitMessagingService` → `PushNotifier`;
  registration via `push/RelayClient.kt` / `push/TokenProof.kt`. See `relay/README.md`.
- **UnifiedPush**: on-device distributor (ntfy, NextPush, Sunup); the relay POSTs to its endpoint (`relay/src/unifiedpush.mjs`) and
  `push/UnifiedPushReceiver.kt` feeds `PushNotifier`.
- **Direct Connection**: no relay or Google services; `DirectHostPushWatcher` polls the signed-in dashboard's plugin feeds (foreground
  loop, `DirectNotificationService`, `DirectPushJobService`).

## Voice providers

`voice/VoiceMode.kt` offers Classic plus four live modes; credentials for hosted live providers are minted by the Hermes host plugin and
never held on the phone (`ConduitApp`). Wire files: Classic (`voice/VoiceConversation.kt` over `data/HermesVoiceApi.kt`), Gemini Live
(`voice/live/GeminiLiveProtocol.kt`), Qwen Live (`voice/live/QwenLiveProtocol.kt`), Grok Live (`voice/live/GrokLiveProtocol.kt`, via host
relay), Local Live (`voice/live/LocalLiveProtocol.kt`, via host relay). Not ported: streaming `speak-stream` TTS, Local Live agent mode,
and GPT-Live (no `VoiceMode` entry or WebRTC wire; see `voice/VoiceMode.kt` and `docs/superpowers/TODO.md`).

## Wire-protocol documentation

`docs/protocol/plan2.md` is the only wire-protocol document in this repo: Plan 2 chat (attachments, reactions, slash commands, steer/queue,
`session.mutate`/`session.title`, clarify, context breakdown, compression, usage events, projects, read state, card arrival, `::preview`,
diff/review cards, picture URLs), recorded against a live dashboard with fixtures in `app/src/test/resources/fixtures/plan2/`. Plans 3–9
have **no** `planN.md` protocol doc; their wire formats live only in code — `proto/`, `push/NotificationE2E.kt`, relay pairing/token-proof
in `push/` + `relay/src/*.mjs`, voice wires in `voice/live/*Protocol.kt`, sealed location/health in `location/LocationCrypto.kt` — and in
`docs/superpowers/ROADMAP.md` / `docs/superpowers/TODO.md` notes. `tools/capture-fixtures.mjs` is the capture path for documenting them as
Plan 2 was.
