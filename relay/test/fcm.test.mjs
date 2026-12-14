import { strict as assert } from 'node:assert';
import { createVerify, generateKeyPairSync } from 'node:crypto';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer as createNetServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { after, test } from 'node:test';

import { FcmClient } from '../src/fcm.mjs';
import { TOKEN_CHALLENGE_KEY, tokenChallengePush } from '../src/token-proof.mjs';

const dir = mkdtempSync(join(tmpdir(), 'conduit-fcm-'));
after(() => rmSync(dir, { recursive: true, force: true }));

const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const serviceAccountPath = join(dir, 'service-account.json');
writeFileSync(serviceAccountPath, JSON.stringify({
  type: 'service_account',
  project_id: 'conduit-test',
  client_email: 'relay@conduit-test.iam.gserviceaccount.com',
  private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
}));

const TOKEN_URI = 'https://oauth2.googleapis.com/token';
const DEVICE_TOKEN = `fMs4Xy9AbC:APA91b${'QwErTy_0123456789'.repeat(6)}`;

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
}

// A fetch double: the token exchange answers with a stub access token, and
// `messages` answers with the next queued response (200 by default).
function stubFetch(messages = []) {
  const calls = [];
  const fetchImpl = async (url, options = {}) => {
    calls.push({ url: String(url), options });
    if (String(url) === TOKEN_URI) return jsonResponse({ access_token: 'ya29.stub', expires_in: 3600 });
    const next = messages.shift();
    if (next instanceof Error) throw next;
    return next ?? jsonResponse({ name: 'projects/conduit-test/messages/0' });
  };
  return { calls, fetchImpl };
}

function client(fetchImpl, extra = {}) {
  return new FcmClient({ serviceAccountPath, fetchImpl, ...extra });
}

test('a send exchanges a signed JWT for an access token and posts a data-only message', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  const payload = {
    aps: { alert: { title: 't', body: 'b' } },
    body: { conduit: { type: 'response.ready', session_id: 'sess-1' } },
    conduit: { type: 'response.ready', session_id: 'sess-1' },
  };
  const result = await fcm.send(DEVICE_TOKEN, { payload, pushType: 'alert', collapseId: 'conduit:abc' });
  assert.deepEqual(result, { ok: true, status: 200, reason: null });

  // OAuth2: the JWT bearer grant, RS256-signed for the service account.
  assert.equal(calls.length, 2);
  assert.equal(calls[0].url, TOKEN_URI);
  assert.equal(calls[0].options.method, 'POST');
  assert.equal(calls[0].options.headers['content-type'], 'application/x-www-form-urlencoded');
  const form = new URLSearchParams(calls[0].options.body);
  assert.equal(form.get('grant_type'), 'urn:ietf:params:oauth:grant-type:jwt-bearer');
  const [header, claims, signature] = form.get('assertion').split('.');
  assert.deepEqual(JSON.parse(Buffer.from(header, 'base64url').toString()), { alg: 'RS256', typ: 'JWT' });
  const decoded = JSON.parse(Buffer.from(claims, 'base64url').toString());
  assert.equal(decoded.iss, 'relay@conduit-test.iam.gserviceaccount.com');
  assert.equal(decoded.scope, 'https://www.googleapis.com/auth/firebase.messaging');
  assert.equal(decoded.aud, TOKEN_URI);
  assert.equal(decoded.exp - decoded.iat, 3600);
  assert.ok(Math.abs(decoded.iat - Math.floor(Date.now() / 1000)) < 60);
  const verifier = createVerify('RSA-SHA256');
  verifier.update(`${header}.${claims}`);
  verifier.end();
  assert.equal(verifier.verify(publicKey.export({ type: 'spki', format: 'pem' }), Buffer.from(signature, 'base64url')), true);

  // The message: project path, bearer token, data-only, uppercase-preserved token.
  assert.equal(calls[1].url, 'https://fcm.googleapis.com/v1/projects/conduit-test/messages:send');
  assert.equal(calls[1].options.headers.authorization, 'Bearer ya29.stub');
  const message = JSON.parse(calls[1].options.body).message;
  assert.equal(message.token, DEVICE_TOKEN);
  assert.equal(message.notification, undefined, 'data-only: the app draws the push');
  assert.deepEqual(message.data, {
    payload: JSON.stringify(payload),
    push_type: 'alert',
    collapse_id: 'conduit:abc',
  });
  assert.equal(message.android.priority, 'HIGH');
  assert.equal(message.android.ttl, undefined);
  assert.equal(message.android.collapse_key, undefined, 'a foreground push needs no collapse key');
});

test('the access token is cached and a second send does not exchange one again', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  const notification = { payload: { aps: {} } };
  await fcm.send(DEVICE_TOKEN, notification);
  await fcm.send(DEVICE_TOKEN, notification);
  assert.equal(fcm.tokenRequests, 1);
  assert.equal(calls.filter((call) => call.url === TOKEN_URI).length, 1);
  assert.equal(calls.filter((call) => call.url.endsWith('/messages:send')).length, 2);
});

test('a background push goes NORMAL with a TTL and collapse key; a zero expiration is 0s', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  const now = Math.floor(Date.now() / 1000);
  await fcm.send(DEVICE_TOKEN, { payload: { aps: {} }, pushType: 'background', priority: 5, expiration: now + 3600, collapseId: 'slot:1' });
  let message = JSON.parse(calls.find((call) => call.url.endsWith('/messages:send')).options.body).message;
  assert.equal(message.android.priority, 'NORMAL');
  const ttl = Number(/^(\d+)s$/.exec(message.android.ttl)[1]);
  assert.ok(ttl >= 3590 && ttl <= 3600, `ttl ${message.android.ttl} follows the expiration`);
  assert.equal(message.android.collapse_key, 'slot:1');
  assert.equal(message.data.push_type, 'background');
  assert.equal(message.data.collapse_id, 'slot:1');

  await fcm.send(DEVICE_TOKEN, { payload: { aps: {} }, priority: 5, expiration: 0 });
  message = JSON.parse(calls[calls.length - 1].options.body).message;
  assert.equal(message.android.ttl, '0s');
});

test('a token-proof challenge goes HIGH while other background pushes stay NORMAL', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  const sends = () => calls
    .filter((call) => call.url.endsWith('/messages:send'))
    .map((call) => JSON.parse(call.options.body).message);

  // The challenge push is APNs-background (priority 5), but the phone blocks
  // waiting for its nonce, so FCM must not defer it in Doze like other
  // background pushes.
  const nonce = 'A'.repeat(43);
  await fcm.send(DEVICE_TOKEN, tokenChallengePush(nonce, { topic: 'app.conduit.android', ttlSeconds: 600 }));
  let message = sends()[0];
  assert.equal(message.android.priority, 'HIGH');
  assert.equal(message.data.push_type, 'background');
  assert.equal(JSON.parse(message.data.payload)[TOKEN_CHALLENGE_KEY], nonce);

  await fcm.send(DEVICE_TOKEN, { payload: { aps: {} }, pushType: 'background', priority: 5 });
  message = sends()[1];
  assert.equal(message.android.priority, 'NORMAL');
});

test('FCM errors map to the APNs result contract', async () => {
  const { fetchImpl } = stubFetch([
    jsonResponse({ error: { code: 404, status: 'NOT_FOUND', details: [{ errorCode: 'UNREGISTERED' }] } }, 404),
    jsonResponse({ error: { code: 400, message: 'The registration token is not a valid FCM registration token', status: 'INVALID_ARGUMENT', details: [{ errorCode: 'INVALID_ARGUMENT' }] } }, 400),
    jsonResponse({ error: { code: 503, status: 'UNAVAILABLE', message: 'try again' } }, 503),
  ]);
  const fcm = client(fetchImpl);
  const notification = { payload: { aps: {} } };
  assert.deepEqual(await fcm.send(DEVICE_TOKEN, notification), { ok: false, status: 410, reason: 'Unregistered' });
  assert.deepEqual(await fcm.send(DEVICE_TOKEN, notification), { ok: false, status: 400, reason: 'BadDeviceToken' });
  assert.deepEqual(await fcm.send(DEVICE_TOKEN, notification), { ok: false, status: 503, reason: 'UNAVAILABLE' });
});

test('a message over FCM\'s 4096-byte cap is refused before any request', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  const result = await fcm.send(DEVICE_TOKEN, { payload: { aps: { alert: { body: 'x'.repeat(5000) } } } });
  assert.deepEqual(result, { ok: false, status: 413, reason: 'PayloadTooLarge' });
  assert.equal(calls.length, 0);
});

test('the relay\'s largest push (3800 payload bytes) still fits FCM\'s data cap', async () => {
  const { calls, fetchImpl } = stubFetch();
  const fcm = client(fetchImpl);
  // A sealed push the relay already bounded at MAX_NOTIFICATION_BYTES (3800).
  const payload = { aps: {}, conduit_e2e: { ct: 'x'.repeat(3600) },
    body: { conduit: { type: 'response.ready', session_id: 'sess-1' } }, conduit: { type: 'response.ready', session_id: 'sess-1' } };
  const encoded = JSON.stringify(payload);
  assert.ok(Buffer.byteLength(encoded) <= 3800);
  assert.equal((await fcm.send(DEVICE_TOKEN, { payload })).ok, true);
  const message = JSON.parse(calls.find((call) => call.url.endsWith('/messages:send')).options.body).message;
  const dataBytes = Object.entries(message.data).reduce((sum, [key, value]) => sum + Buffer.byteLength(key) + Buffer.byteLength(value), 0);
  assert.ok(dataBytes <= 4096, `${dataBytes} data bytes`);
});

test('network failures and a failed token exchange throw, like APNs transport errors', async () => {
  const network = client(async () => { throw new Error('network down'); });
  await assert.rejects(network.send(DEVICE_TOKEN, { payload: { aps: {} } }), /fcm token exchange failed: network down/);

  const refused = client(async (url) => {
    if (String(url) === TOKEN_URI) return jsonResponse({ access_token: 'ya29.stub', expires_in: 3600 });
    throw new Error('connection dropped');
  });
  await assert.rejects(refused.send(DEVICE_TOKEN, { payload: { aps: {} } }), /connection dropped/);

  const denied = client(async () => jsonResponse({ error: 'invalid_grant' }, 400));
  await assert.rejects(denied.send(DEVICE_TOKEN, { payload: { aps: {} } }), /fcm token exchange failed: 400/);
});

// ── A real relay process in FCM mode ────────────────────────────────────

function freePort() {
  return new Promise((resolve, reject) => {
    const probe = createNetServer();
    probe.listen(0, '127.0.0.1', () => {
      const { port } = probe.address();
      probe.close(() => resolve(port));
    });
    probe.on('error', reject);
  });
}

async function api(base, path, { method = 'GET', body, credential } = {}) {
  const response = await fetch(`${base}${path}`, {
    method,
    headers: {
      ...(body !== undefined ? { 'content-type': 'application/json' } : {}),
      ...(credential ? { authorization: `Bearer ${credential}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { status: response.status, json: await response.json().catch(() => null) };
}

test('an FCM-mode relay registers a mixed-case token and delivers an event with it', async () => {
  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const dataPath = join(dir, 'relay-data-fcm.json');
  const capturePath = join(dir, 'fcm-capture.jsonl');
  const child = spawn(process.execPath, ['src/server.mjs'], {
    cwd: fileURLToPath(new URL('..', import.meta.url)),
    env: {
      ...process.env,
      HOST: '127.0.0.1',
      PORT: String(port),
      PUBLIC_URL: `https://relay-${port}.example`,
      DATA_PATH: dataPath,
      // No APNs credentials: FCM mode must not require them.
      APNS_KEY_PATH: '',
      APNS_KEY_ID: '',
      APNS_TEAM_ID: '',
      APNS_TOPIC: 'app.conduit.android',
      FCM_SERVICE_ACCOUNT_PATH: serviceAccountPath,
      // The existing APNs seam stands in for FCM's network here.
      APNS_MODE: 'accept',
      APNS_CAPTURE_PATH: capturePath,
      RELAY_TOKEN_PROOF: 'optional',
      RELAY_TEST_SEAMS: '1',
    },
    stdio: 'ignore',
  });
  try {
    const deadline = Date.now() + 10_000;
    for (;;) {
      try {
        if ((await fetch(`${base}/healthz`)).ok) break;
      } catch {}
      if (Date.now() > deadline) throw new Error('relay did not start');
      await new Promise((resolve) => setTimeout(resolve, 100));
    }

    const registration = await api(base, '/v1/installations', {
      method: 'POST',
      body: { bundle_id: 'app.conduit.android', device_token: DEVICE_TOKEN, environment: 'production' },
    });
    assert.equal(registration.status, 201);
    const installationId = registration.json.installation.id;
    const deviceCredential = registration.json.credential;
    // Byte for byte, not lowercased or otherwise rewritten.
    const stored = JSON.parse(readFileSync(dataPath, 'utf8'));
    assert.equal(stored.installations[installationId].deviceToken, DEVICE_TOKEN);

    const minted = await api(base, `/v1/installations/${installationId}/pairings`, {
      method: 'POST', credential: deviceCredential, body: {},
    });
    assert.equal(minted.status, 201);
    const claimed = await api(base, '/v1/pairings/claim', {
      method: 'POST', body: { pairing_code: minted.json.pairing_code, gateway_name: 'Hermes' },
    });
    assert.equal(claimed.status, 200);

    const event = await api(base, '/v1/events', {
      method: 'POST',
      credential: claimed.json.credential,
      body: { event_id: 'response:fcm00001', type: 'response.ready', session_id: 'sess-fcm', profile: 'default' },
    });
    assert.equal(event.status, 202);
    assert.equal(event.json.delivered, true);

    const pushes = existsSync(capturePath)
      ? readFileSync(capturePath, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line))
      : [];
    assert.equal(pushes.length, 1);
    assert.equal(pushes[0].deviceToken, DEVICE_TOKEN, 'the push goes to the token exactly as registered');
    assert.equal(pushes[0].notification.payload.conduit.session_id, 'sess-fcm');
  } finally {
    if (child.exitCode === null) child.kill('SIGTERM');
    await new Promise((resolve) => {
      if (child.exitCode !== null || child.signalCode !== null) { resolve(); return; }
      const timer = setTimeout(resolve, 5_000);
      timer.unref?.();
      child.once('exit', () => { clearTimeout(timer); resolve(); });
    });
  }
});
