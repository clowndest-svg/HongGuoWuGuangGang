// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import os from 'node:os';
import http from 'node:http';
import https from 'node:https';
import { EventEmitter } from 'node:events';
import { Readable } from 'node:stream';
import {
  CURRENT_VERSION_CODE,
  CURRENT_VERSION_NAME,
  parseAndVerifyDesktopManifest,
  downloadDesktopInstaller,
  validateMirrorUrl,
  isRetryableDownloadError,
} from '../electron/updater.ts';

const { publicKey, privateKey } = crypto.generateKeyPairSync('rsa', {
  modulusLength: 2048,
  publicKeyEncoding: { type: 'spki', format: 'pem' },
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
});

function buildSignedManifest(overrides = {}) {
  const payloadObj = {
    schema: 1,
    packageName: 'com.hongguotv.desktop',
    versionCode: CURRENT_VERSION_CODE + 1,
    versionName: '1.0.1',
    tag: 'desktop-v1.0.1',
    notes: '桌面端单元测试更新',
    installer: {
      name: 'hongguotv-desktop-1.0.1-win64.exe',
      size: 64 * 1024 * 1024,
      sha256: 'a'.repeat(64),
    },
    ...overrides.payload,
  };
  const payload = JSON.stringify(payloadObj);
  const expiresAt = overrides.expiresAt ?? Date.now() + 86400_000;
  const sig = crypto.sign('RSA-SHA256', Buffer.from(`${payload}|${expiresAt}`, 'utf8'), privateKey).toString('base64');
  return JSON.stringify({
    envelopeSchema: 1,
    expiresAt,
    payload,
    signature: overrides.signature ?? sig,
  });
}

test('更新器源码存在且正常 RSA-2048 签名清单校验通过', () => {
  assert.ok(fs.existsSync(new URL('../electron/updater.ts', import.meta.url)), '需要更新器源码');
  const validRaw = buildSignedManifest();
  const parsed = parseAndVerifyDesktopManifest(validRaw, {
    publicKeyPem: publicKey,
    minVersionCode: CURRENT_VERSION_CODE,
  });
  assert.equal(parsed.versionCode, CURRENT_VERSION_CODE + 1);
  assert.equal(parsed.versionName, '1.0.1');
});

test('篡改 RSA 签名清单被拒绝', () => {
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(buildSignedManifest({ signature: Buffer.from('tampered').toString('base64') }), {
        publicKeyPem: publicKey,
      }),
    /签名校验失败/,
  );
});

test('过期更新清单被拒绝', () => {
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(buildSignedManifest({ expiresAt: Date.now() - 1000 }), {
        publicKeyPem: publicKey,
      }),
    /已过期/,
  );
});

test('低于安全基线的版本号触发防回滚拦截', () => {
  const validRaw = buildSignedManifest();
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(validRaw, {
        publicKeyPem: publicKey,
        minVersionCode: CURRENT_VERSION_CODE + 5,
      }),
    /防回滚拦截/,
  );
});

test('非法安装包文件名、空信封与非安全整数数值字段被拒绝', () => {
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(
        buildSignedManifest({
          payload: {
            installer: {
              name: '../evil.exe',
              size: 1024,
              sha256: 'b'.repeat(64),
            },
          },
        }),
        { publicKeyPem: publicKey },
      ),
    /元数据无效/,
  );
  assert.throws(
    () => parseAndVerifyDesktopManifest('null', { publicKeyPem: publicKey }),
    /信封格式/,
  );
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(
        buildSignedManifest({ expiresAt: Number.MAX_SAFE_INTEGER + 10 }),
        { publicKeyPem: publicKey },
      ),
    /已过期/,
  );
  assert.throws(
    () =>
      parseAndVerifyDesktopManifest(
        buildSignedManifest({ payload: { versionCode: Number.MAX_SAFE_INTEGER + 10 } }),
        { publicKeyPem: publicKey },
      ),
    /防回滚拦截/,
  );
});

test('validateMirrorUrl 严格校验归一化 URL 并拦截路径穿越、反斜杠、查询串、锚点、凭证、旧裸域与非 exe 后缀', () => {
  const name = 'hongguotv-desktop-1.0.16-win64.exe';
  const valid = `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/${name}`;
  const validWww = `https://www.scientificexploration.art/hongguotv/desktop/${name}`;
  assert.equal(validateMirrorUrl(valid, name), valid);
  assert.equal(validateMirrorUrl(validWww, name), validWww);

  const badUrls = [
    `https://scientificexploration.art/hongguotv/desktop/${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/../../../../evil/repo/releases/download/v1/${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/%2e%2e/%2e%2e/evil/${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1\\..\\${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/%5c${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/x?a=/${name}`,
    `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/x#/${name}`,
    `https://user:pass@github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/${name}`,
    `http://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/${name}`,
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/v1/hongguotv-desktop-1.0.16-win64.msi',
  ];
  for (const url of badUrls) {
    assert.throws(() => validateMirrorUrl(url, name), /白名单|格式无效/, `应拒绝非法镜像地址: ${url}`);
  }
});

test('发布版本与锁文件一致', () => {
  const pkg = JSON.parse(fs.readFileSync(new URL('../package.json', import.meta.url)));
  const lock = JSON.parse(fs.readFileSync(new URL('../package-lock.json', import.meta.url)));
  assert.equal(CURRENT_VERSION_CODE, 10019);
  assert.equal(CURRENT_VERSION_NAME, '1.0.19');
  for (const version of [pkg.version, lock.version, lock.packages[''].version]) assert.equal(version, CURRENT_VERSION_NAME);
});

test('HTTPS 失败自动切换 IP 备用线路（无重复主线路请求）、损坏缓存重下且哈希不符立刻拒绝并清理', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-update-'));
  const name = 'hongguotv-desktop-1.0.9-win64.exe';
  const target = path.join(dir, name);
  const data = Buffer.from('fixture');
  const update = { installer: { name, size: data.length, sha256: crypto.createHash('sha256').update(data).digest('hex') } };
  t.after(() => {
    for (const file of [target, target + '.part']) fs.rmSync(file, { force: true });
    fs.rmdirSync(dir);
  });
  let httpsCalls = 0;
  let httpCalls = 0;
  let badHashMode = false;
  t.mock.method(https, 'get', (_url, _opts, receive) => {
    const attempt = ++httpsCalls;
    const res = Readable.from((async function* () {
      if (attempt <= 1) {
        yield data.subarray(0, 1);
        throw Object.assign(new Error('aborted'), { code: 'ECONNRESET' });
      }
      yield badHashMode ? Buffer.alloc(data.length) : data;
    })());
    Object.assign(res, { statusCode: 200, headers: {}, complete: true });
    queueMicrotask(() => receive(res));
    return new EventEmitter();
  });
  t.mock.method(http, 'get', (_url, _opts, receive) => {
    httpCalls++;
    const res = Readable.from((async function* () {
      yield badHashMode ? Buffer.alloc(data.length) : data;
    })());
    Object.assign(res, { statusCode: 200, headers: {}, complete: true });
    queueMicrotask(() => receive(res));
    return new EventEmitter();
  });
  const download = () => downloadDesktopInstaller(update, dir, () => {}, { electronNet: null });
  // 主线路失败一次后立刻切到 IP HTTP 备用下载成功并缓存命中（不再重复请求主线路）
  assert.equal(await download(), target);
  assert.equal(httpsCalls, 1);
  assert.equal(httpCalls, 1);
  assert.equal(await download(), target);
  assert.equal(httpsCalls, 1);
  assert.equal(httpCalls, 1);
  // 损坏本地缓存后重新从 HTTPS 主线路恢复
  fs.writeFileSync(target, Buffer.alloc(data.length));
  await download();
  assert.deepEqual(fs.readFileSync(target), data);
  assert.equal(httpsCalls, 2);
  // 哈希不符立刻拒绝且不尝试备用线路、清理 .part 文件
  fs.unlinkSync(target);
  badHashMode = true;
  await assert.rejects(download(), /SHA-256/);
  assert.equal(httpsCalls, 3);
  assert.equal(httpCalls, 1);
  assert.deepEqual(fs.readdirSync(dir), []);
});

test('优先走 GitHub Releases 302 白名单镜像、镜像超时失败回退自有服务器，非白名单地址与跳转被严格拒绝', async t => {
  const name = 'hongguotv-desktop-1.0.9-win64.exe';
  const goodMirror = `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.9/${name}`;
  const data = Buffer.from('github-mirror-installer-fixture');
  const sha = crypto.createHash('sha256').update(data).digest('hex');

  const signedWithMirrors = buildSignedManifest({
    payload: {
      versionCode: 10009,
      versionName: '1.0.9',
      tag: 'desktop-v1.0.9',
      notes: 'mirror test',
      installer: { name, size: data.length, sha256: sha, mirrors: [goodMirror] },
    },
  });
  const parsed = parseAndVerifyDesktopManifest(signedWithMirrors, {
    publicKeyPem: publicKey,
    minVersionCode: 10009,
  });
  assert.deepEqual(parsed.installer.mirrors, [goodMirror]);

  assert.throws(
    () => parseAndVerifyDesktopManifest(buildSignedManifest({
      payload: {
        versionCode: 10009,
        versionName: '1.0.9',
        tag: 'desktop-v1.0.9',
        notes: 'bad mirror',
        installer: { name, size: data.length, sha256: sha, mirrors: [`https://evil.example/${name}`] },
      },
    }), { publicKeyPem: publicKey, minVersionCode: 10009 }),
    /白名单/,
  );

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-mirror-'));
  const target = path.join(dir, name);
  t.after(() => {
    for (const file of [target, target + '.part']) fs.rmSync(file, { force: true });
    fs.rmdirSync(dir);
  });

  let mode = 'github-ok';
  const visited = [];
  t.mock.method(https, 'get', (rawUrl, _opts, receive) => {
    visited.push(String(rawUrl));
    const urlStr = String(rawUrl);
    if (urlStr.startsWith('https://github.com/')) {
      if (mode === 'github-timeout-fallback') {
        const req = new EventEmitter();
        queueMicrotask(() => req.emit('error', Object.assign(new Error('timeout'), { code: 'ETIMEDOUT' })));
        return req;
      }
      const location = mode === 'evil-redirect'
        ? `https://evil.example/${name}`
        : mode === 'apex-redirect'
          ? `https://scientificexploration.art/hongguotv/desktop/${name}`
          : mode === 'downgrade-redirect'
            ? `http://objects.githubusercontent.com/${name}`
            : `https://objects.githubusercontent.com/release-asset/${name}`;
      const res = new EventEmitter();
      Object.assign(res, { statusCode: 302, headers: { location }, destroy() {} });
      queueMicrotask(() => receive(res));
      return new EventEmitter();
    }
    const res = Readable.from((async function* () { yield data; })());
    Object.assign(res, { statusCode: 200, headers: { 'content-length': String(data.length) }, complete: true });
    queueMicrotask(() => receive(res));
    return new EventEmitter();
  });

  // 1. GitHub Releases 302 到 objects.githubusercontent.com 成功下载
  assert.equal(await downloadDesktopInstaller(parsed, dir, () => {}, { electronNet: null }), target);
  assert.deepEqual(visited, [goodMirror, `https://objects.githubusercontent.com/release-asset/${name}`]);

  // 2. GitHub 镜像超时后自动回退至自有服务器
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'github-timeout-fallback';
  assert.equal(await downloadDesktopInstaller(parsed, dir, () => {}, { electronNet: null }), target);
  assert.deepEqual(visited, [goodMirror, `https://www.scientificexploration.art/hongguotv/desktop/${name}`]);

  // 3. 重定向到非白名单域名或 HTTPS->HTTP 降级时直接安全阻断（Fail-Closed）
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'evil-redirect';
  await assert.rejects(downloadDesktopInstaller(parsed, dir, () => {}, { electronNet: null }), /白名单/);
  assert.deepEqual(visited, [goodMirror]);

  visited.length = 0;
  mode = 'apex-redirect';
  await assert.rejects(downloadDesktopInstaller(parsed, dir, () => {}, { electronNet: null }), /白名单/);
  assert.deepEqual(visited, [goodMirror]);

  visited.length = 0;
  mode = 'downgrade-redirect';
  await assert.rejects(downloadDesktopInstaller(parsed, dir, () => {}, { electronNet: null }), /降级跳转/);
  assert.deepEqual(visited, [goodMirror]);
});

function createMockElectronNet(handler) {
  return {
    request(opts) {
      const req = new EventEmitter();
      const headers = {};
      req.aborted = false;
      req.setHeader = (k, v) => { headers[k.toLowerCase()] = v; };
      req.abort = () => { req.aborted = true; req.emit('abort'); };
      req.end = () => {
        queueMicrotask(() => handler({ url: opts.url, headers, req }));
      };
      return req;
    },
  };
}

test('Electron net.request: Chromium net::ERR_* 正确回退国内线路、发送 Accept-Encoding: identity 且严格在 data 前注册 end/aborted/error', async t => {
  // 1. 重试错误分类校验
  for (const msg of [
    'net::ERR_CONNECTION_RESET',
    'net::ERR_NAME_NOT_RESOLVED',
    'net::ERR_PROXY_CONNECTION_FAILED',
    'net::ERR_SSL_PROTOCOL_ERROR',
  ]) {
    assert.equal(isRetryableDownloadError(new Error(msg)), true, `应允许重试: ${msg}`);
  }
  for (const code of ['ENOSPC', 'EACCES', 'EPERM', 'EROFS']) {
    assert.equal(isRetryableDownloadError(Object.assign(new Error('disk fail'), { code })), false, `本地磁盘错误不得重试: ${code}`);
  }

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-electron-net-'));
  const name = 'hongguotv-desktop-1.0.16-win64.exe';
  const target = path.join(dir, name);
  const data = Buffer.from('electron-net-chromium-fallback-payload');
  const sha = crypto.createHash('sha256').update(data).digest('hex');
  const mirror = `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/${name}`;
  const update = {
    schema: 1,
    packageName: 'com.hongguotv.desktop',
    versionCode: 10016,
    versionName: '1.0.16',
    tag: 'desktop-v1.0.16',
    notes: '',
    installer: { name, size: data.length, sha256: sha, mirrors: [mirror] },
  };
  t.after(() => {
    for (const file of [target, target + '.part']) fs.rmSync(file, { force: true });
    fs.rmdirSync(dir);
  });

  const visited = [];
  const seenHeaders = [];
  const listenerOrder = [];
  const mockNet = createMockElectronNet(({ url, headers, req }) => {
    visited.push(url);
    seenHeaders.push(headers);
    if (url.startsWith('https://github.com/')) {
      req.emit('error', new Error('net::ERR_CONNECTION_RESET'));
      return;
    }
    const res = new EventEmitter();
    res.statusCode = 200;
    // 模拟代理返回 gzip Content-Encoding + 压缩后 wire Content-Length，而 Chromium 透明解压后流式输出明文
    res.headers = { 'content-encoding': 'gzip', 'content-length': String(Math.floor(data.length / 2)) };
    const origOn = res.on.bind(res);
    res.on = (ev, fn) => {
      listenerOrder.push(ev);
      return origOn(ev, fn);
    };
    req.emit('response', res);
    res.emit('data', data);
    res.emit('end');
  });

  const out = await downloadDesktopInstaller(update, dir, () => {}, { electronNet: mockNet });
  assert.equal(out, target);
  assert.deepEqual(fs.readFileSync(target), data);
  assert.deepEqual(visited, [mirror, `https://www.scientificexploration.art/hongguotv/desktop/${name}`]);
  for (const h of seenHeaders) {
    assert.equal(h['accept-encoding'], 'identity');
  }
  const dataIdx = listenerOrder.indexOf('data');
  assert.ok(dataIdx > listenerOrder.indexOf('end'), '必须先注册 end 再注册 data');
  assert.ok(dataIdx > listenerOrder.indexOf('aborted'), '必须先注册 aborted 再注册 data');
  assert.ok(dataIdx > listenerOrder.indexOf('error'), '必须先注册 error 再注册 data');
});

test('Electron net.request: 8s 镜像读超时、跳转共享截止时间、低速龟速回退、跳转上限与响应错误不崩溃主进程', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-electron-sla-'));
  const name = 'hongguotv-desktop-1.0.16-win64.exe';
  const target = path.join(dir, name);
  const data = Buffer.from('0123456789abcdef'.repeat(4));
  const sha = crypto.createHash('sha256').update(data).digest('hex');
  const mirror = `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/${name}`;
  const update = {
    schema: 1,
    packageName: 'com.hongguotv.desktop',
    versionCode: 10016,
    versionName: '1.0.16',
    tag: 'desktop-v1.0.16',
    notes: '',
    installer: { name, size: data.length, sha256: sha, mirrors: [mirror] },
  };
  t.after(() => {
    for (const file of [target, target + '.part']) fs.rmSync(file, { force: true });
    fs.rmdirSync(dir);
  });

  // 1. 镜像读空闲严格遵守调用方 timeout（不被 Math.max(timeout, 30000) 拉长），快速回退国内主站
  let mode = 'read-stall';
  const visited = [];
  const mockNet = createMockElectronNet(({ url, req }) => {
    visited.push(url);
    if (url.startsWith('https://github.com/') || url.startsWith('https://objects.githubusercontent.com/')) {
      if (mode === 'read-stall') {
        const res = new EventEmitter();
        res.statusCode = 200;
        res.headers = { 'content-length': String(data.length) };
        req.emit('response', res);
        // 发一个字节后静默，检验 readTimeout 生效
        res.emit('data', data.subarray(0, 1));
        return;
      }
      if (mode === 'slow-trickle') {
        const res = new EventEmitter();
        res.statusCode = 200;
        res.headers = { 'content-length': String(data.length) };
        req.emit('response', res);
        let idx = 0;
        const iv = setInterval(() => {
          if (req.aborted || idx >= data.length) {
            clearInterval(iv);
            return;
          }
          res.emit('data', data.subarray(idx, idx + 1));
          idx++;
        }, 25);
        req.on('abort', () => clearInterval(iv));
        return;
      }
      if (mode === 'early-error-before-pipeline') {
        const res = new EventEmitter();
        res.statusCode = 200;
        res.headers = { 'content-length': String(data.length) };
        req.emit('response', res);
        // 在 resolve(pt) 之后、pipeline 挂载前同步触发 error，不应导致未捕获异常
        res.emit('error', new Error('net::ERR_PROXY_CONNECTION_FAILED'));
        return;
      }
      if (mode === 'redirect-loop') {
        req.emit('redirect', 302, 'GET', `https://objects.githubusercontent.com/hop-${visited.length}/${name}`);
        return;
      }
      if (mode === 'redirect-shared-deadline') {
        setTimeout(() => {
          if (!req.aborted) {
            req.emit('redirect', 302, 'GET', `https://objects.githubusercontent.com/slow-hop-${visited.length}/${name}`);
          }
        }, 55);
        return;
      }
    }
    const res = new EventEmitter();
    res.statusCode = 200;
    res.headers = { 'content-length': String(data.length) };
    req.emit('response', res);
    res.emit('data', data);
    res.emit('end');
  });

  const t0 = Date.now();
  await downloadDesktopInstaller(update, dir, () => {}, { electronNet: mockNet, mirrorTimeoutMs: 120, primaryTimeoutMs: 2000 });
  const elapsed = Date.now() - t0;
  assert.ok(elapsed < 1500, `镜像读超时应快速回退而非 30s（实测 ${elapsed}ms）`);
  assert.deepEqual(visited, [mirror, `https://www.scientificexploration.art/hongguotv/desktop/${name}`]);

  // 2. 低速龟速镜像（不断发 1 字节刷新空闲定时器）触发低速保护并回退国内主站
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'slow-trickle';
  const t1 = Date.now();
  await downloadDesktopInstaller(update, dir, () => {}, {
    electronNet: mockNet,
    mirrorTimeoutMs: 100,
    primaryTimeoutMs: 2000,
    minMirrorBytesPerSec: 64 * 1024,
  });
  assert.ok(Date.now() - t1 < 1500, '低速龟速镜像应及时切换备用线路');
  assert.deepEqual(visited, [mirror, `https://www.scientificexploration.art/hongguotv/desktop/${name}`]);

  // 3. resolve(pt) 与 pipeline() 之间同步报错不触发未捕获异常，并正常回退
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'early-error-before-pipeline';
  await downloadDesktopInstaller(update, dir, () => {}, { electronNet: mockNet, mirrorTimeoutMs: 500, primaryTimeoutMs: 2000 });
  assert.deepEqual(visited, [mirror, `https://www.scientificexploration.art/hongguotv/desktop/${name}`]);

  // 4. 重定向超过 5 次（即使域名都在白名单内）终止镜像并回退主站
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'redirect-loop';
  await downloadDesktopInstaller(update, dir, () => {}, { electronNet: mockNet, mirrorTimeoutMs: 1000, primaryTimeoutMs: 2000 });
  assert.equal(visited.filter((u) => u.includes('github')).length, 6);
  assert.equal(visited[visited.length - 1], `https://www.scientificexploration.art/hongguotv/desktop/${name}`);

  // 5. 多跳重定向共享总连接截止时间（每跳 55ms，120ms 截止时间在 3 跳内即触发超时回退）
  fs.unlinkSync(target);
  visited.length = 0;
  mode = 'redirect-shared-deadline';
  await downloadDesktopInstaller(update, dir, () => {}, { electronNet: mockNet, mirrorTimeoutMs: 120, primaryTimeoutMs: 2000 });
  assert.ok(visited.filter((u) => u.includes('github')).length <= 3, '多跳重定向应共享连接截止时间');
  assert.equal(visited[visited.length - 1], `https://www.scientificexploration.art/hongguotv/desktop/${name}`);
});

test('Electron net.request: 无压缩时 Content-Length 不匹配仍立即触发不可重试 IntegrityError，且支持背压 pause/resume', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-electron-bp-'));
  const name = 'hongguotv-desktop-1.0.16-win64.exe';
  const target = path.join(dir, name);
  const data = Buffer.alloc(600 * 1024, 0x41);
  const sha = crypto.createHash('sha256').update(data).digest('hex');
  const mirror = `https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/${name}`;
  const update = {
    schema: 1,
    packageName: 'com.hongguotv.desktop',
    versionCode: 10016,
    versionName: '1.0.16',
    tag: 'desktop-v1.0.16',
    notes: '',
    installer: { name, size: data.length, sha256: sha, mirrors: [mirror] },
  };
  t.after(() => {
    for (const file of [target, target + '.part']) fs.rmSync(file, { force: true });
    fs.rmdirSync(dir);
  });

  // 1. 非 gzip 响应 Content-Length 与签名清单不符时直接抛出 IntegrityError，不得静默回退
  const visitedBadLen = [];
  const badLenNet = createMockElectronNet(({ url, req }) => {
    visitedBadLen.push(url);
    const res = new EventEmitter();
    res.statusCode = 200;
    res.headers = { 'content-length': String(data.length - 1) };
    req.emit('response', res);
  });
  await assert.rejects(
    downloadDesktopInstaller(update, dir, () => {}, { electronNet: badLenNet }),
    /安装包大小与签名清单不匹配/,
  );
  assert.deepEqual(visitedBadLen, [mirror]);

  // 2. 背压 pause/resume 正常往返，不重复叠加 drain 监听，完整写出 600KB 安装包
  let pauseCalls = 0;
  let resumeCalls = 0;
  const bpNet = createMockElectronNet(({ req }) => {
    const res = new EventEmitter();
    res.statusCode = 200;
    res.headers = { 'content-length': String(data.length) };
    let paused = false;
    let offset = 0;
    const pump = () => {
      while (!paused && offset < data.length && !req.aborted) {
        const end = Math.min(offset + 64 * 1024, data.length);
        const chunk = data.subarray(offset, end);
        offset = end;
        res.emit('data', chunk);
      }
      if (!paused && offset >= data.length && !req.aborted) {
        res.emit('end');
      }
    };
    res.pause = () => {
      pauseCalls++;
      paused = true;
    };
    res.resume = () => {
      resumeCalls++;
      paused = false;
      queueMicrotask(pump);
    };
    req.emit('response', res);
    pump();
  });

  const out = await downloadDesktopInstaller(update, dir, () => {}, { electronNet: bpNet });
  assert.equal(out, target);
  assert.equal(fs.statSync(target).size, data.length);
  assert.ok(pauseCalls >= 1 && resumeCalls >= 1, `应触发背压 pause/resume（pause=${pauseCalls}, resume=${resumeCalls}）`);
});
