// SPDX-License-Identifier: GPL-3.0-only
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import http from 'node:http';
import https from 'node:https';
import { PassThrough, Readable, Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import path from 'node:path';

/**
 * 与 HongGuoTV TV / Mobile 共用同一把 RSA-2048 发布证书公钥（只读公钥）。
 */
export const DESKTOP_UPDATE_PUBLIC_KEY_PEM = `-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwtjMcQLV6Ih1LDtxN1t2
7jO1kUn46o5PG7ko5NQznTcS3Y21DjqNO9wNAiwiXxwHrCiI7kTxq/e+sEo05alv
bz9gCTCIaRWo6uqXpjZpQDrj4oT7ViBfYqC7P17zFSt/MIXieunRwCj+u3oWaqJJ
E7VHtQ3OjWKU7zhn3I00hBwIWDc54r3fTnmPbOFOZ+89RDybGbJIUimCOpYaMWvq
Xx2dD3cTMKepZAL/aisEPZmjGb16dcH0ZUbl0toB9BsPOs11GRV6FiPblDWPEX4r
Qpy5m9w8T7ROsXU7YiWvPnDEh52o+iLEDXOKyWKx6u6TZiv51oRBy58C33bcZzp/
BQIDAQAB
-----END PUBLIC KEY-----
`;

export const CURRENT_VERSION_CODE = 10017;
export const CURRENT_VERSION_NAME = '1.0.17';
export const DESKTOP_MANIFEST_URLS = [
  'https://scientificexploration.art/hongguotv/desktop/manifest.json',
  'http://124.220.54.64/hongguotv/desktop/manifest.json',
] as const;
export const DESKTOP_DOWNLOAD_BASES = [
  'https://scientificexploration.art/hongguotv/desktop/',
  'http://124.220.54.64/hongguotv/desktop/',
] as const;
export const DESKTOP_MANIFEST_URL = DESKTOP_MANIFEST_URLS[0];
export const DESKTOP_DOWNLOAD_BASE = DESKTOP_DOWNLOAD_BASES[0];
const MAX_INSTALLER_BYTES = 350 * 1024 * 1024;
const ALLOWED_PACKAGE_NAME = 'com.hongguotv.desktop';
const INSTALLER_NAME_RE = /^hongguotv-desktop-[0-9][0-9A-Za-z.+-]{0,80}-win64\.exe$/;
const MIRROR_FAST_TIMEOUT_MS = 8000;
const PRIMARY_TIMEOUT_MS = 30000;
const MIN_MIRROR_BYTES_PER_SEC = 64 * 1024;
const NON_RETRYABLE_FS_CODES = new Set(['ENOSPC', 'EACCES', 'EPERM', 'EROFS']);
const ALLOWED_MIRROR_PREFIXES = [
  'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/',
  'https://scientificexploration.art/hongguotv/desktop/',
] as const;
const ALLOWED_REDIRECT_HOSTS = new Set([
  'github.com',
  'objects.githubusercontent.com',
  'release-assets.githubusercontent.com',
  'github-releases.githubusercontent.com',
  'scientificexploration.art',
  'www.scientificexploration.art',
  '124.220.54.64',
]);

export interface DesktopUpdateInfo {
  schema: number;
  packageName: string;
  versionCode: number;
  versionName: string;
  tag: string;
  notes: string;
  installer: {
    name: string;
    size: number;
    sha256: string;
    mirrors?: string[];
  };
}

export interface ElectronNetRequestLike {
  setHeader(name: string, value: string): void;
  on(event: string, listener: (...args: any[]) => void): any;
  end(): void;
  abort(): void;
}

export interface ElectronNetLike {
  request(opts: { url: string; method?: string; redirect?: 'manual' | 'follow' | 'error' }): ElectronNetRequestLike;
}

export interface CheckUpdateOptions {
  electronNet?: ElectronNetLike | null;
  manifestUrls?: readonly string[];
  timeoutMs?: number;
}

export interface DownloadOptions {
  electronNet?: ElectronNetLike | null;
  mirrorTimeoutMs?: number;
  primaryTimeoutMs?: number;
  minMirrorBytesPerSec?: number;
}

export function validateMirrorUrl(raw: unknown, installerName: string): string {
  if (typeof raw !== 'string') throw new Error('更新镜像地址不在白名单中');
  const trimmed = raw.trim();
  if (!trimmed || trimmed.includes('\\') || trimmed.includes('..') || /[\r\n\t\0]/.test(trimmed)) {
    throw new Error('更新镜像地址不在白名单中');
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new Error('更新镜像地址格式无效');
  }
  const normalized = parsed.href;
  let decodedPathname: string;
  try {
    decodedPathname = decodeURIComponent(parsed.pathname);
  } catch {
    throw new Error('更新镜像地址格式无效');
  }
  if (
    parsed.protocol !== 'https:' ||
    parsed.username ||
    parsed.password ||
    parsed.search !== '' ||
    parsed.hash !== '' ||
    parsed.pathname.includes('..') ||
    parsed.pathname.includes('\\') ||
    decodedPathname.includes('..') ||
    decodedPathname.includes('\\') ||
    !normalized.toLowerCase().endsWith('.exe') ||
    !ALLOWED_MIRROR_PREFIXES.some((prefix) => normalized.startsWith(prefix)) ||
    !parsed.pathname.endsWith('/' + installerName)
  ) {
    throw new Error('更新镜像地址不在白名单中');
  }
  return normalized;
}

interface SignedEnvelope {
  envelopeSchema: number;
  expiresAt: number;
  payload: string;
  signature: string;
}

/**
 * 校验证书 RSA-SHA256 签名、有效期与单调递增防回滚版本号，解析可信更新清单。
 */
export function parseAndVerifyDesktopManifest(
  rawJson: string,
  options?: {
    publicKeyPem?: string;
    nowMs?: number;
    minVersionCode?: number;
  },
): DesktopUpdateInfo {
  const pubPem = options?.publicKeyPem ?? DESKTOP_UPDATE_PUBLIC_KEY_PEM;
  const nowMs = options?.nowMs ?? Date.now();
  const minVersionCode = options?.minVersionCode ?? CURRENT_VERSION_CODE;

  const envelope = JSON.parse(rawJson) as SignedEnvelope | null;
  if (!envelope || typeof envelope !== 'object' || Array.isArray(envelope) || envelope.envelopeSchema !== 1) {
    throw new Error('不支持的更新信封格式');
  }
  if (
    typeof envelope.expiresAt !== 'number' ||
    !Number.isFinite(envelope.expiresAt) ||
    !Number.isSafeInteger(envelope.expiresAt) ||
    envelope.expiresAt <= nowMs
  ) {
    throw new Error('更新清单已过期');
  }
  if (typeof envelope.payload !== 'string' || typeof envelope.signature !== 'string') {
    throw new Error('更新清单缺少签名字段');
  }

  const verifyInput = Buffer.from(`${envelope.payload}|${envelope.expiresAt}`, 'utf8');
  const sigBytes = Buffer.from(envelope.signature, 'base64');
  const valid = crypto.verify('RSA-SHA256', verifyInput, pubPem, sigBytes);
  if (!valid) throw new Error('更新清单 RSA 签名校验失败');

  const payload = JSON.parse(envelope.payload) as DesktopUpdateInfo | null;
  if (
    !payload ||
    typeof payload !== 'object' ||
    Array.isArray(payload) ||
    payload.schema !== 1 ||
    payload.packageName !== ALLOWED_PACKAGE_NAME
  ) {
    throw new Error('更新包标识不匹配');
  }
  if (
    typeof payload.versionCode !== 'number' ||
    !Number.isFinite(payload.versionCode) ||
    !Number.isSafeInteger(payload.versionCode) ||
    payload.versionCode < minVersionCode
  ) {
    throw new Error('更新版本号低于安全基线（防回滚拦截）');
  }
  if (typeof payload.versionName !== 'string' || !/^[0-9][0-9A-Za-z.+-]{0,63}$/.test(payload.versionName)) {
    throw new Error('版本号格式无效');
  }
  if (
    !payload.installer ||
    typeof payload.installer !== 'object' ||
    Array.isArray(payload.installer) ||
    typeof payload.installer.name !== 'string' ||
    typeof payload.installer.sha256 !== 'string' ||
    !INSTALLER_NAME_RE.test(payload.installer.name) ||
    payload.installer.name !== 'hongguotv-desktop-' + payload.versionName + '-win64.exe' ||
    typeof payload.installer.size !== 'number' ||
    !Number.isFinite(payload.installer.size) ||
    !Number.isSafeInteger(payload.installer.size) ||
    payload.installer.size <= 0 ||
    payload.installer.size > MAX_INSTALLER_BYTES ||
    !/^[0-9a-f]{64}$/i.test(payload.installer.sha256)
  ) {
    throw new Error('安装包校验元数据无效');
  }
  payload.installer.sha256 = payload.installer.sha256.toLowerCase();
  if (payload.installer.mirrors !== undefined) {
    if (!Array.isArray(payload.installer.mirrors) || payload.installer.mirrors.length > 4) {
      throw new Error('更新镜像列表格式无效');
    }
    payload.installer.mirrors = payload.installer.mirrors.map((m) => validateMirrorUrl(m, payload.installer.name));
  }
  return payload;
}

interface HttpStreamResponse extends Readable {
  statusCode?: number;
  headers: Record<string, string | string[] | undefined>;
  complete: boolean;
}

function normalizeHeaders(raw: Record<string, string | string[] | undefined> | undefined): Record<string, string | string[] | undefined> {
  const out: Record<string, string | string[] | undefined> = {};
  if (!raw) return out;
  for (const [k, v] of Object.entries(raw)) {
    out[k.toLowerCase()] = v;
  }
  return out;
}

function firstHeader(value: string | string[] | undefined): string | undefined {
  return Array.isArray(value) ? value[0] : value;
}

function resolveElectronNet(injected?: ElectronNetLike | null): ElectronNetLike | null {
  if (injected !== undefined) return injected;
  if (!process.versions.electron) return null;
  try {
    // 仅在 Electron 主进程中启用 Chromium net 网络栈，自动继承 Windows 系统代理加速 GitHub Releases 下载。
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const electronNet = require('electron')?.net as ElectronNetLike | undefined;
    return electronNet && typeof electronNet.request === 'function' ? electronNet : null;
  } catch {
    return null;
  }
}

function electronNetRequest(
  url: string,
  connectTimeoutMs: number,
  readTimeoutMs: number,
  injectedNet?: ElectronNetLike | null,
): Promise<HttpStreamResponse> | null {
  const electronNet = resolveElectronNet(injectedNet);
  if (!electronNet) return null;

  return new Promise((resolve, reject) => {
    const req = electronNet.request({ url, method: 'GET', redirect: 'manual' });
    req.setHeader('Cache-Control', 'no-cache');
    req.setHeader('Accept-Encoding', 'identity');
    req.setHeader('User-Agent', 'HongGuoDesktop-Updater/' + CURRENT_VERSION_NAME);
    let settled = false;
    let timer: ReturnType<typeof setTimeout> | null = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { req.abort(); } catch { /* ignore */ }
        reject(new Error('更新连接超时'));
      }
    }, Math.max(1, connectTimeoutMs));
    const clearTimer = () => {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
    };
    req.on('redirect', (statusCode: number, _method: string, redirectUrl: string) => {
      clearTimer();
      if (settled) return;
      settled = true;
      try { req.abort(); } catch { /* ignore */ }
      const pt = new PassThrough() as PassThrough & HttpStreamResponse;
      pt.statusCode = statusCode;
      pt.headers = { location: redirectUrl };
      pt.complete = true;
      pt.end();
      resolve(pt);
    });
    req.on('response', (res: any) => {
      clearTimer();
      if (settled) return;
      settled = true;
      const pt = new PassThrough({ highWaterMark: 256 * 1024 }) as PassThrough & HttpStreamResponse;
      pt.statusCode = res.statusCode;
      pt.headers = normalizeHeaders(res.headers);
      pt.complete = false;
      let finished = false;
      let paused = false;
      let pendingError: Error | null = null;
      let idleTimer: ReturnType<typeof setTimeout> | null = null;

      const clearIdle = () => {
        if (idleTimer) {
          clearTimeout(idleTimer);
          idleTimer = null;
        }
      };

      // 避免 resolve(pt) 与 pipeline() 挂载之间或非 200 destroy() 时抛出未捕获的 'error' 事件崩溃主进程。
      const failStream = (err: Error) => {
        clearIdle();
        if (finished) return;
        finished = true;
        try { req.abort(); } catch { /* ignore */ }
        if (pt.destroyed) return;
        if (pt.listenerCount('error') > 0) {
          pt.destroy(err);
        } else {
          pendingError = err;
        }
      };

      pt.on('newListener', (event: string) => {
        if (event === 'error' && pendingError) {
          const err = pendingError;
          pendingError = null;
          queueMicrotask(() => {
            if (!pt.destroyed) pt.destroy(err);
          });
        }
      });

      const armIdle = () => {
        clearIdle();
        if (finished || pt.destroyed) return;
        idleTimer = setTimeout(() => {
          failStream(new Error('更新下载读取超时'));
        }, Math.max(1, readTimeoutMs));
      };
      armIdle();

      pt.on('close', () => {
        clearIdle();
        pendingError = null;
        if (!finished) {
          finished = true;
          try { req.abort(); } catch { /* ignore */ }
        }
      });

      // Electron 35 IncomingMessage 契约要求在注册 'data' 之前先注册 'end'/'aborted'/'error'。
      res.on('end', () => {
        clearIdle();
        if (finished) return;
        finished = true;
        pt.complete = true;
        if (!pt.destroyed && !pt.writableEnded) pt.end();
      });
      res.on('aborted', () => {
        failStream(new Error('更新连接中断'));
      });
      res.on('error', (err: Error) => {
        failStream(err instanceof Error ? err : new Error(String(err)));
      });
      res.on('data', (chunk: Buffer) => {
        if (finished || pt.destroyed || pt.writableEnded) return;
        armIdle();
        if (!pt.write(chunk) && !paused && typeof res.pause === 'function' && typeof res.resume === 'function') {
          paused = true;
          res.pause();
          pt.once('drain', () => {
            paused = false;
            if (!finished && !pt.destroyed) res.resume();
          });
        }
      });
      resolve(pt);
    });
    req.on('error', (err: Error) => {
      clearTimer();
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
    req.end();
  });
}

// 请求超时、安全跳转或中途断流时统一流向消费者；限制跳转次数与白名单域名，共享连接/跳转截止时间，禁止 HTTPS 降级。
function response(
  url: string,
  readTimeoutMs: number,
  remainingRedirects = 5,
  connectDeadlineMs = Date.now() + readTimeoutMs,
  electronNet?: ElectronNetLike | null,
): Promise<HttpStreamResponse> {
  const remainingConnectMs = connectDeadlineMs - Date.now();
  if (remainingConnectMs <= 0) {
    return Promise.reject(new Error('更新连接超时'));
  }

  const safeDestroy = (res: HttpStreamResponse) => {
    if (res.listenerCount('error') === 0) res.on('error', () => {});
    res.destroy();
  };

  const handleRes = (res: HttpStreamResponse, resolve: (r: HttpStreamResponse) => void, reject: (e: unknown) => void) => {
    const status = res.statusCode ?? 0;
    if (status === 200) return resolve(res);
    const location = firstHeader(res.headers.location);
    if ([301, 302, 303, 307, 308].includes(status) && typeof location === 'string' && location.trim()) {
      safeDestroy(res);
      if (remainingRedirects <= 0) {
        return reject(new Error('更新跳转次数过多'));
      }
      let target: URL;
      try {
        target = new URL(location.trim(), url);
      } catch {
        return reject(new Error('更新跳转地址无效'));
      }
      if (url.startsWith('https:') && target.protocol !== 'https:') {
        return reject(new IntegrityError('拒绝非 HTTPS 安全降级跳转'));
      }
      if ((target.protocol !== 'https:' && target.protocol !== 'http:') || target.username || target.password) {
        return reject(new IntegrityError('更新跳转协议受限'));
      }
      if (!ALLOWED_REDIRECT_HOSTS.has(target.hostname.toLowerCase())) {
        return reject(new IntegrityError('更新跳转域名不在白名单内: ' + target.hostname));
      }
      response(target.toString(), readTimeoutMs, remainingRedirects - 1, connectDeadlineMs, electronNet).then(resolve, reject);
      return;
    }
    safeDestroy(res);
    reject(new Error('更新服务器返回 HTTP ' + status));
  };

  const electronPromise = electronNetRequest(url, remainingConnectMs, readTimeoutMs, electronNet);
  if (electronPromise) {
    return new Promise((resolve, reject) => {
      electronPromise.then((res) => handleRes(res, resolve, reject), reject);
    });
  }

  return new Promise((resolve, reject) => {
    const transport = url.startsWith('https:') ? https : http;
    let settled = false;
    let connectTimer: ReturnType<typeof setTimeout> | null = setTimeout(() => {
      if (!settled) {
        settled = true;
        req.destroy(new Error('更新连接超时'));
        reject(new Error('更新连接超时'));
      }
    }, Math.max(1, remainingConnectMs));
    const clearConnectTimer = () => {
      if (connectTimer) {
        clearTimeout(connectTimer);
        connectTimer = null;
      }
    };
    const req = transport.get(url, {
      headers: {
        'Cache-Control': 'no-cache',
        'Accept-Encoding': 'identity',
        'User-Agent': 'HongGuoDesktop-Updater/' + CURRENT_VERSION_NAME,
      },
      timeout: Math.max(1, readTimeoutMs),
    }, (res) => {
      clearConnectTimer();
      if (settled) {
        res.on('error', () => {});
        res.destroy();
        return;
      }
      settled = true;
      handleRes(res as unknown as HttpStreamResponse, resolve, reject);
    });
    req.on('timeout', () => req.destroy(new Error('更新连接超时')));
    req.on('error', (err) => {
      clearConnectTimer();
      if (!settled) {
        settled = true;
        reject(err);
      }
    });
  });
}

async function httpGetText(url: string, options?: CheckUpdateOptions) {
  const timeoutMs = options?.timeoutMs ?? 15000;
  const res = await response(url, timeoutMs, 5, Date.now() + timeoutMs, options?.electronNet);
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of res) {
    size += chunk.length;
    if (size > 131072) throw new Error('更新清单体积超出限制');
    chunks.push(chunk);
  }
  if (!res.complete) throw new Error('更新清单传输中断');
  return Buffer.concat(chunks).toString('utf8');
}

export async function checkDesktopUpdate(
  highWaterVersion: number = CURRENT_VERSION_CODE,
  options?: CheckUpdateOptions,
): Promise<DesktopUpdateInfo | null> {
  let raw = '';
  let lastErr: unknown = null;
  const urls = options?.manifestUrls ?? DESKTOP_MANIFEST_URLS;
  for (const url of urls) {
    try {
      raw = await httpGetText(url, options);
      lastErr = null;
      break;
    } catch (err) {
      lastErr = err;
    }
  }
  if (lastErr) throw lastErr;
  // 签名、有效期、防回滚与元数据校验严格 Fail-Closed，不在校验失败时降级重试。
  const parsed = parseAndVerifyDesktopManifest(raw, { minVersionCode: highWaterVersion });
  return parsed.versionCode > CURRENT_VERSION_CODE ? parsed : null;
}

class IntegrityError extends Error {}

export function isRetryableDownloadError(err: unknown): boolean {
  if (err instanceof IntegrityError) return false;
  const e = err as (NodeJS.ErrnoException & { cause?: NodeJS.ErrnoException }) | null | undefined;
  const code = String(e?.code ?? e?.cause?.code ?? '').toUpperCase();
  if (code && NON_RETRYABLE_FS_CODES.has(code)) return false;
  const detail = `${code} ${String(e?.message ?? '')} ${String(e?.cause?.message ?? '')}`;
  if (/\b(?:ENOSPC|EACCES|EPERM|EROFS)\b/i.test(detail)) return false;
  if (/\bnet::ERR_[A-Z0-9_]+\b/i.test(detail)) return true;
  return true;
}

/**
 * 流式下载安装包到指定目录，实时计算 SHA-256 并在校验一致后原子重命名。
 * 优先走白名单高速镜像（8s 快速超时与低速兜底），异常时依次回退自有 HTTPS 主线路与 IP 备用线路；校验不符立即拒绝。
 */
export async function downloadDesktopInstaller(
  update: DesktopUpdateInfo,
  destDir: string,
  onProgress: (percent: number) => void,
  options?: DownloadOptions,
): Promise<string> {
  await fsp.mkdir(destDir, { recursive: true });
  const finalPath = path.join(destDir, update.installer.name);
  if (fs.existsSync(finalPath)) {
    const stat = await fsp.stat(finalPath);
    if (stat.size === update.installer.size) {
      const existingSha = await fileSha256(finalPath);
      if (existingSha === update.installer.sha256) {
        onProgress(100);
        return finalPath;
      }
    }
  }

  const partPath = `${finalPath}.part`;
  const { size, sha256, name } = update.installer;
  const mirrorTimeoutMs = options?.mirrorTimeoutMs ?? MIRROR_FAST_TIMEOUT_MS;
  const primaryTimeoutMs = options?.primaryTimeoutMs ?? PRIMARY_TIMEOUT_MS;
  const minMirrorBytesPerSec = options?.minMirrorBytesPerSec ?? MIN_MIRROR_BYTES_PER_SEC;
  const primaryHttpsUrl = DESKTOP_DOWNLOAD_BASES[0] + name;
  const backupIpUrl = DESKTOP_DOWNLOAD_BASES[1] + name;

  const validatedMirrors: string[] = [];
  const seenUrls = new Set<string>();
  for (const rawMirror of update.installer.mirrors ?? []) {
    try {
      const normalized = validateMirrorUrl(rawMirror, name);
      if (normalized === primaryHttpsUrl || seenUrls.has(normalized)) continue;
      seenUrls.add(normalized);
      validatedMirrors.push(normalized);
    } catch {
      // 忽略非法镜像，回退至内置可信主备线路。
    }
  }
  const plan: Array<{ url: string; timeoutMs: number; isMirror: boolean }> = [
    ...validatedMirrors.map((mirrorUrl) => ({ url: mirrorUrl, timeoutMs: mirrorTimeoutMs, isMirror: true })),
    { url: primaryHttpsUrl, timeoutMs: primaryTimeoutMs, isMirror: false },
    { url: backupIpUrl, timeoutMs: primaryTimeoutMs, isMirror: false },
  ];
  for (let i = 0; i < plan.length; i++) {
    const candidate = plan[i];
    await fsp.rm(partPath, { force: true });
    let trickleTimer: ReturnType<typeof setInterval> | null = null;
    try {
      const res = await response(
        candidate.url,
        candidate.timeoutMs,
        5,
        Date.now() + candidate.timeoutMs,
        options?.electronNet,
      );
      const encoding = firstHeader(res.headers['content-encoding'])?.trim().toLowerCase();
      const isEncoded = Boolean(encoding && encoding !== 'identity');
      const length = firstHeader(res.headers['content-length']);
      if (length !== undefined && !isEncoded) {
        const parsedLen = Number(length);
        if (!Number.isSafeInteger(parsedLen) || parsedLen !== size) {
          if (res.listenerCount('error') === 0) res.on('error', () => {});
          res.destroy();
          throw new IntegrityError('安装包大小与签名清单不匹配');
        }
      }
      let received = 0;
      let windowBytes = 0;
      let windowStartMs = Date.now();
      let last = -1;
      if (candidate.isMirror && minMirrorBytesPerSec > 0) {
        const checkIntervalMs = Math.max(20, Math.min(1000, Math.floor(candidate.timeoutMs / 4) || 20));
        trickleTimer = setInterval(() => {
          if (received >= size || res.destroyed) return;
          const elapsedMs = Date.now() - windowStartMs;
          if (elapsedMs >= candidate.timeoutMs) {
            const bytesPerSec = (windowBytes * 1000) / elapsedMs;
            if (bytesPerSec < minMirrorBytesPerSec) {
              if (trickleTimer) {
                clearInterval(trickleTimer);
                trickleTimer = null;
              }
              res.destroy(new Error('镜像下载速率过低，切换备用线路'));
            } else {
              windowStartMs = Date.now();
              windowBytes = 0;
            }
          }
        }, checkIntervalMs);
      }
      const hash = crypto.createHash('sha256');
      const meter = new Transform({
        transform(chunk: Buffer, _, done) {
          received += chunk.length;
          windowBytes += chunk.length;
          if (received > size) return done(new IntegrityError('下载字节超出清单声明大小'));
          hash.update(chunk);
          const percent = Math.floor(received * 100 / size);
          if (percent !== last) onProgress(last = percent);
          done(null, chunk);
        },
      });
      await pipeline(res, meter, fs.createWriteStream(partPath, { flags: 'wx' }));
      if (!res.complete || received !== size) throw new Error('安装包下载不完整');
      if (hash.digest('hex') !== sha256 || await fileSha256(partPath) !== sha256) {
        throw new IntegrityError('安装包 SHA-256 校验未通过，已拒绝安装');
      }
      await fsp.rename(partPath, finalPath);
      return finalPath;
    } catch (err) {
      await fsp.rm(partPath, { force: true });
      if (i >= plan.length - 1 || !isRetryableDownloadError(err)) throw err;
      onProgress(0);
    } finally {
      if (trickleTimer) clearInterval(trickleTimer);
    }
  }
  throw new Error('下载安装包失败');
}

async function fileSha256(filePath: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash('sha256');
    const stream = fs.createReadStream(filePath);
    stream.on('data', (d) => hash.update(d));
    stream.on('end', () => resolve(hash.digest('hex').toLowerCase()));
    stream.on('error', reject);
  });
}
