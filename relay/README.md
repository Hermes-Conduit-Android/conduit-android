# Conduit push relay (Android / FCM fork)

A fork of the [kaishi00/hermes-conduit-notifier](https://github.com/kaishi00/hermes-conduit-notifier)
push relay, version 0.29.0, that delivers to the Android Conduit app through
Firebase Cloud Messaging (HTTP v1) instead of APNs.

The HTTP API, installation registration, pairing and event flow are the
upstream relay's. With `FCM_SERVICE_ACCOUNT_PATH` set, the relay sends
data-only FCM messages (`message.data.payload` carries the same payload an
iOS push would), the app decrypts and draws them, and you do not need Apple
credentials.

MIT licensed; see [LICENSE](./LICENSE).

## Requirements

- Node.js 22 or newer, or Docker (see "Running with Docker" below).
- A Firebase project with the `app.conduit.android` Android app, and a service
  account JSON with the Firebase Cloud Messaging API enabled.

## Environment

| Variable | Meaning |
| --- | --- |
| `PUBLIC_URL` | Public HTTPS URL of the relay. Must be `https://`; the relay refuses to start otherwise. |
| `DATA_PATH` | Where the relay persists installations, pairings and pending decisions, e.g. `./relay-data.json`. |
| `APNS_TOPIC` | The app id, kept from upstream. On this fork it is the Android package name: `app.conduit.android`. Registration requests must carry the same `bundle_id`. |
| `FCM_SERVICE_ACCOUNT_PATH` | Path to the Firebase service account JSON. Setting it selects FCM delivery and makes the APNs variables unnecessary. |
| `UNIFIEDPUSH_ENABLED` | Set to `1` to enable UnifiedPush delivery (ntfy, NextPush, Sunup) with **zero** Firebase or Apple credentials required. Can be combined with `FCM_SERVICE_ACCOUNT_PATH` or used standalone. |
| `UNIFIEDPUSH_ALLOW_PRIVATE` | Set to `1` if your UnifiedPush distributor runs on a private LAN or Tailscale address. Cloud metadata addresses remain blocked. |
| `RELAY_TOKEN_PROOF` | `required` (default) or `optional`. Registration proof is a nonce pushed to the device token; current Android builds answer it. Use `optional` only while older app builds without token proof still need to register. |
| `HOST` / `PORT` | Listen address and port (default `127.0.0.1:9120`). |

Optional: `TRUST_PROXY`, the `RELAY_*` capacity limits, `CRASH_REPORTS_TOKEN`
and the rest of the upstream relay's settings still apply.

## Running on a PC

1. Install Node 22+ and put the service account JSON somewhere private, e.g.
   `./service-account.json` (gitignored).
2. Expose the relay over HTTPS. A Tailscale funnel/serve is the easy way:

   ```sh
   tailscale serve --bg 9120
   ```

   Use the resulting `https://…ts.net` URL as `PUBLIC_URL`.
3. Start it:

   ```sh
   PUBLIC_URL=https://your-machine.tailnet.ts.net \
   DATA_PATH=./relay-data.json \
   APNS_TOPIC=app.conduit.android \
   FCM_SERVICE_ACCOUNT_PATH=./service-account.json \
   node src/server.mjs
   ```

4. Check `GET /healthz` answers, then point the app and Hermes at the relay
   (see "Point the app and Hermes at it" below).

### Running with Docker

The `Dockerfile` runs the same `node src/server.mjs` on `node:22-alpine` as
the unprivileged `node` user, exposing port 9120. Build it from the repo
root:

```sh
docker build -t conduit-push-relay relay/
```

It uses the same environment variables as the PC install. Startup refuses
to boot without `PUBLIC_URL` (HTTPS only), `DATA_PATH` and
`APNS_TOPIC=app.conduit.android`, plus either `FCM_SERVICE_ACCOUNT_PATH` or
`UNIFIEDPUSH_ENABLED=1`. With neither set, startup requires the Apple
`APNS_KEY_PATH` / `APNS_KEY_ID` / `APNS_TEAM_ID` instead:

```sh
docker run -d --name conduit-push-relay --restart unless-stopped \
  -e PUBLIC_URL=https://push.example.com \
  -e DATA_PATH=/var/lib/conduit-push/relay-data.json \
  -e APNS_TOPIC=app.conduit.android \
  -e FCM_SERVICE_ACCOUNT_PATH=/run/secrets/service-account.json \
  -e HOST=0.0.0.0 \
  -v conduit-push-data:/var/lib/conduit-push \
  -v ./service-account.json:/run/secrets/service-account.json:ro \
  -p 127.0.0.1:9120:9120 \
  conduit-push-relay
```

- The image pre-creates `/var/lib/conduit-push` owned by the `node` user; the
  named volume above keeps that ownership. A bind mount keeps the host
  directory's owner instead, and the relay (uid 1000) refuses to start unless
  you make it writable: `mkdir -p data && sudo chown 1000:1000 data`. Set
  `DATA_PATH` to a path inside it.
- The service account JSON is read once at startup, so a wrong path fails the
  boot. Mount it read-only as above, readable by the container's `node` user
  (uid 1000) — the relay reads it as that user at boot and fails to start if
  it cannot; never bake it into the image.
- `HOST=0.0.0.0` overrides the loopback default so the published port is
  reachable. The port is published on host loopback only: terminate HTTPS
  in front of it (Tailscale serve or a reverse proxy) and use that HTTPS URL
  as `PUBLIC_URL`. With one reverse proxy in front, also set
  `TRUST_PROXY=1`.
- For UnifiedPush instead of FCM, drop the service-account env and mount and
  add `-e UNIFIEDPUSH_ENABLED=1`; you need no Firebase or Apple credentials.
- No Compose file ships in this repo; the `docker run` above is the whole
  deployment. Check it with `curl http://127.0.0.1:9120/healthz`.

## Point the app and Hermes at it

The app and Hermes both use the relay's `PUBLIC_URL`. On the phone:

1. Open **Settings > Notifications** and choose **Firebase (FCM)** as the
   push transport (Automatic also resolves to FCM in a Firebase-configured
   build once a relay URL is set). In a build without Firebase configured,
   that row shows **Unavailable** instead. Use Automatic, Direct
   Connection, or UnifiedPush there.
2. In **Advanced · Push relay** (it opens automatically once you
   choose **Firebase (FCM)**), enter the relay's `PUBLIC_URL` as the
   **Push relay URL** (a full `https://…` URL), and tap **Save Relay URL**.
3. Turn on the **Notifications** toggle (and allow the notification
   permission). The phone registers itself with the relay as
   `app.conduit.android`; if the relay requires token proof, the app answers
   the challenge automatically.
4. Tap **Pair** for the profile (under **Paired gateways**, or
   **Pair \<profile\>** in the Advanced section) while signed in to that
   Hermes dashboard. The app mints a one-time pairing code at the relay and
   hands the code, the relay URL and its installation id to the Hermes host;
   upstream host code stores them in the profile's `conduit-push.json`
   (host-side, external to this repo; see below). Repeat for each
   additional profile or gateway.

Then verify on the Hermes host (the app shows these same commands after
pairing):

```sh
hermes conduit-push status
hermes conduit-push test
```

Hermes-side configuration is upstream, not in this repo: the gateway, the
`conduit_push` plugin and the `hermes conduit-push` CLI belong to the
upstream Hermes/notifier. In this repo, the app passes the relay URL to
the host during pairing (`POST /api/plugins/conduit_push/pair`), so there
is no separate gateway relay-URL setting to fill in.

Run the tests with `node --test` (Node 22+). The tests need no network or
real Firebase credentials.
