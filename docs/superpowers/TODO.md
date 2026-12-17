# TODO — current work (v0.2.10)

Master builds as v0.2.10 (`versionCode 14` in `app/build.gradle.kts`). Plans 1–9 are largely built. See [ROADMAP](ROADMAP.md) for the status of each plan.

Older notes were removed as stale. They described unbuilt cloud-sandbox copies and a push decision that is already shipped. Push now works three ways (FCM relay fork in `relay/`, UnifiedPush, Direct Connection). See `app/src/main/java/app/conduit/android/push/PushTransport.kt`.

## Still to do

- **GPT-Live voice.** Not built. iOS speaks WebRTC to OpenAI, so Android needs a WebRTC library first. Classic, Gemini Live, Qwen Live, Grok Live, and Local Live are built. See `voice/VoiceMode.kt`.
- **Hermes speech streaming (`speak-stream`).** Replies are spoken once a piece is complete. The streaming speech socket is not ported. Live transcription (`transcribe-stream`) is built in `voice/HermesLiveTranscription.kt`.
- **Assistant app actions.** Chat indexing publishes `GET_THING` long-lived shortcuts (with `thingName` fallback in `MainActivity`/`AppNav`; see [FEATURES](../FEATURES.md)), Send to Hermes is built (`CREATE_MESSAGE` in `res/xml/shortcuts.xml`, `ConduitActionActivity` with confirmation and App Lock, `ShortcutSender`/`ShortcutChatStore`), Log to Hermes is ported as the sealed inbox broadcast, Call a Bot is built as one parameterised App Action like iOS's `CallBotIntent` (`launch/CallBotAction.kt`, `res/xml/shortcuts.xml`; also reachable by `app.conduit.android.action.CALL_BOT` and `conduit://widget/v1/call?profile=<name>`), and Ask about the screen's pending-screenshot composer/voice bridge is built (`launch/ScreenQuestion.kt`, `ui/ScreenQuestionViews.kt`). Still missing: Ask about the screen's `MediaProjection` capture pipeline, Quick Settings tile, external `ASK_ABOUT_SCREEN` entry, and Settings setup screen.
- **Outgoing calls.** Hermes calls ring through Telecom (`calls/ConduitConnectionService.kt`). The app does not place outgoing Telecom calls. Call a Bot starts an in-app voice conversation instead.
- **On-device checks.** Recent slices still need phone verification passes. The README "Project status" section says the same.

## Backlog restored 2026-12-13 — verify before picking up

Restored 2026-12-13 from the pre-rewrite TODO (`git show 024dcb49d099065e47f542d25ac494c1433a08ac:docs/superpowers/TODO.md`, the commit before the rewrite). Only still-missing "Not ported" detail and phone-check risks were restored. Lines now built (for example Local Live, Cloudflare Access, browser/OAuth sign-in, device-only Chat settings, Branch/Retry/Pin) and pure history (branch names, uncompiled flags, test counts) were not restored. Verify each item in code before picking it up; this section is a backlog source, not a verified gap list. Verified gaps live in [PORT-AUDIT](../PORT-AUDIT.md).

### Voice (Plan 4)

- **`speak-stream` speech streaming.** Hermes' own speech socket, so speech starts after a piece is made. Replies are still spoken once made whole (`speak()` in `data/HermesVoiceApi.kt`). The generic `openAudioSocket` helper exists in `data/Connection.kt`, but no caller opens `speak-stream` (checked 2026-12-13).
- **Live-call tools beyond `ask_thread` and `end_conversation`.** Jobs (`start_job`, `list_jobs`, `interrupt_job`, ask first), `show_on_screen`, approvals and questions by voice, `find_chat` / `open_chat` / `read_chat`, `recall_memory`, and the Hermes web search tool.
- **Photos on a call.** Mid-call still-photo input is not ported.
- **Provider consent screen.** Each live provider's consent flow and keys are not ported as an iOS-style consent screen.
- **Live style settings.** Voice picker, tone, greeting, and extra instructions for live calls.
- **Call saves and the call bar.** Saving calls as chats and the in-call bar are not ported.
- **Keep listening when locked.** Wake-phrase listening while the phone is locked / Conduit is off screen is not ported; listening is in-app while Conduit is on screen.
- **Voice messages (hold-to-record bar).** Composer hold-to-record voice messages are not ported.
- **Lock-screen Now Playing for Read Aloud.** No media session / Now Playing surface yet (`voice/ReadAloudController.kt` KDoc notes the iOS Now Playing control is not built).
- **GPT-Live.** See "Still to do" above (WebRTC library needed).

### Phone, widgets and sharing (Plan 9)

- **Sort it out / Remember it share actions.** The two share actions are not ported. Picking an existing chat when sharing is also outstanding.
- **Widget labels and resume title.** The launcher widget has no workspace/profile labels and no resume-last-chat title; both need iOS' widget snapshot.
- **Bots / Pulse / Usage widgets.** Only the open / New Chat / Talk launcher widget exists. The Bots, Pulse, and Usage widgets are not ported.
- **`conduit://new` link.** Entry handling exists in `MainActivity.kt` (scheme `conduit`, host `new` opens New Chat). Verify its depth against iOS before treating the link as done; the pre-rewrite TODO listed the link itself as not ported.
- **Assistant App Actions.** Chat indexing is built (`GET_THING` shortcuts and `thingName` fallback in `launch/AppShortcuts.kt`, `launch/ChatShortcutIndexer.kt`, `res/xml/shortcuts.xml`, `MainActivity.kt`), Send to Hermes is built (`launch/ShortcutSender.kt`, `launch/ConduitActionActivity.kt`, `res/xml/shortcuts.xml`), Log to Hermes is ported as the sealed shortcut inbox broadcast receiver (`launch/LogToHermesReceiver.kt`) and Settings > Shortcuts inbox (`ui/ShortcutInboxScreen.kt`), Call a Bot is built (`res/xml/shortcuts.xml`, `launch/CallBotAction.kt`, matching iOS's parameterised `CallBotIntent`), and Ask about the screen's waiting-screenshot bridge is built (`launch/ScreenQuestion.kt`, `ui/ScreenQuestionViews.kt`). Still missing: Ask about the screen's `MediaProjection` capture service, Quick Settings tile, external `ASK_ABOUT_SCREEN` entry, and Settings setup page.
- **Pair a Computer.** Sending sign-ins to another device is not ported.
- **Combined dashboards.** The merged multi-dashboard view is not built. Badge colours and the saved-dashboard badge exist (`ui/theme/ConduitBadges.kt`, used in `ui/SettingsInfoScreens.kt`); no merged view was found on 2026-12-13.
- **Last used marker.** No "last used" marker on saved dashboards.

### Bots and Bot Screen (Plan 6)

- **Bot Screen extras.** In-app install with sudo prompt, sandbox image switch, and pinch zoom are not built (`ui/BotScreenView.kt` KDoc, checked 2026-12-13). "Who is using it" is also outstanding.

### Skills, tools, models and plugins

- **Installed-skill detail pages and bulk switches.** Installed-skill/toolset detail pages and bulk Turn All On/Off are not ported (hub skill detail is built; see [FEATURES](../FEATURES.md)).
- **Connector editor, OAuth and Add Server.** Connector editor page (JSON/form), in-app OAuth sign-in, Add Server by hand, and saved keys are not ported. See also the verified connector entry in [PORT-AUDIT](../PORT-AUDIT.md).
- **Plugin settings and catalog detail.** Plugin settings pages, the catalog detail page with screenshots, and plugin sign-in commands are not ported. Restarting the gateway from the app is also outstanding.
- **Hosted apps.** `HostedAppsViews` equivalent is not ported.
- **Image generation model and Ultrafast.** The image generation model choice and the Ultrafast choice are not ported; iOS' model chooser page is replaced by menus.
- **Background review extras.** Background review on/off switch and intervals, and a slot's own endpoint field, were listed as not ported.

### Appearance and connection setup

- **App icon choice — deliberately skipped (rationale preserved).** iOS ships two icons (`Light.appiconset`, `AlternateIcons`) and both are the creator's Conduit-chan artwork, which must not be committed here. The Android launcher icon stays as is.
- **Connection Setup assistant sub-gaps.** iOS' address form, staged connection test, review step, Repair mode, and Cloudflare Access / TLS pages are not built (`ui/ConnectionSetupAssistant.kt` KDoc, checked 2026-12-13).

### Risks and phone checks

- **Sealing tested only against an in-test host.** Location/Health sealing was checked against a test host that derives the key the way iOS does (labels from `LocationCrypto.swift` / `HealthSyncCrypto.swift`), not against the real notifier. First real-host test: turn Location on with a host running the Conduit plugin and confirm `/location/status` reports stored; same for Health.
- **Wake-loop battery watch.** The wake loop restarts `SpeechRecognizer` every few seconds, which may beep or drain battery on some phones. Turn the switch off if so.
- **Light-mode colour checks.** Many hardcoded `Color.White` / `Color(0xFF…)` values remain (mostly chat bubbles and cards). Check Light mode screen by screen, especially `ReviewCard` and `InfoCardViews`.
- **Off-cable Tailscale test.** Install Tailscale on the phone (same account), scan the `tools/conduit-pair` QR, and sign in to the dashboard over Tailscale with no cable attached.
- **Link-cut phone test.** Re-run on the current build: Reconnecting banner shows, the chat does not jump to the top, and Stop stays available while Hermes writes.
- **Live voice phone checks.** Host plugin routes answer as iOS reads them (Gemini / Qwen / Grok), first-audio latency, echo on the speaker (`AcousticEchoCanceler` ignored on some phones — use headphones), a long call across a GoAway reconnect, push-to-talk slide-off cancel, and whether the plugin's `/api/audio/transcribe` takes `data_url` + `mime_type` as iOS sends it.
