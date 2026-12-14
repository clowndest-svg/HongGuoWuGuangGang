// SPDX-License-Identifier: GPL-3.0-only
import { LiveManifestSummary, PlatformArtifactConfig, PortalCatalogData } from '../types/portal';

const OFFICIAL_HOSTS = new Set([
  '124.220.54.64',
  'scientificexploration.art',
  'www.scientificexploration.art',
]);

const ALLOWED_MIRROR_PREFIX = 'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/';

/** 仅允许受信任的高速镜像直链（当前为本仓库 GitHub Releases）。 */
export function sanitizeMirrorUrl(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined;
  const trimmed = raw.trim();
  if (!trimmed || /[\s\u0000-\u001F]/.test(trimmed)) return undefined;
  try {
    const parsed = new URL(trimmed);
    if (
      parsed.protocol === 'https:' &&
      !parsed.username &&
      !parsed.password &&
      trimmed.startsWith(ALLOWED_MIRROR_PREFIX)
    ) {
      return parsed.href;
    }
  } catch {
    return undefined;
  }
  return undefined;
}

/** 仅允许同源相对路径（./ 或 /）或官方服务器/域名地址，阻止恶意协议与跨域跳转。 */
export function sanitizePortalUrl(raw: unknown, fallback = '#'): string {
  if (typeof raw !== 'string') return fallback;
  const trimmed = raw.trim();
  if (!trimmed || /[\s\u0000-\u001F]/.test(trimmed)) return fallback;
  if (
    ((trimmed.startsWith('/') && !trimmed.startsWith('//')) ||
      (trimmed.startsWith('./') && !trimmed.startsWith('.//'))) &&
    !trimmed.includes(':')
  ) {
    return trimmed;
  }
  try {
    const parsed = new URL(trimmed, window.location.origin);
    const sameOrigin = parsed.origin === window.location.origin;
    const officialHost = OFFICIAL_HOSTS.has(parsed.hostname.toLowerCase());
    if ((parsed.protocol === 'https:' || parsed.protocol === 'http:') && (sameOrigin || officialHost)) {
      return parsed.href;
    }
  } catch {
    return fallback;
  }
  return fallback;
}

/** 拉取静态门户配置 apps.json 并做运行时结构与链接安全校验。 */
export async function fetchPortalCatalog(): Promise<PortalCatalogData> {
  const resp = await fetch('./data/apps.json', { cache: 'no-store' });
  if (!resp.ok) {
    throw new Error(`加载软件目录失败（HTTP ${resp.status}）`);
  }
  const raw = (await resp.json()) as Partial<PortalCatalogData> | null;
  if (!raw || typeof raw !== 'object' || !raw.site || !Array.isArray(raw.apps)) {
    throw new Error('软件清单数据结构无效');
  }
  const safeApps = raw.apps
    .filter((app) => app && typeof app.id === 'string' && typeof app.name === 'string' && Array.isArray(app.platforms))
    .map((app) => ({
      ...app,
      icon: sanitizePortalUrl(app.icon, './assets/apps/hongguo-icon.png'),
      platforms: app.platforms.map((plat) => ({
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
 * 保证页面展示的版本号、体积与 SHA-256 永远与服务器端最新包一致。
 */
export async function fetchPlatformLiveManifest(
  platform: PlatformArtifactConfig,
): Promise<LiveManifestSummary> {
  const fallback: LiveManifestSummary = {
    versionName: platform.fallbackVersion,
    liveLoaded: false,
  };
  const safeUrl = platform.manifestUrl ? sanitizePortalUrl(platform.manifestUrl, '') : '';
  if (!safeUrl) return fallback;

  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 8000);
  try {
    const resp = await fetch(safeUrl, {
      cache: 'no-store',
      signal: controller.signal,
    });
    if (!resp.ok) return fallback;

    const raw = (await resp.json()) as {
      envelopeSchema?: number;
      payload?: string;
      versionName?: string;
    };

    const payloadObj =
      typeof raw.payload === 'string'
        ? (JSON.parse(raw.payload) as Record<string, unknown>)
        : (raw as unknown as Record<string, unknown>);

    const versionName =
      typeof payloadObj.versionName === 'string' && payloadObj.versionName.trim()
        ? payloadObj.versionName.trim()
        : platform.fallbackVersion;
    const versionCode =
      typeof payloadObj.versionCode === 'number' ? payloadObj.versionCode : undefined;
    const notes = typeof payloadObj.notes === 'string' ? payloadObj.notes.trim() : undefined;

    const artifact = (payloadObj.apk ?? payloadObj.installer) as
      | { size?: unknown; sha256?: unknown; mirrors?: unknown }
      | undefined;
    const sizeBytes = typeof artifact?.size === 'number' ? artifact.size : undefined;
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
    window.clearTimeout(timer);
  }
}

/** 将字节数格式化为可读体积。 */
export function formatBytes(bytes?: number, fallbackText?: string): string {
  if (!bytes || bytes <= 0) return fallbackText ?? '--';
  const mb = bytes / (1024 * 1024);
  return `${mb.toFixed(2)} MB`;
}
