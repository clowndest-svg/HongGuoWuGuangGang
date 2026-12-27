/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue';
  const component: DefineComponent<Record<string, unknown>, Record<string, unknown>, unknown>;
  export default component;
}

export interface DesktopBridgeGlobal {
  getBridgeConfig(): Promise<{ baseUrl: string; token: string }>;
  onBridgeLost(listener: (retry: boolean) => void): () => void;
  windowMinimize(): void;
  windowToggleMaximize(): void;
  windowClose(): void;
  onWindowHidden(listener: () => void): () => void;
  toggleAlwaysOnTop(): Promise<boolean>;
  checkUpdate(manual: boolean): void;
  installUpdate(): void;
  onUpdateEvent(
    listener: (ev: {
      status: 'checking' | 'available' | 'latest' | 'downloading' | 'ready' | 'error';
      message?: string;
      progress?: number;
      update?: { versionCode: number; versionName: string; notes: string; size: number };
    }) => void,
  ): () => void;
}

declare global {
  const __APP_VERSION__: string;
  interface Window {
    hongguoDesktop?: DesktopBridgeGlobal;
  }
}
