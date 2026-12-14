import { createPrivateKey, createSign } from 'node:crypto';
import { readFileSync } from 'node:fs';

import { TOKEN_CHALLENGE_KEY } from './token-proof.mjs';

// Production origin; the constructor override exists for tests.
const DEFAULT_FCM_ORIGIN = 'https://fcm.googleapis.com';
const DEFAULT_TOKEN_URI = 'https://oauth2.googleapis.com/token';
const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
// One send is bounded like an APNs send (see apns.mjs): a stalled peer must
// never hold an intake request open. The OAuth token exchange uses it too.
const SEND_TIMEOUT_MS = 10_000;
// The access token is reused until five minutes before Google expires it,
// so a send never races the expiry with a token that is already dead.
const TOKEN_MARGIN_MS = 5 * 60_000;
// FCM caps the data payload at 4096 bytes (keys and values together). The
// relay builds payloads under MAX_NOTIFICATION_BYTES (3800), so the few extra
// keys below still fit; a larger one is refused here rather than sent for
// FCM to reject.
const MAX_MESSAGE_BYTES = 4096;
// FCM accepts a TTL up to four weeks and no longer.
const MAX_TTL_S = 2_419_200;

// A data-only FCM (HTTP v1) client: the Android app decrypts and draws the
// push itself, so there is no `notification` block — only `message.data`
// carrying the same payload the APNs client posts, plus the routing fields
// the app needs before it can read the payload.
export class FcmClient {
  constructor({ serviceAccountPath, origin, tokenUri, fetchImpl, sendTimeoutMs = SEND_TIMEOUT_MS }) {
    const account = JSON.parse(readFileSync(serviceAccountPath, 'utf8'));
    if (!account.client_email || !account.private_key || !account.project_id) {
      throw new Error('FCM service account JSON must carry client_email, private_key and project_id.');
    }
    this.clientEmail = account.client_email;
    this.projectId = account.project_id;
    this.privateKey = createPrivateKey(account.private_key);
    this.origin = (origin || DEFAULT_FCM_ORIGIN).replace(/\/$/, '');
    this.tokenUri = tokenUri || DEFAULT_TOKEN_URI;
    this.fetch = fetchImpl || globalThis.fetch;
    this.sendTimeoutMs = sendTimeoutMs;
    this.cachedToken = null;
    this.tokenExpiresAt = 0;
    // Token exchanges made, for tests and the logs.
    this.tokenRequests = 0;
  }

  async send(deviceToken, notification) {
    const data = { payload: JSON.stringify(notification.payload) };
    // Routing the app reads before it can decrypt the payload.
    if (notification.pushType) data.push_type = notification.pushType;
    if (notification.collapseId) data.collapse_id = notification.collapseId;
    const isTokenChallenge = notification.payload != null && Object.hasOwn(notification.payload, TOKEN_CHALLENGE_KEY);
    // A token-proof challenge is APNs-background (priority 5) but must not
    // wait in Doze like one: the phone blocks on its nonce (30 s).
    const background = notification.priority === 5 && !isTokenChallenge;
    const android = {
      priority: background ? 'NORMAL' : 'HIGH',
      ...(notification.expiration !== undefined ? { ttl: ttlFor(notification.expiration) } : {}),
      // Collapse keys are a background-push optimization; the foreground
      // pushes already replace each other by notification id in the app.
      ...(background && notification.collapseId ? { collapse_key: notification.collapseId.slice(0, 64) } : {}),
    };
    const body = JSON.stringify({ message: { token: deviceToken, data, android } });
    // FCM's 4096-byte limit counts the data keys and values together (not
    // the token or the JSON envelope). The relay keeps payloads under 3800
    // bytes, so a max-size push plus these few keys still fits.
    if (dataBytes(data) > MAX_MESSAGE_BYTES) {
      return { ok: false, status: 413, reason: 'PayloadTooLarge' };
    }
    const accessToken = await this.accessToken();
    const response = await this.fetch(`${this.origin}/v1/projects/${encodeURIComponent(this.projectId)}/messages:send`, {
      method: 'POST',
      headers: {
        authorization: `Bearer ${accessToken}`,
        'content-type': 'application/json',
      },
      body,
      signal: AbortSignal.timeout(this.sendTimeoutMs),
    });
    if (response.status === 200) return { ok: true, status: 200, reason: null };
    let detail = null;
    try { detail = JSON.parse(await response.text()); } catch { detail = null; }
    const error = detail?.error;
    const errorCode = (Array.isArray(error?.details) ? error.details : []).find((entry) => entry?.errorCode)?.errorCode ?? null;
    // FCM says UNREGISTERED (HTTP 404) for a token that no longer exists.
    if (errorCode === 'UNREGISTERED' || (response.status === 404 && error?.status === 'NOT_FOUND')) {
      return { ok: false, status: 410, reason: 'Unregistered' };
    }
    // INVALID_ARGUMENT is also a malformed message, so only the invalid-
    // registration-token wording maps to APNs' bad-token contract.
    if (response.status === 400 && /registration token/i.test(error?.message ?? '')) {
      return { ok: false, status: 400, reason: 'BadDeviceToken' };
    }
    return { ok: false, status: response.status, reason: errorCode ?? error?.status ?? error?.message ?? null };
  }

  // A cached OAuth2 access token, exchanged with the service account's
  // RS256-signed JWT bearer assertion.
  async accessToken() {
    const now = Date.now();
    if (this.cachedToken && now < this.tokenExpiresAt) return this.cachedToken;
    const headers = { 'content-type': 'application/x-www-form-urlencoded' };
    let response;
    this.tokenRequests += 1;
    try {
      response = await this.fetch(this.tokenUri, {
        method: 'POST',
        headers,
        body: new URLSearchParams({
          grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
          assertion: this.signedAssertion(),
        }).toString(),
        signal: AbortSignal.timeout(this.sendTimeoutMs),
      });
    } catch (error) {
      // Like APNs' transport failures: throw, so the caller reports 502.
      throw new Error(`fcm token exchange failed: ${error instanceof Error ? error.message : String(error)}`, { cause: error });
    }
    if (!response.ok) {
      const detail = await response.text().catch(() => '');
      throw new Error(`fcm token exchange failed: ${response.status}${detail ? ` ${detail.slice(0, 200)}` : ''}`);
    }
    const token = await response.json();
    if (!token?.access_token) throw new Error('fcm token exchange returned no access_token');
    const expiresInMs = Number(token.expires_in ?? 3600) * 1000;
    this.cachedToken = token.access_token;
    this.tokenExpiresAt = now + Math.max(0, expiresInMs - TOKEN_MARGIN_MS);
    return this.cachedToken;
  }

  signedAssertion() {
    const now = Math.floor(Date.now() / 1000);
    const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
    const claims = base64url(JSON.stringify({
      iss: this.clientEmail,
      scope: FCM_SCOPE,
      aud: this.tokenUri,
      iat: now,
      exp: now + 3600,
    }));
    const signingInput = `${header}.${claims}`;
    const signer = createSign('RSA-SHA256');
    signer.update(signingInput);
    signer.end();
    return `${signingInput}.${signer.sign(this.privateKey).toString('base64url')}`;
  }
}

function dataBytes(data) {
  let bytes = 0;
  for (const [key, value] of Object.entries(data)) bytes += Buffer.byteLength(key) + Buffer.byteLength(value);
  return bytes;
}

// An absolute APNs expiration is epoch seconds; FCM's TTL is a relative
// countdown. 0 means "deliver now or never" on both.
function ttlFor(expiration) {
  if (expiration === 0) return '0s';
  const seconds = Math.floor(Number(expiration) - Date.now() / 1000);
  return `${Math.min(MAX_TTL_S, Math.max(0, seconds))}s`;
}

function base64url(value) {
  return Buffer.from(value).toString('base64url');
}
