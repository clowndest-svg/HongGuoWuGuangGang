// SPDX-License-Identifier: GPL-3.0-only
import { contextBridge, ipcRenderer } from 'electron';

export interface BridgeConfig {
  baseUrl: string;
  token: string;
}

export interface UpdateEvent {
  status: 'checking' | 'available' | 'latest' | 'downloading' | 'ready' | 'error';
  message?: string;
  progress?: number;
  update?: {
    versionCode: number;
    versionName: string;
    notes: string;
    size: number;
  };
}

if (process.isMainFrame) contextBridge.exposeInMainWorld('hongguoDesktop', {
  getBridgeConfig: (): Promise<BridgeConfig> => ipcRenderer.invoke('bridge:config'),
  onBridgeLost: (listener: (retry: boolean) => void) => {
    const handler = (_: Electron.IpcRendererEvent, retry: boolean) => listener(retry === true);
    ipcRenderer.on('bridge:lost', handler);
    return () => ipcRenderer.removeListener('bridge:lost', handler);
  },
  windowMinimize: () => ipcRenderer.send('win:minimize'),
  windowToggleMaximize: () => ipcRenderer.send('win:maximize'),
  windowClose: () => ipcRenderer.send('win:close'),
  toggleAlwaysOnTop: (): Promise<boolean> => ipcRenderer.invoke('win:always-on-top'),
  checkUpdate: (manual: boolean) => ipcRenderer.send('updater:check', manual),
  installUpdate: () => ipcRenderer.send('updater:install'),
  onUpdateEvent: (listener: (ev: UpdateEvent) => void) => {
    const handler = (_: Electron.IpcRendererEvent, data: UpdateEvent) => listener(data);
    ipcRenderer.on('updater:event', handler);
    return () => ipcRenderer.removeListener('updater:event', handler);
  },
});
