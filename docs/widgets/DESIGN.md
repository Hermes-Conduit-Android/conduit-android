# Widget visual design contract

Acceptance contract for the Agent Dock and Launcher widget visuals (v1.0), and
the reusable appearance system future widgets (Overview, Pulse, Command Center)
must build on. Passing CI is not acceptance: visual quality, device behaviour
and security must all pass on a device.

## Principles

- Purpose-built premium AI interfaces, not Android buttons in rounded boxes.
- Profile pictures are the primary element. No grey slabs, tiny centred
  pictures, wasted space or one layout recoloured four times.
- Decoration is static and subtle. Never invent telemetry, online status,
  agent activity or icons copied from games or Apple.

## Themes (`WidgetStyle.kt` palettes, `WidgetArt.kt` drawing)

| Theme | Background | Surface | Accent | Text | Secondary | Border |
| --- | --- | --- | --- | --- | --- | --- |
| JARVIS HUD | `#07121C` | `#102838` | `#47DFFF` | `#E0F7FF` | `#7496A9` | `#28576C` |
| Retro terminal | `#081208` | `#142713` | `#9BF66A` | `#B8F59B` | `#7CB65B` | `#456B32` |
| AMOLED | `#000000` | `#101010` | `#FFFFFF` | `#F5F5F5` | `#929292` | `#292929` |
| Material You | system dynamic colours on Android 12+, Conduit's palettes before | | | | | |

- **JARVIS**: chamfered panel, corner brackets, double-ring pictures with a
  four-arc outer ring, thin accent lines, small uppercase headings.
- **Terminal**: monospace text, rectangular framed pictures, phosphor borders,
  static scanlines, `[ BRACKETED ]` actions. Picture colours are never tinted.
- **AMOLED**: true black, large circular pictures, hairline borders and
  separators, no card backgrounds, monochrome type.
- **Material You**: tonal rounded cells, tonal pill actions, circular or
  rounded-square pictures, light, dark and follow-system.

## Layouts and sizing (`planDock`, `planLauncher`)

Sizes come from the widget's real dp size (portrait width and height range, or
landscape), never from launcher cells. Targets: compact 180–280 × 80–140,
standard 280–400 × 140–220, expanded 280–400 × 220–360.

- **Horizontal**: one row, evenly spaced. **Grid**: one or two rows, up to six
  agents. **List**: picture left, name centre, chat icon right, rows of at
  least 56 dp. **Automatic** picks from size and agent count.
- The header needs 150 dp of height (or shows when there is only a message). A new
  dock is placed about three cells tall (`targetCellHeight` 3, `minHeight` 160 dp) so
  it has the header and the settings shortcut at once; it can still be resized to
  112 dp. Docks already on the home screen keep their size.
- Names use sp, but the name slot grows with the system font only up to 130%
  (`MAX_LABEL_SCALE`); the text is held to the same cap, so a huge font shrinks
  the pictures a little and never clips a name.
- When Conduit is locked, signed out or reconnecting, the dock shows a themed lock
  glyph over "Open Conduit to unlock or sign in" and keeps the settings shortcut.
  The message is tappable and shows no agent data.
- Picture size is derived from the cell: automatic is capped at 56, 88 and 120 dp
  for compact, standard and expanded. Typical ranges are 40–56, 56–88, 80–120.
- Pictures are centre-cropped and masked, never stretched. Missing pictures
  show initials; with private content off they show the slot number.
- Every control keeps a 48 dp touch target.

## Per-widget settings (`WidgetSettings`, store version 2)

Theme, layout, accent (theme default or custom, nudged to 3:1 contrast),
background opacity (30–100), picture size and shape, header, names, decorative
border, Light/Dark/Follow app (Material You), private content, agent selection
and order. Reset returns the look to the theme's defaults. Version 1 values
migrate as Material You with their appearance and privacy kept.

## Rendering

RemoteViews only. A bounded panel bitmap sits behind the content and each
picture is a framed bitmap, drawn at no more than 512 px (panel) and 200 px
(tile), which keeps even a six-agent dock under 2 MB of bitmaps, and sized in dp
through the bitmap density. Disk reads, picture decoding and widget redraws run off
the main thread, and redraws are debounced. Text and taps stay real
views; the terminal's monospace font is a `TypefaceSpan` on the same TextView. No new
dependency, service, polling or request.

## Configuration preview

`WidgetPreview` inflates the same RemoteViews that `buildDock` and
`LauncherWidget.build` give the launcher, at compact, standard or expanded
size, on a stand-in wallpaper. Preview and widget share every calculation. It
is labelled a simulation because launchers may crop or round widgets. Save
commits; back out keeps the previous settings.

## Defaults

A widget added after the redesign starts with the JARVIS look; its preview and
first Save use it. A widget saved earlier keeps Material You, so nothing
changes under existing placements until the owner picks a theme. Background
opacity can go down to 30%, so text contrast of 4.5:1 is guaranteed against the
theme palette, not against every wallpaper.

## Security and privacy (unchanged)

Private content is off by default and shown only when opted in; taps still
revalidate against the server and cached data never authorizes anything;
account and profile isolation, app lock and biometric chat protection are
untouched; no signing change.

## Visual evidence

`WidgetGalleryTest` renders every theme at compact and expanded sizes, plus
the list layout and both launcher sizes, to `app/build/widget-gallery/*.png`.
CI uploads them as the `widget-gallery-*` artifact. They are simulated renders
with synthetic pictures, not launcher screenshots. Device acceptance still
needs the debug APK on a phone.
