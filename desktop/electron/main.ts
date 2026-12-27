// SPDX-License-Identifier: GPL-3.0-only
import { type ChildProcess, spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { app, BrowserWindow, ipcMain, Menu, nativeImage, protocol, shell, Tray } from 'electron';
import {
  checkDesktopUpdate,
  CURRENT_VERSION_CODE,
  type DesktopUpdateInfo,
  downloadDesktopInstaller,
} from './updater';

const APP_SCHEME = 'hongguo-app';
const APP_ORIGIN = `${APP_SCHEME}://local`;
const APP_ENTRY_URL = `${APP_ORIGIN}/index.html`;
const BRIDGE_TOKEN_ENV = 'HONGGUO_BRIDGE_TOKEN';

export interface BridgeSpawnSpec {
  args: string[];
  env: NodeJS.ProcessEnv;
}

/** 构造桥接子进程启动参数：认证令牌仅通过环境变量传递，绝不暴露在命令行 argv 中。 */
export function buildBridgeSpawnSpec(options: {
  bridgeJar: string;
  ffmpegBin: string;
  dataDir: string;
  token: string;
  isPackaged: boolean;
  baseEnv?: NodeJS.ProcessEnv;
  relayPort?: number;
}): BridgeSpawnSpec {
  const relayPort = options.relayPort ?? 46521;
  const args = [
    '-Xms64m',
    '-Xmx512m',
    '-jar',
    options.bridgeJar,
    '--port=0',
    `--ffmpeg=${options.ffmpegBin}`,
    `--data-dir=${options.dataDir}`,
    `--relay-port=${relayPort}`,
  ];
  const env: NodeJS.ProcessEnv = {
    ...(options.baseEnv ?? process.env),
    [BRIDGE_TOKEN_ENV]: options.token,
  };
  if (options.isPackaged) delete env.VITE_DEV_SERVER_URL;
  return { args, env };
}

export function isTrustedRendererOrigin(origin: string, devServerUrl?: string): boolean {
  if (!origin) return false;
  let parsed: URL;
  try {
    parsed = new URL(origin);
  } catch {
    return false;
  }
  if (devServerUrl) {
    try {
      const dev = new URL(devServerUrl);
      return dev.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(dev.hostname) &&
        parsed.origin === dev.origin;
    } catch {
      return false;
    }
  }
  return parsed.protocol === `${APP_SCHEME}:` && parsed.hostname.toLowerCase() === 'local';
}

export function isTrustedRendererUrl(
  url: string,
  options: { devServerUrl?: string; entryPath?: string; platform?: NodeJS.Platform } = {},
): boolean {
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    return false;
  }
  if (options.devServerUrl) {
    try {
      const dev = new URL(options.devServerUrl);
      return dev.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(dev.hostname) &&
        parsed.origin === dev.origin;
    } catch {
      return false;
    }
  }
  if (parsed.protocol === `${APP_SCHEME}:`) {
    return parsed.hostname.toLowerCase() === 'local' && parsed.pathname === '/index.html';
  }
  if (parsed.protocol === 'file:' && options.entryPath) {
    try {
      const clean = new URL(parsed.href);
      clean.search = '';
      clean.hash = '';
      const actual = path.resolve(fileURLToPath(clean));
      const expected = path.resolve(options.entryPath);
      const platform = options.platform ?? process.platform;
      return platform === 'win32'
        ? actual.toLowerCase() === expected.toLowerCase()
        : actual === expected;
    } catch {
      return false;
    }
  }
  return false;
}

export function isPermissionAllowed(
  permission: string,
  requestingOrigin: string | undefined,
  options: {
    isMainContents: boolean;
    contentsUrl: string;
    devServerUrl?: string;
    entryPath?: string;
    platform?: NodeJS.Platform;
  },
): boolean {
  if (!options.isMainContents || permission !== 'fullscreen') return false;
  if (!isTrustedRendererUrl(options.contentsUrl, options)) return false;
  if (!requestingOrigin) return true;
  return isTrustedRendererOrigin(requestingOrigin, options.devServerUrl);
}

// 注册打包版渲染进程专用安全协议，替代 file:// 以提供显式 Origin 并彻底杜绝 Origin: null 风险。
protocol.registerSchemesAsPrivileged([
  {
    scheme: APP_SCHEME,
    privileges: {
      standard: true,
      secure: true,
      supportFetchAPI: true,
      corsEnabled: true,
    },
  },
]);

const STATIC_MIME_TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
};

let mainWin: BrowserWindow | null = null;
let tray: Tray | null = null;
let bridgeProc: ChildProcess | null = null;
const liveBridgeProcs = new Set<ChildProcess>();
let bridgeStopPromise: Promise<void> | null = null;
let bridgeConfig: { baseUrl: string; token: string } | null = null;
let isQuitting = false;
let quitFlushDone = false;
let quitFlowInFlight = false;
let miniMode = false;
let normalBounds: Electron.Rectangle | null = null;
let revealTimer: ReturnType<typeof setTimeout> | null = null;
let cancelReveal: (() => void) | null = null;
let updateStartupTimer: ReturnType<typeof setTimeout> | null = null;
let updatePollInterval: ReturnType<typeof setInterval> | null = null;

let latestAvailable: DesktopUpdateInfo | null = null;
let updateCheckInFlight = false;
let updateDownloadInFlight = false;

function resolveResourcePath(...segments: string[]): string {
  if (app.isPackaged) {
    return path.join(process.resourcesPath, ...segments);
  }
  const desktopRoot = path.resolve(__dirname, '..');
  return path.join(desktopRoot, 'resources', ...segments);
}

function resolveIconPath(): string {
  if (app.isPackaged) {
    return path.join(process.resourcesPath, 'app-icon.png');
  }
  return path.join(path.resolve(__dirname, '..'), 'build-assets', 'app-icon.png');
}

function stateFilePath(): string {
  return path.join(app.getPath('userData'), 'updater-state.json');
}

async function readHighWaterVersion(): Promise<number> {
  try {
    const raw = await fsp.readFile(stateFilePath(), 'utf8');
    const parsed = JSON.parse(raw) as { highWaterVersion?: number };
    const v = Number(parsed.highWaterVersion ?? CURRENT_VERSION_CODE);
    return Number.isInteger(v) && v >= CURRENT_VERSION_CODE ? v : CURRENT_VERSION_CODE;
  } catch {
    return CURRENT_VERSION_CODE;
  }
}

async function writeHighWaterVersion(ver: number): Promise<void> {
  const file = stateFilePath();
  await fsp.mkdir(path.dirname(file), { recursive: true });
  await fsp.writeFile(file + '.tmp', JSON.stringify({ highWaterVersion: ver }), 'utf8');
  await fsp.rename(file + '.tmp', file);
}

function sendUpdateEvent(payload: unknown): void {
  if (mainWin && !mainWin.isDestroyed()) {
    mainWin.webContents.send('updater:event', payload);
  }
}

function startBridgeProcess(): Promise<{ baseUrl: string; token: string }> {
  return new Promise((resolve, reject) => {
    const javaExeName = app.isPackaged ? 'javaw.exe' : 'java.exe';
    const javaBin = resolveResourcePath('jre', 'bin', javaExeName);
    const bridgeJar = resolveResourcePath('bridge', 'desktop-bridge-all.jar');
    const ffmpegBin = resolveResourcePath('ffmpeg', 'ffmpeg.exe');
    const token = crypto.randomBytes(24).toString('hex');
    const dataDir = path.join(app.getPath('userData'), 'bridge-data');

    if (!fs.existsSync(javaBin) || !fs.existsSync(bridgeJar)) {
      reject(new Error(`桌面后端运行组件缺失: ${javaBin} / ${bridgeJar}`));
      return;
    }

    const { args, env } = buildBridgeSpawnSpec({
      bridgeJar,
      ffmpegBin,
      dataDir,
      token,
      isPackaged: app.isPackaged,
    });
    const proc = spawn(javaBin, args, {
      env,
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true,
    });
    bridgeProc = proc;
    quitFlushDone = false;
    liveBridgeProcs.add(proc);
    proc.once('exit', () => liveBridgeProcs.delete(proc));
    proc.once('close', () => liveBridgeProcs.delete(proc));

    let ready = false;
    let probing = false;
    let buffer = '';
    const timer = setTimeout(() => fail(new Error('后端桥接服务启动超时')), 25000);
    function fail(error: Error) {
      clearTimeout(timer);
      if (!ready) reject(error);
    }
    proc.stdin.on('error', fail);
    proc.on('error', fail);
    proc.stderr.resume();
    proc.stdout.on('data', (chunk: Buffer) => {
      if (probing) return;
      buffer += chunk.toString('utf8');
      if (buffer.length > 65536) return fail(new Error('后端握手数据过长'));
      const lines = buffer.split(/\r?\n/);
      buffer = lines.pop() ?? '';
      for (const line of lines) {
        if (!line.trim().startsWith('{')) continue;
        probing = true;
        try {
          const info = JSON.parse(line);
          if (info.ready !== true || info.token !== token || !Number.isInteger(info.port) || info.port < 1 || info.port > 65535)
            throw new Error('后端握手无效');
          const baseUrl = 'http://127.0.0.1:' + info.port;
          void fetch(baseUrl + '/api/health', {
            headers: { 'X-Bridge-Token': token }, redirect: 'error', signal: AbortSignal.timeout(15000),
          }).then(async res => {
            const status = await res.json() as { ok: boolean; state: string };
            if (!res.ok || !status.ok || status.state !== 'ready' || bridgeProc !== proc || bridgeStopPromise || isQuitting)
              throw new Error('本地服务未就绪');
            clearTimeout(timer);
            ready = true;
            resolve({ baseUrl, token });
          }).catch(fail);
        } catch {
          fail(new Error('后端握手失败'));
        }
        break;
      }
    });

    proc.once('close', () => {
      fail(new Error('桌面后端服务退出'));
      if (bridgeProc !== proc) return;
      bridgeProc = bridgeConfig = null;
      if (ready && !isQuitting && !bridgeStopPromise) {
        // 让页面重新取得密钥并从本地进度恢复，连续故障等待手动重试。
        if (mainWin && !mainWin.isDestroyed()) mainWin.webContents.send('bridge:lost', consumeRestart());
      }
    });
  });
}

let lastRestart = -Infinity;
function consumeRestart() {
  const now = Date.now();
  if (now - lastRestart < 60000) return false;
  lastRestart = now;
  return true;
}

let starting: ReturnType<typeof startBridgeProcess> | null = null;
async function ensureBridge() {
  if (bridgeStopPromise) await bridgeStopPromise;
  if (isQuitting) throw new Error('正在退出');
  if (bridgeConfig) return bridgeConfig;
  if (!starting) {
    starting = (async () => {
      for (let attempt = 0; ; attempt++) {
        try {
          const config = await startBridgeProcess();
          if (isQuitting || !bridgeProc || bridgeStopPromise) throw new Error('服务启动已取消');
          bridgeConfig = config;
          return config;
        } catch (error) {
          await stopBridgeProcess();
          if (attempt || isQuitting || !consumeRestart()) throw error;
        }
      }
    })().finally(() => { starting = null; });
  }
  return starting;
}

function stopBridgeProcess(): Promise<void> {
  if (bridgeStopPromise) return bridgeStopPromise;
  const proc = bridgeProc;
  bridgeConfig = null;
  if (!proc) return Promise.resolve();
  bridgeStopPromise = new Promise<void>(resolve => {
    let settled = false;
    let timer: NodeJS.Timeout | null = null;
    let hardTimer: NodeJS.Timeout | null = null;
    const done = () => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      if (hardTimer) clearTimeout(hardTimer);
      if (bridgeProc === proc) bridgeProc = null;
      resolve();
    };
    // stdin EOF 触发 Kotlin 清理。超时才按当前子进程 PID 回收整棵树，并设硬截止避免阻塞退出。
    timer = setTimeout(() => {
      if (!proc.pid || proc.exitCode !== null || bridgeProc !== proc) return;
      const killer = spawn(path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'taskkill.exe'),
        ['/PID', String(proc.pid), '/T', '/F'], { windowsHide: true, stdio: 'ignore', timeout: 4000 });
      const fallback = () => { if (bridgeProc === proc && proc.exitCode === null) proc.kill(); };
      killer.once('error', fallback);
      killer.once('close', fallback);
    }, 8000);
    hardTimer = setTimeout(done, 13000);
    proc.once('close', done);
    try {
      proc.stdin?.end();
    } catch {
      proc.kill();
      done();
    }
  }).finally(() => { bridgeStopPromise = null; });
  return bridgeStopPromise;
}

export function killProcessTreeSync(
  proc: Pick<ChildProcess, 'pid' | 'exitCode' | 'signalCode' | 'stdin' | 'kill'>,
  options: {
    platform?: NodeJS.Platform;
    systemRoot?: string;
    runTaskkill?: (exe: string, args: string[]) => void;
  } = {},
): void {
  if (proc.exitCode !== null || proc.signalCode !== null) return;
  try {
    proc.stdin?.end();
  } catch {
    // ignore
  }
  const platform = options.platform ?? process.platform;
  if (platform === 'win32' && proc.pid) {
    const exe = path.join(options.systemRoot || process.env.SystemRoot || 'C:\\Windows', 'System32', 'taskkill.exe');
    const args = ['/PID', String(proc.pid), '/T', '/F'];
    try {
      if (options.runTaskkill) {
        options.runTaskkill(exe, args);
      } else {
        spawnSync(exe, args, { windowsHide: true, stdio: 'ignore', timeout: 3000 });
      }
    } catch {
      // 回退到直接结束子进程
    }
  }
  if (proc.exitCode === null && proc.signalCode === null) {
    try {
      proc.kill('SIGKILL');
    } catch {
      // 进程已退出
    }
  }
}

function killLingeringBridgeProcsSync(): void {
  for (const proc of Array.from(liveBridgeProcs)) {
    killProcessTreeSync(proc);
    liveBridgeProcs.delete(proc);
  }
  if (bridgeProc) {
    killProcessTreeSync(bridgeProc);
    bridgeProc = null;
  }
  bridgeConfig = null;
}

function triggerRendererFlush(): Promise<void> {
  if (quitFlushDone) return Promise.resolve();
  quitFlushDone = true;
  if (!mainWin || mainWin.isDestroyed()) return Promise.resolve();
  try {
    mainWin.webContents.send('win:hidden');
  } catch {
    return Promise.resolve();
  }
  if (!bridgeProc) return Promise.resolve();
  // 给渲染进程短暂窗口把播放进度（POST /api/account/progress）与暂停状态落盘，再停桥接。
  return new Promise<void>(resolve => setTimeout(resolve, 250));
}

function requestAppQuit(fromTray = false): void {
  if (quitFlowInFlight) return;
  isQuitting = true;
  cancelReveal?.();
  if (fromTray && mainWin && !mainWin.isDestroyed()) {
    quitFlowInFlight = true;
    void triggerRendererFlush()
      .then(() => stopBridgeProcess())
      .finally(() => {
        quitFlowInFlight = false;
        app.quit();
      });
    return;
  }
  app.quit();
}

async function performUpdateCheck(manual: boolean): Promise<void> {
  if (updateCheckInFlight || updateDownloadInFlight) {
    if (manual) {
      sendUpdateEvent({
        status: updateDownloadInFlight ? 'downloading' : 'checking',
        message: updateDownloadInFlight ? '正在下载更新，请稍候…' : '正在检查更新，请稍候…',
      });
    }
    return;
  }
  updateCheckInFlight = true;
  const hadAvailable = latestAvailable !== null;
  if (manual) {
    latestAvailable = null;
    sendUpdateEvent({ status: 'checking', message: '正在连接服务器检查最新版本…' });
  }
  try {
    const highWater = await readHighWaterVersion();
    const update = await checkDesktopUpdate(highWater);
    if (update) {
      await writeHighWaterVersion(Math.max(highWater, update.versionCode));
      latestAvailable = update;
      sendUpdateEvent({
        status: 'available',
        message: `发现新版本 v${update.versionName}`,
        update: {
          versionCode: update.versionCode,
          versionName: update.versionName,
          notes: update.notes,
          size: update.installer.size,
        },
      });
    } else {
      latestAvailable = null;
      if (manual || hadAvailable) {
        sendUpdateEvent({ status: 'latest', message: manual ? '当前已是最新版本' : '' });
      }
    }
  } catch (err) {
    if (manual) {
      sendUpdateEvent({
        status: 'error',
        message: err instanceof Error ? err.message : '检查更新失败',
      });
    }
  } finally {
    updateCheckInFlight = false;
  }
}

async function performUpdateDownloadAndInstall(): Promise<void> {
  if (isQuitting || !latestAvailable || updateCheckInFlight || updateDownloadInFlight) return;
  updateDownloadInFlight = true;
  const target = latestAvailable;
  sendUpdateEvent({ status: 'downloading', progress: 0, message: `正在下载 v${target.versionName} (0%)…` });
  try {
    const cacheDir = path.join(app.getPath('userData'), 'updates');
    const exePath = await downloadDesktopInstaller(target, cacheDir, (pct) => {
      sendUpdateEvent({
        status: 'downloading',
        progress: pct,
        message: `正在下载 v${target.versionName} (${pct}%)…`,
      });
    });
    sendUpdateEvent({ status: 'ready', message: '下载完成并校验通过，即将启动安装向导…' });
    if (!isQuitting) await launchInstallerAndQuit(exePath);
  } catch (err) {
    if (isQuitting) return;
    sendUpdateEvent({
      status: 'error',
      message: err instanceof Error ? err.message : '下载安装包失败',
    });
  } finally {
    updateDownloadInFlight = false;
  }
}

async function launchInstallerAndQuit(exePath: string): Promise<void> {
  if (!fs.existsSync(exePath)) {
    throw new Error('安装程序文件不存在，请重试下载');
  }
  // 先触发渲染进程进度落盘，再彻底停止本地桥接与 FFmpeg 子进程，释放安装目录内的 Windows 文件锁，避免 NSIS 覆盖失败。
  await triggerRendererFlush();
  await stopBridgeProcess();

  // 优先走 ShellExecuteEx（shell.openPath）以原生支持 Program Files 目录的 UAC 提权安装，失败再回退 detached spawn。
  try {
    const openErr = await shell.openPath(exePath);
    if (openErr) {
      await new Promise<void>((resolve, reject) => {
        let settled = false;
        const child = spawn(exePath, [], { detached: true, stdio: 'ignore' });
        child.once('exit', code => {
          if (!settled && code !== 0) {
            settled = true;
            reject(new Error(`安装器启动后异常退出，请重试（${code} / ${openErr}）`));
          }
        });
        child.once('error', (err) => {
          if (!settled) {
            settled = true;
            reject(new Error(`无法启动安装器，请检查系统权限后重试（${openErr}; ${err.message}）`));
          }
        });
        child.once('spawn', () => setTimeout(() => {
          if (!settled) {
            settled = true;
            child.unref();
            resolve();
          }
        }, 1000));
      });
    }
  } catch (err) {
    // 若用户取消 UAC 或安装器启动失败，立即通知渲染进程并恢复后台桥接，避免界面停留在断连状态。
    if (!isQuitting) {
      void ensureBridge().catch(() => {});
      if (mainWin && !mainWin.isDestroyed()) {
        mainWin.webContents.send('bridge:lost', consumeRestart());
      }
    }
    throw err;
  }
  isQuitting = true;
  app.quit();
}

const distDir = path.resolve(__dirname, '..', 'dist');
const entry = path.join(distDir, 'index.html');
const devUrl = !app.isPackaged ? process.env.VITE_DEV_SERVER_URL : undefined;

function registerAppProtocol(): void {
  protocol.handle(APP_SCHEME, async (request) => {
    if (request.method !== 'GET' && request.method !== 'HEAD') {
      return new Response('Method Not Allowed', { status: 405 });
    }
    let parsed: URL;
    try {
      parsed = new URL(request.url);
    } catch {
      return new Response('Bad Request', { status: 400 });
    }
    if (parsed.protocol !== `${APP_SCHEME}:` || parsed.hostname.toLowerCase() !== 'local') {
      return new Response('Forbidden', { status: 403 });
    }
    let decodedPath: string;
    try {
      decodedPath = decodeURIComponent(parsed.pathname);
    } catch {
      return new Response('Bad Request', { status: 400 });
    }
    if (decodedPath.includes('\0') || decodedPath.includes('\\')) {
      return new Response('Forbidden', { status: 403 });
    }
    const rel = decodedPath === '/' ? 'index.html' : decodedPath.replace(/^\/+/, '');
    const resolved = path.resolve(distDir, rel);
    const relCheck = path.relative(distDir, resolved);
    if (relCheck.startsWith('..') || path.isAbsolute(relCheck)) {
      return new Response('Forbidden', { status: 403 });
    }
    try {
      const stat = await fsp.stat(resolved);
      if (!stat.isFile()) return new Response('Not Found', { status: 404 });
      const contentType = STATIC_MIME_TYPES[path.extname(resolved).toLowerCase()] ?? 'application/octet-stream';
      const headers = {
        'Content-Type': contentType,
        'Content-Length': String(stat.size),
        'X-Content-Type-Options': 'nosniff',
      };
      if (request.method === 'HEAD') {
        return new Response(null, { status: 200, headers });
      }
      const data = await fsp.readFile(resolved);
      return new Response(data, { status: 200, headers });
    } catch {
      return new Response('Not Found', { status: 404 });
    }
  });
}

function trusted(url: string): boolean {
  return isTrustedRendererUrl(url, { devServerUrl: devUrl, entryPath: entry });
}
function authorize(event: Electron.IpcMainEvent | Electron.IpcMainInvokeEvent) {
  const frame = event.senderFrame;
  return !!frame && event.sender === mainWin?.webContents && frame === event.sender.mainFrame && trusted(frame.url);
}

let wasMaximized = false;
function createWindow(): void {
  const icon = nativeImage.createFromPath(resolveIconPath());
  mainWin = new BrowserWindow({
    width: 1280,
    height: 800,
    minWidth: 360,
    minHeight: 540,
    show: false,
    frame: false,
    backgroundColor: '#f6f7f8',
    title: '红果短剧电脑版',
    icon: icon.isEmpty() ? undefined : icon,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  // 等待首帧主题渲染完成后再显示窗口，避免亮白模式下冷启动先黑闪一下；窗口隐藏/关闭/二次唤起时立刻清理兜底定时器。
  let shownOnce = false;
  const clearRevealTimer = () => {
    if (revealTimer) {
      clearTimeout(revealTimer);
      revealTimer = null;
    }
  };
  const markRevealed = () => {
    shownOnce = true;
    clearRevealTimer();
  };
  cancelReveal = markRevealed;
  const revealWindow = () => {
    if (shownOnce || !mainWin || mainWin.isDestroyed()) {
      clearRevealTimer();
      return;
    }
    markRevealed();
    mainWin.show();
  };
  mainWin.once('ready-to-show', revealWindow);
  mainWin.on('show', markRevealed);
  mainWin.on('hide', markRevealed);
  mainWin.on('closed', markRevealed);
  clearRevealTimer();
  revealTimer = setTimeout(revealWindow, 2500);

  const contents = mainWin.webContents;
  contents.setWindowOpenHandler(() => ({ action: 'deny' }));
  contents.on('will-navigate', event => event.preventDefault());
  contents.on('will-redirect', event => event.preventDefault());
  contents.on('will-attach-webview', event => event.preventDefault());
  contents.session.setPermissionCheckHandler((web, permission, requestingOrigin) =>
    isPermissionAllowed(permission, requestingOrigin, {
      isMainContents: web === contents,
      contentsUrl: web ? web.getURL() : '',
      devServerUrl: devUrl,
      entryPath: entry,
    }),
  );
  contents.session.setPermissionRequestHandler((web, permission, callback) => {
    callback(
      isPermissionAllowed(permission, undefined, {
        isMainContents: web === contents,
        contentsUrl: web.getURL(),
        devServerUrl: devUrl,
        entryPath: entry,
      }),
    );
  });
  contents.on('render-process-gone', () => {
    if (!isQuitting) void stopBridgeProcess().then(() => {
      if (!isQuitting && !contents.isDestroyed()) contents.reload();
    });
  });

  if (devUrl) {
    if (!trusted(devUrl)) throw new Error('开发服务器必须位于本机');
    void mainWin.loadURL(devUrl);
  } else {
    void mainWin.loadURL(APP_ENTRY_URL);
  }

  mainWin.on('close', (ev) => {
    markRevealed();
    if (!isQuitting && tray) {
      ev.preventDefault();
      if (!mainWin?.isDestroyed()) mainWin?.webContents.send('win:hidden');
      mainWin?.hide();
    }
  });
}

function createTray(): void {
  const icon = nativeImage.createFromPath(resolveIconPath());
  if (icon.isEmpty()) return;
  tray = new Tray(icon.resize({ width: 16, height: 16 }));
  tray.setToolTip('红果短剧电脑版');
  tray.setContextMenu(
    Menu.buildFromTemplate([
      {
        label: '显示主窗口',
        click: () => {
          mainWin?.show();
          mainWin?.focus();
        },
      },
      {
        label: '检查更新',
        click: () => {
          mainWin?.show();
          void performUpdateCheck(true);
        },
      },
      { type: 'separator' },
      {
        label: '退出红果短剧',
        click: () => {
          requestAppQuit(true);
        },
      },
    ]),
  );
  tray.on('click', () => {
    if (mainWin?.isVisible()) mainWin.focus();
    else mainWin?.show();
  });
}

// 启用 Windows 平台 HEVC 硬件解码与 GPU 光栅化，支持 1080P HEVC 零转码硬解直出。
app.commandLine.appendSwitch('enable-features', 'PlatformHEVCDecoderSupport');
app.commandLine.appendSwitch('enable-gpu-rasterization');

const primary = app.requestSingleInstanceLock();
if (!primary) app.quit();
app.on('second-instance', () => {
  cancelReveal?.();
  if (mainWin?.isMinimized()) mainWin.restore();
  mainWin?.show();
  mainWin?.focus();
});
if (primary) void app.whenReady().then(() => {
  registerAppProtocol();
  ipcMain.handle('bridge:config', event => {
    if (!authorize(event)) throw new Error('拒绝未授权页面');
    return ensureBridge();
  });
  ipcMain.on('win:minimize', event => { if (authorize(event)) mainWin?.minimize(); });
  ipcMain.on('win:maximize', event => {
    if (!authorize(event)) return;
    if (!mainWin) return;
    if (mainWin.isMaximized()) mainWin.unmaximize();
    else mainWin.maximize();
  });
  ipcMain.on('win:close', event => {
    if (!authorize(event)) return;
    cancelReveal?.();
    if (tray) {
      if (mainWin && !mainWin.isDestroyed()) mainWin.webContents.send('win:hidden');
      mainWin?.hide();
    } else {
      requestAppQuit(false);
    }
  });
  ipcMain.handle('win:always-on-top', event => {
    if (!authorize(event)) return;
    if (!mainWin) return false;
    miniMode = !miniMode;
    if (miniMode) {
      wasMaximized = mainWin.isMaximized();
      normalBounds = mainWin.getNormalBounds();
      if (mainWin.isMaximized()) mainWin.unmaximize();
      mainWin.setAlwaysOnTop(true, 'floating');
      mainWin.setSize(400, 680);
    } else {
      mainWin.setAlwaysOnTop(false);
      if (normalBounds) mainWin.setBounds(normalBounds);
      if (wasMaximized) mainWin.maximize();
    }
    return miniMode;
  });
  ipcMain.on('updater:check', (event, manual: boolean) => {
    if (!authorize(event) || typeof manual !== 'boolean') return;
    void performUpdateCheck(Boolean(manual));
  });
  ipcMain.on('updater:install', event => {
    if (!authorize(event)) return;
    void performUpdateDownloadAndInstall();
  });

  createWindow();
  createTray();

  updateStartupTimer = setTimeout(() => void performUpdateCheck(false), 5000);
  updatePollInterval = setInterval(() => void performUpdateCheck(false), 30 * 60 * 1000);
});

app.on('before-quit', (ev) => {
  isQuitting = true;
  if (quitFlowInFlight) {
    ev.preventDefault();
    return;
  }
  if (bridgeProc) {
    ev.preventDefault();
    quitFlowInFlight = true;
    void triggerRendererFlush()
      .then(() => stopBridgeProcess())
      .finally(() => {
        quitFlowInFlight = false;
        app.quit();
      });
  }
});

app.on('will-quit', () => {
  if (updateStartupTimer) {
    clearTimeout(updateStartupTimer);
    updateStartupTimer = null;
  }
  if (updatePollInterval) {
    clearInterval(updatePollInterval);
    updatePollInterval = null;
  }
  cancelReveal?.();
  killLingeringBridgeProcsSync();
});
