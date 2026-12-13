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
import { CURRENT_VERSION_CODE, CURRENT_VERSION_NAME, parseAndVerifyDesktopManifest,
  downloadDesktopInstaller } from '../electron/updater.ts';

assert.ok(fs.existsSync(new URL('../electron/updater.ts', import.meta.url)), '需要更新器源码');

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

// 1. 正常签名清单应验证通过
const validRaw = buildSignedManifest();
const parsed = parseAndVerifyDesktopManifest(validRaw, {
  publicKeyPem: publicKey,
  minVersionCode: CURRENT_VERSION_CODE,
});
assert.equal(parsed.versionCode, CURRENT_VERSION_CODE + 1);
assert.equal(parsed.versionName, '1.0.1');

// 2. 篡改签名拒绝
assert.throws(
  () =>
    parseAndVerifyDesktopManifest(buildSignedManifest({ signature: Buffer.from('tampered').toString('base64') }), {
      publicKeyPem: publicKey,
    }),
  /签名校验失败/,
);

// 3. 过期拒绝
assert.throws(
  () =>
    parseAndVerifyDesktopManifest(buildSignedManifest({ expiresAt: Date.now() - 1000 }), {
      publicKeyPem: publicKey,
    }),
  /已过期/,
);

// 4. 防回滚拦截
assert.throws(
  () =>
    parseAndVerifyDesktopManifest(validRaw, {
      publicKeyPem: publicKey,
      minVersionCode: CURRENT_VERSION_CODE + 5,
    }),
  /防回滚拦截/,
);

// 5. 非法文件名拦截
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

console.log('[OK] Desktop updater RSA-2048 signature, tamper, expiry, and anti-rollback tests passed (5/5)');

test('发布版本与锁文件一致', () => {
  const pkg = JSON.parse(fs.readFileSync(new URL('../package.json', import.meta.url)));
  const lock = JSON.parse(fs.readFileSync(new URL('../package-lock.json', import.meta.url)));
  assert.equal(CURRENT_VERSION_CODE, 10006);
  assert.equal(CURRENT_VERSION_NAME, '1.0.6');
  for (const version of [pkg.version, lock.version, lock.packages[''].version]) assert.equal(version, CURRENT_VERSION_NAME);
});

test('HTTPS 失败自动切换 IP 备用线路、损坏缓存重下且哈希不符立刻拒绝并清理', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-update-'));
  const name = 'hongguotv-desktop-1.0.7-win64.exe';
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
      if (attempt <= 2) {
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
  const download = () => downloadDesktopInstaller(update, dir, () => {});
  // 主线路失败两次后切到 IP HTTP 备用下载成功并缓存命中
  assert.equal(await download(), target);
  assert.equal(httpsCalls, 2);
  assert.equal(httpCalls, 1);
  assert.equal(await download(), target);
  assert.equal(httpsCalls, 2);
  assert.equal(httpCalls, 1);
  // 损坏本地缓存后重新从 HTTPS 主线路恢复
  fs.writeFileSync(target, Buffer.alloc(data.length));
  await download();
  assert.deepEqual(fs.readFileSync(target), data);
  assert.equal(httpsCalls, 3);
  // 哈希不符立刻拒绝且不尝试备用线路、清理 .part 文件
  fs.unlinkSync(target);
  badHashMode = true;
  await assert.rejects(download(), /SHA-256/);
  assert.equal(httpsCalls, 4);
  assert.equal(httpCalls, 1);
  assert.deepEqual(fs.readdirSync(dir), []);
});
