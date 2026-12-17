// SPDX-License-Identifier: GPL-3.0-only
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import http from 'node:http';
import https from 'node:https';
import { Transform } from 'node:stream';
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

export const CURRENT_VERSION_CODE = 10011;
export const CURRENT_VERSION_NAME = '1.0.11';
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

function validateMirrorUrl(raw: unknown, installerName: string): string {
  if (typeof raw !== 'string') throw new Error('更新镜像地址不在白名单中');
  const trimmed = raw.trim();
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new Error('更新镜像地址格式无效');
  }
  if (
    parsed.protocol !== 'https:' ||
    parsed.username ||
    parsed.password ||
    !ALLOWED_MIRROR_PREFIXES.some((prefix) => trimmed.startsWith(prefix)) ||
    !trimmed.endsWith('/' + installerName)
  ) {
    throw new Error('更新镜像地址不在白名单中');
  }
  return trimmed;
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

  const envelope = JSON.parse(rawJson) as SignedEnvelope;
  if (envelope.envelopeSchema !== 1) throw new Error('不支持的更新信封格式');
  if (typeof envelope.expiresAt !== 'number' || envelope.expiresAt <= nowMs) {
    throw new Error('更新清单已过期');
  }
  if (typeof envelope.payload !== 'string' || typeof envelope.signature !== 'string') {
    throw new Error('更新清单缺少签名字段');
  }

  const verifyInput = Buffer.from(`${envelope.payload}|${envelope.expiresAt}`, 'utf8');
  const sigBytes = Buffer.from(envelope.signature, 'base64');
  const valid = crypto.verify('RSA-SHA256', verifyInput, pubPem, sigBytes);
  if (!valid) throw new Error('更新清单 RSA 签名校验失败');

  const payload = JSON.parse(envelope.payload) as DesktopUpdateInfo;
  if (payload.schema !== 1 || payload.packageName !== ALLOWED_PACKAGE_NAME) {
    throw new Error('更新包标识不匹配');
  }
  if (!Number.isInteger(payload.versionCode) || payload.versionCode < minVersionCode) {
    throw new Error('更新版本号低于安全基线（防回滚拦截）');
  }
  if (typeof payload.versionName !== 'string' || !/^[0-9][0-9A-Za-z.+-]{0,63}$/.test(payload.versionName)) {
    throw new Error('版本号格式无效');
  }
  if (
    !payload.installer ||
    !INSTALLER_NAME_RE.test(payload.installer.name) ||
    payload.installer.name !== 'hongguotv-desktop-' + payload.versionName + '-win64.exe' ||
    !Number.isInteger(payload.installer.size) ||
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

// 请求超时、安全跳转或中途断流时统一流向消费者；限制跳转次数与白名单域名，禁止 HTTPS 降级。
function response(url: string, timeout: number, remainingRedirects = 5): Promise<http.IncomingMessage> {
  return new Promise((resolve, reject) => {
    const transport = url.startsWith('https:') ? https : http;
    const req = transport.get(url, {
      headers: { 'Cache-Control': 'no-cache', 'User-Agent': 'HongGuoDesktop-Updater/' + CURRENT_VERSION_NAME },
      timeout,
    }, res => {
      const status = res.statusCode ?? 0;
      if (status === 200) return resolve(res);
      const location = res.headers.location;
      if ([301, 302, 303, 307, 308].includes(status) && typeof location === 'string' && location.trim()) {
        res.destroy();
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
        response(target.toString(), timeout, remainingRedirects - 1).then(resolve, reject);
        return;
      }
      res.destroy();
      reject(new Error('更新服务器返回 HTTP ' + status));
    });
    req.on('timeout', () => req.destroy(new Error('更新连接超时')));
    req.on('error', reject);
  });
}

async function httpGetText(url: string) {
  const res = await response(url, 15000);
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
): Promise<DesktopUpdateInfo | null> {
  let raw = '';
  let lastErr: unknown = null;
  for (const url of DESKTOP_MANIFEST_URLS) {
    try {
      raw = await httpGetText(url);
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

function isRetryableDownloadError(err: unknown): boolean {
  if (err instanceof IntegrityError) return false;
  const e = err as NodeJS.ErrnoException;
  return /ECONNRESET|ETIMEDOUT|ECONNREFUSED|ENOTFOUND|EAI_AGAIN|ERR_TLS|PREMATURE_CLOSE|超时|不完整|aborted|中断|HTTP /.test(
    String(e?.code ?? '') + ' ' + String(e?.message ?? ''),
  );
}

/**
 * 流式下载安装包到指定目录，实时计算 SHA-256 并在校验一致后原子重命名。
 * 优先走 HTTPS 主线路（最多重试 1 次），传输异常时自动切至 IP 备用线路再试 1 次；校验不符立即拒绝。
 */
export async function downloadDesktopInstaller(
  update: DesktopUpdateInfo,
  destDir: string,
  onProgress: (percent: number) => void,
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
  const validatedMirrors = (update.installer.mirrors ?? [])
    .filter((m): m is string => typeof m === 'string')
    .filter((m) => {
      try {
        validateMirrorUrl(m, name);
        return true;
      } catch {
        return false;
      }
    });
  const plan: Array<{ url: string; timeoutMs: number }> = [
    ...validatedMirrors.map((mirrorUrl) => ({ url: mirrorUrl, timeoutMs: MIRROR_FAST_TIMEOUT_MS })),
    { url: DESKTOP_DOWNLOAD_BASES[0] + name, timeoutMs: PRIMARY_TIMEOUT_MS },
    { url: DESKTOP_DOWNLOAD_BASES[0] + name, timeoutMs: PRIMARY_TIMEOUT_MS },
    { url: DESKTOP_DOWNLOAD_BASES[1] + name, timeoutMs: PRIMARY_TIMEOUT_MS },
  ];
  for (let i = 0; i < plan.length; i++) {
    const candidate = plan[i];
    await fsp.rm(partPath, { force: true });
    try {
      const res = await response(candidate.url, candidate.timeoutMs);
      const length = res.headers['content-length'];
      if (length !== undefined && Number(length) !== size) {
        res.destroy();
        throw new IntegrityError('安装包大小与签名清单不匹配');
      }
      let received = 0;
      let last = -1;
      const hash = crypto.createHash('sha256');
      const meter = new Transform({
        transform(chunk: Buffer, _, done) {
          received += chunk.length;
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
