// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import module from 'node:module';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

// 在纯 Node 单测中为 electron 模块提供轻量桩，以便直接测试 main.ts 导出的安全、环境变量令牌与退出清理逻辑。
const appHandlers = new Map();
const ipcHandlers = new Map();
const ipcListeners = new Map();
const privilegedSchemes = [];
const sessionPermissions = {
  checkHandler: null,
  requestHandler: null,
};
let trayMenuTemplate = null;
const sentRendererEvents = [];
let appQuitCalls = 0;

const fakeWebContents = {
  getURL: () => 'hongguo-app://local/index.html',
  send: (channel, payload) => sentRendererEvents.push({ channel, payload }),
  setWindowOpenHandler: () => {},
  on: () => {},
  isDestroyed: () => false,
  session: {
    setPermissionCheckHandler: (fn) => {
      sessionPermissions.checkHandler = fn;
    },
    setPermissionRequestHandler: (fn) => {
      sessionPermissions.requestHandler = fn;
    },
  },
};

class FakeBrowserWindow {
  constructor() {
    this.webContents = fakeWebContents;
  }
  once() {}
  on() {}
  isDestroyed() { return false; }
  isMinimized() { return false; }
  isMaximized() { return false; }
  isVisible() { return true; }
  show() {}
  hide() {}
  focus() {}
  restore() {}
  minimize() {}
  maximize() {}
  unmaximize() {}
  setAlwaysOnTop() {}
  setSize() {}
  getNormalBounds() { return { x: 0, y: 0, width: 1280, height: 800 }; }
  setBounds() {}
  loadURL() { return Promise.resolve(); }
}

class FakeTray {
  setToolTip() {}
  setContextMenu(menu) { trayMenuTemplate = menu; }
  on() {}
}

const prevResourcesPath = process.resourcesPath;
process.resourcesPath = path.resolve('resources');

globalThis.__hgElectronMock = {
  app: {
    isPackaged: true,
    commandLine: { appendSwitch: () => {} },
    requestSingleInstanceLock: () => true,
    whenReady: () => Promise.resolve(),
    getPath: () => path.resolve('.'),
    on: (event, fn) => {
      const list = appHandlers.get(event) ?? [];
      list.push(fn);
      appHandlers.set(event, list);
    },
    quit: () => { appQuitCalls++; },
  },
  BrowserWindow: FakeBrowserWindow,
  ipcMain: {
    handle: (ch, fn) => ipcHandlers.set(ch, fn),
    on: (ch, fn) => ipcListeners.set(ch, fn),
  },
  Menu: {
    buildFromTemplate: (tpl) => tpl,
  },
  nativeImage: {
    createFromPath: () => ({
      isEmpty: () => false,
      resize: () => ({}),
    }),
  },
  protocol: {
    registerSchemesAsPrivileged: (list) => privilegedSchemes.push(...list),
    handle: () => {},
  },
  shell: {
    openPath: async () => '',
  },
  Tray: FakeTray,
};

const hooks = module.registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === 'electron') {
      return { url: 'hg-mock://electron', shortCircuit: true };
    }
    if (specifier === './updater' && context.parentURL?.endsWith('/electron/main.ts')) {
      return nextResolve('./updater.ts', context);
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url === 'hg-mock://electron') {
      return {
        format: 'module',
        shortCircuit: true,
        source: `
          const m = globalThis.__hgElectronMock;
          export const { app, BrowserWindow, ipcMain, Menu, nativeImage, protocol, shell, Tray } = m;
          export default m;
        `,
      };
    }
    const result = nextLoad(url, context);
    if (url.endsWith('/electron/main.ts') && result.source) {
      const dir = path.dirname(fileURLToPath(url));
      const text = typeof result.source === 'string'
        ? result.source
        : Buffer.from(result.source).toString('utf8');
      return {
        ...result,
        source: `const __dirname = ${JSON.stringify(dir)};\n${text}`,
      };
    }
    return result;
  },
});

const mainMod = await import('../electron/main.ts');
// 等待 app.whenReady() 微任务完成窗口与托盘初始化
await new Promise((resolve) => setImmediate(resolve));

test.after(() => {
  // 触发 will-quit 清理周期定时器，避免阻塞 Node 测试进程退出
  for (const fn of appHandlers.get('will-quit') ?? []) fn();
  hooks.deregister();
  delete globalThis.__hgElectronMock;
  if (prevResourcesPath === undefined) delete process.resourcesPath;
  else process.resourcesPath = prevResourcesPath;
});

test('buildBridgeSpawnSpec 仅通过环境变量 HONGGUO_BRIDGE_TOKEN 传递令牌且不写入命令行 argv', () => {
  const token = 'a'.repeat(48);
  const packaged = mainMod.buildBridgeSpawnSpec({
    bridgeJar: 'C:\\app\\desktop-bridge-all.jar',
    ffmpegBin: 'C:\\app\\ffmpeg.exe',
    dataDir: 'C:\\Users\\demo\\bridge-data',
    token,
    isPackaged: true,
    baseEnv: { PATH: 'C:\\Windows', VITE_DEV_SERVER_URL: 'http://localhost:5173' },
  });

  assert.equal(packaged.env.HONGGUO_BRIDGE_TOKEN, token);
  assert.equal(packaged.env.VITE_DEV_SERVER_URL, undefined);
  assert.ok(!packaged.args.some((arg) => arg.includes('--token=') || arg.includes(token)), '命令行 argv 绝不能泄露令牌');
  assert.ok(packaged.args.includes('--port=0'));
  assert.ok(packaged.args.includes('--relay-port=46521'));

  const dev = mainMod.buildBridgeSpawnSpec({
    bridgeJar: 'bridge.jar',
    ffmpegBin: 'ffmpeg.exe',
    dataDir: 'data',
    token,
    isPackaged: false,
    baseEnv: { VITE_DEV_SERVER_URL: 'http://localhost:5173' },
  });
  assert.equal(dev.env.HONGGUO_BRIDGE_TOKEN, token);
  assert.equal(dev.env.VITE_DEV_SERVER_URL, 'http://localhost:5173');
});

test('isTrustedRendererUrl、isTrustedRendererOrigin 与 isPermissionAllowed 严格限制权限与来源', () => {
  const entryPath = path.resolve('dist', 'index.html');
  const fileUrl = pathToFileURL(entryPath).href;

  assert.equal(mainMod.isTrustedRendererUrl('hongguo-app://local/index.html', { entryPath }), true);
  assert.equal(mainMod.isTrustedRendererUrl('hongguo-app://local/other.html', { entryPath }), false);
  assert.equal(mainMod.isTrustedRendererUrl('https://evil.example/index.html', { entryPath }), false);
  assert.equal(mainMod.isTrustedRendererUrl('not a url', { entryPath }), false);
  assert.equal(mainMod.isTrustedRendererUrl(`${fileUrl}?x=1#hash`, { entryPath }), true);
  assert.equal(
    mainMod.isTrustedRendererUrl('http://localhost:5173/index.html', { devServerUrl: 'http://localhost:5173' }),
    true,
  );
  assert.equal(
    mainMod.isTrustedRendererUrl('http://evil.example:5173/index.html', { devServerUrl: 'http://localhost:5173' }),
    false,
  );

  assert.equal(mainMod.isTrustedRendererOrigin('hongguo-app://local'), true);
  assert.equal(mainMod.isTrustedRendererOrigin('hongguo-app://evil'), false);
  assert.equal(mainMod.isTrustedRendererOrigin('null'), false);
  assert.equal(mainMod.isTrustedRendererOrigin('http://localhost:5173', 'http://localhost:5173'), true);

  assert.equal(
    mainMod.isPermissionAllowed('fullscreen', 'hongguo-app://local', {
      isMainContents: true,
      contentsUrl: 'hongguo-app://local/index.html',
      entryPath,
    }),
    true,
  );
  assert.equal(
    mainMod.isPermissionAllowed('media', 'hongguo-app://local', {
      isMainContents: true,
      contentsUrl: 'hongguo-app://local/index.html',
      entryPath,
    }),
    false,
  );
  assert.equal(
    mainMod.isPermissionAllowed('fullscreen', 'https://evil.example', {
      isMainContents: true,
      contentsUrl: 'hongguo-app://local/index.html',
      entryPath,
    }),
    false,
  );
  assert.equal(
    mainMod.isPermissionAllowed('fullscreen', 'hongguo-app://local', {
      isMainContents: false,
      contentsUrl: 'hongguo-app://local/index.html',
      entryPath,
    }),
    false,
  );
});

test('Electron 主进程注册了匹配的 setPermissionCheckHandler/setPermissionRequestHandler 且保留 hongguo-app 协议与托盘退出链路', async () => {
  assert.equal(privilegedSchemes.length, 1);
  assert.equal(privilegedSchemes[0].scheme, 'hongguo-app');
  assert.equal(typeof sessionPermissions.checkHandler, 'function');
  assert.equal(typeof sessionPermissions.requestHandler, 'function');

  assert.equal(sessionPermissions.checkHandler(fakeWebContents, 'fullscreen', 'hongguo-app://local'), true);
  assert.equal(sessionPermissions.checkHandler(fakeWebContents, 'notifications', 'hongguo-app://local'), false);
  assert.equal(sessionPermissions.checkHandler(null, 'fullscreen', 'hongguo-app://local'), false);
  assert.equal(sessionPermissions.checkHandler(fakeWebContents, 'fullscreen', 'https://evil.example'), false);

  let reqGranted = null;
  sessionPermissions.requestHandler(fakeWebContents, 'fullscreen', (ok) => { reqGranted = ok; });
  assert.equal(reqGranted, true);
  sessionPermissions.requestHandler(fakeWebContents, 'geolocation', (ok) => { reqGranted = ok; });
  assert.equal(reqGranted, false);

  const quitItem = Array.isArray(trayMenuTemplate)
    ? trayMenuTemplate.find((item) => item.label === '退出红果短剧')
    : null;
  assert.ok(quitItem && typeof quitItem.click === 'function', '托盘应存在退出菜单项');
  sentRendererEvents.length = 0;
  const beforeQuitCount = appQuitCalls;
  quitItem.click();
  // 托盘退出必须先触发 win:hidden 进度落盘事件，再执行 app.quit()
  assert.ok(sentRendererEvents.some((ev) => ev.channel === 'win:hidden'), '托盘退出必须先发送 win:hidden');
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(appQuitCalls, beforeQuitCount + 1);
});

test('killProcessTreeSync 对残留桥接子进程执行 stdin 关闭、Windows taskkill 树回收与 SIGKILL 兜底', () => {
  let stdinEnded = false;
  let taskkillCall = null;
  let killSignal = null;
  const lingeringProc = {
    pid: 43210,
    exitCode: null,
    signalCode: null,
    stdin: { end: () => { stdinEnded = true; } },
    kill: (sig) => { killSignal = sig; return true; },
  };
  mainMod.killProcessTreeSync(lingeringProc, {
    platform: 'win32',
    systemRoot: 'C:\\Windows',
    runTaskkill: (exe, args) => { taskkillCall = { exe, args }; },
  });
  assert.equal(stdinEnded, true);
  assert.deepEqual(taskkillCall, {
    exe: path.join('C:\\Windows', 'System32', 'taskkill.exe'),
    args: ['/PID', '43210', '/T', '/F'],
  });
  assert.equal(killSignal, 'SIGKILL');

  // 已退出进程不得误杀 PID
  let calledOnExited = false;
  mainMod.killProcessTreeSync(
    {
      pid: 99999,
      exitCode: 0,
      signalCode: null,
      stdin: { end: () => { calledOnExited = true; } },
      kill: () => { calledOnExited = true; return true; },
    },
    {
      platform: 'win32',
      runTaskkill: () => { calledOnExited = true; },
    },
  );
  assert.equal(calledOnExited, false);
});
