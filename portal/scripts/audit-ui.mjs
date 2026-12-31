// SPDX-License-Identifier: GPL-3.0-only
/**
 * 下载门户多端四视口（PC 1440×900 & 1280×720 + 移动 H5 375×812 & 430×932）自动化 DOM 与视觉体检门禁。
 * - 使用系统 Chrome/Edge CDP 实测列表页、详情页与打赏弹窗，零第三方依赖。
 * - 可选参数：`--screenshots <dir>` 输出实渲染 PNG 供视觉复核。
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
  '.jpeg': 'image/jpeg',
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

function startStaticServer(dir) {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const clean = decodeURIComponent((req.url || '/').split('?')[0]);
      if (clean.endsWith('/manifest.json')) {
        // 本地静态预览无线上 OTA 签名清单，返回 204 避免浏览器报静态资源 404，前端自动走 fallbackVersion。
        res.writeHead(204);
        res.end();
        return;
      }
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
  const overflowXEls = [];
  const rawNullTexts = [];
  const clickableDivs = [];
  let primaryBtnCount = 0;
  let rewardBtnCount = 0;

  for (const el of document.querySelectorAll('*')) {
    if (!visible(el)) continue;
    const s = getComputedStyle(el);
    const r = el.getBoundingClientRect();
    if (el.tagName === 'IMG' && (!el.complete || el.naturalWidth === 0)) {
      brokenImages.push(el.getAttribute('src') || el.outerHTML.slice(0, 80));
    }
    if (r.right > vw + 2 && s.position !== 'fixed' && r.width < vw * 1.5) {
      overflowXEls.push({ tag: el.tagName, cls: String(el.className).slice(0, 50), right: Math.round(r.right) });
    }
    if (el.tagName === 'BUTTON' || el.tagName === 'A') {
      const cls = String(el.className);
      if (/btn-primary/.test(cls)) primaryBtnCount++;
      if (/btn-reward/.test(cls)) rewardBtnCount++;
      if (el.tagName === 'BUTTON' && r.height > 54 && el.innerText.trim().length > 0 && el.innerText.trim().length <= 16 && !el.querySelector('svg,img')) {
        wrappedButtons.push({ text: el.innerText.trim().slice(0, 20), h: Math.round(r.height) });
      }
    }
    if ((el.tagName === 'DIV' || el.tagName === 'SPAN') && s.cursor === 'pointer' && !el.closest('button,a,[role="button"],input,select,label')) {
      const txt = el.innerText?.trim().slice(0, 20);
      if (txt && el.children.length <= 2) clickableDivs.push({ tag: el.tagName, text: txt });
    }
    if (el.childNodes.length === 1 && el.childNodes[0].nodeType === 3) {
      const text = el.childNodes[0].textContent.trim();
      if (text && /^(null|undefined|NaN|Invalid Date)$/i.test(text)) rawNullTexts.push(text);
    }
  }
  return {
    viewport: vw + 'x' + vh,
    rootOverflowX,
    primaryBtnCount,
    rewardBtnCount,
    brokenImagesCount: brokenImages.length,
    brokenImages: brokenImages.slice(0, 5),
    wrappedButtons: wrappedButtons.slice(0, 6),
    overflowXSample: overflowXEls.slice(0, 6),
    rawNullTexts: rawNullTexts.slice(0, 6),
    clickableDivsSample: clickableDivs.slice(0, 6),
  };
})()`;

async function sleep(ms) {
  await new Promise((r) => setTimeout(r, ms));
}

async function runAudit() {
  if (!fs.existsSync(path.join(DIST_DIR, 'index.html'))) {
    throw new Error('缺少 portal/dist/index.html，请先执行 npm run build');
  }
  if (SCREENSHOT_DIR) fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });

  const browserBin = findBrowser();
  const { server: staticSrv, port } = await startStaticServer(DIST_DIR);
  const cdpPort = 9622 + Math.floor(Math.random() * 400);
  const profileDir = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-portal-audit-'));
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
      { width: 1440, height: 900, mobile: false, tag: '1440x900' },
      { width: 1280, height: 720, mobile: false, tag: '1280x720' },
      { width: 375, height: 812, mobile: true, tag: '375x812' },
      { width: 430, height: 932, mobile: true, tag: '430x932' },
    ];
    const results = [];

    for (const vp of viewports) {
      await cdp.send('Emulation.setDeviceMetricsOverride', {
        width: vp.width,
        height: vp.height,
        deviceScaleFactor: 1,
        mobile: vp.mobile,
      });

      const routes = [
        { name: 'list', url: `http://127.0.0.1:${port}/#/` },
        { name: 'detail', url: `http://127.0.0.1:${port}/#/app/hongguo` },
      ];
      for (const route of routes) {
        await cdp.send('Page.navigate', { url: route.url });
        await sleep(750);
        const metrics = await evalJs(DOM_AUDIT_EXPR);
        results.push({ viewport: vp.tag, view: route.name, ...metrics });

        if (SCREENSHOT_DIR && (vp.tag === '1440x900' || vp.tag === '375x812')) {
          const shot = await cdp.send('Page.captureScreenshot', { format: 'png' });
          fs.writeFileSync(path.join(SCREENSHOT_DIR, `portal-${vp.tag}-${route.name}.png`), Buffer.from(shot.data, 'base64'));
        }

        assert.equal(metrics.rootOverflowX, 0, `[portal ${vp.tag} ${route.name}] 横向溢出 ${metrics.rootOverflowX}px: ${JSON.stringify(metrics.overflowXSample)}`);
        assert.equal(metrics.brokenImagesCount, 0, `[portal ${vp.tag} ${route.name}] 存在裂图: ${JSON.stringify(metrics.brokenImages)}`);
        assert.equal(metrics.rawNullTexts.length, 0, `[portal ${vp.tag} ${route.name}] 暴露原始空值: ${JSON.stringify(metrics.rawNullTexts)}`);
        assert.equal(metrics.wrappedButtons.length, 0, `[portal ${vp.tag} ${route.name}] 存在折行按钮: ${JSON.stringify(metrics.wrappedButtons)}`);
        assert.equal(metrics.clickableDivsSample.length, 0, `[portal ${vp.tag} ${route.name}] 存在裸点击 div: ${JSON.stringify(metrics.clickableDivsSample)}`);
        assert.ok(metrics.rewardBtnCount <= 1, `[portal ${vp.tag} ${route.name}] 存在重复打赏按钮 (${metrics.rewardBtnCount})`);
        assert.ok(metrics.primaryBtnCount <= 1, `[portal ${vp.tag} ${route.name}] 主实心按钮过多 (${metrics.primaryBtnCount})`);
      }

      // 检验打赏弹窗在当前视口下零溢出且图片完整
      await evalJs(`document.querySelector('.btn-reward')?.click();`);
      await sleep(300);
      const modalMetrics = await evalJs(DOM_AUDIT_EXPR);
      assert.equal(modalMetrics.rootOverflowX, 0, `[portal ${vp.tag} reward-modal] 横向溢出`);
      assert.equal(modalMetrics.brokenImagesCount, 0, `[portal ${vp.tag} reward-modal] 二维码裂图`);
      await evalJs(`document.querySelector('.close-btn')?.click();`);
      await sleep(150);
    }

    assert.equal(consoleErrors.length, 0, `门户控制台存在报错: ${consoleErrors.join('; ')}`);
    assert.equal(networkErrors.length, 0, `门户网络存在异常: ${networkErrors.join('; ')}`);
    console.log(`[PASS] portal audit:ui passed across ${results.length} multi-viewport checks + 4 modal checks (0 console/network errors, 0 overflow, 0 duplicate CTAs, 0 broken images).`);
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
    try {
      fs.rmSync(profileDir, { recursive: true, force: true, maxRetries: 3, retryDelay: 200 });
    } catch {
      // Windows 无头浏览器退出后偶发临时目录短暂文件锁，忽略非关键清理异常
    }
  }
}

runAudit().catch((err) => {
  console.error('[FAIL] portal audit:ui:', err.message);
  process.exit(1);
});
