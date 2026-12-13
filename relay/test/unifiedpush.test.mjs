import test from 'node:test';
import assert from 'node:assert/strict';
import { createDecipheriv, createECDH, hkdfSync } from 'node:crypto';
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  UnifiedPushClient,
  encryptWebPushPayload,
  isAllowedHost,
  isUnifiedPushEndpoint,
  validateUnifiedPushEndpoint,
  validateWebPushKeys,
} from '../src/unifiedpush.mjs';

// RFC 8291 Section 5 known-answer test vector values (octet arrays avoid secret-scanner false positives).
const RFC8291_UA_PRIVATE = Buffer.from([
  0xab, 0x57, 0x57, 0xa7, 0x0d, 0xd4, 0xa5, 0x3e, 0x55, 0x3a, 0x6b, 0xbf, 0x71, 0xff, 0xef, 0xea,
  0x28, 0x74, 0xec, 0x07, 0xa6, 0xb3, 0x79, 0xe3, 0xc4, 0x8f, 0x89, 0x5a, 0x02, 0xdc, 0x33, 0xde,
]).toString('base64url');
const RFC8291_UA_PUBLIC = 'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4';
const RFC8291_AUTH = Buffer.from([
  0x05, 0x30, 0x59, 0x32, 0xa1, 0xc7, 0xea, 0xbe, 0x13, 0xb6, 0xce, 0xc9, 0xfd, 0xa4, 0x88, 0x82,
]).toString('base64url');
const RFC8291_SALT = 'DGv6ra1nlYgDCS1FRnbzlw';
const RFC8291_AS_PRIVATE = Buffer.from([
  0xc9, 0xf5, 0x8f, 0x89, 0x81, 0x3e, 0x9f, 0x8e, 0x87, 0x2e, 0x71, 0xf4, 0x2a, 0xa6, 0x4e, 0x17,
  0x57, 0xc9, 0x25, 0x4d, 0xcc, 0x62, 0xb7, 0x2d, 0xdc, 0x01, 0x0b, 0xb4, 0x04, 0x3e, 0xa1, 0x1c,
]).toString('base64url');
const RFC8291_EXPECTED_CIPHERTEXT =
  'DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN';

function decryptRfc8291ForTest(wireBytes, uaPrivateB64, uaPublicB64, authB64) {
  const buf = Buffer.from(wireBytes);
  assert.ok(buf.length >= 103, 'wire body too short');
  const salt = buf.subarray(0, 16);
  const idlen = buf[20];
  assert.equal(idlen, 65);
  const asPublic = buf.subarray(21, 86);
  const body = buf.subarray(86);

  const ecdh = createECDH('prime256v1');
  ecdh.setPrivateKey(Buffer.from(uaPrivateB64, 'base64url'));
  const shared = ecdh.computeSecret(asPublic);

  const keyInfo = Buffer.concat([
    Buffer.from('WebPush: info\0', 'ascii'),
    Buffer.from(uaPublicB64, 'base64url'),
    asPublic,
  ]);
  const ikm = Buffer.from(hkdfSync('sha256', shared, Buffer.from(authB64, 'base64url'), keyInfo, 32));
  const cek = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: aes128gcm\0', 'ascii'), 16));
  const nonce = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: nonce\0', 'ascii'), 12));

  const ciphertext = body.subarray(0, body.length - 16);
  const tag = body.subarray(body.length - 16);
  const decipher = createDecipheriv('aes-128-gcm', cek, nonce);
  decipher.setAuthTag(tag);
  const padded = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  let end = padded.length - 1;
  while (end >= 0 && padded[end] === 0) end -= 1;
  assert.equal(padded[end], 0x02);
  return padded.subarray(0, end);
}

test('validateUnifiedPushEndpoint accepts HTTPS public URLs and blocks unsafe schemes, loopback, IPv6-mapped, and metadata hosts', () => {
  assert.equal(validateUnifiedPushEndpoint('https://ntfy.sh/upAbCdEf123456'), 'https://ntfy.sh/upAbCdEf123456');
  assert.equal(validateUnifiedPushEndpoint('http://ntfy.sh/upAbCdEf123456'), null);
  assert.equal(validateUnifiedPushEndpoint('https://169.254.169.254/latest/meta-data'), null);
  assert.equal(validateUnifiedPushEndpoint('https://metadata.google.internal/computeMetadata/v1/'), null);
  assert.equal(validateUnifiedPushEndpoint('https://user:pass@ntfy.sh/topic'), null);
  assert.equal(validateUnifiedPushEndpoint('https://192.168.1.50/topic'), null);
  assert.equal(validateUnifiedPushEndpoint('https://192.168.1.50/topic', { allowPrivate: true }), 'https://192.168.1.50/topic');

  // HTTPS loopback must be rejected unless allowLoopback is explicitly enabled.
  assert.equal(validateUnifiedPushEndpoint('https://127.0.0.1/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://localhost/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://127.0.0.1/up', { allowLoopback: true }), 'https://127.0.0.1/up');
  assert.equal(validateUnifiedPushEndpoint('http://127.0.0.1:8080/up', { allowLoopback: true }), 'http://127.0.0.1:8080/up');

  // IPv6-mapped IPv4 (normalized to hex by WHATWG URL) and special IPv6 ranges must be blocked.
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:169.254.169.254]/latest/meta-data'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:169.254.169.254]/latest/meta-data', { allowPrivate: true, allowLoopback: true }), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:127.0.0.1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::ffff:10.0.0.1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[::]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[fe90::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[fc00::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[100::1]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[64:ff9b::169.254.169.254]/up'), null);
  assert.equal(validateUnifiedPushEndpoint('https://[ff02::1]/up'), null);
  assert.equal(isAllowedHost('2001:4860:4860::8888'), true);
  assert.equal(isAllowedHost('fe90::1'), false);

  assert.equal(isUnifiedPushEndpoint('https://ntfy.sh/abc'), true);
  assert.equal(isUnifiedPushEndpoint('abc123:APA91bToken'), false);
});

test('UnifiedPushClient sends nested JSON payload envelope without double-escaping and sets TTL, Urgency, and Topic headers', async () => {
  const calls = [];
  const client = new UnifiedPushClient({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      return new Response('ok', { status: 200 });
    },
  });

  const future = Math.floor(Date.now() / 1000) + 120;
  const result = await client.send('https://ntfy.sh/upTestTopic123', {
    payload: { conduit: { type: 'response.ready' }, conduit_e2e: { v: 1 } },
    pushType: 'alert',
    collapseId: 'chat:abc-123',
    priority: 10,
    expiration: future,
  });

  assert.equal(result.ok, true);
  assert.equal(result.status, 200);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, 'https://ntfy.sh/upTestTopic123');
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(calls[0].init.redirect, 'manual');
  assert.equal(calls[0].init.headers.urgency, 'high');
  assert.equal(calls[0].init.headers.topic, 'chatabc-123');
  assert.ok(Number(calls[0].init.headers.ttl) > 0);
  const parsedBody = JSON.parse(calls[0].init.body);
  assert.equal(parsedBody.push_type, 'alert');
  assert.equal(parsedBody.collapse_id, 'chat:abc-123');
  assert.deepEqual(parsedBody.payload, { conduit: { type: 'response.ready' }, conduit_e2e: { v: 1 } });

  // A 3.6KB JSON payload with nested quotes must NOT falsely overflow 4096 bytes.
  const largeValid = { conduit: { type: 'response.ready' }, text: '"'.repeat(1700) };
  assert.ok(Buffer.byteLength(JSON.stringify(largeValid)) < 3800);
  const largeRes = await client.send('https://ntfy.sh/upTestTopic123', { payload: largeValid });
  assert.equal(largeRes.ok, true);
  // Default TTL header is always present even when notification.expiration is omitted (autopush-rs / Sunup requirement).
  assert.equal(calls[1].init.headers.ttl, '86400');
});

test('encryptWebPushPayload matches official RFC 8291 Section 5 test vector and validates keys', () => {
  const encrypted = encryptWebPushPayload(
    Buffer.from('When I grow up, I want to be a watermelon', 'utf8'),
    { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH },
    { salt: RFC8291_SALT, ephemeralPrivateKey: RFC8291_AS_PRIVATE, recordSize: 4096 },
  );
  assert.equal(encrypted.toString('base64url'), RFC8291_EXPECTED_CIPHERTEXT);

  // Round-trip with random ephemeral key and salt.
  const roundTrip = encryptWebPushPayload(
    JSON.stringify({ payload: { conduit: { type: 'response.ready' } } }),
    { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH },
  );
  const decrypted = decryptRfc8291ForTest(roundTrip, RFC8291_UA_PRIVATE, RFC8291_UA_PUBLIC, RFC8291_AUTH);
  assert.deepEqual(JSON.parse(decrypted.toString('utf8')), { payload: { conduit: { type: 'response.ready' } } });

  // Key validation accepts canonical keys and rejects malformed / off-curve inputs.
  assert.deepEqual(validateWebPushKeys({ p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH }), {
    p256dh: RFC8291_UA_PUBLIC,
    auth: RFC8291_AUTH,
  });
  assert.equal(validateWebPushKeys(null), null);
  assert.equal(validateWebPushKeys({ p256dh: 'short', auth: RFC8291_AUTH }), null);
  assert.equal(validateWebPushKeys({ p256dh: RFC8291_UA_PUBLIC, auth: 'short' }), null);
  // 65 bytes starting with 0x04 but not a point on P-256 (all-zero coordinates).
  const offCurve = Buffer.alloc(65, 0);
  offCurve[0] = 0x04;
  assert.equal(validateWebPushKeys({ p256dh: offCurve.toString('base64url'), auth: RFC8291_AUTH }), null);

  // recordSize and single-record length bounds are enforced.
  assert.throws(
    () => encryptWebPushPayload('hi', { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH }, { recordSize: 17 }),
    RangeError,
  );
  assert.throws(
    () => encryptWebPushPayload('hi', { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH }, { recordSize: 0x1_0000_0000 }),
    RangeError,
  );
  assert.throws(
    () => encryptWebPushPayload('a'.repeat(20), { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH }, { recordSize: 32 }),
    RangeError,
  );
});

test('UnifiedPushClient encrypts with RFC 8291 aes128gcm and sets Content-Encoding + TTL when webpushKeys are provided', async () => {
  const calls = [];
  const client = new UnifiedPushClient({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      return new Response('', { status: 201 });
    },
  });

  const result = await client.send('https://updates.push.services.mozilla.com/wpush/v1/test-endpoint', {
    payload: { conduit: { type: 'response.ready', session_id: 's-1' } },
    pushType: 'alert',
    collapseId: 'done:s-1',
    expiration: null, // null / non-finite expiration must fall back to default TTL 86400.
    webpushKeys: { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH },
  });
  assert.equal(result.ok, true);
  assert.equal(result.status, 201);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].init.headers['content-encoding'], 'aes128gcm');
  assert.equal(calls[0].init.headers['content-type'], 'application/octet-stream');
  assert.equal(calls[0].init.headers.ttl, '86400');
  assert.ok(Buffer.isBuffer(calls[0].init.body));

  // NaN expiration also falls back to default TTL 86400.
  const nanRes = await client.send('https://updates.push.services.mozilla.com/wpush/v1/test-endpoint', {
    payload: { conduit: { type: 'response.ready' } },
    expiration: Number.NaN,
  });
  assert.equal(nanRes.ok, true);
  assert.equal(calls[1].init.headers.ttl, '86400');

  const plain = decryptRfc8291ForTest(calls[0].init.body, RFC8291_UA_PRIVATE, RFC8291_UA_PUBLIC, RFC8291_AUTH);
  assert.deepEqual(JSON.parse(plain.toString('utf8')), {
    payload: { conduit: { type: 'response.ready', session_id: 's-1' } },
    push_type: 'alert',
    collapse_id: 'done:s-1',
  });

  // Encrypted payload exceeding 4096 bytes after RFC 8291 overhead returns 413.
  const oversize = await client.send('https://updates.push.services.mozilla.com/wpush/v1/test-endpoint', {
    payload: { text: 'a'.repeat(4020) },
    webpushKeys: { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH },
  });
  assert.deepEqual(oversize, { ok: false, status: 413, reason: 'PayloadTooLarge' });
});

test('UnifiedPushClient pinned lookup refuses DNS resolution to metadata, loopback, or private IPs', async () => {
  const blockedTargets = [
    [{ address: '169.254.169.254', family: 4 }],
    [{ address: '127.0.0.1', family: 4 }],
    [{ address: '10.0.0.5', family: 4 }],
    [{ address: '::ffff:169.254.169.254', family: 6 }],
    [{ address: 'fe80::1', family: 6 }],
    [{ address: '93.184.216.34', family: 4 }, { address: '169.254.169.254', family: 4 }],
  ];
  for (const resolved of blockedTargets) {
    const client = new UnifiedPushClient({
      lookupImpl: async () => resolved,
    });
    const result = await client.send('https://rebind.example.com/up', { payload: { a: 1 } });
    assert.deepEqual(result, { ok: false, status: 400, reason: 'BadDeviceToken' });
  }
});

test('UnifiedPushClient maps 404/410 to Unregistered and 413 to PayloadTooLarge', async () => {
  const gone = new UnifiedPushClient({
    fetchImpl: async () => new Response('gone', { status: 410 }),
  });
  assert.deepEqual(await gone.send('https://ntfy.sh/upGone', { payload: { a: 1 } }), {
    ok: false,
    status: 410,
    reason: 'Unregistered',
  });

  const huge = new UnifiedPushClient({
    fetchImpl: async () => new Response('ok', { status: 200 }),
  });
  assert.deepEqual(await huge.send('https://ntfy.sh/upHuge', { payload: { blob: 'x'.repeat(5000) } }), {
    ok: false,
    status: 413,
    reason: 'PayloadTooLarge',
  });
});

test('UnifiedPushClient sendPinned handles mid-body TCP reset without uncaught res error', async () => {
  const resettingServer = createServer((req, res) => {
    req.resume();
    res.writeHead(200, { 'content-length': '1000' });
    res.write('partial');
    setTimeout(() => res.socket?.destroy(), 10);
  });
  await new Promise((resolve) => resettingServer.listen(0, '127.0.0.1', resolve));
  const port = resettingServer.address().port;
  try {
    const client = new UnifiedPushClient({ allowLoopback: true });
    const result = await client.send(`http://127.0.0.1:${port}/rst`, { payload: { a: 1 } });
    assert.equal(result.ok, true);
    assert.equal(result.status, 200);
    // Allow delayed socket.destroy() to fire and verify no uncaught exception escapes.
    await new Promise((resolve) => setTimeout(resolve, 40));
  } finally {
    resettingServer.close();
  }
});

test('UnifiedPush-only relay enforces token proof on POST/PUT installations and rejects raw APNs hex tokens', async () => {
  const received = [];
  const distributor = createServer((req, res) => {
    let raw = '';
    req.setEncoding('utf8');
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      received.push({ url: req.url, body: JSON.parse(raw) });
      res.writeHead(200).end('ok');
    });
  });
  await new Promise((resolve) => distributor.listen(0, '127.0.0.1', resolve));
  const distPort = distributor.address().port;
  const endpoint1 = `http://127.0.0.1:${distPort}/up1`;
  const endpoint2 = `http://127.0.0.1:${distPort}/up2`;

  const dir = mkdtempSync(join(tmpdir(), 'conduit-up-relay-'));
  const port = 19000 + Math.floor(Math.random() * 10000);
  const child = spawn(process.execPath, ['src/server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      HOST: '127.0.0.1',
      PORT: String(port),
      PUBLIC_URL: `https://relay.example.test`,
      DATA_PATH: join(dir, 'relay.json'),
      APNS_TOPIC: 'app.conduit.android',
      UNIFIEDPUSH_ENABLED: '1',
      RELAY_TOKEN_PROOF: 'required',
      RELAY_TEST_SEAMS: '1',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('relay did not start')), 5000);
      child.stdout.on('data', (chunk) => {
        if (String(chunk).includes('Conduit push relay listening')) {
          clearTimeout(timer);
          resolve();
        }
      });
      child.once('exit', (code) => {
        clearTimeout(timer);
        reject(new Error(`relay exited early (${code})`));
      });
    });

    const base = `http://127.0.0.1:${port}`;
    const post = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(auth ? { authorization: `Bearer ${auth}` } : {}),
      },
      body: JSON.stringify(body),
    });
    const put = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'PUT',
      headers: {
        'content-type': 'application/json',
        authorization: `Bearer ${auth}`,
      },
      body: JSON.stringify(body),
    });

    // 1. UnifiedPush-only relay must reject raw 64-char hex APNs token.
    const hexRes = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      device_token: 'a'.repeat(64),
      environment: 'production',
    });
    assert.equal(hexRes.status, 400);

    // 2. UnifiedPush registration without token_proof must fail with 403 token_proof_required.
    const noProof = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
    });
    assert.equal(noProof.status, 403);
    assert.equal((await noProof.json()).error, 'token_proof_required');

    // 3. Request token challenge for endpoint1 -> pushed to distributor.
    const challengeRes = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
    });
    assert.equal(challengeRes.status, 202);
    assert.equal(received.length, 1);
    const nonce1 = received[0].body.payload.conduit_token_challenge;
    assert.ok(typeof nonce1 === 'string' && nonce1.length === 43);

    // 4. Register endpoint1 with proof -> 201 Created.
    const createdRes = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint1,
      environment: 'production',
      token_proof: nonce1,
    });
    assert.equal(createdRes.status, 201);
    const created = await createdRes.json();

    // 5. Updating to endpoint2 without proof -> 403 token_proof_required.
    const moveNoProof = await put(`/v1/installations/${created.installation.id}`, {
      platform: 'unifiedpush',
      endpoint: endpoint2,
    }, created.credential);
    assert.equal(moveNoProof.status, 403);

    // 6. Challenge endpoint2 and move with proof -> 200 OK.
    const ch2 = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint: endpoint2,
      environment: 'production',
    });
    assert.equal(ch2.status, 202);
    const nonce2 = received[1].body.payload.conduit_token_challenge;
    const moved = await put(`/v1/installations/${created.installation.id}`, {
      platform: 'unifiedpush',
      endpoint: endpoint2,
      token_proof: nonce2,
    }, created.credential);
    assert.equal(moved.status, 200);
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    distributor.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

test('UnifiedPush relay encrypts token challenges and event pushes with aes128gcm + TTL when webpush_keys are registered', async () => {
  const received = [];
  let requireEncrypted = true;
  // Strict Sunup / autopush-rs style distributor: requires TTL on every POST and aes128gcm while requireEncrypted is true.
  const distributor = createServer((req, res) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      const ttl = req.headers.ttl;
      const encoding = req.headers['content-encoding'];
      if (!ttl || (requireEncrypted && encoding !== 'aes128gcm')) {
        res.writeHead(400).end('Missing TTL or aes128gcm');
        return;
      }
      received.push({
        url: req.url,
        headers: req.headers,
        body: Buffer.concat(chunks),
      });
      res.writeHead(201).end();
    });
  });
  await new Promise((resolve) => distributor.listen(0, '127.0.0.1', resolve));
  const distPort = distributor.address().port;
  const endpoint = `http://127.0.0.1:${distPort}/wpush/v1/sunup-device`;
  const webpushKeys = { p256dh: RFC8291_UA_PUBLIC, auth: RFC8291_AUTH };

  const dir = mkdtempSync(join(tmpdir(), 'conduit-up-sunup-'));
  const port = 19000 + Math.floor(Math.random() * 10000);
  const child = spawn(process.execPath, ['src/server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      HOST: '127.0.0.1',
      PORT: String(port),
      PUBLIC_URL: 'https://relay.example.test',
      DATA_PATH: join(dir, 'relay.json'),
      APNS_TOPIC: 'app.conduit.android',
      UNIFIEDPUSH_ENABLED: '1',
      RELAY_TOKEN_PROOF: 'required',
      RELAY_TEST_SEAMS: '1',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('relay did not start')), 5000);
      child.stdout.on('data', (chunk) => {
        if (String(chunk).includes('Conduit push relay listening')) {
          clearTimeout(timer);
          resolve();
        }
      });
      child.once('exit', (code) => {
        clearTimeout(timer);
        reject(new Error(`relay exited early (${code})`));
      });
    });

    const base = `http://127.0.0.1:${port}`;
    const post = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(auth ? { authorization: `Bearer ${auth}` } : {}),
      },
      body: JSON.stringify(body),
    });

    // 1. Malformed webpush_keys returns 400 invalid_webpush_keys.
    const badKeys = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint,
      environment: 'production',
      webpush_keys: { p256dh: 'not-valid', auth: RFC8291_AUTH },
    });
    assert.equal(badKeys.status, 400);
    assert.equal((await badKeys.json()).error, 'invalid_webpush_keys');

    // 2. Token challenge with webpush_keys encrypts challenge with aes128gcm + TTL.
    const chRes = await post('/v1/token-challenges', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint,
      environment: 'production',
      webpush_keys: webpushKeys,
    });
    assert.equal(chRes.status, 202);
    assert.equal(received.length, 1);
    assert.equal(received[0].headers['content-encoding'], 'aes128gcm');
    assert.ok(Number(received[0].headers.ttl) > 0);
    const challengeEnvelope = JSON.parse(
      decryptRfc8291ForTest(received[0].body, RFC8291_UA_PRIVATE, RFC8291_UA_PUBLIC, RFC8291_AUTH).toString('utf8'),
    );
    const nonce = challengeEnvelope.payload.conduit_token_challenge;
    assert.ok(typeof nonce === 'string' && nonce.length === 43);

    // 3. Register installation with webpush_keys + proof -> 201 Created.
    const createdRes = await post('/v1/installations', {
      bundle_id: 'app.conduit.android',
      platform: 'unifiedpush',
      endpoint,
      environment: 'production',
      token_proof: nonce,
      webpush_keys: webpushKeys,
    });
    assert.equal(createdRes.status, 201);
    const created = await createdRes.json();
    assert.equal(created.installation.webpush, true);

    // 4. Pair a gateway and send a notification event -> distributor receives aes128gcm + default TTL!
    const pairRes = await post(`/v1/installations/${created.installation.id}/pairings`, {}, created.credential);
    assert.equal(pairRes.status, 201);
    const { pairing_code: pairingCode } = await pairRes.json();
    const claimRes = await post('/v1/pairings/claim', { pairing_code: pairingCode, gateway_name: 'Hermes' });
    assert.equal(claimRes.status, 200);
    const claimed = await claimRes.json();

    const eventRes = await post('/v1/events', {
      event_id: 'evt-sunup-001',
      type: 'response.ready',
      profile: 'default',
      session_id: 'sess-sunup-1',
      title: 'Hermes',
      body: 'Encrypted end-to-end for Sunup',
    }, claimed.credential);
    assert.equal(eventRes.status, 202);
    assert.equal(received.length, 2);
    assert.equal(received[1].headers['content-encoding'], 'aes128gcm');
    assert.equal(received[1].headers.ttl, '86400');
    const eventEnvelope = JSON.parse(
      decryptRfc8291ForTest(received[1].body, RFC8291_UA_PRIVATE, RFC8291_UA_PUBLIC, RFC8291_AUTH).toString('utf8'),
    );
    assert.equal(eventEnvelope.payload.conduit.type, 'response.ready');
    assert.equal(eventEnvelope.payload.conduit.session_id, 'sess-sunup-1');

    // 5. PUT /v1/installations/{id}: reject invalid webpush_keys, rotate to a new keypair, then clear with null.
    const put = (path, body, auth) => fetch(`${base}${path}`, {
      method: 'PUT',
      headers: { 'content-type': 'application/json', authorization: `Bearer ${auth}` },
      body: JSON.stringify(body),
    });

    const badPut = await put(`/v1/installations/${created.installation.id}`, {
      webpush_keys: { p256dh: 'not-valid', auth: RFC8291_AUTH },
    }, created.credential);
    assert.equal(badPut.status, 400);
    assert.equal((await badPut.json()).error, 'invalid_webpush_keys');

    const rotatedEcdh = createECDH('prime256v1');
    rotatedEcdh.generateKeys();
    const rotatedPriv = rotatedEcdh.getPrivateKey().toString('base64url');
    const rotatedPub = rotatedEcdh.getPublicKey(null, 'uncompressed').toString('base64url');
    const rotatedAuth = Buffer.alloc(16, 0x42).toString('base64url');
    const rotatedPut = await put(`/v1/installations/${created.installation.id}`, {
      webpush_keys: { p256dh: rotatedPub, auth: rotatedAuth },
    }, created.credential);
    assert.equal(rotatedPut.status, 200);
    assert.equal((await rotatedPut.json()).installation.webpush, true);

    const rotatedEventRes = await post('/v1/events', {
      event_id: 'evt-sunup-002',
      type: 'response.ready',
      profile: 'default',
      session_id: 'sess-sunup-2',
    }, claimed.credential);
    assert.equal(rotatedEventRes.status, 202);
    assert.equal(received.length, 3);
    const rotatedEnvelope = JSON.parse(
      decryptRfc8291ForTest(received[2].body, rotatedPriv, rotatedPub, rotatedAuth).toString('utf8'),
    );
    assert.equal(rotatedEnvelope.payload.conduit.session_id, 'sess-sunup-2');

    // Clearing webpush_keys with null switches back to plaintext JSON delivery (still with TTL).
    requireEncrypted = false;
    const clearPut = await put(`/v1/installations/${created.installation.id}`, {
      webpush_keys: null,
    }, created.credential);
    assert.equal(clearPut.status, 200);
    assert.equal((await clearPut.json()).installation.webpush, undefined);

    const plainEventRes = await post('/v1/events', {
      event_id: 'evt-sunup-003',
      type: 'response.ready',
      profile: 'default',
      session_id: 'sess-sunup-3',
    }, claimed.credential);
    assert.equal(plainEventRes.status, 202);
    assert.equal(received.length, 4);
    assert.equal(received[3].headers['content-encoding'], undefined);
    assert.equal(received[3].headers.ttl, '86400');
    assert.equal(JSON.parse(received[3].body.toString('utf8')).payload.conduit.session_id, 'sess-sunup-3');
  } finally {
    child.kill('SIGTERM');
    await new Promise((resolve) => child.once('exit', resolve));
    distributor.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
