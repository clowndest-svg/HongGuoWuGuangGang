// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import test from 'node:test';
import {
  OTA_PUBLIC_KEY_PEM,
  fetchPlatformLiveManifest,
  fetchPortalCatalog,
  resolvePlatformMirrorUrl,
  sanitizeMirrorUrl,
  sanitizePortalUrl,
} from '../src/api/manifest.ts';

const VALID_EXE_MIRROR =
  'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/hongguotv-desktop-1.0.16-win64.exe';
const VALID_APK_MIRROR =
  'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/kotlin-v0.16.54/hongguotv-kotlin-0.16.54-android6.apk';

const { publicKey: TEST_PUBLIC_KEY_PEM, privateKey: TEST_PRIVATE_KEY_PEM } = crypto.generateKeyPairSync(
  'rsa',
  {
    modulusLength: 2048,
    publicKeyEncoding: { type: 'spki', format: 'pem' },
    privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
  },
);

function buildSignedEnvelope(options = {}) {
  const payloadObj = options.payloadObj ?? {
    schema: 1,
    packageName: 'com.hongguotv.desktop',
    versionCode: 10017,
    versionName: '1.0.17',
    notes: '桌面端签名测试版本',
    installer: {
      name: 'hongguotv-desktop-1.0.17-win64.exe',
      size: 170 * 1024 * 1024,
      sha256: 'A'.repeat(64),
      mirrors: [
        'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.17/hongguotv-desktop-1.0.17-win64.exe',
      ],
    },
  };
  const payload = options.payload ?? JSON.stringify(payloadObj);
  const expiresAt = options.expiresAt ?? Date.now() + 86_400_000;
  const signingInput = Buffer.from(`${payload}|${expiresAt}`, 'utf8');
  const signature =
    options.signature ??
    crypto.sign('RSA-SHA256', signingInput, options.privateKey ?? TEST_PRIVATE_KEY_PEM).toString('base64');

  return {
    envelopeSchema: options.envelopeSchema ?? 1,
    expiresAt,
    payload,
    signature,
  };
}

function makePlatform(overrides = {}) {
  return {
    key: 'desktop',
    label: 'Windows 电脑版',
    deviceSupport: 'Windows 10/11',
    downloadUrl: '/hongguotv/desktop/HongGuo-Desktop-Setup.exe',
    mirrorUrl: VALID_EXE_MIRROR,
    manifestUrl: 'https://www.scientificexploration.art/hongguotv/desktop/manifest.json',
    fallbackVersion: '1.0.16',
    fallbackSizeText: '约 166.71 MB',
    installSteps: [],
    features: [],
    ...overrides,
  };
}

test('sanitizeMirrorUrl: 允许合法 GitHub Release .exe 与 .apk 镜像地址', () => {
  assert.equal(sanitizeMirrorUrl(VALID_EXE_MIRROR), VALID_EXE_MIRROR);
  assert.equal(sanitizeMirrorUrl(`  ${VALID_APK_MIRROR}  `), VALID_APK_MIRROR);
});

test('sanitizeMirrorUrl: 拦截路径穿越、反斜杠、查询参数、锚点、凭据、错误仓库与非安装包后缀', () => {
  const malicious = [
    null,
    undefined,
    123,
    '',
    '   ',
    // 路径穿越到攻击者仓库
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/../../../../evil/repo/releases/download/v1/malware.exe',
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/../evil.exe',
    // 百分号编码穿越
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/%2e%2e/evil.exe',
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/%5cevil.exe',
    // 反斜杠绕过
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16\\evil.exe',
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/a\\..\\evil.exe',
    // Query / Hash
    `${VALID_EXE_MIRROR}?token=123`,
    `${VALID_EXE_MIRROR}?`,
    `${VALID_EXE_MIRROR}#section`,
    `${VALID_EXE_MIRROR}#`,
    // 非 .exe / .apk 后缀与裸后缀
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/archive.zip',
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/script.msi',
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/.exe',
    // 错误协议、仓库与 userinfo
    VALID_EXE_MIRROR.replace('https://', 'http://'),
    'https://github.com/evil/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/app.exe',
    'https://user:pass@github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/app.exe',
    'https://user@github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/app.exe',
    'https://github.com:8443/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.16/app.exe',
  ];

  for (const url of malicious) {
    assert.equal(sanitizeMirrorUrl(url), undefined, `应当拦截非法镜像地址: ${String(url)}`);
  }
});

test('sanitizePortalUrl: 允许相对路径与官方 www 域名，拦截旧裸域、/\\evil.com、javascript:、凭据与非受信任主机', () => {
  // 允许列表
  assert.equal(sanitizePortalUrl('./assets/apps/hongguo-icon.png'), './assets/apps/hongguo-icon.png');
  assert.equal(sanitizePortalUrl('/hongguotv/desktop/HongGuo-Desktop-Setup.exe'), '/hongguotv/desktop/HongGuo-Desktop-Setup.exe');
  assert.equal(
    sanitizePortalUrl('https://www.scientificexploration.art/hongguotv/desktop/manifest.json'),
    'https://www.scientificexploration.art/hongguotv/desktop/manifest.json',
  );
  assert.equal(
    sanitizePortalUrl('https://www.scientificexploration.art/hongguotv/manifest.json'),
    'https://www.scientificexploration.art/hongguotv/manifest.json',
  );
  assert.equal(
    sanitizePortalUrl('http://124.220.54.64/hongguotv/manifest.json'),
    'http://124.220.54.64/hongguotv/manifest.json',
  );

  // 拒绝列表
  const blocked = [
    'https://scientificexploration.art/hongguotv/desktop/manifest.json',
    '/\\evil.com/malware.apk',
    '\\/evil.com/malware.apk',
    '\\\\evil.com\\share\\a.exe',
    '//evil.com/malware.apk',
    './/evil.com/malware.apk',
    '/hongguotv/../etc/passwd',
    'javascript:alert(1)',
    'JAVASCRIPT:void(0)',
    'data:text/html,<script>alert(1)</script>',
    'https://user:pass@www.scientificexploration.art/hongguotv/manifest.json',
    'https://user@124.220.54.64/hongguotv/manifest.json',
    'https://:@www.scientificexploration.art/hongguotv/manifest.json',
    'https://evil.com/hongguotv/manifest.json',
    'https://www.scientificexploration.art.evil.com/hongguotv/manifest.json',
    'ftp://www.scientificexploration.art/file.apk',
    'https://www.scientificexploration.art\\@evil.com/file.apk',
  ];

  for (const url of blocked) {
    assert.equal(sanitizePortalUrl(url, 'BLOCKED'), 'BLOCKED', `应当拦截非法门户地址: ${url}`);
  }
});

test('fetchPlatformLiveManifest: 合法 RSA-2048 签名清单校验通过并解析元数据', async () => {
  assert.ok(OTA_PUBLIC_KEY_PEM.includes('BEGIN PUBLIC KEY'));
  const envelope = buildSignedEnvelope();
  const result = await fetchPlatformLiveManifest(makePlatform(), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    fetchImpl: async () => new Response(JSON.stringify(envelope), { status: 200 }),
  });

  assert.equal(result.liveLoaded, true);
  assert.equal(result.versionName, '1.0.17');
  assert.equal(result.versionCode, 10017);
  assert.equal(result.sizeBytes, 170 * 1024 * 1024);
  assert.equal(result.sha256, 'a'.repeat(64));
  assert.equal(result.notes, '桌面端签名测试版本');
  assert.equal(
    result.mirrorUrl,
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.17/hongguotv-desktop-1.0.17-win64.exe',
  );
});

test('fetchPlatformLiveManifest: 篡改 payload、篡改 signature、无信封明文或非法 schema 严格 Fail-Closed', async () => {
  const valid = buildSignedEnvelope();
  const tamperedPayload = {
    ...valid,
    payload: valid.payload.replace('1.0.17', '9.9.9'),
  };
  const tamperedSig = {
    ...valid,
    signature: Buffer.from('forged-signature').toString('base64'),
  };
  const unsignedPlain = {
    versionName: '9.9.9',
    installer: { size: 1234, sha256: 'b'.repeat(64) },
  };
  const badEnvelopeSchema = buildSignedEnvelope({ envelopeSchema: 2 });

  for (const body of [tamperedPayload, tamperedSig, unsignedPlain, badEnvelopeSchema]) {
    const result = await fetchPlatformLiveManifest(makePlatform(), {
      publicKeyPem: TEST_PUBLIC_KEY_PEM,
      fetchImpl: async () => new Response(JSON.stringify(body), { status: 200 }),
    });
    assert.equal(result.liveLoaded, false);
    assert.equal(result.versionName, '1.0.16');
    assert.equal(result.sha256, undefined);
    assert.equal(result.mirrorUrl, undefined);
  }
});

test('fetchPlatformLiveManifest: 过期信封被拒绝（Fail-Closed）', async () => {
  const nowMs = Date.now();
  const expired = buildSignedEnvelope({ expiresAt: nowMs - 1000 });
  const result = await fetchPlatformLiveManifest(makePlatform(), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    nowMs,
    fetchImpl: async () => new Response(JSON.stringify(expired), { status: 200 }),
  });

  assert.equal(result.liveLoaded, false);
  assert.equal(result.versionName, '1.0.16');
});

test('fetchPlatformLiveManifest: 跨端 packageName 不匹配被拒绝（防 TV/Mobile 清单重放至 Desktop）', async () => {
  const tvEnvelope = buildSignedEnvelope({
    payloadObj: {
      schema: 1,
      packageName: 'com.hongguotv.xiaomi',
      versionCode: 1655,
      versionName: '0.16.55',
      apk: { size: 3_600_000, sha256: 'c'.repeat(64) },
    },
  });

  // 投递给 desktop 时应被拒绝
  const desktopRes = await fetchPlatformLiveManifest(makePlatform({ key: 'desktop' }), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    fetchImpl: async () => new Response(JSON.stringify(tvEnvelope), { status: 200 }),
  });
  assert.equal(desktopRes.liveLoaded, false);
  assert.equal(desktopRes.versionName, '1.0.16');

  // 投递给 tv 时应正常通过
  const tvRes = await fetchPlatformLiveManifest(
    makePlatform({
      key: 'tv',
      fallbackVersion: '0.16.54',
      manifestUrl: 'https://www.scientificexploration.art/hongguotv/manifest.json',
    }),
    {
      publicKeyPem: TEST_PUBLIC_KEY_PEM,
      fetchImpl: async () => new Response(JSON.stringify(tvEnvelope), { status: 200 }),
    },
  );
  assert.equal(tvRes.liveLoaded, true);
  assert.equal(tvRes.versionName, '0.16.55');
  assert.equal(tvRes.sha256, 'c'.repeat(64));
});

test('fetchPlatformLiveManifest: 非 HTTPS / 缺失 crypto.subtle 时严格 Fail-Closed 且不信任未验签载荷', async () => {
  let fetchCalled = false;
  const valid = buildSignedEnvelope();
  const result = await fetchPlatformLiveManifest(makePlatform(), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    subtle: null,
    fetchImpl: async () => {
      fetchCalled = true;
      return new Response(JSON.stringify(valid), { status: 200 });
    },
  });

  assert.equal(result.liveLoaded, false);
  assert.equal(result.versionName, '1.0.16');
  assert.equal(result.sha256, undefined);
  assert.equal(fetchCalled, false);
});

test('fetchPlatformLiveManifest: 签名合法但清单内携带非法 mirrorUrl 时自动过滤该镜像', async () => {
  const envelopeWithEvilMirror = buildSignedEnvelope({
    payloadObj: {
      schema: 1,
      packageName: 'com.hongguotv.desktop',
      versionCode: 10018,
      versionName: '1.0.18',
      installer: {
        size: 170 * 1024 * 1024,
        sha256: 'd'.repeat(64),
        mirrors: [
          'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/../../../../evil/repo/releases/download/v1/bad.exe',
        ],
      },
    },
  });

  const result = await fetchPlatformLiveManifest(makePlatform(), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    fetchImpl: async () => new Response(JSON.stringify(envelopeWithEvilMirror), { status: 200 }),
  });

  assert.equal(result.liveLoaded, true);
  assert.equal(result.versionName, '1.0.18');
  assert.equal(result.mirrorUrl, undefined);
});

test('fetchPortalCatalog: 触发超时 AbortController 时中止请求并抛错', async () => {
  let aborted = false;
  await assert.rejects(
    () =>
      fetchPortalCatalog({
        timeoutMs: 30,
        fetchImpl: (_input, init) =>
          new Promise((_resolve, reject) => {
            init?.signal?.addEventListener('abort', () => {
              aborted = true;
              const err = new Error('The operation was aborted');
              err.name = 'AbortError';
              reject(err);
            });
          }),
      }),
    /aborted/i,
  );
  assert.equal(aborted, true);
});

test('resolvePlatformMirrorUrl: 防止新版实时清单无镜像时误回退到静态旧版 mirrorUrl', () => {
  const plat = makePlatform({ fallbackVersion: '1.0.16', mirrorUrl: VALID_EXE_MIRROR });

  // 1. 实时清单未加载（undefined 或 liveLoaded=false）：允许回退到静态 mirrorUrl
  assert.equal(resolvePlatformMirrorUrl(plat, undefined), VALID_EXE_MIRROR);
  assert.equal(
    resolvePlatformMirrorUrl(plat, { versionName: '1.0.16', liveLoaded: false }),
    VALID_EXE_MIRROR,
  );

  // 2. 实时清单已加载且版本与 fallbackVersion 一致（无 live mirrorUrl）：允许回退到静态 mirrorUrl
  assert.equal(
    resolvePlatformMirrorUrl(plat, { versionName: '1.0.16', liveLoaded: true }),
    VALID_EXE_MIRROR,
  );

  // 3. 实时清单已加载且已升级到新版本（无 live mirrorUrl）：严禁回退到旧版静态 mirrorUrl
  assert.equal(
    resolvePlatformMirrorUrl(plat, { versionName: '1.0.17', liveLoaded: true }),
    undefined,
  );

  // 4. 实时清单已加载新版本且携带新版镜像：优先使用实时镜像
  const newerMirror =
    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.17/hongguotv-desktop-1.0.17-win64.exe';
  assert.equal(
    resolvePlatformMirrorUrl(plat, {
      versionName: '1.0.17',
      liveLoaded: true,
      mirrorUrl: newerMirror,
    }),
    newerMirror,
  );
});

test('fetchPlatformLiveManifest: 内置官方 OTA_PUBLIC_KEY_PEM 可正常导入 WebCrypto 且拒绝非官方私钥签名的信封', async () => {
  const spkiBody = OTA_PUBLIC_KEY_PEM.replace(/-----BEGIN PUBLIC KEY-----/g, '')
    .replace(/-----END PUBLIC KEY-----/g, '')
    .replace(/\s+/g, '');
  const spkiBytes = Buffer.from(spkiBody, 'base64');
  const imported = await globalThis.crypto.subtle.importKey(
    'spki',
    spkiBytes,
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
    false,
    ['verify'],
  );
  assert.equal(imported.type, 'public');

  // 使用非官方测试私钥签名，默认使用内置 OTA_PUBLIC_KEY_PEM 验签必须拒绝
  const foreignSigned = buildSignedEnvelope();
  const res = await fetchPlatformLiveManifest(makePlatform(), {
    fetchImpl: async () => new Response(JSON.stringify(foreignSigned), { status: 200 }),
  });
  assert.equal(res.liveLoaded, false);
  assert.equal(res.versionName, '1.0.16');
});

test('fetchPlatformLiveManifest: mobile 包名校验与超时 AbortController 回退', async () => {
  const mobileEnvelope = buildSignedEnvelope({
    payloadObj: {
      schema: 1,
      packageName: 'com.hongguotv.mobile',
      versionCode: 10014,
      versionName: '1.0.14',
      apk: { size: 3_200_000, sha256: 'e'.repeat(64) },
    },
  });

  const mobileOk = await fetchPlatformLiveManifest(
    makePlatform({
      key: 'mobile',
      fallbackVersion: '1.0.13',
      manifestUrl: 'https://www.scientificexploration.art/hongguotv/mobile/manifest.json',
    }),
    {
      publicKeyPem: TEST_PUBLIC_KEY_PEM,
      fetchImpl: async () => new Response(JSON.stringify(mobileEnvelope), { status: 200 }),
    },
  );
  assert.equal(mobileOk.liveLoaded, true);
  assert.equal(mobileOk.versionName, '1.0.14');

  let aborted = false;
  const timedOut = await fetchPlatformLiveManifest(makePlatform(), {
    publicKeyPem: TEST_PUBLIC_KEY_PEM,
    timeoutMs: 30,
    fetchImpl: (_input, init) =>
      new Promise((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          aborted = true;
          const err = new Error('The operation was aborted');
          err.name = 'AbortError';
          reject(err);
        });
      }),
  });
  assert.equal(aborted, true);
  assert.equal(timedOut.liveLoaded, false);
  assert.equal(timedOut.versionName, '1.0.16');
});

test('fetchPortalCatalog: 清洗 apps.json 中的恶意下载链接、镜像地址与二维码地址', async () => {
  const catalog = await fetchPortalCatalog({
    fetchImpl: async () =>
      new Response(
        JSON.stringify({
          site: {
            title: '测试站点',
            tagline: '测试',
            reward: {
              title: '打赏',
              subtitle: '说明',
              qrImageUrl: '/\\evil.com/qr.png',
              notice: '提示',
            },
          },
          apps: [
            {
              id: 'hongguo',
              name: '红果短剧',
              subtitle: '副标题',
              category: '影音',
              icon: 'javascript:alert(1)',
              description: '简介',
              highlights: [],
              platforms: [
                {
                  key: 'desktop',
                  label: '电脑版',
                  deviceSupport: 'Windows',
                  downloadUrl: 'https://user:pass@www.scientificexploration.art/evil.exe',
                  mirrorUrl:
                    'https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/../../../evil/repo/a.exe',
                  manifestUrl: '/\\evil.com/manifest.json',
                  fallbackVersion: '1.0.16',
                  installSteps: [],
                  features: [],
                },
              ],
            },
          ],
        }),
        { status: 200 },
      ),
  });

  assert.equal(catalog.site.reward.qrImageUrl, './assets/wechat-reward-qr.jpg');
  assert.equal(catalog.apps[0].icon, './assets/apps/hongguo-icon.png');
  assert.equal(catalog.apps[0].platforms[0].downloadUrl, '#');
  assert.equal(catalog.apps[0].platforms[0].mirrorUrl, undefined);
  assert.equal(catalog.apps[0].platforms[0].manifestUrl, undefined);
});
