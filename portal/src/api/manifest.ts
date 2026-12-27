// SPDX-License-Identifier: GPL-3.0-only
import type {
  LiveManifestSummary,
  PlatformArtifactConfig,
  PlatformKey,
  PortalCatalogData,
} from '../types/portal';

const OFFICIAL_HOSTS = new Set([
  '124.220.54.64',
  'scientificexploration.art',
  'www.scientificexploration.art',
]);

const ALLOWED_MIRROR_PREFIX = 'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/';
const DEFAULT_FETCH_TIMEOUT_MS = 8000;
const MAX_MANIFEST_BYTES = 131072;

/**
 * 与 HongGuoTV TV / Mobile / Desktop 三端共用的官方 RSA-2048 OTA 签名公钥（只读公钥）。
 */
export const OTA_PUBLIC_KEY_PEM = `-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwtjMcQLV6Ih1LDtxN1t2
7jO1kUn46o5PG7ko5NQznTcS3Y21DjqNO9wNAiwiXxwHrCiI7kTxq/e+sEo05alv
bz9gCTCIaRWo6uqXpjZpQDrj4oT7ViBfYqC7P17zFSt/MIXieunRwCj+u3oWaqJJ
E7VHtQ3OjWKU7zhn3I00hBwIWDc54r3fTnmPbOFOZ+89RDybGbJIUimCOpYaMWvq
Xx2dD3cTMKepZAL/aisEPZmjGb16dcH0ZUbl0toB9BsPOs11GRV6FiPblDWPEX4r
Qpy5m9w8T7ROsXU7YiWvPnDEh52o+iLEDXOKyWKx6u6TZiv51oRBy58C33bcZzp/
BQIDAQAB
-----END PUBLIC KEY-----`;

export const EXPECTED_PACKAGE_NAMES: Record<PlatformKey, string> = {
  tv: 'com.hongguotv.xiaomi',
  mobile: 'com.hongguotv.mobile',
  desktop: 'com.hongguotv.desktop',
};

export interface PortalCatalogOptions {
  timeoutMs?: number;
  fetchImpl?: typeof fetch;
}

export interface LiveManifestOptions {
  publicKeyPem?: string;
  nowMs?: number;
  timeoutMs?: number;
  fetchImpl?: typeof fetch;
  subtle?: SubtleCrypto | null;
}

const rsaKeyCache = new WeakMap<SubtleCrypto, Map<string, Promise<CryptoKey>>>();

function decodeBase64(b64: string): Uint8Array<ArrayBuffer> | null {
  const cleaned = b64.replace(/\s+/g, '');
  if (!cleaned || cleaned.length % 4 !== 0 || !/^[A-Za-z0-9+/]+={0,2}$/.test(cleaned)) {
    return null;
  }
  try {
    const bin = atob(cleaned);
    const bytes = new Uint8Array(new ArrayBuffer(bin.length));
    for (let i = 0; i < bin.length; i++) {
      bytes[i] = bin.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

function pemToSpkiBytes(pem: string): Uint8Array<ArrayBuffer> | null {
  const body = pem
    .replace(/-----BEGIN PUBLIC KEY-----/g, '')
    .replace(/-----END PUBLIC KEY-----/g, '')
    .replace(/\s+/g, '');
  return decodeBase64(body);
}

function importRsaPublicKey(subtle: SubtleCrypto, pem: string): Promise<CryptoKey> {
  let perSubtle = rsaKeyCache.get(subtle);
  if (!perSubtle) {
    perSubtle = new Map<string, Promise<CryptoKey>>();
    rsaKeyCache.set(subtle, perSubtle);
  }
  const cached = perSubtle.get(pem);
  if (cached) return cached;

  const spki = pemToSpkiBytes(pem);
  if (!spki) {
    return Promise.reject(new Error('Invalid OTA public key PEM'));
  }

  const pending = subtle
    .importKey('spki', spki, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify'])
    .catch((err) => {
      perSubtle?.delete(pem);
      throw err;
    });
  perSubtle.set(pem, pending);
  return pending;
}

/** 仅允许受信任的高速镜像直链（当前为本仓库 GitHub Releases 的 .exe/.apk 资产）。 */
export function sanitizeMirrorUrl(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined;
  const trimmed = raw.trim();
  if (!trimmed || /[\s\u0000-\u001F\u007F]/.test(trimmed)) return undefined;
  if (trimmed.includes('..') || trimmed.includes('\\') || trimmed.includes('?') || trimmed.includes('#')) {
    return undefined;
  }
  try {
    const parsed = new URL(trimmed);
    if (
      parsed.protocol !== 'https:' ||
      parsed.origin !== 'https://github.com' ||
      parsed.username ||
      parsed.password ||
      parsed.search !== '' ||
      parsed.hash !== '' ||
      !parsed.href.startsWith(ALLOWED_MIRROR_PREFIX)
    ) {
      return undefined;
    }
    const normalizedPath = parsed.pathname;
    if (
      normalizedPath.includes('..') ||
      normalizedPath.includes('\\') ||
      normalizedPath.includes('//') ||
      /%(?:2e|2f|5c)/i.test(normalizedPath)
    ) {
      return undefined;
    }
    const suffix = parsed.href.slice(ALLOWED_MIRROR_PREFIX.length);
    const slashIdx = suffix.lastIndexOf('/');
    if (slashIdx <= 0) return undefined;
    const fileName = suffix.slice(slashIdx + 1);
    const lowerFile = fileName.toLowerCase();
    if (
      !(lowerFile.endsWith('.exe') || lowerFile.endsWith('.apk')) ||
      fileName.length <= 4
    ) {
      return undefined;
    }
    return parsed.href;
  } catch {
    return undefined;
  }
}

/** 仅允许同源相对路径（./ 或 /）或官方服务器/域名地址，阻止恶意协议、反斜杠绕过、凭据注入与跨域跳转。 */
export function sanitizePortalUrl(raw: unknown, fallback = '#'): string {
  if (typeof raw !== 'string') return fallback;
  const trimmed = raw.trim();
  if (!trimmed || /[\s\u0000-\u001F\u007F]/.test(trimmed)) return fallback;
  if (trimmed.includes('\\')) return fallback;
  if (trimmed.startsWith('//') || trimmed.startsWith('.//')) return fallback;
  if (
    (trimmed.startsWith('/') || trimmed.startsWith('./')) &&
    !trimmed.includes(':') &&
    !/(^|\/)\.\.(\/|$)/.test(trimmed)
  ) {
    return trimmed;
  }
  if (/^https?:\/\/[^/?#]*@/i.test(trimmed)) return fallback;
  try {
    const baseOrigin =
      typeof globalThis.location?.origin === 'string' &&
      globalThis.location.origin !== 'null'
        ? globalThis.location.origin
        : undefined;
    const parsed = baseOrigin ? new URL(trimmed, baseOrigin) : new URL(trimmed);
    if (parsed.username || parsed.password) return fallback;
    const sameOrigin = Boolean(baseOrigin && parsed.origin === baseOrigin);
    const officialHost = OFFICIAL_HOSTS.has(parsed.hostname.toLowerCase());
    if ((parsed.protocol === 'https:' || parsed.protocol === 'http:') && (sameOrigin || officialHost)) {
      return parsed.href;
    }
  } catch {
    return fallback;
  }
  return fallback;
}

/**
 * 解析平台可用的高速镜像链接：
 * 1. 若实时签名清单已提供受信任镜像，优先使用清单镜像；
 * 2. 仅当实时清单未加载（!manifest?.liveLoaded）或实时版本号与静态 fallbackVersion 一致时，
 *    才回退到静态 apps.json 中的 plat.mirrorUrl，防止新版发布后误指向旧版镜像。
 */
export function resolvePlatformMirrorUrl(
  platform: Pick<PlatformArtifactConfig, 'mirrorUrl' | 'fallbackVersion'>,
  manifest?: Pick<LiveManifestSummary, 'mirrorUrl' | 'liveLoaded' | 'versionName'>,
): string | undefined {
  const liveMirror = sanitizeMirrorUrl(manifest?.mirrorUrl);
  if (liveMirror) return liveMirror;
  if (!manifest?.liveLoaded || manifest.versionName === platform.fallbackVersion) {
    return sanitizeMirrorUrl(platform.mirrorUrl);
  }
  return undefined;
}

/** 拉取静态门户配置 apps.json 并做运行时结构、超时与链接安全校验。 */
export async function fetchPortalCatalog(
  options?: PortalCatalogOptions,
): Promise<PortalCatalogData> {
  const fetchFn = options?.fetchImpl ?? globalThis.fetch;
  const timeoutMs = options?.timeoutMs ?? DEFAULT_FETCH_TIMEOUT_MS;
  const controller = new AbortController();
  const timer = globalThis.setTimeout(() => controller.abort(), timeoutMs);
  let raw: Partial<PortalCatalogData> | null;
  try {
    const resp = await fetchFn('./data/apps.json', {
      cache: 'no-store',
      signal: controller.signal,
    });
    if (!resp.ok) {
      throw new Error(`加载软件目录失败（HTTP ${resp.status}）`);
    }
    raw = (await resp.json()) as Partial<PortalCatalogData> | null;
  } finally {
    globalThis.clearTimeout(timer);
  }

  if (!raw || typeof raw !== 'object' || !raw.site || typeof raw.site !== 'object' || !Array.isArray(raw.apps)) {
    throw new Error('软件清单数据结构无效');
  }
  const safeApps = raw.apps
    .filter((app) => app && typeof app.id === 'string' && typeof app.name === 'string' && Array.isArray(app.platforms))
    .map((app) => ({
      ...app,
      icon: sanitizePortalUrl(app.icon, './assets/apps/hongguo-icon.png'),
      platforms: app.platforms
        .filter((plat) => plat && typeof plat === 'object' && typeof plat.key === 'string')
        .map((plat) => ({
          ...plat,
          downloadUrl: sanitizePortalUrl(plat.downloadUrl, '#'),
          mirrorUrl: sanitizeMirrorUrl(plat.mirrorUrl),
          manifestUrl: plat.manifestUrl ? sanitizePortalUrl(plat.manifestUrl, '') || undefined : undefined,
        })),
    }));

  return {
    site: {
      ...raw.site,
      reward: {
        ...raw.site.reward,
        qrImageUrl: sanitizePortalUrl(raw.site.reward?.qrImageUrl, './assets/wechat-reward-qr.jpg'),
      },
    },
    apps: safeApps,
  };
}

/**
 * 从服务器端 RSA-2048 签名 manifest.json 提取最新版元数据，
 * 强校验信封格式、有效期、RSA-SHA256 签名与包名；若运行环境无 WebCrypto（如明文 HTTP）或校验失败，
 * 严格 Fail-Closed 回退为静态兜底版本（liveLoaded: false），防止中间人篡改镜像或伪造校验码。
 */
export async function fetchPlatformLiveManifest(
  platform: PlatformArtifactConfig,
  options?: LiveManifestOptions,
): Promise<LiveManifestSummary> {
  const fallback: LiveManifestSummary = {
    versionName: platform.fallbackVersion,
    liveLoaded: false,
  };
  const safeUrl = platform.manifestUrl ? sanitizePortalUrl(platform.manifestUrl, '') : '';
  if (!safeUrl) return fallback;

  const subtle =
    options && 'subtle' in options ? options.subtle : globalThis.crypto?.subtle;
  if (!subtle || typeof subtle.importKey !== 'function' || typeof subtle.verify !== 'function') {
    return fallback;
  }

  const fetchFn = options?.fetchImpl ?? globalThis.fetch;
  const timeoutMs = options?.timeoutMs ?? DEFAULT_FETCH_TIMEOUT_MS;
  const controller = new AbortController();
  const timer = globalThis.setTimeout(() => controller.abort(), timeoutMs);
  try {
    const resp = await fetchFn(safeUrl, {
      cache: 'no-store',
      signal: controller.signal,
    });
    if (!resp.ok) return fallback;

    let raw: unknown;
    if (typeof resp.text === 'function') {
      const bodyText = await resp.text();
      if (bodyText.length > MAX_MANIFEST_BYTES) return fallback;
      raw = JSON.parse(bodyText);
    } else {
      raw = await resp.json();
    }

    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return fallback;
    const envelope = raw as Record<string, unknown>;
    if (envelope.envelopeSchema !== 1) return fallback;
    if (typeof envelope.payload !== 'string' || !envelope.payload) return fallback;
    if (typeof envelope.signature !== 'string' || !envelope.signature) return fallback;

    const nowMs = options?.nowMs ?? Date.now();
    if (
      typeof envelope.expiresAt !== 'number' ||
      !Number.isSafeInteger(envelope.expiresAt) ||
      envelope.expiresAt <= nowMs
    ) {
      return fallback;
    }

    const sigBytes = decodeBase64(envelope.signature);
    if (!sigBytes || sigBytes.byteLength === 0) return fallback;

    const publicKey = await importRsaPublicKey(subtle, options?.publicKeyPem ?? OTA_PUBLIC_KEY_PEM);
    const verifyPayload = new TextEncoder().encode(`${envelope.payload}|${envelope.expiresAt}`);
    const signatureOk = await subtle.verify(
      { name: 'RSASSA-PKCS1-v1_5' },
      publicKey,
      sigBytes,
      verifyPayload,
    );
    if (!signatureOk) return fallback;

    const parsedPayload = JSON.parse(envelope.payload) as unknown;
    if (!parsedPayload || typeof parsedPayload !== 'object' || Array.isArray(parsedPayload)) {
      return fallback;
    }
    const payloadObj = parsedPayload as Record<string, unknown>;
    if (payloadObj.schema !== undefined && payloadObj.schema !== 1) {
      return fallback;
    }

    const expectedPackage = EXPECTED_PACKAGE_NAMES[platform.key];
    if (payloadObj.packageName !== undefined) {
      if (
        typeof payloadObj.packageName !== 'string' ||
        (expectedPackage && payloadObj.packageName !== expectedPackage)
      ) {
        return fallback;
      }
    }

    const versionName =
      typeof payloadObj.versionName === 'string' && payloadObj.versionName.trim()
        ? payloadObj.versionName.trim()
        : platform.fallbackVersion;
    const versionCode =
      typeof payloadObj.versionCode === 'number' &&
      Number.isInteger(payloadObj.versionCode) &&
      payloadObj.versionCode > 0
        ? payloadObj.versionCode
        : undefined;
    const notes = typeof payloadObj.notes === 'string' ? payloadObj.notes.trim() : undefined;

    const artifact = (payloadObj.apk ?? payloadObj.installer) as
      | { size?: unknown; sha256?: unknown; mirrors?: unknown }
      | undefined;
    const sizeBytes =
      typeof artifact?.size === 'number' && Number.isFinite(artifact.size) && artifact.size > 0
        ? artifact.size
        : undefined;
    const sha256 =
      typeof artifact?.sha256 === 'string' && /^[0-9a-f]{64}$/i.test(artifact.sha256)
        ? artifact.sha256.toLowerCase()
        : undefined;
    const mirrorUrl = Array.isArray(artifact?.mirrors)
      ? artifact.mirrors.map((m) => sanitizeMirrorUrl(m)).find((m): m is string => Boolean(m))
      : undefined;

    return {
      versionName,
      versionCode,
      sizeBytes,
      sha256,
      notes,
      mirrorUrl,
      liveLoaded: true,
    };
  } catch {
    return fallback;
  } finally {
    globalThis.clearTimeout(timer);
  }
}

/** 将字节数格式化为可读体积。 */
export function formatBytes(bytes?: number, fallbackText?: string): string {
  if (!bytes || bytes <= 0) return fallbackText ?? '--';
  const mb = bytes / (1024 * 1024);
  return `${mb.toFixed(2)} MB`;
}
