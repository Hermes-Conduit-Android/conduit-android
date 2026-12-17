# Development status

Phase 0 records a source investigation at Android `def05c8f9342` and iOS
`4e3f7c1b23cd4ecb6dea93b08c6de7136ad5bde3`. Performance measurements remain future work.

| Area | Status |
| --- | --- |
| Phase 1 (Quick Assistant) | Implemented. Ten Samsung device tests were reported successful for Phase 1. `LauncherWidget` keeps its provider identity and redraws on `onAppWidgetOptionsChanged`. Height below 110 dp, or unknown, draws `widget_launcher_compact`; otherwise `widget_launcher` (expanded). Open, New Chat and Talk links are unchanged. Resize minimums are 180 × 56 dp, subject to launcher grid and padding. At the declared sizes, controls have 48 dp touch targets and labels can ellipsize; the Open mark has a content description. No new dependencies, requests or services. |
| Phase 2 (Configuration and appearance) | Implemented. `LauncherWidgetConfigActivity` (exported for the launcher, checks provider ownership at launch and save, and returns CANCELED unless the user saves) edits `WidgetSettings`: Follow app / Light / Dark and Show private content (default off, reserved; nothing private is rendered). `WidgetSettingsStore` keeps one versioned JSON value per appWidgetId in the `conduit_widget_settings` preferences; missing, damaged or newer values read as defaults. The provider deletes settings in `onDeleted`, restores appearance and clears private display permission in `onRestored`, and redraws on save, app theme changes and Android configuration changes delivered while the app process is running. When the process is stopped, the launcher may retain the last appearance until the next widget update or app start. `widgetFeatures="reconfigurable"` enables reconfiguring on Android 9+ launchers; elsewhere remove and re-add. Existing placements keep working with defaults, and the provider identity is unchanged. No dependencies, requests, services or credential changes. |
| Android baseline | Verified existing RemoteViews provider, launcher resources, launch handlers and code paths for account, voice, roster, Pulse and notifications. |
| iOS comparison | Verified WidgetKit configuration and snapshot code by source inspection. Runtime behavior and launcher rendering were outside Phase 0. |
| Rendering recommendation | Extend RemoteViews and retain the existing provider identity. Revisit Glance if layout complexity warrants a measured comparison. |
| Data access | Start with generic actions and bounded projections of already loaded data. No additional backend service is required. |

## Phase 3 Agent Dock

The separate picker entry shares widget appearance and privacy settings. Each
instance saves an ordered selection for one dashboard, sign-in and profile.
The widget uses roster and avatar data already loaded by Conduit. Opening Bots
warms the roster if the app has just started. Restore keeps appearance and
clears the targets and privacy opt-in. Home screen actions verify current
roster access before opening an existing canonical Bot Chat. A selected agent
is pinned to the Bot Chat it had when chosen and becomes unavailable if that
chat changes, so a replaced agent never opens another chat. Locking the app
refreshes the widget at once. Load Bots before configuring; reconfiguring
loads the saved dock settings.

Polish: private names and pictures follow only **Show private content**, and
the configuration explains home screen visibility. A failed or dropped roster
request no longer clears the in-memory roster, so tiles survive ordinary
disconnection; sign-out, account change and app lock still clear it, and taps
revalidate against the server; the cache can only agree with the fresh roster.
Locking the app clears it, so unlocking needs Bots opened again. A header with a
48dp settings shortcut and two tile sizes scale to the widget (minimum height
112dp). After process death, open Bots to reload the roster.
Not yet device tested.

Avatar reliability: Bots reads pictures through the on-disk picture store, and a
fresh stored copy never reaches the dock's fetch callback, so the dock only got
pictures downloaded in the current session. The dock now fills missing pictures
from that store whenever a roster loads, and shows a neutral initials monogram
when there is none. Stored pictures are keyed by bot name only, so the store is
cleared on sign-out and account change. A generation counter bumped by `clear()`
makes in-flight fetches and refreshes discard their write, returned picture and
callback if the store was cleared meanwhile. After process death the roster is not
persisted; open Conduit or Bots once and tiles return with their stored pictures.

## Visual redesign (design contract v1.0)

Device acceptance of the first Agent Dock look failed (tiny pictures in grey
slabs). The dock and the launcher widget now share one appearance system with
four themes (JARVIS HUD, Retro terminal, AMOLED, Material You), responsive
Horizontal, Grid and List layouts, large masked pictures, per-widget
customization and a live configuration preview built from the same RemoteViews.
See [DESIGN.md](DESIGN.md). Settings store version 2 migrates version 1 values
as Material You. The old tile grid arithmetic (`dockGrid`) is replaced by
`planDock`, and its test by the plan tests in `WidgetStyleTest`.
Unit tests, lint and the simulated gallery run in CI; **device acceptance is
still open**: all four themes on a real launcher at compact and expanded sizes,
resize, reconfigure, dynamic colour on Android 12+, API 26 fallback palette,
TalkBack, large font and the preview's likeness to the home screen.
Follow-ups after the first device test: the dock's roster is no longer lost to the app lock
(a fresh sign-in counts as unlocked for the launch; Use biometrics applies at once), new docks
are placed three cells tall so the header shows, names are capped at 130% font scale, and a
locked dock shows a lock glyph.

## Device checks

Phases 1 and 2 passed Samsung device testing as reported by the project owner.
Phase 3 device checks remain open for widget picker placement, reconfiguration,
compact and expanded layouts, TalkBack, theme changes, and real account switches.
Verify that launchers clear old names and pictures on logout, disconnection,
app lock, and roster changes. Include a launcher on API 26 when available.

## Phase 2 compatibility matrix

Additional launcher and platform checks: first-add configure and cancel on a reference and
a Samsung launcher; reconfigure from the widget menu; launcher without
reconfigure support; two instances with different settings after resize,
reboot, force-stop and app update; launcher restore to a new device; widget
redraw when the device flips between light and dark with Follow app on System,
including when the app is in the background or its process has stopped;
contrast in both palettes with large font and high contrast; TalkBack on the
configuration screen; RTL and API 26.

## Phase 2 device results

The owner reported that all 12 Samsung (One UI Home) physical device tests
passed on the debug APK. Their individual cases are not recorded here, so the
items under "Phase 2 device checks" stay outstanding until mapped to them;
nothing else is claimed as tested (other launchers, API 26 and TalkBack in
particular).

## Phase 2 device report: configuration did not launch

The CI debug APK for `bd84907` was unpacked: the package is
`app.conduit.android.debug`, the provider XML has `configure` set to the
exported activity (which carries `APPWIDGET_CONFIGURE`) and
`widgetFeatures=reconfigurable`. The source and APK are correct, so the failure
was not reproduced from the package. Unverified likely causes on the device:
the new APK did not replace the running one (CI debug keys change per run, so
an update over an earlier CI APK is refused until it is uninstalled), or One
UI Home kept the old provider info. A regression test now resolves `configure`
against the installed package. Debug builds show the Git commit under Settings >
Updates > App version > Debug build, so the installed build can be confirmed.
If it matches and configuration still does not open, uninstall, reinstall,
restart the launcher and add a fresh widget.

## Open decisions

- Confirm the stable identifier and source of authorization for dashboard,
  profile and agent binding. Check the same-dashboard fast path in
  `Connection.switchProfile` independently of dashboard-change callbacks.
- Decide whether preview opt-in is acceptable given launcher retention.
  Agree on expiry windows by data type and behavior when the host delays
  redraw. Validate restore and reconfiguration support across launchers.
- Confirm which capability-gated Pulse and agent data is available from
  existing app updates. Define expected freshness when users rarely open
  the corresponding screen, especially with push disabled.
- Get maintainer feedback on parity, naming and per-instance appearance.
  Agree on performance budgets after measuring the existing launcher widget.

See [architecture](ARCHITECTURE.md), [compatibility](COMPATIBILITY.md),
[roadmap](ROADMAP.md) and [test plan](TEST_PLAN.md).
