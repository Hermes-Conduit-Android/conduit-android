# Widget design rules

Read `AGENTS.md` and `CONTRIBUTING.md` first; they apply here. This file only
records the widget design requirements so later work keeps them.

## Widgets: visual design contract

Full contract: `docs/widgets/DESIGN.md`. Short version:

- Four themes, each with its own identity (not one layout recoloured):
  **JARVIS HUD** (`#07121C` bg, `#47DFFF` accent, double-ring pictures, brackets),
  **Retro terminal** (`#081208`, `#9BF66A`, monospace, scanlines, `[ ACTIONS ]`),
  **AMOLED** (`#000000`, `#FFFFFF`, circular pictures, hairlines, no cards),
  **Material You** (system dynamic colours on Android 12+, Conduit palettes before).
  Never use Fallout art or logos, copied icons, or invented telemetry/status.
- Pictures are the primary element: sized from the cell, centre-cropped, masked,
  never stretched. Initials when missing, slot numbers when private content is off.
- Layouts: Horizontal, Grid (up to 2 rows, 6 agents), List, Automatic. Size
  from real dp, not launcher cells. 48 dp touch targets. Contrast 4.5:1 text.
- Every look option is saved per widget (`WidgetSettings`, store v2, v1 migrates).
  Defaults must be good; Reset returns to theme defaults.
- The configuration preview and the widget share `planDock`/`buildDock`
  (and `LauncherWidget.build`); keep them one code path. Label previews as
  simulations.
- New widgets reuse `widgetPalette`, `WidgetArt` and the plan functions.

## Hard rules

- Keep: authorization on every tap, no cache-as-authorization, account/profile
  isolation, biometric chat protection, private content off by default, API 26.
- No new dependencies, services, polling, network requests or signing changes.
- Never merge a PR or touch signing secrets. Validate with GitHub Actions
  (the `widget-gallery-*` artifact has the renders); avoid repeated local builds.
- Update `docs/widgets/DESIGN.md`, `DEVELOPMENT_STATUS.md` and `docs/FEATURES.md`
  with any widget behaviour change.
