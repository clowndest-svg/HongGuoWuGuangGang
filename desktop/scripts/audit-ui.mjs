// SPDX-License-Identifier: GPL-3.0-only
/**
 * 桌面端双视口（1440×900 & 1280×720）自动化 DOM 布局与视觉体检门禁（零第三方依赖）。
 * - 使用本地只读模拟桥接与静态 dist 服务渲染真实页面，不修改任何源码。
 * - 通过系统 Chrome/Edge CDP 检查控制台报错、横向溢出、双滚动条、裂图、折行按钮、裸点击 div、主按钮克制与空值兜底。
 * - 可选参数：`--screenshots <dir>` 输出各核心视图实渲染 PNG 供视觉复核。
 */
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const DIST_DIR = path.join(ROOT, 'dist');

const argShotIdx = process.argv.indexOf('--screenshots');
const SCREENSHOT_DIR = argShotIdx >= 0 && process.argv[argShotIdx + 1]
  ? path.resolve(process.argv[argShotIdx + 1])
  : '';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.svg': 'image/svg+xml',
  '.webp': 'image/webp',
};

function findBrowser() {
  const candidates = process.platform === 'win32'
    ? [
        'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
        'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
        'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
        'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
      ]
    : ['/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'];
  const envBin = process.env.CHROME_PATH || process.env.EDGE_PATH;
  if (envBin && fs.existsSync(envBin)) return envBin;
  const hit = candidates.find((p) => fs.existsSync(p));
  if (!hit) throw new Error('未找到本机 Chrome 或 Edge 浏览器，可设置 CHROME_PATH 环境变量');
  return hit;
}

function makePosterUri(title, tag, c1, c2) {
  const safeTitle = String(title).replace(/[<>&"]/g, '');
  const safeTag = String(tag).replace(/[<>&"]/g, '');
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="360" height="480" viewBox="0 0 360 480"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="${c1}"/><stop offset="100%" stop-color="${c2}"/></linearGradient></defs><rect width="360" height="480" fill="url(#g)"/><rect x="24" y="28" width="96" height="28" rx="6" fill="rgba(15,17,24,0.62)"/><text x="72" y="47" fill="#fff" font-family="sans-serif" font-size="13" font-weight="700" text-anchor="middle">${safeTag}</text><text x="24" y="405" fill="#fff" font-family="sans-serif" font-size="24" font-weight="800">${safeTitle.slice(0, 8)}</text></svg>`;
  return `data:image/svg+xml;base64,${Buffer.from(svg, 'utf8').toString('base64')}`;
}

const SAMPLE_SERIES = [
  ['s1', '盛夏炽恋：逆风翻盘', '全82集 · 9.4分', '都市 · 逆袭', '#3b1d45', '#d6336c'],
  ['s2', '长夜星河听风录', '全96集 · 热播', '古装 · 悬疑', '#15253d', '#00aeec'],
  ['s3', '重返九零创业大王', '全75集 · 完结', '年代 · 商战', '#1c332d', '#00b578'],
  ['s4', '锦鲤萌宝神助攻', '全68集 · 热播', '家庭 · 轻喜', '#3a222b', '#e85d87'],
  ['s5', '玄天剑尊归来', '全100集 · 漫剧', '漫剧 · 仙侠', '#1e1b38', '#4f46e5'],
  ['s6', '雾港迷案档案', '全60集 · 高分', '悬疑 · 推理', '#182433', '#0284c7'],
  ['s7', '青云医圣在都市', '全88集 · 热门', '都市 · 热血', '#2d2336', '#d6336c'],
  ['s8', '星际机甲纪元', '全54集 · AI', 'AI · 科幻', '#132436', '#06b6d4'],
  ['s9', '茶香小筑慢时光', '全45集 · 治愈', '田园 · 美食', '#1f3229', '#10b981'],
  ['s10', '凤鸣九霄之凰图', '全92集 · 爆款', '古风 · 权谋', '#3d1c2e', '#f43f5e'],
  ['s11', '代码狂想曲2026', '全64集 · 职场', '职场 · 科技', '#1a243b', '#3b82f6'],
  ['s12', '北境战神护家国', '全80集 · 热播', '热血 · 动作', '#2a2232', '#ec4899'],
  ['s13', '山海奇谭之灵兽志', '全72集 · 漫剧', '漫剧 · 国风', '#172d38', '#14b8a6'],
  ['s14', '时光照相馆的秘密', '全50集 · 口碑', '奇幻 · 温情', '#2c2538', '#f472b6'],
  ['s15', '棋局天下之无双国手', '全78集 · 经典', '古装 · 智斗', '#1b2638', '#38bdf8'],
  ['s16', '繁花巷的美食大厨', '全66集 · 轻喜', '美食 · 都市', '#362324', '#fb923c'],
].map(([id, title, badge, tags, c1, c2]) => ({
  id,
  title,
  badge,
  tags,
  description: '高清无广告短剧作品，节奏紧凑全集畅看。',
  cover: makePosterUri(title, tags.split(' · ')[0], c1, c2),
}));

function startStaticServer(dir) {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const clean = decodeURIComponent((req.url || '/').split('?')[0]);
      const rel = clean === '/' ? 'index.html' : clean.replace(/^\/+/, '');
      const full = path.resolve(dir, rel);
      const target = full.startsWith(path.resolve(dir)) && fs.existsSync(full) && fs.statSync(full).isFile()
        ? full
        : path.join(dir, 'index.html');
      const ext = path.extname(target).toLowerCase();
      res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
      fs.createReadStream(target).pipe(res);
    });
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

function startMockBridge() {
  return new Promise((resolve) => {
    const now = Date.now();
    const server = http.createServer((req, res) => {
      res.setHeader('Access-Control-Allow-Origin', '*');
      res.setHeader('Access-Control-Allow-Headers', 'Content-Type, X-Bridge-Token');
      res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
      if (req.method === 'OPTIONS') {
        res.writeHead(204);
        res.end();
        return;
      }
      const url = new URL(req.url || '/', 'http://127.0.0.1');
      const json = (obj) => {
        res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify(obj));
      };
      if (url.pathname === '/api/health') {
        return json({ ok: true, state: 'ready', ffmpegOk: true, ffmpegVersion: '8.0-VVC', relayRunning: false, relayPort: 46521, relayUrl: '', coverToken: 'audit' });
      }
      if (url.pathname === '/api/feed') return json({ items: SAMPLE_SERIES, hasMore: false });
      if (url.pathname === '/api/discovery') {
        return json({
          items: SAMPLE_SERIES,
          groups: [
            { type: 'genre', label: '题材', options: [{ id: '', label: '全部' }, { id: 'urban', label: '都市' }, { id: 'ancient', label: '古装' }, { id: 'suspense', label: '悬疑' }] },
            { type: 'sort', label: '排序', options: [{ id: 'hot', label: '最热' }, { id: 'new', label: '最新' }] },
          ],
          nextCursor: null,
        });
      }
      if (url.pathname === '/api/ranking') {
        const positions = {};
        SAMPLE_SERIES.forEach((s, i) => {
          positions[s.id] = { rank: i + 1, heat: `${980 - i * 32}万热度`, metrics: '上升' };
        });
        return json({ board: url.searchParams.get('board') || 'ALL', items: SAMPLE_SERIES, topics: ['都市', '古装', '悬疑', '漫剧'], positions });
      }
      if (url.pathname === '/api/account/status') return json({ signedIn: true, profile: { id: '10086', nickname: '果影剧迷' } });
      if (url.pathname === '/api/account/cloud') {
        return json({
          favorites: SAMPLE_SERIES.slice(0, 6),
          history: SAMPLE_SERIES.slice(0, 5).map((s, idx) => ({
            series: s,
            episodeIndex: idx + 3,
            episodeId: `${s.id}-ep-${idx + 4}`,
            positionMs: (idx + 2) * 95000,
            updatedAt: now - idx * 1800_000,
          })),
          reservations: [
            { series: SAMPLE_SERIES[1], online: false, publishAt: now + 86400_000 * 5, publishText: '预计下周五上线 · 第2季' },
            { series: SAMPLE_SERIES[4], online: true, publishAt: now - 3600_000, publishText: '已上线' },
          ],
          onlineOffset: 1,
          pendingOffset: 1,
          partial: false,
          favoritesOk: true,
          historyOk: true,
          onlineReservationsOk: true,
          pendingReservationsOk: true,
          reservationsHasMore: false,
          newlyOnlineIds: [],
        });
      }
      if (url.pathname === '/api/extras/state') {
        return json({
          localFavorites: [],
          localHistory: [],
          bookmarks: [{ series: SAMPLE_SERIES[0], episodeIndex: 11, episodeId: 's1-ep-12', positionMs: 142000, createdAt: now - 5000_000 }],
          hidden: [],
          overrides: {},
          tvConsoleUrl: '',
        });
      }
      if (url.pathname === '/api/relay/status') return json({ running: false, port: 46521, url: '', host: '192.168.1.25', hosts: ['192.168.1.25'] });
      if (url.pathname === '/api/suggest') return json({ items: ['盛夏炽恋', '长夜星河'] });
      json({ ok: true });
    });
    server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
  });
}

async function waitForCdp(port, deadlineMs = 15000) {
  const end = Date.now() + deadlineMs;
  while (Date.now() < end) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/json/list`);
      if (res.ok) {
        const list = await res.json();
        const page = list.find((t) => t.type === 'page' && t.webSocketDebuggerUrl);
        if (page) return page.webSocketDebuggerUrl;
      }
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error('等待无头浏览器 CDP 端口就绪超时');
}

function createCdpClient(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    let seq = 0;
    const pending = new Map();
    const listeners = new Map();
    ws.addEventListener('open', () => {
      resolve({
        send(method, params = {}) {
          const id = ++seq;
          return new Promise((res, rej) => {
            pending.set(id, { res, rej });
            ws.send(JSON.stringify({ id, method, params }));
          });
        },
        on(method, fn) {
          const arr = listeners.get(method) || [];
          arr.push(fn);
          listeners.set(method, arr);
        },
        close() {
          ws.close();
        },
      });
    });
    ws.addEventListener('error', (err) => reject(err));
    ws.addEventListener('message', (ev) => {
      const msg = JSON.parse(String(ev.data));
      if (msg.id && pending.has(msg.id)) {
        const { res, rej } = pending.get(msg.id);
        pending.delete(msg.id);
        if (msg.error) rej(new Error(`${msg.error.code}: ${msg.error.message}`));
        else res(msg.result);
      } else if (msg.method && listeners.has(msg.method)) {
        for (const fn of listeners.get(msg.method)) fn(msg.params);
      }
    });
  });
}

const DOM_AUDIT_EXPR = `(() => {
  const vw = window.innerWidth;
  const vh = window.innerHeight;
  const rootOverflowX = Math.max(0, document.documentElement.scrollWidth - vw);
  const visible = (el) => {
    const s = getComputedStyle(el);
    if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
    const r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  };
  const brokenImages = [];
  const wrappedButtons = [];
  const tinyTexts = [];
  const overflowXEls = [];
  const scrollContainers = [];
  const rawNullTexts = [];
  const clickableDivs = [];
  let primaryBtnCount = 0;
  const rail = document.querySelector('nav.rail');
  const railOverflowY = rail ? Math.max(0, rail.scrollHeight - rail.clientHeight) : 0;

  for (const el of document.querySelectorAll('*')) {
    if (!visible(el)) continue;
    const s = getComputedStyle(el);
    const r = el.getBoundingClientRect();
    if (el.tagName === 'IMG' && (!el.complete || el.naturalWidth === 0)) {
      brokenImages.push(el.getAttribute('src') || el.outerHTML.slice(0, 80));
    }
    if ((s.overflowY === 'auto' || s.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 8 && r.height > 120) {
      scrollContainers.push({ tag: el.tagName, cls: String(el.className).slice(0, 50), h: Math.round(r.height) });
    }
    if (r.right > vw + 2 && s.position !== 'fixed' && r.width < vw * 1.5) {
      overflowXEls.push({ tag: el.tagName, cls: String(el.className).slice(0, 50), right: Math.round(r.right) });
    }
    if (el.tagName === 'BUTTON' || el.getAttribute('role') === 'button') {
      const cls = String(el.className);
      if (/btn-primary/.test(cls)) primaryBtnCount++;
      if (el.tagName === 'BUTTON' && r.height > 48 && el.innerText.trim().length > 0 && el.innerText.trim().length <= 16 && !el.querySelector('svg,img')) {
        wrappedButtons.push({ text: el.innerText.trim().slice(0, 20), h: Math.round(r.height) });
      }
    }
    if ((el.tagName === 'DIV' || el.tagName === 'SPAN') && s.cursor === 'pointer' && !el.closest('button,a,[role="button"],input,select,label')) {
      const txt = el.innerText?.trim().slice(0, 20);
      if (txt && el.children.length <= 2) clickableDivs.push({ tag: el.tagName, text: txt });
    }
    if (el.childNodes.length === 1 && el.childNodes[0].nodeType === 3) {
      const text = el.childNodes[0].textContent.trim();
      if (text) {
        const fs = parseFloat(s.fontSize);
        if (fs > 0 && fs < 11) tinyTexts.push({ text: text.slice(0, 20), fs });
        if (/^(null|undefined|NaN|Invalid Date)$/i.test(text)) rawNullTexts.push(text);
      }
    }
  }
  return {
    viewport: vw + 'x' + vh,
    rootOverflowX,
    railOverflowY,
    scrollContainerCount: scrollContainers.length,
    scrollContainers: scrollContainers.slice(0, 6),
    primaryBtnCount,
    brokenImagesCount: brokenImages.length,
    brokenImages: brokenImages.slice(0, 5),
    wrappedButtons: wrappedButtons.slice(0, 6),
    overflowXSample: overflowXEls.slice(0, 6),
    tinyTextsSample: tinyTexts.slice(0, 6),
    rawNullTexts: rawNullTexts.slice(0, 6),
    clickableDivsSample: clickableDivs.slice(0, 6),
  };
})()`;

async function sleep(ms) {
  await new Promise((r) => setTimeout(r, ms));
}

async function runAudit() {
  if (!fs.existsSync(path.join(DIST_DIR, 'index.html'))) {
    throw new Error('缺少 desktop/dist/index.html，请先执行 npm run build');
  }
  if (SCREENSHOT_DIR) fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });

  const browserBin = findBrowser();
  const [{ server: staticSrv, port: appPort }, { server: bridgeSrv, port: bridgePort }] = await Promise.all([
    startStaticServer(DIST_DIR),
    startMockBridge(),
  ]);
  const cdpPort = 9222 + Math.floor(Math.random() * 400);
  const profileDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-desktop-audit-'));
  const chrome = spawn(
    browserBin,
    [
      '--headless=new',
      '--disable-gpu',
      '--no-first-run',
      '--no-default-browser-check',
      `--remote-debugging-port=${cdpPort}`,
      `--user-data-dir=${profileDir}`,
      'about:blank',
    ],
    { stdio: 'ignore', windowsHide: true },
  );

  const consoleErrors = [];
  const networkErrors = [];
  let cdp = null;
  try {
    const wsUrl = await waitForCdp(cdpPort);
    cdp = await createCdpClient(wsUrl);
    await cdp.send('Page.enable');
    await cdp.send('Runtime.enable');
    await cdp.send('Network.enable');

    cdp.on('Runtime.exceptionThrown', (p) => consoleErrors.push(p.exceptionDetails?.text || 'RuntimeException'));
    cdp.on('Runtime.consoleAPICalled', (p) => {
      if (p.type === 'error') consoleErrors.push((p.args || []).map((a) => a.value || a.description).join(' '));
    });
    cdp.on('Network.responseReceived', (p) => {
      if (p.response.status >= 400) networkErrors.push(`${p.response.status} ${p.response.url}`);
    });
    cdp.on('Network.loadingFailed', (p) => {
      if (!p.canceled) networkErrors.push(`FAILED ${p.errorText}`);
    });

    const evalJs = async (expression) => {
      const r = await cdp.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
      if (r.exceptionDetails) throw new Error(r.exceptionDetails.text || 'JS eval failed');
      return r.result?.value;
    };

    const viewports = [
      { width: 1440, height: 900, tag: '1440x900' },
      { width: 1280, height: 720, tag: '1280x720' },
    ];
    const results = [];

    for (const vp of viewports) {
      await cdp.send('Emulation.setDeviceMetricsOverride', {
        width: vp.width,
        height: vp.height,
        deviceScaleFactor: 1,
        mobile: false,
      });
      await cdp.send('Page.navigate', { url: `http://127.0.0.1:${appPort}/?bridge=http://127.0.0.1:${bridgePort}&token=audit` });
      await sleep(900);

      const scenarios = [
        { name: 'home-light', action: `document.documentElement.dataset.theme = 'light';` },
        { name: 'home-dark', action: `document.querySelector('.theme-toggle-btn')?.click();` },
        { name: 'theater', action: `document.querySelector('.theme-toggle-btn')?.click(); Array.from(document.querySelectorAll('.rail-btn')).find(b => b.innerText.includes('剧场'))?.click();` },
        { name: 'ranking', action: `Array.from(document.querySelectorAll('.rail-btn')).find(b => b.innerText.includes('榜单'))?.click();` },
        { name: 'history', action: `Array.from(document.querySelectorAll('.rail-btn')).find(b => b.innerText.includes('历史'))?.click();` },
        { name: 'settings', action: `Array.from(document.querySelectorAll('.rail-btn')).find(b => b.innerText.includes('设置'))?.click();` },
        { name: 'relay', action: `Array.from(document.querySelectorAll('.rail-btn')).find(b => b.innerText.includes('伴机'))?.click();` },
      ];

      for (const sc of scenarios) {
        await evalJs(sc.action);
        await sleep(450);
        const metrics = await evalJs(DOM_AUDIT_EXPR);
        results.push({ viewport: vp.tag, view: sc.name, ...metrics });

        if (SCREENSHOT_DIR && (sc.name === 'home-light' || sc.name === 'home-dark' || sc.name === 'settings')) {
          const shot = await cdp.send('Page.captureScreenshot', { format: 'png' });
          fs.writeFileSync(path.join(SCREENSHOT_DIR, `desktop-${vp.tag}-${sc.name}.png`), Buffer.from(shot.data, 'base64'));
        }

        assert.equal(metrics.rootOverflowX, 0, `[desktop ${vp.tag} ${sc.name}] 横向溢出 ${metrics.rootOverflowX}px: ${JSON.stringify(metrics.overflowXSample)}`);
        assert.equal(metrics.railOverflowY, 0, `[desktop ${vp.tag} ${sc.name}] 左侧导航栏纵向溢出 ${metrics.railOverflowY}px`);
        assert.equal(metrics.brokenImagesCount, 0, `[desktop ${vp.tag} ${sc.name}] 存在裂图: ${JSON.stringify(metrics.brokenImages)}`);
        assert.equal(metrics.rawNullTexts.length, 0, `[desktop ${vp.tag} ${sc.name}] 暴露原始空值: ${JSON.stringify(metrics.rawNullTexts)}`);
        assert.equal(metrics.wrappedButtons.length, 0, `[desktop ${vp.tag} ${sc.name}] 存在异常折行按钮: ${JSON.stringify(metrics.wrappedButtons)}`);
        assert.equal(metrics.clickableDivsSample.length, 0, `[desktop ${vp.tag} ${sc.name}] 存在无语义裸点击 div: ${JSON.stringify(metrics.clickableDivsSample)}`);
        assert.ok(metrics.scrollContainerCount <= 2, `[desktop ${vp.tag} ${sc.name}] 滚动容器过多 (${metrics.scrollContainerCount}): ${JSON.stringify(metrics.scrollContainers)}`);
        assert.ok(metrics.primaryBtnCount <= 2, `[desktop ${vp.tag} ${sc.name}] 主实心按钮过多 (${metrics.primaryBtnCount})`);
      }
    }

    assert.equal(consoleErrors.length, 0, `桌面端控制台存在报错: ${consoleErrors.join('; ')}`);
    assert.equal(networkErrors.length, 0, `桌面端网络存在异常: ${networkErrors.join('; ')}`);
    console.log(`[PASS] desktop audit:ui passed across ${results.length} dual-viewport checks (0 console/network errors, 0 overflow, 0 broken images, 0 clickable divs, 0 rail clip).`);
  } finally {
    cdp?.close();
    if (chrome.exitCode === null) {
      chrome.kill();
      await Promise.race([
        new Promise((resolve) => chrome.once('exit', resolve)),
        sleep(1500),
      ]);
    }
    staticSrv.close();
    bridgeSrv.close();
    try {
      fs.rmSync(profileDir, { recursive: true, force: true, maxRetries: 3, retryDelay: 200 });
    } catch {
      // Windows 无头浏览器退出后偶发临时目录短暂文件锁，忽略非关键清理异常
    }
  }
}

runAudit().catch((err) => {
  console.error('[FAIL] desktop audit:ui:', err.message);
  process.exit(1);
});
