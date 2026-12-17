# Port audit: Android vs iOS Conduit (2026-12-13, v0.2.10 `024dcb4`)

This revision updates the 2026-12-09 audit (master `466893f`); it does not supersede it in full. Each verified gap below was checked against shipped code at v0.2.10 by grep and read on 2026-12-13, and items listed under "Corrected" were removed because the code now builds them. An item from the 2026-12-09 audit with no entry here and no "Corrected" entry was **not** re-checked on 2026-12-13: it is listed in the appendix ("Unverified since 2026-12-09") and its absence here must not be read as built. The 2026-12-09 text remains in git history (`git show 024dcb49d099065e47f542d25ac494c1433a08ac:docs/PORT-AUDIT.md`, the commit before this rewrite).

## Corrected since 2026-12-09: now built (removed from the gap list)

| Area | What shipped | Evidence in code |
|---|---|---|
| Message menu: Branch, Retry, Pin reply | Wired to real handlers at the `ChatScreen` call site. The `comingSoon()` defaults in `MessageActions.kt` are fallbacks only. | `ui/ChatScreen.kt:1411-1415` (`viewModel::branch`, `viewModel::retry`, Pin reply toggles `PinnedReplies`); fallbacks at `ui/MessageActions.kt:252-257` |
| Calls: Telecom `ConnectionService` | Self-managed `ConnectionService`, not just a notification, for **incoming** calls. Manifest declares `android.telecom.ConnectionService`. Outgoing Telecom calls are not placed: `onCreateOutgoingConnection` returns `null`, so the service is incoming-only. | `calls/ConduitConnectionService.kt:30` (incoming) and `:50-53` (`onCreateOutgoingConnection` returns `null`); `AndroidManifest.xml:249-253` |
| Voice: Local Live | `VoiceMode.LocalLive` is ported (Hermes-turns mode). Caveat: Local Live agent mode (Live > Local) is still not ported. | `voice/VoiceMode.kt:23` and `:7-9`; `voice/live/LocalLive*.kt` |
| Connection: Cloudflare Access | Access token holder and interceptor, plus Cloudflare-edge sign-in. | `net/CloudflareAccess.kt`; `net/CloudflareEdge.kt`; `ui/SignInViewModel.kt` |
| Connection: browser/OAuth sign-in | Native OAuth flow with PKCE and a loopback redirect, driven from `SignInViewModel`. | `net/NativeOAuth.kt` (`NativeOAuthFlow`); `ui/SignInViewModel.kt:18` |
| Settings > Chat: device-only sections | Device-only cards for Text, Typing, Replies, Attachments, Activity and Feedback. Nothing reaches the host. | `ui/ChatDeviceSettingsCards.kt:53-60` |
| Push transport | FCM, UnifiedPush and Direct Connection all exist. The relay fork is built. | `push/PushTransport.kt:12-45`; `push/ConduitMessagingService.kt:19` (`FirebaseMessagingService`); `push/UnifiedPushReceiver.kt`; `relay/README.md:1-9` |
| Chat: Hermes notices | `notification.show` / `notification.clear` parse, render muted in-chat notice rows with expandable detail and copy/remove, update keyed notices in place, and persist notes locally per dashboard/profile/session. | `proto/HermesNotice.kt`; `proto/Parse.kt` (`notification.show` / `notification.clear`); `data/LocalChatNoteStore.kt`; `ui/HermesNoticeRow.kt`; `ui/MessageItem.kt`; `ui/ChatViewModel.kt` |
| Phone features: Quick Settings tile | One-shot Quick Settings tile opens a new chat via `unlockAndRun` (with localized subtitle); registered with `BIND_QUICK_SETTINGS_TILE` and `QS_TILE`. | `launch/ConduitTileService.kt:11-35`; `AndroidManifest.xml:174-183` |
| Widget/shortcut launch: workspace routing and per-profile voice | Talk and New Chat links naming a saved dashboard/profile switch there (saved credentials only; biometric targets raise the app lock; unknown/missing targets are ignored), and open a new chat when a profile switch is needed or the visible chat belongs to another profile. Launcher shortcuts stay New Chat and Talk only; per-profile voice launch is reachable through profile-scoped links/widget, matching iOS's profile parameter on the voice intent rather than icon shortcuts. | `ui/WidgetLaunchRouting.kt:23` (`resolveWidgetLaunch`); `ui/AppNav.kt:252-297`; `launch/WidgetLaunchLink.kt:140-141` (workspace UUID check) |
| Pending voice launch staleness | Queued voice launches carry profile/dashboard ids and a 30-second deadline (iOS `PendingVoiceLaunchPolicy` budget); taking an expired or mismatched one discards it instead of opening Voice later or in the wrong chat. | `launch/PendingVoiceLaunch.kt:4-43`; `ui/VoiceConversationSheet.kt:114-123` (`VoiceLaunch`) |
| App shortcuts: chat indexing | Pinned, recent and bot chats publish as long-lived dynamic shortcuts with the `actions.intent.GET_THING` capability (declared in `res/xml/shortcuts.xml`), debounced 2 s, privacy-safe (titles/labels only), capped beside New Chat/Talk with up to 2 slots reserved for bots (1 on a 3-slot launcher), skipped/cleared when biometric App Lock is enabled on the saved sign-in, stale entries removed on chat/dashboard/sign-out changes, and routed through `conduit://widget/v1/resume`, `conduit://session/…`, or `conduit://bot/…` (with a `thingName` extra fallback in `MainActivity`/`AppNav` failing closed on ambiguity). | `launch/AppShortcuts.kt`, `launch/ChatShortcutIndexer.kt`, `launch/LaunchRequests.kt` (`ThingLookupBus`), `res/xml/shortcuts.xml`, `AndroidManifest.xml` (`MainActivity` metadata), `MainActivity.kt`, `ui/AppNav.kt`, `ConduitApp.kt`, `SessionsViewModel.kt`, `BotsViewModel.kt` |
| Assistant App Actions: Call a Bot | One parameterised action like iOS's `CallBotIntent`: `actions.intent.CREATE_CALL` in `res/xml/shortcuts.xml` targets `MainActivity`'s `CALL_BOT` action with `extra_profile`; `CallBotAction` also accepts the `CALL_BOT` intent and `conduit://widget/v1/call?profile=…`, resolves the bot uniquely (failing closed on ambiguous names), queues pending requests with the 30-second `PendingVoiceLaunch` TTL behind App Lock/sign-in, confirms before switching profiles or opening voice (`CallBotConfirmDialog`, surfacing profile switches), blocks a second active call, and starts voice in a new chat; no per-bot launcher shortcuts. | `launch/CallBotAction.kt`; `launch/LaunchRequests.kt` (`CallBotBus`); `res/xml/shortcuts.xml`; `AndroidManifest.xml` (`CALL_BOT` filter, `android.app.shortcuts`); `ui/AppNav.kt`; `ui/CallBotConfirmDialog.kt` |
| Log to Hermes sealed inbox & Settings > Shortcuts inbox browser | The sealed event inbox, OTP/magic-link filter, encrypted 50-event/30-day offline queue, single-flight sender/browser, token-gated `app.conduit.android.action.LOG_TO_HERMES` receiver (fixed result enum, immediate enqueue + background drain, unverified caller source labeling), and Settings > On this device > Shortcuts inbox page are ported. Android automation apps use the broadcast action. | `launch/ShortcutInbox.kt`; `launch/ShortcutInboxController.kt`; `launch/LogToHermesReceiver.kt`; `ui/ShortcutInboxScreen.kt`; `AndroidManifest.xml` |
| Ask Hermes about screen: pending-screenshot bridge | Ported the waiting-screenshot store and policy (5-minute recent-chat window, 5-second on-screen grace, max 4 pending screenshots with oldest-file eviction, dashboard isolation, offline parking, `lastUsedAt` persistence, untrusted-external safety flags), lossless PNG `AttachmentStaging.stageScreenshot`, foreground/lock/sign-out lifecycle wiring, composer chip + `"New Chat"` move button, `ScreenQuestionVoiceBanner` over voice, and live-voice `ask_thread` delegation instructions. Screen capture (`MediaProjection`), Quick Settings tile, external `ASK_ABOUT_SCREEN` entry, and Settings setup UI remain to be added on top of this bridge. | `launch/ScreenQuestion.kt`; `data/Attachments.kt` (`stageScreenshot`); `ui/ScreenQuestionViews.kt`; `ui/ChatViewModel.kt`; `ui/ChatScreen.kt`; `ui/Composer.kt`; `ui/VoiceConversationSheet.kt`; `voice/live/GeminiLiveInstructions.kt`; `ui/AppNav.kt`; `MainActivity.kt`; `ConduitApp.kt` |

## Still missing at v0.2.10 (verified in code)

**Voice**

- **GPT-Live.** There is no GPT-Live `VoiceMode` entry and no WebRTC code or dependency. `voice/VoiceMode.kt:8-9` says GPT-Live needs its own wire protocol. iOS speaks WebRTC to OpenAI, so this needs a WebRTC library on Android.
- **`speak-stream`.** Hermes' streaming speech socket is not ported: a reply is spoken only once it has been made whole. (The live transcription socket is a different socket and **is** built: `transcribe-stream` lives in `voice/HermesLiveTranscription.kt`, opened via `openLiveTranscription` in `data/HermesVoiceApi.kt`. No caller opens `speak-stream`; the generic `openAudioSocket` helper in `data/Connection.kt` takes a path but nothing passes `speak-stream`.)
- **Live-call tools.** A live call offers only `ask_thread` and `end_conversation`. Missing: jobs (`start_job`, `list_jobs`, `interrupt_job`), `show_on_screen`, approvals and questions by voice, find/open/read chat, recall memory, and the Hermes web search tool. See `voice/live/GeminiLiveInstructions.kt:40-43`.
- **Photos on a call.** The still-photo input is not ported (`voice/live/QwenLiveProtocol.kt:56`; also listed in `voice/live/GeminiLiveConversationController.kt:34`).

**Connectors (Skills & tools)**

- **Connector editor and OAuth sign-in.** There is no connector editor page, no in-app OAuth sign-in, no Add Server by hand, and no saved keys. An OAuth connector tells the user to finish signing in from the Hermes dashboard. See `ui/CapabilityExtras.kt:510-511` and `:732`.

**Groups and rooms**

- **Linked rooms: partial.** Receiving and answering invites is built: `RoomInvitesApi` (`data/RoomInvites.kt:231-249`), the join card `RoomInviteSheet` (`ui/RoomExtrasUi.kt:154`), and the Room Invites section in `ui/GroupChatsScreen.kt:361-409`. Still missing: creating and managing Links with friends' Conduits, and sending or drafting invites from Android. `RoomInvitesApi` has no send or create call.
- **Per-room pictures.** Room settings carry no picture. There is no picture or avatar field in `data/GroupsApi.kt`, `data/GroupRoomSettings.kt` or `ui/GroupRoomSettingsSheet.kt`. Room file attachments exist, but they are not a room picture.

**Bots**

- **Animated avatars.** GIF/video pictures, Bring to Life, and generated pictures are not built. `ui/BotEditorScreen.kt:115-117` says this in so many words.

**Appearance**

- **V2-shell appearance items.** `ui/AppearanceSettingsScreen.kt` has only Accent color, Theme, Avatar shape, a Chats preview switch, a Moving background switch, and App language (`:99`, `:124`, `:145`, `:166`, `:181`, `:196`). There are no settings for Tabs/Edit Tabs, Main button, Sessions bar, Chat voice button, Project chats, Layout, or window background.

**Phone features**

- **Assistant App Actions: Ask about the screen capture & entry.** The waiting-screenshot bridge (`launch/ScreenQuestion.kt`, composer/voice UI, lossless `stageScreenshot`, routing, and live-voice instructions) is built; `MediaProjection` screen capture, the Ask-about-screen Quick Settings tile, external `ASK_ABOUT_SCREEN` entry, and the Settings setup page are still missing.
## Appendix: Unverified since 2026-12-09

The following items were gaps in the 2026-12-09 audit. The 2026-12-13 revision dropped them with no "Corrected" evidence and no re-check, so each is **unverified** here: neither confirmed still-missing nor confirmed built. Re-check in code before relying on any item. Where a file now exists on disk, that alone is noted as a needs-check, not as a built claim.

- **Tasks board editor.** The 2026-12-09 audit listed the board editor (with bulk actions and the other detail panels) as missing. `data/KanbanBoardAdmin.kt` and `ui/KanbanBoardEditorSheet.kt` now exist in the tree. That existence is a needs-check only: no verification was done that the editor is wired up or works, so this is not a built claim.
- **Scheduled-jobs extras.** Pinning, "From a blueprint", Show runs in Chats, the notify and "let the bot act" switches, the per-job Model page, and the Advanced card (script, run mode, change monitor, skills, continuity), plus the profile-zone label.
- **Chat Gateway entry and Folders.** The chat menu's "Gateway" entry (was `comingSoon()`) and the Chats Folders header button, with the iOS project extras (search within projects, sort, rename/delete project, New conversation inside a project).
- **Location background layer, agent locate, and maps.** The background layer (saved-place arrive/leave, visits, significant moves), the agent's on-demand locate, maps lookups/navigation, and address search in the place editor. (Pulse-spot geofencing shipped separately; do not conflate it with the general background layer.)
- **Health background sync and HealthKit-only groups.** Background delivery / periodic sync, HealthKit-only groups and metrics (Mobility, Symptoms, Hearing), detailed raw readings, logged records, cycle days, the read log, and `/voice-tools` reads.
- **Bot Screen sudo install and pinch zoom.** In-app install with sudo, the sandbox image switch, and pinch zoom (the viewer itself exists; see `ui/BotScreenView.kt` KDoc).
- **MCP flows.** Bot-editor MCP setup flows beyond the on/off switches: catalog, API keys, OAuth, and Add Server from the bot context. (The separate connector OAuth gap above is the verified Skills & tools entry.)
- **Combined dashboards.** The merged multi-dashboard view, with the related dropped sign-in items Pair a Computer and the Last used marker. (Saved-dashboard badge colours exist in `ui/theme/ConduitBadges.kt`; that is not the merged view.)
- **Setup-assistant gaps.** The iOS address form, staged connection test, review step, Repair mode, and Cloudflare Access / TLS pages (`ui/ConnectionSetupAssistant.kt` KDoc lists these as not built; not re-verified end to end on 2026-12-13).
- **Light-mode risk.** Roughly 178 hardcoded colours at audit time; Light mode unverified screen by screen, especially `ReviewCard` and `InfoCardViews`.
- **Assistant App Actions: Send to Hermes, Log to Hermes, Call a Bot, and Ask-screen bridge built; capture/entry pending.** Send to Hermes is built: `res/xml/shortcuts.xml` declares `actions.intent.CREATE_MESSAGE`, `ConduitActionActivity` handles `app.conduit.android.action.SEND_TO_HERMES` with a confirmation screen, App Lock gate, and result extras, and `ShortcutSender`/`ShortcutChatStore`/`ShortcutSendRuntime` implement sending, named-chat reuse, reconnect/reopen recovery, and reply waiting. Log to Hermes is ported as the broadcast receiver and sealed Settings browser noted under Corrected above. Call a Bot is built too (see Corrected above). Ask about the screen's pending-screenshot bridge is built; its `MediaProjection` capture flow, Quick Settings tile, and Settings setup page remain (Plan 9). The restored backlog in [TODO](superpowers/TODO.md) carries the remaining items.

## Suggested order

1. `speak-stream` and the live-call tools. Neither needs a new dependency.
2. Connector OAuth sign-in, the connector editor, and Add Server by hand.
3. Linked-room creation and invite sending, per-room pictures, and animated avatars.
4. GPT-Live, after a decision on the WebRTC library.
5. V2-shell appearance settings.
