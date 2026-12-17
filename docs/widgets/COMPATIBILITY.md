# Platform and parity

## Android constraints

`app/build.gradle.kts`, `gradle/libs.versions.toml` and `settings.gradle.kts`
define one Android app module, min API 26, compile/target 36, JVM 17,
AGP 8.13.2 and Kotlin 2.4.21. The wrapper pins Gradle 8.14.3. Existing
dependencies include Compose Material 3, Navigation, lifecycle, coroutines,
serialization, OkHttp, AndroidX Security, biometric, Firebase messaging and
Robolectric. There is no declared Glance dependency.

| Decision | Framework RemoteViews | Jetpack Glance |
| --- | --- | --- |
| Integration | Already deployed. XML and explicit view updates preserve provider identity. | Compose-style Kotlin translates to RemoteViews. Requires Glance artifacts and compatible compiler/runtime versions. |
| Layout | Small fixed rows and click targets are straightforward. More variants cost XML and binding maintenance. | Responsive composition can simplify combinations. Uses Glance elements, so existing Material composables cannot be dropped in. |
| Cost | Can skip unchanged updates and avoid composition. Bound serialized views and bitmap sizes. | Adds composition and library overhead. Same host restrictions and remote payload concerns apply. |
| Maintenance | No dependency migration. Test each layout and binding together. | Potentially useful for many combinations. Adds version and state lifecycle work. |

**Choose RemoteViews first.** These are engineering expectations, not benchmark
results. Revisit Glance only if Command Center variants become difficult to
maintain. Compare equivalent builds for API 26 support, transitive dependencies,
APK delta, cold update latency, memory and parcel size before adoption.

- API 26–30: use option bounds and `onAppWidgetOptionsChanged` with a compact
  fallback for missing dimensions. Provide in-app editing where the launcher
  cannot reconfigure. Avoid dependence on exact grid cells.
- API 31–36: consider a small `SizeF` to RemoteViews map, target cell metadata,
  host corner radii and supported reconfiguration. Keep original placement
  valid. Always launch the activity directly. Test resizing on multiple hosts.
- Map `AppearanceSettings` in `ui/theme/Appearance.kt` and `ui/ConduitTheme.kt` tokens to simple
  resources. Follow app appearance by default. Offer optional per-instance
  light, dark and contrast-checked accents. Replace glass and motion with
  opaque surfaces. Use original outline icons, 48 dp targets, 4.5:1 text
  contrast, text plus status symbols, logical focus order and localized
  spoken labels. Reduce rows at large font sizes. Follow [STYLE](../STYLE.md)
  and the existing `tr()` / `trf()` pipeline. Keep unmatched text English.

Android references: [widget updates](https://developer.android.com/develop/ui/views/appwidgets),
[responsive layouts](https://developer.android.com/develop/ui/views/appwidgets/layouts),
[Glance](https://developer.android.com/develop/ui/compose/glance),
[PendingIntent identity](https://developer.android.com/reference/android/app/PendingIntent).

## iOS source comparison

Inspected [kaishi00/hermes-conduit at 4e3f7c1](https://github.com/kaishi00/hermes-conduit/tree/4e3f7c1b23cd4ecb6dea93b08c6de7136ad5bde3)
as a design reference. This revision may differ from the Android port baseline.

- `ConduitWidgets/LauncherWidgets.swift` uses AppIntent configuration and
  small, medium and large families. `BotsWidget.swift` uses medium/large
  linked bot tiles, spoken pin state and privacy-sensitive names.
- `ConduitWidgets/PulseWidget.swift` displays a bounded card selection with
  dashboard/card links. The iOS widget can read from the host and act on
  cards in place. The Android proposal uses cached data and routes actions
  into the app. Confirm this parity difference with maintainers.
  `InboxWidget.swift` and `UsageWidget.swift` are
  separate surfaces outside this proposal.
- `Conduit/Services/AppState+Widgets.swift` publishes, relabels and removes
  workspace snapshots. `WidgetSnapshotPublisher.swift` writes on change.
  Reuse the separation between app data and presentation. Android has its
  own host lifecycle and cannot assume WidgetKit privacy redaction.

[Plan 9](../superpowers/TODO.md) records missing labels, resume title and
Bots/Pulse/Usage widgets. Dock resembles Bots. Overview, Command Center,
custom themes and expanded configuration need maintainer agreement under
[porting policy](../../CONTRIBUTING.md). No character art or iOS assets.
