import { createCipheriv, createECDH, ECDH, hkdfSync, randomBytes } from 'node:crypto';
import { lookup as dnsLookup } from 'node:dns/promises';
import { request as httpRequest } from 'node:http';
import { request as httpsRequest } from 'node:https';
import { isIP } from 'node:net';

// Bounded timeout matching apns.mjs / fcm.mjs so a stalled distributor never holds intake open.
const SEND_TIMEOUT_MS = 10_000;
const MAX_ENDPOINT_CHARS = 2048;
// UnifiedPush distributors (ntfy, NextPush, Sunup) commonly cap message bodies around 4 KB.
const MAX_MESSAGE_BYTES = 4096;
const MAX_TTL_S = 2_419_200;
const DEFAULT_TTL_S = 86_400; // autopush-rs / Sunup require TTL on every push

const METADATA_HOSTS = new Set([
  '169.254.169.254',
  '169.254.170.2',
  '169.254.170.23',
  '169.254.169.253',
  '168.63.129.16',
  '100.100.100.200',
  'fd00:ec2::254',
  'fd00:ec2::23',
  'metadata.google.internal',
  'metadata.goog',
  'metadata',
  'instance-data',
  'instance-data.ec2.internal',
]);

class DisallowedEndpointAddressError extends Error {
  constructor(message) {
    super(message);
    this.name = 'DisallowedEndpointAddressError';
  }
}

export function isUnifiedPushEndpoint(value) {
  return typeof value === 'string' && /^https?:\/\//i.test(value);
}

function decodeBase64Url(raw, expectedLength) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!/^[A-Za-z0-9_-]+={0,2}$/.test(trimmed)) return null;
  const buf = Buffer.from(trimmed, 'base64url');
  return buf.length === expectedLength && buf.toString('base64url') === trimmed.replace(/=+$/, '') ? buf : null;
}

/** Validates RFC 8291 WebPush keys (`p256dh` 65B uncompressed P-256 point, `auth` 16B secret). */
export function validateWebPushKeys(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const p256dh = decodeBase64Url(raw.p256dh, 65);
  const auth = decodeBase64Url(raw.auth, 16);
  if (!p256dh || p256dh[0] !== 0x04 || !auth) return null;
  try {
    const point = ECDH.convertKey(p256dh, 'prime256v1', undefined, undefined, 'uncompressed');
    if (!Buffer.isBuffer(point) || point.length !== 65 || point[0] !== 0x04) return null;
  } catch {
    return null;
  }
  return { p256dh: p256dh.toString('base64url'), auth: auth.toString('base64url') };
}

/** Encrypts plaintext using RFC 8291 / RFC 8188 single-record `aes128gcm`. */
export function encryptWebPushPayload(plaintext, webpushKeys, { salt, ephemeralPrivateKey, recordSize = 4096 } = {}) {
  const valid = validateWebPushKeys(webpushKeys);
  if (!valid) throw new Error('Invalid WebPush keys');
  if (!Number.isInteger(recordSize) || recordSize < 18 || recordSize > 0xffffffff) {
    throw new RangeError('recordSize must be an integer between 18 and 4294967295');
  }
  const toBuf = (v) => (Buffer.isBuffer(v) ? v : Buffer.from(v, 'base64url'));
  const hkdf = (ikm, s, info, len) => Buffer.from(hkdfSync('sha256', ikm, s, info, len));
  const uaPublic = toBuf(valid.p256dh);
  const plaintextBuf = Buffer.isBuffer(plaintext) ? plaintext : Buffer.from(String(plaintext), 'utf8');
  if (plaintextBuf.length + 17 > recordSize) {
    throw new RangeError('Plaintext exceeds single-record aes128gcm recordSize');
  }
  const ecdh = createECDH('prime256v1');
  if (ephemeralPrivateKey) ecdh.setPrivateKey(toBuf(ephemeralPrivateKey));
  else ecdh.generateKeys();
  const asPublic = ecdh.getPublicKey(null, 'uncompressed');
  const msgSalt = salt ? toBuf(salt) : randomBytes(16);
  if (msgSalt.length !== 16) throw new Error('Salt must be 16 bytes');

  const keyInfo = Buffer.concat([Buffer.from('WebPush: info\0'), uaPublic, asPublic]);
  const ikm = hkdf(ecdh.computeSecret(uaPublic), toBuf(valid.auth), keyInfo, 32);
  const cek = hkdf(ikm, msgSalt, 'Content-Encoding: aes128gcm\0', 16);
  const nonce = hkdf(ikm, msgSalt, 'Content-Encoding: nonce\0', 12);

  const cipher = createCipheriv('aes-128-gcm', cek, nonce);
  const ciphertext = Buffer.concat([cipher.update(plaintextBuf), cipher.update(Buffer.from([0x02])), cipher.final(), cipher.getAuthTag()]);
  const header = Buffer.alloc(86);
  msgSalt.copy(header, 0);
  header.writeUInt32BE(recordSize, 16);
  header[20] = 65;
  asPublic.copy(header, 21);
  return Buffer.concat([header, ciphertext]);
}

/**
 * Validates a UnifiedPush endpoint URL (HTTPS everywhere; HTTP loopback only
 * when `allowLoopback` is enabled for local tests; private/LAN hosts only when
 * `allowPrivate` is enabled; loopback on HTTPS also requires `allowLoopback`;
 * cloud metadata addresses are always refused).
 */
export function validateUnifiedPushEndpoint(raw, { allowPrivate = false, allowLoopback = false } = {}) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.length > MAX_ENDPOINT_CHARS || /[\x00-\x20\x7f\\]/.test(trimmed)) {
    return null;
  }
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.username || parsed.password || parsed.hash) return null;
  const host = parsed.hostname.toLowerCase().replace(/^\[|\]$/g, '').replace(/\.$/, '');
  if (!host || host.includes('%')) return null;

  if (!isAllowedHost(host, { allowPrivate, allowLoopback })) {
    return null;
  }

  const loopback = isLoopbackHost(host);
  if (parsed.protocol === 'http:') {
    if (!allowLoopback || !loopback) return null;
  } else if (parsed.protocol !== 'https:') {
    return null;
  }
  return parsed.toString();
}

/**
 * Checks whether a hostname or resolved IP address is permitted under the
 * configured SSRF policy. Metadata addresses are unconditionally refused.
 */
export function isAllowedHost(rawHost, { allowPrivate = false, allowLoopback = false } = {}) {
  const host = String(rawHost ?? '').toLowerCase().replace(/^\[|\]$/g, '').replace(/\.$/, '');
  if (!host || host.includes('%')) return false;
  if (isMetadataHost(host)) return false;
  if (isLoopbackHost(host)) return allowLoopback;
  if (isPrivateHost(host)) return allowPrivate;
  return true;
}

function isMetadataHost(host) {
  if (METADATA_HOSTS.has(host)) return true;
  const version = isIP(host);
  if (version === 4) return false;
  if (version === 6) {
    const bytes = parseIpv6Bytes(host);
    if (!bytes) return true; // Fail closed on unparseable IPv6.
    if (isIpv6Metadata(bytes)) return true;
    const embedded = extractEmbeddedIpv4(bytes);
    if (embedded && METADATA_HOSTS.has(embedded)) return true;
    return false;
  }
  for (const name of METADATA_HOSTS) {
    if (host.endsWith(`.${name}`)) return true;
  }
  return false;
}

function isLoopbackHost(host) {
  if (host === 'localhost' || host.endsWith('.localhost')) return true;
  const version = isIP(host);
  if (version === 4) {
    return host.split('.').map(Number)[0] === 127;
  }
  if (version === 6) {
    const bytes = parseIpv6Bytes(host);
    if (!bytes) return false;
    if (isIpv6LoopbackBytes(bytes)) return true;
    const embedded = extractIpv4Mapped(bytes);
    return embedded !== null && embedded.split('.').map(Number)[0] === 127;
  }
  return false;
}

function isPrivateHost(host) {
  const version = isIP(host);
  if (version === 4) return isPrivateIpv4(host);
  if (version === 6) {
    const bytes = parseIpv6Bytes(host);
    if (!bytes) return true; // Fail closed.
    return isPrivateIpv6Bytes(bytes);
  }
  return (
    host.endsWith('.local') ||
    host.endsWith('.internal') ||
    host.endsWith('.lan') ||
    host.endsWith('.home.arpa') ||
    host.endsWith('.ts.net')
  );
}

function isPrivateIpv4(ip) {
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return true;
  const [a, b, c] = parts;
  return (
    a === 0 ||
    a === 10 ||
    a === 127 ||
    (a === 100 && b >= 64 && b <= 127) ||
    (a === 169 && b === 254) ||
    (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 0 && c === 0) ||
    (a === 192 && b === 0 && c === 2) ||
    (a === 192 && b === 168) ||
    (a === 198 && (b === 18 || b === 19)) ||
    (a === 198 && b === 51 && c === 100) ||
    (a === 203 && b === 0 && c === 113) ||
    a >= 224
  );
}

function parseIpv6Bytes(ip) {
  if (typeof ip !== 'string' || !ip || ip.includes('%')) return null;
  const halves = ip.split('::');
  if (halves.length > 2) return null;

  const parsePart = (part) => {
    if (!part) return [];
    const tokens = part.split(':');
    const words = [];
    for (let i = 0; i < tokens.length; i += 1) {
      const token = tokens[i];
      if (token.includes('.')) {
        if (i !== tokens.length - 1) return null;
        const octets = token.split('.').map(Number);
        if (octets.length !== 4 || octets.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return null;
        words.push((octets[0] << 8) | octets[1], (octets[2] << 8) | octets[3]);
      } else {
        if (!/^[0-9a-f]{1,4}$/i.test(token)) return null;
        words.push(parseInt(token, 16));
      }
    }
    return words;
  };

  const left = parsePart(halves[0]);
  if (!left) return null;
  let words;
  if (halves.length === 2) {
    const right = parsePart(halves[1]);
    if (!right) return null;
    const missing = 8 - left.length - right.length;
    if (missing < 1) return null;
    words = [...left, ...new Array(missing).fill(0), ...right];
  } else {
    if (left.length !== 8) return null;
    words = left;
  }

  const bytes = new Uint8Array(16);
  for (let i = 0; i < 8; i += 1) {
    bytes[i * 2] = (words[i] >> 8) & 0xff;
    bytes[i * 2 + 1] = words[i] & 0xff;
  }
  return bytes;
}

function bytesToIpv4(bytes, offset) {
  return `${bytes[offset]}.${bytes[offset + 1]}.${bytes[offset + 2]}.${bytes[offset + 3]}`;
}

function isAllZero(bytes, start, end) {
  for (let i = start; i < end; i += 1) {
    if (bytes[i] !== 0) return false;
  }
  return true;
}

function extractIpv4Mapped(bytes) {
  if (isAllZero(bytes, 0, 10) && bytes[10] === 0xff && bytes[11] === 0xff) {
    return bytesToIpv4(bytes, 12);
  }
  return null;
}

function extractEmbeddedIpv4(bytes) {
  const mapped = extractIpv4Mapped(bytes);
  if (mapped) return mapped;
  // NAT64 well-known prefix 64:ff9b::/96
  if (bytes[0] === 0x00 && bytes[1] === 0x64 && bytes[2] === 0xff && bytes[3] === 0x9b && isAllZero(bytes, 4, 12)) {
    return bytesToIpv4(bytes, 12);
  }
  // 6to4 prefix 2002::/16
  if (bytes[0] === 0x20 && bytes[1] === 0x02) {
    return bytesToIpv4(bytes, 2);
  }
  return null;
}

function isIpv6LoopbackBytes(bytes) {
  return isAllZero(bytes, 0, 15) && bytes[15] === 1;
}

function isIpv6Metadata(bytes) {
  // AWS IPv6 IMDS: fd00:ec2::254 and fd00:ec2::23
  return (
    bytes[0] === 0xfd &&
    bytes[1] === 0x00 &&
    bytes[2] === 0x0e &&
    bytes[3] === 0xc2 &&
    isAllZero(bytes, 4, 14) &&
    ((bytes[14] === 0x02 && bytes[15] === 0x54) || (bytes[14] === 0x00 && bytes[15] === 0x23))
  );
}

function isPrivateIpv6Bytes(bytes) {
  if (isAllZero(bytes, 0, 16)) return true; // :: unspecified
  if (isIpv6LoopbackBytes(bytes)) return true; // ::1
  if (isAllZero(bytes, 0, 12)) return true; // ::/96 deprecated IPv4-compatible
  const mapped = extractIpv4Mapped(bytes);
  if (mapped) return isPrivateIpv4(mapped);
  // IPv4-translated ::ffff:0:0:0/96
  if (isAllZero(bytes, 0, 8) && bytes[8] === 0xff && bytes[9] === 0xff && bytes[10] === 0 && bytes[11] === 0) return true;
  // NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
  if (bytes[0] === 0x00 && bytes[1] === 0x64 && bytes[2] === 0xff && bytes[3] === 0x9b) {
    if (isAllZero(bytes, 4, 12) || (bytes[4] === 0x00 && bytes[5] === 0x01)) return true;
  }
  // Discard prefix 100::/64
  if (bytes[0] === 0x01 && bytes[1] === 0x00 && isAllZero(bytes, 2, 8)) return true;
  // Documentation 2001:db8::/32
  if (bytes[0] === 0x20 && bytes[1] === 0x01 && bytes[2] === 0x0d && bytes[3] === 0xb8) return true;
  // 6to4 2002::/16 carrying private IPv4
  if (bytes[0] === 0x20 && bytes[1] === 0x02) return isPrivateIpv4(bytesToIpv4(bytes, 2));
  // Unique local fc00::/7
  if ((bytes[0] & 0xfe) === 0xfc) return true;
  // Link-local fe80::/10 and deprecated site-local fec0::/10
  if (bytes[0] === 0xfe && ((bytes[1] & 0xc0) === 0x80 || (bytes[1] & 0xc0) === 0xc0)) return true;
  // Multicast ff00::/8
  if (bytes[0] === 0xff) return true;
  return false;
}

/**
 * UnifiedPush HTTP push client (works with ntfy, NextPush, Sunup, and any
 * UnifiedPush-compliant push server without Firebase or Apple credentials).
 *
 * Uses a custom socket-connect `lookup` that validates every resolved IP
 * against SSRF / metadata / private-range rules and pins the validated IP at
 * connect time to prevent DNS-to-private and DNS-rebinding attacks.
 */
export class UnifiedPushClient {
  constructor({
    fetchImpl,
    lookupImpl,
    sendTimeoutMs = SEND_TIMEOUT_MS,
    allowPrivate = false,
    allowLoopback = false,
  } = {}) {
    this.fetch = fetchImpl || null;
    this.lookupImpl = lookupImpl || ((hostname) => dnsLookup(hostname, { all: true, verbatim: true }));
    this.sendTimeoutMs = sendTimeoutMs;
    this.allowPrivate = allowPrivate;
    this.allowLoopback = allowLoopback;
  }

  async send(endpoint, notification) {
    const valid = validateUnifiedPushEndpoint(endpoint, {
      allowPrivate: this.allowPrivate,
      allowLoopback: this.allowLoopback,
    });
    if (!valid) {
      return { ok: false, status: 400, reason: 'BadDeviceToken' };
    }

    const envelope = {
      payload: notification.payload,
      ...(notification.pushType ? { push_type: notification.pushType } : {}),
      ...(notification.collapseId ? { collapse_id: notification.collapseId } : {}),
    };
    const jsonBody = JSON.stringify(envelope);
    const hasExpiration = notification.expiration != null && Number.isFinite(Number(notification.expiration));
    const headers = {
      ttl: String(hasExpiration ? ttlSeconds(notification.expiration) : DEFAULT_TTL_S),
      urgency: notification.priority === 5 ? 'low' : 'high',
      'content-type': 'application/json; charset=utf-8',
    };
    let body = jsonBody;
    if (notification.webpushKeys) {
      const validKeys = validateWebPushKeys(notification.webpushKeys);
      if (!validKeys) return { ok: false, status: 400, reason: 'BadWebPushKeys' };
      const plaintextBuf = Buffer.from(jsonBody, 'utf8');
      if (plaintextBuf.length + 103 > MAX_MESSAGE_BYTES) return { ok: false, status: 413, reason: 'PayloadTooLarge' };
      body = encryptWebPushPayload(plaintextBuf, validKeys);
      headers['content-type'] = 'application/octet-stream';
      headers['content-encoding'] = 'aes128gcm';
    } else if (Buffer.byteLength(body) > MAX_MESSAGE_BYTES) {
      return { ok: false, status: 413, reason: 'PayloadTooLarge' };
    }
    if (notification.collapseId) {
      const topic = String(notification.collapseId).replace(/[^A-Za-z0-9_-]/g, '').slice(0, 32);
      if (topic) headers.topic = topic;
    }

    let status;
    try {
      if (this.fetch) {
        const response = await this.fetch(valid, {
          method: 'POST',
          headers,
          body,
          redirect: 'manual',
          signal: AbortSignal.timeout(this.sendTimeoutMs),
        });
        status = response.status;
        try {
          await response.body?.cancel?.();
        } catch {
          // Best-effort socket cleanup.
        }
      } else {
        status = await this.sendPinned(valid, headers, body);
      }
    } catch (error) {
      if (error instanceof DisallowedEndpointAddressError) {
        return { ok: false, status: 400, reason: 'BadDeviceToken' };
      }
      throw error;
    }

    if (status >= 200 && status < 300) {
      return { ok: true, status, reason: null };
    }
    if (status === 404 || status === 410) {
      return { ok: false, status: 410, reason: 'Unregistered' };
    }
    if (status === 413) {
      return { ok: false, status: 413, reason: 'PayloadTooLarge' };
    }
    if (status >= 300 && status < 400) {
      return { ok: false, status: 400, reason: 'BadDeviceToken' };
    }
    return { ok: false, status, reason: `UnifiedPushHTTP${status}` };
  }

  sendPinned(validUrl, headers, body) {
    const parsed = new URL(validUrl);
    const requestFn = parsed.protocol === 'https:' ? httpsRequest : httpRequest;
    const policy = { allowPrivate: this.allowPrivate, allowLoopback: this.allowLoopback };
    const lookupImpl = this.lookupImpl;

    const pinnedLookup = (hostname, options, callback) => {
      const cb = typeof options === 'function' ? options : callback;
      const wantAll = typeof options === 'object' && options !== null && options.all === true;
      const requestedFamily = typeof options === 'object' && options !== null ? options.family : undefined;
      Promise.resolve()
        .then(() => lookupImpl(hostname))
        .then((raw) => {
          const entries = (Array.isArray(raw) ? raw : [raw]).filter((e) => e && typeof e.address === 'string');
          const filtered = requestedFamily ? entries.filter((e) => e.family === requestedFamily) : entries;
          if (!filtered.length) {
            cb(new DisallowedEndpointAddressError('No allowed DNS addresses for endpoint'));
            return;
          }
          for (const entry of filtered) {
            if (!isAllowedHost(entry.address, policy)) {
              cb(new DisallowedEndpointAddressError(`Refused resolved endpoint address: ${entry.address}`));
              return;
            }
          }
          if (wantAll) {
            cb(null, filtered);
          } else {
            cb(null, filtered[0].address, filtered[0].family);
          }
        })
        .catch((err) => cb(err));
    };

    return new Promise((resolve, reject) => {
      let settled = false;
      const done = (fn, value) => {
        if (settled) return;
        settled = true;
        fn(value);
      };
      const req = requestFn(
        parsed,
        {
          method: 'POST',
          headers: {
            ...headers,
            'content-length': String(Buffer.byteLength(body)),
          },
          lookup: pinnedLookup,
          signal: AbortSignal.timeout(this.sendTimeoutMs),
        },
        (res) => {
          // Always attach an error listener so a mid-body RST or post-header timeout
          // never turns into an uncaught exception crashing the relay process.
          res.on('error', () => {});
          res.resume();
          done(resolve, res.statusCode ?? 502);
        },
      );
      req.on('error', (err) => done(reject, err));
      req.end(body);
    });
  }
}

function ttlSeconds(expiration) {
  if (expiration === 0) return 0;
  const seconds = Math.floor(Number(expiration) - Date.now() / 1000);
  return Math.min(MAX_TTL_S, Math.max(0, seconds));
}
