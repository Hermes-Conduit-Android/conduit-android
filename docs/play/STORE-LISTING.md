# Store listing drafts

Limits: title 30 characters, short description 80, full description 4000.
Do **not** use the creator's mascot or crew artwork, or the iOS app icon,
anywhere here without written permission from the creator.

## Title options (pick one; avoid using "Hermes" as the lead word)
- Conduit for Hermes   (20)
- Conduit: Hermes Client   (23)
- Conduit Chat Client   (20)

"Hermes" is Nous Research's product name; "for Hermes" as a descriptive reference is fine, and the full
description carries the not-affiliated line. Reconsider if Play flags it.

## Short description (80)
A native chat client for your own Hermes AI server.

## Full description
Conduit is a touch-first Android client for your own Hermes gateway and dashboard. Bring your server, sign in, and chat with your agents from your phone.

What you can do
• Chat with your Hermes bots with streaming replies, Markdown, code blocks, images and rich cards
• Switch between bots and conversations, with saved lists that open instantly
• Approve or reject agent actions from the app
• Dictate messages and have replies read aloud (uses your phone's speech services or your server)
• Browse projects on your server, and pick your default model in Settings > Models & providers
• Turn skills and toolsets on or off, and browse connectors and plugins, in Settings > Skills & tools
• Pair quickly by scanning a QR code
• 14 languages including English, 繁體中文, 简体中文, Japanese, Korean, German, French and Spanish (coverage is partial: strings without a translation fall back to English)
• Light and dark themes with accent colours

Your data stays between your phone and your server. The developer runs no server, and the app has no ads and no analytics. See the privacy policy for details.

Requirements: a Hermes installation you run or can access (for example over your home network or Tailscale). Conduit does nothing without one.

Conduit for Android is an independent, open-source app, based on Hermes Conduit for iOS by kaishi00 (MIT License). It is not affiliated with or endorsed by Nous Research.

Source code: https://github.com/twbluenaxela/conduit-android

> Check the bullet list against what is actually working in the build you ship; remove anything not built yet (see `docs/superpowers/TODO.md`).

## Release notes (first release)
First public release. Chat, approvals, voice, projects and settings.

## Screenshots and assets

- App icon `icon-512.png` (512x512) and feature graphic
  `feature-1024x500.png` (1024x500) are in `docs/play/assets/`; upload
  2-8 phone screenshots from `docs/play/assets/screenshots/`.
- **Blocker:** `03-setup-access.png` is currently byte-identical to
  `02-setup-dashboard.png` (same 252,565-byte file). Recapture the real
  setup-access screen into `03-setup-access.png` before uploading to
  Play Console; do not upload the duplicate.
- Do not use the creator's mascot or crew artwork in any store asset
  (see `docs/PLAY-RELEASE.md` section 0.3).

## Reviewer notes (App access box)
Conduit needs a Hermes server. Test dashboard: [URL], user: [USER], password: [PASSWORD].
Plain http addresses are supported because home and Tailscale dashboards often have no certificate.
