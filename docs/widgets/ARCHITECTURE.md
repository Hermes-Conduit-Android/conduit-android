# Native home-screen widgets

Phase 0 recommendation for Android at `def05c8f9342`. Paths below are relative to
`app/src/main/java/app/conduit/android/` unless indicated. See the
[platform comparison](COMPATIBILITY.md) and [delivery plan](ROADMAP.md).

## What ships today

- `app/src/main/AndroidManifest.xml` registers the non-exported
  `launch/LauncherWidget.kt` provider. It renders `res/layout/widget_launcher.xml`
  for every ID with the same three localized actions and immutable activity
  PendingIntents. `res/xml/launcher_widget_info.xml` specifies 180 × 110 dp,
  a 3 × 2 target, both resize axes and no periodic updates. There is no
  configuration activity or size-dependent rendering in this provider.
- `ConduitApp.kt:onCreate` refreshes all instances after language and appearance
  initialization, **before** HTTP and connection setup. Keep that path safe
  during cold starts. A provider wake can start the whole application.
- `launch/WidgetLaunchLink.kt` validates Open, NewChat, Talk and Resume.
  `MainActivity.kt` handles intents, presents the app lock and forwards links
  through `launch/LaunchRequests.kt`. The pending widget bus holds one value.
  `ui/AppNav.kt` waits past sign-in, consumes it and uses Navigation Compose.
  Resume uses session ID and scope profile. This handler does not select or
  validate the link's dashboard. A syntactically valid link cannot establish
  authority. Keep existing shortcuts and the Quick Settings tile compatible.
- Talk signals the current chat or requests voice in a new chat.
  `ui/ChatScreen.kt` consumes `VoiceLaunch` and `ui/VoiceConversationSheet.kt`
  checks microphone permission before starting. Keep recording in that UI.

## Reuse boundaries

| Area | Existing owner | Proposed integration |
| --- | --- | --- |
| Session | `data/Connection.kt` owns sign-in, profile changes, REST and socket operations. `data/CredentialStore.kt` separates encrypted credentials and remembered dashboards. `data/AppLock.kt` controls unlock for the running process. | Check current authenticated scope after unlock. An unlocked process or remembered dashboard alone grants nothing. Never read credentials in a widget. |
| Agents | `ConduitApp.kt:onBotRosterLoaded`, `Connection.botRoster`, `data/BotWorkStore.kt` and dashboard/profile-scoped `data/BotWorkDiskCache.kt` | Project authorized roster entries and available work summaries. Keep profile keys distinct from display names. Use `data/BotLiveStatus.kt` only for observed status. Missing data means unknown. |
| Bot navigation | `launch/ConduitBotLink.kt` and `ui/AppNav.kt:resolveLinkedBotChat` | Reuse canonical chat resolution after scope checks. Never create chats while rendering. |
| Pulse | `data/PulseApi.kt`, `data/Pulse.kt` and `ui/PulseScreen.kt` | The screen remembers a feed page and may call `markSeen` after loading. Project a successful page before discarding it. Rendering must never mark, dismiss or rate cards. Reuse `pulseRoute(false)` inside AppNav. |
| Notifications | `push/PushNotifier.kt`, `ConduitMessagingService.kt`, `UnifiedPushReceiver.kt` and `DirectPushJobService.kt` in `push/` | Direct mode already schedules network-dependent polling through JobScheduler. Reuse completed app updates where available. Never schedule Direct mode for widgets or treat a notification payload as a feed. |

## Proposed data flow

1. Keep the existing provider and default actions for installed instances.
   Start with a pure Kotlin function mapping settings, available size, privacy
   state and optional local data to a bounded list of labels and actions.
   Add shared machinery only as the second use case needs it.
2. A Compose configuration activity validates the allocated ID against
   AppWidgetManager and provider, starts canceled, then saves atomically,
   redraws that ID and returns it on success. Gate account selection behind
   the existing unlock flow. Persist versioned private settings per provider
   and appWidgetId, including mode, ordered selections, style, disclosure
   choice and an opaque local account/profile binding. Never hardcode hosts,
   agents or credentials. Delete on removal. On restore reconcile remapped
   IDs and require rebinding before exposing account data.
3. Only with interested instances, project existing results off the UI thread.
   Share a small, timestamped snapshot per authorized scope. Default to counts
   or generic actions. Keep sensitive previews in memory pending storage
   review. Exclude tokens, server URLs, message bodies, raw JSON and remote artwork.
   After process death fall back to generic actions until trusted data returns.
   Coalesce equal updates, refresh affected IDs only and show stale age or
   hide expired rows. No widget fetch, timer, new service or backend.
4. Use explicit immutable activity PendingIntents with distinct identities
   per instance, slot and configuration generation. Extras alone do not
   distinguish them. Pass only opaque references. Treat exported activity
   input as untrusted. Resolve a saved slot after unlock, verify installation,
   generation, dashboard, profile and current target access, then dispatch
   once through existing navigation. Reject mismatches and offer setup.
   Never silently switch accounts, replay after another sign-in or route a
   missing bot to the current chat.
5. Extend existing sign-out and dashboard callbacks in `ConduitApp.kt` without
   replacing them. Also handle profile switch, lock, revoked access and
   privacy changes. Invalidate generations before clearing projections and
   replacing visible views. Drop late results from old generations. During
   unknown startup state publish only safe views. A launcher can retain a
   previous render or screenshot. Explain this before opt-in and suppress
   private previews entirely when app lock is enabled.
