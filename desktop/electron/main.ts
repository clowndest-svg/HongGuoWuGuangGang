// SPDX-License-Identifier: GPL-3.0-only
import { ChildProcess, spawn } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { app, BrowserWindow, ipcMain, Menu, nativeImage, Tray } from 'electron';
import {
  checkDesktopUpdate,
  CURRENT_VERSION_CODE,
  DesktopUpdateInfo,
  downloadDesktopInstaller,
} from './updater';

let mainWin: BrowserWindow | null = null;
let tray: Tray | null = null;
let bridgeProc: ChildProcess | null = null;
let bridgeStopPromise: Promise<void> | null = null;
let bridgeConfig: { baseUrl: string; token: string } | null = null;
let isQuitting = false;
let miniMode = false;
let normalBounds: Electron.Rectangle | null = null;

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

    const args = [
      '-Xms64m',
      '-Xmx512m',
      '-jar',
      bridgeJar,
      '--port=0',
      `--token=${token}`,
      `--ffmpeg=${ffmpegBin}`,
      `--data-dir=${dataDir}`,
      '--relay-port=46521',
    ];

    const env = { ...process.env };
    if (app.isPackaged) delete env.VITE_DEV_SERVER_URL;
    const proc = spawn(javaBin, args, {
      env,
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true,
    });
    bridgeProc = proc;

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
  latestAvailable = null;
  sendUpdateEvent({ status: 'checking', message: '正在连接服务器检查最新版本…' });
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
      sendUpdateEvent({ status: 'latest', message: manual ? '当前已是最新版本' : '' });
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
  // 安装器成功创建后才进入正常退出流程，失败时保留播放和本地服务。
  await new Promise<void>((resolve, reject) => {
    let settled = false;
    const child = spawn(exePath, [], { detached: true, stdio: 'ignore' });
    child.once('exit', code => {
      if (!settled && code !== 0) {
        settled = true;
        reject(new Error('安装器启动后异常退出，请重试（' + code + '）'));
      }
    });
    child.once('error', (err) => {
      if (!settled) {
        settled = true;
        reject(new Error('无法启动安装器，请检查系统权限后重试（' + err.message + '）'));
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
  app.quit();
}

const entry = path.join(__dirname, '..', 'dist', 'index.html');
const devUrl = !app.isPackaged ? process.env.VITE_DEV_SERVER_URL : undefined;
function trusted(url: string) {
  if (!devUrl) return url === pathToFileURL(entry).href;
  const dev = new URL(devUrl);
  return dev.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(dev.hostname) &&
    new URL(url).origin === dev.origin;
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
    frame: false,
    backgroundColor: '#0d0f14',
    title: '红果短剧电脑版',
    icon: icon.isEmpty() ? undefined : icon,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  const contents = mainWin.webContents;
  contents.setWindowOpenHandler(() => ({ action: 'deny' }));
  contents.on('will-navigate', event => event.preventDefault());
  contents.on('will-redirect', event => event.preventDefault());
  contents.on('will-attach-webview', event => event.preventDefault());
  contents.session.setPermissionRequestHandler((web, permission, callback) => {
    callback(web === contents && permission === 'fullscreen' && trusted(web.getURL()));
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
    void mainWin.loadFile(entry);
  }

  mainWin.on('close', (ev) => {
    if (!isQuitting && tray) {
      ev.preventDefault();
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
          isQuitting = true;
          app.quit();
        },
      },
    ]),
  );
  tray.on('click', () => {
    if (mainWin?.isVisible()) mainWin.focus();
    else mainWin?.show();
  });
}

const primary = app.requestSingleInstanceLock();
if (!primary) app.quit();
app.on('second-instance', () => {
  if (mainWin?.isMinimized()) mainWin.restore();
  mainWin?.show();
  mainWin?.focus();
});
if (primary) void app.whenReady().then(() => {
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
    if (tray) mainWin?.hide();
    else {
      isQuitting = true;
      app.quit();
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

  setTimeout(() => void performUpdateCheck(false), 5000);
  setInterval(() => void performUpdateCheck(false), 30 * 60 * 1000);
});

app.on('before-quit', (ev) => {
  isQuitting = true;
  if (bridgeProc) {
    ev.preventDefault();
    void stopBridgeProcess().finally(() => {
      app.quit();
    });
  }
});

app.on('will-quit', () => {
  void stopBridgeProcess();
});
