# Conduit push relay (Android / FCM fork)

A fork of the [kaishi00/hermes-conduit-notifier](https://github.com/kaishi00/hermes-conduit-notifier)
push relay, version 0.29.0, that delivers to the Android Conduit app through
Firebase Cloud Messaging (HTTP v1) instead of APNs.

The HTTP API, installation registration, pairing and event flow are the
upstream relay's. With `FCM_SERVICE_ACCOUNT_PATH` set, the relay sends
data-only FCM messages (`message.data.payload` carries the same payload an
iOS push would), the app decrypts and draws them, and you do not need Apple
credentials. With `UNIFIEDPUSH_ENABLED=1` it delivers to UnifiedPush
distributors (ntfy, NextPush, Sunup) instead, also with no Firebase or
Apple credentials. With neither set, the upstream APNs delivery applies
and the Apple variables below are required.

MIT licensed; see [LICENSE](./LICENSE).

## Requirements

- Node.js 22 or newer, or Docker (see "Running with Docker" below).
- A Firebase project with the `app.conduit.android` Android app, and a service
  account JSON with the Firebase Cloud Messaging API enabled.

## Environment

Configuration is read from environment variables by `relay/src/*.mjs`
(`server.mjs`, `limits.mjs`, `token-proof.mjs`, `crash-reports.mjs`,
`maps-tokens.mjs`, and `unifiedpush.mjs`).

### Required at boot

`server.mjs` (`readConfig`) refuses to start unless all three are set:

| Variable | Meaning |
| --- | --- |
| `PUBLIC_URL` | Public HTTPS URL of the relay. Must parse as a URL with the `https:` protocol; the relay refuses to start otherwise. Registration and pairing requests must not depend on any other origin: clients are told this URL (`relay_url`) at registration and claim time. |
| `DATA_PATH` | Path of the single JSON data file the relay persists installations, pairings and pending decisions in, e.g. `./relay-data.json`. The parent directory is created if needed and must be writable by the relay user; boot probes it and refuses to start if it is not. |
| `APNS_TOPIC` | The app id, kept from upstream. On this fork it is the Android package name: `app.conduit.android`. Registration requests must carry the same `bundle_id`. Required in every delivery mode. |

### Delivery transport selection

Exactly one fallback chain is configured at boot (`server.mjs` `main()` and
`readConfig()`):

| Variable | Meaning |
| --- | --- |
| `FCM_SERVICE_ACCOUNT_PATH` | Path to the Firebase service account JSON. Setting it selects FCM delivery (HTTP v1, data-only messages) and causes the APNs variables to be ignored. The file is read once at startup, so a missing or invalid path fails the boot. Can be combined with UnifiedPush (below): UnifiedPush endpoints go to the distributor, FCM tokens go to Firebase. |
| `UNIFIEDPUSH_ENABLED` | Set to `1` (or `true`) to enable UnifiedPush delivery (ntfy, NextPush, Sunup) with **zero** Firebase or Apple credentials required. Can be combined with `FCM_SERVICE_ACCOUNT_PATH` or used standalone. |
| `UNIFIEDPUSH_ALLOW_PRIVATE` | Set to `1` (or `true`) if your UnifiedPush distributor runs on a private LAN or Tailscale address (RFC 1918 addresses, `.local`, `.lan`, `.internal`, `.home.arpa`, `.ts.net`, private IPv6). Cloud-metadata hosts (`169.254.169.254`, `metadata.google.internal`, and the other addresses in `unifiedpush.mjs`) remain blocked even with this set, and loopback stays blocked outside tests. |
| `APNS_KEY_PATH` / `APNS_KEY_ID` / `APNS_TEAM_ID` | Apple signing key file, key id and team id. Required at boot only when neither `FCM_SERVICE_ACCOUNT_PATH` nor `UNIFIEDPUSH_ENABLED=1` is set; otherwise optional (with UnifiedPush alone they still enable APNs as a fallback for non-UnifiedPush tokens). |

Two further APNs settings belong to the inherited upstream transport:

| Variable | Meaning |
| --- | --- |
| `APNS_WATCH_TOPIC` | Topic for Apple Watch VoIP ring pushes. Default: `${APNS_TOPIC}.watchkitapp`. |
| `APNS_ORIGIN` | Optional HTTPS override of the APNs origin (default `https://api.push.apple.com`). If set it must use HTTPS or boot fails. Only relevant to APNs delivery and tests that exercise the real transport. |

### Listener and proxy

| Variable | Default | Meaning |
| --- | --- | --- |
| `HOST` | `127.0.0.1` | Listen address. Set `0.0.0.0` in Docker so a published port is reachable. |
| `PORT` | `9120` | Listen port. The Docker image exposes 9120. |
| `TRUST_PROXY` | `0` (unset) | Number of reverse proxies in front of the relay, `0` to `10` (each appends to `X-Forwarded-For`). Any other value (including `true` or `11`) fails the boot. With one proxy in front, set `TRUST_PROXY=1`. |

### Security and optional guarded features

| Variable | Meaning |
| --- | --- |
| `RELAY_TOKEN_PROOF` | `required` (default) or `optional`. When `required`, registering a device token (or moving an installation to a new token) needs a one-time nonce the relay pushed to that token (`POST /v1/token-challenges`); current Android builds answer it. Use `optional` only while older app builds without token proof still need to register. Any other value fails the boot; unset or empty means `required`. |
| `CRASH_REPORTS_TOKEN` | Admin token for crash-report reads, at least 32 characters. Without it (or if shorter), crash reports stay off: the intake routes answer 404, the `crash-reports` capability is omitted from `GET /v1/meta`, and a too-short token logs an error without stopping the relay. |
| `MAPS_KEY_PATH`, `MAPS_KEY_ID` | Apple Maps Server API key for `POST /v1/maps/token` (inherited upstream feature; see HTTP endpoints). Both are needed to enable it; otherwise the route answers 404 `maps_unavailable`. |
| `MAPS_TEAM_ID` | Team id for the Maps key. Optional: falls back to `APNS_TEAM_ID`. A missing or unreadable `MAPS_KEY_PATH` file turns Maps tokens off with a warning; it does not stop the relay. |

### Capacity and rate limits (`RELAY_*`)

Every bound lives in `relay/src/limits.mjs`. Unset or empty keeps the
default; anything else must be a positive integer in plain digits (no
underscores or signs), or boot fails naming the variable. The defaults are
high safety caps well above normal traffic.

Store and decision bounds:

| Variable | Default | Meaning |
| --- | --- | --- |
| `RELAY_MAX_INSTALLATIONS` | 50000 | Installations kept. At capacity, the longest-inactive installation is reclaimed to make room. Also the `capacity` reported by `npm run storage:status`. |
| `RELAY_MAX_GATEWAYS_PER_INSTALLATION` | 64 | Paired gateways (Hermes profiles) per installation. Re-pairing adds a gateway without revoking the old one, so long-lived installations accumulate them. |
| `RELAY_MAX_EVENT_IDS_PER_INSTALLATION` | 5000 | Accepted event IDs remembered per installation for dedupe (in memory only). Past the bound the oldest IDs are forgotten; events are never rejected for it. |
| `RELAY_MAX_EVENT_IDS` | 250000 | Accepted event IDs remembered relay-wide (in memory only); same forget-oldest behaviour. |
| `RELAY_MAX_ACTIVE_DECISIONS` | 1024 | Pending (parked, unanswered) decisions kept relay-wide. |
| `RELAY_MAX_RETAINED_DECISIONS` | 4096 | Answered/released decisions retained relay-wide so gateways can still poll their outcome. |

Two per-installation decision bounds are fixed in code with no environment
variable: 32 active and 128 retained decisions per installation.

Per-minute budgets (process-wide admissions, one bucket per action class):

| Variable | Default | Meaning |
| --- | --- | --- |
| `RELAY_REGISTRATIONS_PER_MINUTE` | 24 | New installation registrations. |
| `RELAY_TOKEN_CHALLENGES_PER_MINUTE` | 240 | Registration-proof challenges issued. Each one is a push to a device token. |
| `RELAY_EVENTS_PER_MINUTE` | 6000 | New host events accepted for delivery. |
| `RELAY_DEVICE_CHANGES_PER_MINUTE` | 240 | Device updates that change state, pairing creation, and valid pairing claims. |
| `RELAY_DECISION_ACTIONS_PER_MINUTE` | 600 | State-changing decision answers and releases. |
| `RELAY_REVOCATIONS_PER_MINUTE` | 24 | Installation deactivations and gateway revocations. |
| `RELAY_WATCH_CALLS_PER_MINUTE` | 1200 | Watch tool calls (inherited feature; each runs a lookup on its host). |
| `RELAY_LIVE_ACTIVITY_REGISTRATIONS_PER_MINUTE` | 3000 | Live Activity tokens phones register (inherited feature). |
| `RELAY_LIVE_ACTIVITY_UPDATES_PER_MINUTE` | 30000 | Live Activity updates hosts send (inherited feature). |

Call bound:

| Variable | Default | Meaning |
| --- | --- | --- |
| `RELAY_CALLS_PER_INSTALLATION_PER_DAY` | 60 | `call.requested` events ("Hermes calls you") accepted per installation per 24 hours, delivered or not. |

Inherited Watch and Live Activity bounds (all in-memory only):

| Variable | Default | Meaning |
| --- | --- | --- |
| `RELAY_MAX_WATCH_GRANTS` | 2048 | Simultaneous Watch tool grants relay-wide. |
| `RELAY_MAX_WATCH_GRANTS_PER_GATEWAY` | 4 | Grants per gateway; a host past the bound replaces its oldest grant instead of failing. |
| `RELAY_MAX_WATCH_AUDIO_BRIDGES` | 200 | Simultaneous live Watch audio bridges relay-wide. |
| `RELAY_MAX_WATCH_AUDIO_BRIDGES_PER_GATEWAY` | 2 | Live audio bridges per gateway. |
| `RELAY_MAX_LIVE_ACTIVITIES` | 50000 | Registered Live Activities relay-wide; past the bound the oldest registration is forgotten. |
| `RELAY_MAX_LIVE_ACTIVITIES_PER_INSTALLATION` | 8 | Live Activities per installation; same forget-oldest behaviour. |

### Test-only seams (never use in production)

`RELAY_TEST_SEAMS=1` is the master switch for the fake-delivery seams used
by `relay/test/`. They write payloads (including device tokens) to disk and
replace real delivery, so never enable them on a production relay. Boot
behaviour varies by variable:

| Variable | Effect | Boot without `RELAY_TEST_SEAMS=1` |
| --- | --- | --- |
| `APNS_MODE` | `accept` makes every send succeed, `reject` makes it fail 403, `throw` makes it raise (dropped connection), all without touching the network. Any other value falls through to the real transport. | Refused: boot fails naming it. |
| `APNS_CAPTURE_PATH` | Under `APNS_MODE=accept`, appends every "delivered" `{deviceToken, notification}` as a JSON line (`0600`) so tests can assert on the real outgoing payload. | Refused when set. |
| `APNS_FAIL_FIRST` | Under `accept`, the first N non-VoIP event pushes fail (alternating throw / refusal) like an APNs blip. Must match 1–3 digits. | Refused when set. |
| `APNS_SEND_DELAY_MS` | Under `accept`, delays every send by this many milliseconds (1–5 digits) so tests can race a copy mid-send. | Refused when set. |
| `APNS_VOIP_FAILURE` | Under `accept`, VoIP pushes fail with this reason (`throw`, or a reason such as `Unregistered`). `APNS_VOIP_FAILURE_TOPIC` limits it to one topic. | `APNS_VOIP_FAILURE` refused when set; the `_TOPIC` variant is only read under `accept`. |
| `RELAY_TEST_LOCATION_PUSHES_PER_HOUR` | Replaces the 60/hour location-push budget (values matching 1–3 digits). | Silently ignored (stays 60) unless seams are on. |
| `MAPS_MODE=fake` | Hands paired hosts a fixed `fake-maps-token` without calling Apple. Logs a warning. | Not refused by boot; still a test seam, so never set it on a real relay. |
| `WATCH_CALL_WAIT_MS` (25000), `WATCH_HOST_POLL_WAIT_MS` (25000), `WATCH_HOST_GONE_MS` (40000), `WATCH_AUDIO_IDLE_MS` (60000) | Positive-integer millisecond overrides for Watch tool waits and the Watch audio idle cut. | Not refused by boot; unset in production. Invalid values fail boot. |

With `RELAY_TEST_SEAMS=1` the relay also accepts loopback UnifiedPush
endpoints (`allowLoopback` in `unifiedpush.mjs`). It is not a setting to
copy into any real deployment.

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
   push transport (Automatic also resolves to FCM once Firebase is
   configured and a relay URL is set). The row shows **Unavailable** while
   neither the build nor the phone has a Firebase config; step 2 adds one.
2. In **Advanced · Push relay** (it opens automatically once you
   choose **Firebase (FCM)**), enter the relay's `PUBLIC_URL` as the
   **Push relay URL** (a full `https://…` URL), and tap **Save Relay URL**.
   For FCM, also import your project's `google-services.json` under **Your
   own Firebase settings** and tap **Save Firebase settings**. It has to be
   the project of the relay's service account, because FCM tokens only work
   with the project that issued them. It wins over a config in the build.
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

## HTTP endpoints

Routes live in `relay/src/server.mjs` (`route()`), `rings.mjs`,
`watch-tools.mjs`, `watch-audio.mjs`, and `crash-reports.mjs`. Two credential
shapes recur: a **device** bearer is `installationId.deviceSecret` (returned
by registration); a **gateway** bearer is
`installationId.gatewayId.gatewaySecret` (returned by the pairing claim).
"Phone" below means the Conduit app on either platform in the shared relay
flow; the second table is upstream iOS/Watch surface the Android app does
not call.

### Android deployment flow: push, decisions, pairing

| Route | Caller | Purpose |
| --- | --- | --- |
| `GET`/`HEAD /` | public | Browser liveness check: `{ok, service, version, health}`. |
| `GET`/`HEAD /healthz` | public | `{ok:true}`; adds `unsaved_since` while data-file writes are failing, so an operator can see changes held only in memory. |
| `GET /v1/meta` | device or gateway | Relay `version` + `capabilities` list. A device also gets its gateways' plugin version/capabilities, last-seen time and dashboard binding. |
| `POST /v1/token-challenges` | device (pre-registration) | Pushes a one-time nonce to the presented device token; `202 {challenge_sent, expires_in:600}`. The nonce is the registration proof when `RELAY_TOKEN_PROOF=required`. |
| `POST /v1/installations` | device | Register a phone: `201 {installation, credential, relay_url}`. Honors the token proof, UnifiedPush endpoints and WebPush keys. |
| `PUT /v1/installations/{id}` | device | Update tokens/preferences. Moving to a new device token needs the same token proof as registering it. |
| `DELETE /v1/installations/{id}` | device | Deactivate the installation (`204`). |
| `DELETE /v1/installations/{id}/gateways/{gatewayId}` | device | Remove one pairing from the phone side (`204`, also when the gateway is already gone). The host's next push is then refused `401`. |
| `POST /v1/installations/{id}/pairings` | device | Mint a one-time pairing code: `201 {pairing_code, expires_at}`. An optional `dashboard_id` binds the pairing to one saved dashboard at creation. |
| `POST /v1/pairings/claim` | gateway (Hermes host) | Claim a pairing code: `{installation_id, gateway_id, credential, relay_url}` for the host plugin. |
| `POST /v1/events` | gateway | Host event in, push out: dedupes by event ID, parks clarify decisions, delivers via the selected transport. `202 {accepted, delivered}`; `plugin.hello` is recorded and never notified. |
| `POST /v1/decisions/{id}/respond` (alias `POST /v1/decisions/{id}`) | device | Answer a parked clarify decision (`question_id` answers one question of a batch; `gateway_id` names the owning gateway). |
| `GET /v1/decisions/{id}` | gateway | Poll the parked decision's status while the host's clarify middleware waits. |
| `DELETE /v1/decisions/{id}` | gateway | Release a parked decision when the native clarify path won; a late device answer is then refused `410`. |
| `DELETE /v1/gateways/current` | gateway | A host unpairs itself (`204`). `?replaced_by={installationId}` tells the relay which installation a Watch token should follow (inherited Watch handling). |

### Inherited upstream iOS/Watch surface

Present and functional, but not used by the Android app: Live Activities,
phone/Watch call rings, Watch tools and audio, Apple Maps token brokering,
APNs delivery, and iOS crash-report intake.

| Route | Caller | Purpose |
| --- | --- | --- |
| `PUT`/`DELETE /v1/installations/{id}/live-activities` | iOS device | Register/remove a Live Activity push token for watched chats. |
| `POST /v1/live-activity` | gateway | Report turn progress; returns `{tracked}` so the host can stop reporting turns nobody watches. |
| `POST /v1/rings/{id}/settled` | phone or Watch (ring token) | Settle a call ringing on both devices (`answered`/`declined`, first settle wins) and push "stop ringing" to the other device. |
| `PUT /v1/rings/{id}/session` | phone (ring token) | Store the sealed call session for a Watch-answered call. |
| `GET /v1/rings/{id}/session?wait={s}` | Watch (`Authorization: Bearer` ring token) | Fetch that session, waiting up to 20 s; `204` while pending. |
| `POST /v1/rings/{id}/control` | phone or Watch (ring token) | Set the call's mute/end flags (a write may `adopt` a ring lost to a relay restart). |
| `GET /v1/rings/{id}/control?after={seq}&wait={s}` | phone or Watch (Bearer ring token) | Long-poll the other device's control changes, waiting up to 20 s; `204` while unchanged. |
| `POST /v1/watch-tools/grants` | gateway | Open a short-lived Watch tool grant (TTL 60–1800 s, at most 120 calls). |
| `POST /v1/watch-tools/grants/{id}/calls` | Watch (grant key Bearer) | Post one sealed tool call; the relay holds the request open for the host's answer. |
| `GET /v1/watch-tools/grants/{id}/calls?wait_ms={ms}` | gateway | Long-poll for waiting calls (default wait 25 s). |
| `POST /v1/watch-tools/grants/{id}/results/{rid}` | gateway | Post the sealed answer to one waiting call. |
| `DELETE /v1/watch-tools/grants/{id}` | host or Watch | Close the grant; always `204` so a wrong key learns nothing. |
| `GET /v1/watch-audio/{grantId}/host` and `/watch` (WebSocket upgrade) | gateway / Watch (grant key) | Binary audio bridge between host and Watch for live-provider calls; the host must attach first, nothing is queued. |
| `POST /v1/maps/token` | gateway | Exchange the relay's Maps key for a short-lived Apple Maps Server API token (`{access_token, expires_in}`); the host then calls Apple Maps itself, so no lookup passes through the relay. Answers `404 maps_unavailable` when no Maps key is configured; at most 12 tokens/hour/gateway. |
| `POST /v1/crash-reports` | iOS app (tester) | Intake a crash/hang/chat-trace report (only when `CRASH_REPORTS_TOKEN` is set; otherwise `404`). Rate-limited per address and relay-wide. |
| `GET /v1/crash-reports`, `GET /v1/crash-reports/{id}` | admin (`Bearer CRASH_REPORTS_TOKEN`) | List report headings (optional `?build=` filter) and fetch one full report. |

### Modules and persistence

`relay/src/` has 16 ES modules. `server.mjs` is the HTTP server and route
table; `fcm.mjs`, `unifiedpush.mjs` and `apns.mjs` are the three delivery
transports behind one send dispatch; `token-proof.mjs` holds the in-memory
registration challenges (sent at FCM `HIGH` priority despite their APNs
`priority: 5`, so Doze cannot defer them past the phone's proof timeout);
`limits.mjs` holds every `RELAY_*` bound above;
`rings.mjs`, `live-activities.mjs`, `watch-tools.mjs`, `watch-audio.mjs`,
`maps-tokens.mjs` and `crash-reports.mjs` implement the inherited surface.
There are no npm dependencies.

Persistence is one JSON file at `DATA_PATH` (`store.mjs`, format
`{version:1, installations, pairings, pendingDecisions}`), rewritten whole
but debounced: metadata writes at most every 5 s, decision changes within
1 s, and everything flushes on `SIGTERM`/`SIGINT`/exit. Accepted event IDs
are deliberately **not** persisted (`event-ledger.mjs`): they live in memory
for 24 hours to dedupe deliveries, so a restart costs at most one duplicate
push. Data files from before that change may still carry `eventIds`; they
are imported once at load for dedupe and left out of the next save. Parked
decisions expire after about 2 hours. Crash reports, when enabled, are
separate `0600` files in a `crash-reports/` directory beside the data
file, kept at most 90 days and 1000 reports (`crash-reports.mjs`). Rings,
grants, bridges, Live Activities and token challenges are memory-only and
drop on restart.

## Storage & maintenance CLIs

Two operator scripts (`relay/package.json`) read the same data file. Both
take an optional positional path argument that overrides `DATA_PATH`, print
exactly one JSON line to stdout on success, and on any failure write to
stderr and exit `1` without disclosing stored data.

### `npm run storage:status`

```sh
npm run storage:status -- /path/to/relay-data.json   # path optional; DATA_PATH otherwise
```

Prints `{"installations":{"total":N,"active":N,"inactive":N,"capacity":N}}`,
where `capacity` is `RELAY_MAX_INSTALLATIONS` (default 50000) and active
means `active === true`. More than one argument, no path from either
source, an unreadable/corrupt/wrong-version file, or an invalid `RELAY_*`
value fails with `storage_status_unavailable` on stderr and exit `1` (for a
bad limit the stderr first names the misconfigured variable, as at boot).

### `npm run storage:prune-inactive`

```sh
npm run storage:prune-inactive -- [--apply --relay-stopped] [<path>]
```

Dry-run by default: it changes nothing and prints
`{"eligible":N,"removed":0,"remaining":N}`. An installation is eligible
only when **all** of these hold: `active === false`; its `updatedAt` is at
least 30 days old; it has no gateways; it has no `gatewaySecretHash`; and
no pairing or pending decision references it. Removal requires both flags:
`--apply` alone is refused: the relay must be stopped (`--relay-stopped`)
because a running relay holds the file in memory and rewrites it whole. With both flags it first writes a backup copy to
`<path>.backup-<uuid>`, then replaces the data file only if its bytes are
unchanged since reading, and prints `removed` equal to `eligible`.
Unknown or duplicate flags, more than one path, a missing file, or a
malformed data file fails with `storage_prune_unavailable` on stderr and
exit `1`, changing nothing.

## Tests

Run from `relay/` with `npm test` (`node --test`, Node 22+). The tests need
no network or real Firebase credentials; the fake-delivery seams in the
environment table exist for them.




