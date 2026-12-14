# Conduit for Android — Plan 1: Foundation and chat core

> **Historical snapshot:** Archived Plan 1 implementation plan (2026-12-01), kept as a record of what was built. References below (such as SDK 35, `~/conduit-android`, `/tmp/hc`, and Hermes `0.23.5`) reflect the repo at that time. For current setup and architecture, see `docs/ARCHITECTURE.md`, `CONTRIBUTING.md`, and `docs/DEVELOPMENT.md`.

> Plan 1 of 9. Full scope and order: `docs/superpowers/ROADMAP.md`.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A native Kotlin Android phone app that signs in to a user's own Hermes dashboard, lists their chats, and lets them chat with Hermes with live streaming replies, tool steps, approvals and stop.

**Protocol facts verified live on Hermes 0.23.5 (2026-12-01), override anything below that disagrees:**
- Two auth modes. *Token mode*: header `X-Hermes-Session-Token: <token>` on REST, WebSocket `/api/ws?token=<token>` (no ticket). A loopback dashboard (`/api/status` → `auth_required:false`) embeds the token in `GET /` as `__HERMES_SESSION_TOKEN__="…"`; remote dashboards use `HERMES_DASHBOARD_SESSION_TOKEN`, which the user pastes. *Password mode*: login + ws-ticket as described below. `GET /api/status` is public; use it first to pick the mode.
- First frame after open: event `gateway.ready`.
- `session.create {}` returns `session_id` (live, e.g. `e7d5f071`) **and** `stored_session_id` (e.g. `20261201_102828_12a6b6`). Events and `prompt.submit` use the live id; `session.resume` and `session.list` rows use the stored id. Keep both per chat.
- `session.list` rows: `id,title,preview,started_at,message_count,source,_lineage_root_id`. Resume result: `messages[]` rows `role,text,timestamp,row_id[,reasoning]`, plus `session_id`, `session_key`, `running`.
- Turn events: `session.info`, `message.start`, `session.title`, `thinking.delta` and `reasoning.delta` (both → reasoning), `message.delta {text}`, `message.complete {text, status, usage, reasoning}`, `sessions.changed`.

**Architecture:** Same wire protocol as the iOS app (`/tmp/hc`, `Conduit/Services/HermesClient.swift`, `NativeAuthClient.swift`, `StreamEventParser.swift`): password login over HTTP for cookies, then `POST /api/auth/ws-ticket` for a ticket, then one JSON-RPC 2.0 WebSocket at `/api/ws?ticket=…` carrying requests, responses and `event` notifications. Pure-Kotlin protocol layer (auth, socket, parsers, chat reducer) is unit-tested on the JVM against fixtures recorded from a real dashboard; Jetpack Compose UI on top with one `ViewModel` per screen.

**Tech Stack:** Kotlin 2.x, Jetpack Compose (Material 3, BOM), navigation-compose, kotlinx-coroutines, kotlinx-serialization-json, OkHttp 4 (HTTP + WebSocket, `mockwebserver` for tests), `com.mikepenz:multiplatform-markdown-renderer-m3` for Markdown, `androidx.security:security-crypto` for the saved password, JUnit 4.

**Spec:** No separate spec. User decisions 2026-12-01: native Kotlin; full iOS feature set except Watch and car integrations; this plan is the first slice. Feature reference: `/tmp/hc/README.md` "Chat" section and the iOS sources named above.

## Global Constraints

- Project root: `~/conduit-android` (new git repo). Package / applicationId: `app.conduit.android`. App name: `Conduit`.
- `minSdk 26`, `targetSdk 35`, `compileSdk 35`, JDK 17.
- Never build: Android Auto, Wear OS (the only cuts the user made). Everything else is in scope for the app, but belongs to the later plan named in `ROADMAP.md`; do not start it here. Keep `net/`, `proto/`, `data/` free of UI code so later plans reuse them.
- Every WebSocket upgrade sends header `X-Conduit-Client: conduit` (lets the notifier plugin tell Conduit from Desktop).
- JSON-RPC frames are WebSocket **text** frames (`{"jsonrpc":"2.0","id":<int>,"method":…,"params":…}`); the gateway ignores binary frames.
- RPC `params` get `"profile": <name>` added when the selected profile is not `default` and the caller didn't set one (iOS `scopeParams`).
- Gradle on WSL (9 GB RAM): `org.gradle.jvmargs=-Xmx2g`, `org.gradle.workers.max=2`, `kotlin.daemon.jvmargs=-Xmx1g`. Never run two Gradle builds at once.
- No secrets in the repo. The fixture script reads `HERMES_URL`, `HERMES_USER`, `HERMES_PASS` from the environment and scrubs cookies/tickets from what it writes.
- Cleartext HTTP is allowed (dashboards are often on Tailscale `http://100.x…`); the sign-in screen warns when the URL is `http://` and the host is not private/Tailscale/localhost.

## Review Focus

1. **Socket drop mid-reply** (phone sleeps, Wi-Fi→LTE): app re-logs in, mints a fresh ticket, reconnects with backoff, re-runs `session.resume` for the open chat, and the transcript ends up complete with no duplicated text. → test in Task 4 (`ChatReducerTest.resumeAfterDropReplacesPartialStream`) and Task 2 (`RpcSocketTest.dropFailsPendingAndReconnects`).
2. **Base URL forms**: trailing slash, path prefix (`https://example.com/hermes`), `http`→`ws`, `https`→`wss`. → Task 1 (`DashboardUrlTest`).
3. **Bad sign-in**: wrong password (401/403), 429, a URL that isn't Hermes (HTML 200), no response — each gives its own message, never a crash. → Task 1 (`DashboardAuthTest`).
4. **Events for other chats** arrive while one chat is open → that chat ignores them; the list marks the other chat as updated. → Task 4 (`ChatReducerTest.ignoresOtherSessions`).
5. **Long transcripts** (300+ messages, big code blocks, fast deltas) → no jank/ANR: `LazyColumn` with stable keys, deltas coalesced at most every 50 ms. → Task 5 (`ChatViewModelTest.coalescesDeltas`).

---

### Task 0: Toolchain, project skeleton, live fixtures

**Files:**
- Create: `~/conduit-android/{settings.gradle.kts,build.gradle.kts,gradle.properties,gradle/libs.versions.toml,gradlew,gradle/wrapper/*}`
- Create: `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/app/conduit/android/MainActivity.kt`
- Create: `tools/capture-fixtures.mjs`
- Create: `app/src/test/resources/fixtures/{status.json,gateway_ready.json,profiles_list.json,session_list.json,session_create.json,session_resume.json,turn_events.jsonl}  — DONE in commit f568bdc (token mode; no password fixtures)`
- Create: `.gitignore`, `README.md` (build + install steps only)

**Interfaces:**
- Produces: a building app module; fixture files later tasks parse.

- [ ] **Step 1: Install toolchain without sudo.** Temurin JDK 17 tarball → `~/.local/jdk-17`; Android cmdline-tools → `~/Android/Sdk/cmdline-tools/latest`; `sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools"`; accept licenses. Export `JAVA_HOME`, `ANDROID_HOME` in `~/.bashrc`.
  Verify: `java -version` prints 17; `$ANDROID_HOME/platform-tools/adb version` runs.
- [ ] **Step 2: Skeleton.** Gradle wrapper, version catalog with the Tech Stack libs, Compose enabled, `INTERNET` permission, `android:usesCleartextTraffic="true"`, `MainActivity` showing "Conduit". One test `SmokeTest.kt` asserting `1 + 1 == 2`.
  Verify: `./gradlew :app:assembleDebug :app:testDebugUnitTest` → BUILD SUCCESSFUL; `app/build/outputs/apk/debug/app-debug.apk` exists.
- [ ] **Step 3: Fixture script** `tools/capture-fixtures.mjs` (Node 22, built-in `fetch` + `WebSocket`, no deps). Flow: `GET /api/auth/providers`; if `HERMES_USER` set, `POST /auth/password-login` JSON `{username,password}` and keep `Set-Cookie`; `POST /api/auth/ws-ticket` with cookies → `{ticket}`; open `/api/ws?ticket=` with `X-Conduit-Client: conduit`; call `profiles.list`, `session.list`, `session.create` `{}`, `prompt.submit` `{session_id, text:"Reply with the single word pong."}`, record every inbound frame with `method:"event"` to `turn_events.jsonl` until an event of type `message.complete`, then `session.resume` `{session_id, cols:96, source:"desktop"}`. Write each response's `result` to its fixture. Replace any `ticket`, cookie, or token value with `"REDACTED"`.
- [ ] **Step 4: Record.** Start the dashboard with `hermes dashboard` (port 9119), run `HERMES_URL=http://127.0.0.1:9119 node tools/capture-fixtures.mjs` (add `HERMES_USER/HERMES_PASS` if the dashboard has a password — ask the lead for them, never read `.env`). Stop the dashboard afterwards if you started it.
  Verify: all six fixture files exist and are non-empty; `grep -ri "ticket\|cookie" app/src/test/resources/fixtures` shows only `REDACTED`.
  If the ws-ticket call needs auth you don't have, stop and report — do not invent fixtures.
- [ ] **Step 5: Commit** — the lead commits (executor cannot).

### Task 1: Dashboard URL + password sign-in

**Files:**
- Create: `app/src/main/java/app/conduit/android/net/DashboardUrl.kt`, `net/DashboardAuth.kt`
- Test: `app/src/test/java/app/conduit/android/net/DashboardUrlTest.kt`, `DashboardAuthTest.kt`

**Interfaces:**
- Produces:
  - `object DashboardUrl { fun normalize(input: String): String /* throws IllegalArgumentException */; fun endpoint(base: String, path: String): HttpUrl; fun webSocket(base: String, ticket: String): String }`
  - `sealed class AuthError : Exception { BadCredentials; RateLimited; NotHermes; Network(cause); Server(status: Int) }`
  - `sealed interface AuthMode { data class Token(val token: String) : AuthMode; data class Password(val user: String, val pass: String) : AuthMode }`
  - `class DashboardAuth(baseUrl: String, client: OkHttpClient) { suspend fun status(): JsonObject /* GET /api/status */; suspend fun loopbackToken(): String? /* scrape GET / */; suspend fun socketUrl(mode: AuthMode): String /* token → ?token=, password → login+ticket → ?ticket= */; suspend fun needsPassword(): Boolean; suspend fun login(user: String, pass: String): List<Cookie>; suspend fun mintTicket(cookies: List<Cookie>): Pair<String, List<Cookie>> }`

- [ ] **Step 1: Failing tests.**
  - `DashboardAuthTest` token cases: `status()` parses `status.json` fixture; `loopbackToken()` extracts `abc` from HTML containing `window.__HERMES_SESSION_TOKEN__="abc";`; `socketUrl(Token("abc"))` == `ws://…/api/ws?token=abc` with no HTTP call; `socketUrl(Password(..))` does login then ticket.
  - `DashboardUrlTest`: `normalize("example.com/")=="https://example.com"`; `normalize("http://100.1.2.3:9119/")=="http://100.1.2.3:9119"`; `endpoint("https://e.com/hermes","/api/status").toString()=="https://e.com/hermes/api/status"`; `webSocket("https://e.com/hermes","t1")=="wss://e.com/hermes/api/ws?ticket=t1"`; `webSocket("http://h:9119","t")` starts with `ws://`; `normalize("ftp://x")` throws.
  - `DashboardAuthTest` (MockWebServer): providers `{"providers":[{"id":"password"}]}` → `needsPassword()==true`, `{"providers":[]}` → false; HTML 200 → `AuthError.NotHermes`; login 401 → `BadCredentials`, 403 → `BadCredentials`, 429 → `RateLimited`, 500 → `Server(500)`; login 200 with `Set-Cookie: hermes_session=abc` → cookie returned and sent on the next `POST /api/auth/ws-ticket` whose body `{"ticket":"T"}` yields `"T"`; ticket body without `ticket` → `Server(200)`; cross-origin redirect is not followed.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*Dashboard*'` → FAIL (unresolved references).
- [ ] **Step 3: Implement.** Login is `POST {base}/auth/password-login` JSON `{"username","password"}`. Ticket is `POST {base}/api/auth/ws-ticket` with the login cookies, returns `{ticket}`; merge any rotated cookies. OkHttp `followRedirects` only for same-origin (custom interceptor). `needsPassword` reads `GET /api/auth/providers` `providers[]`.
- [ ] **Step 4: Run** same command → PASS.
- [ ] **Step 5: Commit** (lead).

### Task 2: JSON-RPC WebSocket

**Files:**
- Create: `net/RpcSocket.kt`, `net/RpcError.kt`
- Test: `app/src/test/java/app/conduit/android/net/RpcSocketTest.kt`

**Interfaces:**
- Consumes: `DashboardUrl.webSocket`.
- Produces:
  - `class RpcError(val code: Int, override val message: String, val data: JsonElement?) : Exception()`
  - `class RpcSocket(client: OkHttpClient, scope: CoroutineScope) { val events: SharedFlow<JsonObject> /* params of method=="event" */; val state: StateFlow<SocketState>; suspend fun open(url: String); suspend fun call(method: String, params: JsonObject? = null, timeoutMs: Long = 30_000): JsonElement; var profile: String? ; fun close() }`
  - `enum class SocketState { Closed, Connecting, Open }`

- [ ] **Step 1: Failing tests** (MockWebServer `withWebSocketUpgrade`):
  - upgrade request carries header `X-Conduit-Client: conduit`;
  - `call("session.list")` writes a text frame with `"jsonrpc":"2.0"`, integer `id`, `method`; a reply `{"id":1,"result":{"sessions":[]}}` resolves it; `{"id":2,"error":{"code":-32000,"message":"x"}}` throws `RpcError(-32000,"x",…)`;
  - with `profile="work"`, params gain `"profile":"work"`; with `"default"` or null they don't; an explicit `profile` param is kept;
  - `{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta",…}}` is emitted on `events`;
  - a server request `{"id":"s1","method":"clarify","params":{}}` is answered with `{"jsonrpc":"2.0","id":"s1","error":{"code":-32601,…}}`;
  - no reply within `timeoutMs` → `TimeoutCancellationException`-derived failure;
  - `dropFailsPendingAndReconnects`: server closes socket → pending call fails, `state` becomes `Closed`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*RpcSocket*'` → FAIL.
- [ ] **Step 3: Implement** with OkHttp `WebSocket`, a `ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>`, and a 25 s `ping` RPC keepalive while open. Reconnect policy lives in Task 4, not here.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** (lead).

### Task 3: Protocol models and parsers

**Files:**
- Create: `proto/Models.kt`, `proto/StreamEvent.kt`, `proto/Parse.kt`
- Test: `app/src/test/java/app/conduit/android/proto/ParseTest.kt`

**Interfaces:**
- Produces:
  - `data class SessionSummary(val id: String, val title: String, val preview: String?, val updatedAt: Double?, val profile: String?, val archived: Boolean)`
  - `data class ChatMessage(val id: String, val role: Role, val text: String, val reasoning: String? = null, val tools: List<ToolStep> = emptyList())`, `enum class Role { User, Assistant, System }`
  - `data class ToolStep(val id: String?, val name: String, val input: String?, val output: String?, val done: Boolean)`
  - `data class Approval(val sessionId: String, val requestId: String, val command: String, val description: String?)`
  - `sealed interface StreamEvent { val sessionId: String }` with: `MessageStart`, `MessageDelta(text)`, `ReasoningDelta(text)` (from `reasoning.delta` and `thinking.delta`), `MessageComplete(messageId: String?, content: String?)` (content from `payload.text`, then `content`), `ToolStart(name, input, toolId)`, `ToolComplete(name, output, toolId)`, `ApprovalRequest(approval)`, `Busy(busy: Boolean)`, `Interrupted`, `Error(message)`, `TitleChanged(title)`, `SessionsChanged`
  - `object Parse { fun sessions(result: JsonElement): List<SessionSummary>; fun transcript(resumeResult: JsonElement): List<ChatMessage>; fun event(params: JsonObject): StreamEvent?; fun profiles(result: JsonElement): List<String> }`

- [ ] **Step 1: Failing tests** against Task 0 fixtures: `sessions(session_list.json)` non-empty with non-blank ids; `transcript(session_resume.json)` ends with an Assistant message whose text contains `pong` (case-insensitive) and has a User message before it; parsing every line of `turn_events.jsonl` yields at least one `MessageDelta` and exactly one `MessageComplete`; unknown event type → `null`; `profiles(profiles_list.json)` contains `"default"`. Inline cases copied from iOS `StreamEventParser.swift`: `message.delta` reads `payload.text` else top-level `text`, empty → null; reasoning reads `payload.reasoning`→`reasoning_content`→`text`→`content`; `tool.start` id from first of `tool_id`/`tool_call_id`/`call_id`, input from `args_text`/`input`/`arguments`/`args`; `approval.request` id from `payload.request_id` else `prompt_id`, command from `command` else `code`, description from `description` else `message`/`prompt`/`text` (iOS `HermesClient.swift:7198`); `session.busy` reads `payload.busy`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ParseTest*'` → FAIL.
- [ ] **Step 3: Implement.** Field names: read them from the fixtures; where the iOS parser accepts several aliases, accept the same ones. Skip transcript rows whose `display_kind` is `"hidden"` and rows with role `tool` (fold their output into the preceding assistant message's `tools`).
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** (lead).

### Task 4: Connection manager and chat reducer

**Files:**
- Create: `data/CredentialStore.kt`, `data/Connection.kt`, `data/ChatReducer.kt`
- Test: `app/src/test/java/app/conduit/android/data/ChatReducerTest.kt`, `ConnectionTest.kt`

**Interfaces:**
- Consumes: `DashboardAuth`, `RpcSocket`, `Parse`, `StreamEvent`.
- Produces:
  - `class CredentialStore(context: Context) { fun save(c: Credentials); fun load(): Credentials?; fun clear() }`, `data class Credentials(val baseUrl: String, val mode: AuthMode?, val profile: String = "default")  /* null mode = loopback token scraped each connect */` — `EncryptedSharedPreferences`.
  - `class Connection(store: CredentialStore, http: OkHttpClient, scope: CoroutineScope) { val state: StateFlow<SocketState>; val events: SharedFlow<StreamEvent>; val reconnected: SharedFlow<Unit>; suspend fun signIn(c: Credentials); fun signOut(); suspend fun sessions(): List<SessionSummary>; suspend fun profiles(): List<String>; suspend fun createSession(): ChatIds; /* data class ChatIds(val live: String?, val stored: String) */ suspend fun resume(id: String): List<ChatMessage>; suspend fun send(id: String, text: String); suspend fun interrupt(id: String); suspend fun answerApproval(a: Approval, choice: String) }`
  - `data class ChatState(val messages: List<ChatMessage>, val busy: Boolean, val approval: Approval?, val error: String?)`; `object ChatReducer { fun reduce(s: ChatState, sessionId: String, e: StreamEvent): ChatState; fun userSent(s: ChatState, text: String): ChatState }`

- [ ] **Step 1: Failing tests.**
  - `ChatReducerTest`: start+deltas "po","ng"+complete(content="pong") → one Assistant message `"pong"` (complete content replaces streamed text); `ignoresOtherSessions`: delta for another session id leaves state unchanged; ToolStart then ToolComplete with same `toolId` → one `ToolStep(done=true)` on the streaming message; ApprovalRequest sets `approval`, next MessageDelta keeps it, MessageComplete clears it; Interrupted → `busy=false`; Error → `error` set; `resumeAfterDropReplacesPartialStream`: state with partial "po" replaced by a fresh transcript list → no duplicate message.
  - `ConnectionTest` (MockWebServer serving providers, login, ticket and ws): `signIn` ends `Open`; server closes socket → Connection re-mints a ticket and reopens within 5 s (backoff 1,2,4,…,30 s; tests inject a fast clock) and emits `reconnected`; `send` calls `prompt.submit` with `{session_id, text}`; `interrupt` calls `session.interrupt` `{session_id}`; `answerApproval` calls `approval.respond` `{session_id, request_id, choice}`; `createSession` calls `session.create` `{}` and returns `ChatIds(live = result.session_id, stored = result.stored_session_id)`; `resume` calls `session.resume` `{session_id, cols:96, source:"desktop"}`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ChatReducer*' --tests '*ConnectionTest*'` → FAIL.
- [ ] **Step 3: Implement.** Reconnect only while signed in; stop on `AuthError.BadCredentials` and surface it. Approval choices are exactly `"once"`, `"session"`, `"always"`, `"deny"`.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** (lead).

### Task 5: Compose UI

**Files:**
- Create: `ui/SignInScreen.kt`, `ui/SessionsScreen.kt`, `ui/ChatScreen.kt`, `ui/MessageItem.kt`, `ui/ApprovalCard.kt`, `ui/AppNav.kt`, `ui/SignInViewModel.kt`, `ui/SessionsViewModel.kt`, `ui/ChatViewModel.kt`, `ConduitApp.kt` (Application holding one `Connection`)
- Modify: `MainActivity.kt`, `AndroidManifest.xml`
- Test: `app/src/test/java/app/conduit/android/ui/ChatViewModelTest.kt`, `SignInViewModelTest.kt`

**Interfaces:**
- Consumes: everything in Task 4.

- [ ] **Step 1: Failing tests.**
  - `SignInViewModelTest`: `http://203.0.113.5` → `insecureWarning=true`; `http://100.64.1.2`, `http://192.168.1.4`, `http://localhost`, any `https://` → false; `AuthError.BadCredentials` → message `"Wrong username or password."`; `RateLimited` → `"Too many attempts. Try again shortly."`; `NotHermes` → `"That address isn't a Hermes dashboard."`.
  - `ChatViewModelTest`: `coalescesDeltas`: 100 deltas emitted within 50 ms produce ≤ 3 state emissions and final text equals their concatenation; on `reconnected` it calls `resume` again for its session; sending clears the composer and appends the user message immediately.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ViewModelTest*'` → FAIL.
- [ ] **Step 3: Implement screens.**
  - Sign-in: URL, then by `/api/status`: loopback → connect directly; password providers → username/password; otherwise a "Session token" field, Connect button, error text, insecure warning. Saved credentials skip this screen on launch.
  - Sessions: top bar with profile dropdown (`profiles()`, switching saves `profile` and reconnects), pull-to-refresh, list (title, preview, relative time), FAB "New chat", overflow "Sign out". Reload on `SessionsChanged`.
  - Chat: `LazyColumn` keyed by message id, auto-scroll while at bottom; assistant text via Markdown renderer (code blocks monospace, horizontally scrollable); reasoning and tool steps folded behind a tap; `ApprovalCard` with Once / This session / Always / Deny; composer with Send, which becomes Stop while `busy`; connection banner when `state != Open`.
  - Material 3 dynamic color, dark mode, content descriptions on icon buttons, back gesture returns to Sessions.
- [ ] **Step 4: Run** `./gradlew :app:testDebugUnitTest :app:assembleDebug` → PASS, APK built.
- [ ] **Step 5: Live check on device/emulator** (lead does, or user): install `app-debug.apk`, sign in to the dashboard over Tailscale, open a chat, send "Reply with the single word pong.", see it stream; ask for a shell command to trigger an approval and answer it; tap Stop mid-reply; toggle airplane mode mid-reply and confirm the transcript recovers.
- [ ] **Step 6: Commit** (lead).
