// SPDX-License-Identifier: GPL-3.0-only
/** 软件门户全站配置与数据类型定义，便于通过 apps.json 零代码扩容更多自研软件。 */

export type PlatformKey = 'tv' | 'desktop' | 'mobile';

export interface PlatformArtifactConfig {
  /** 端别唯一键 */
  key: PlatformKey;
  /** 展示标签 */
  label: string;
  /** 适配设备说明 */
  deviceSupport: string;
  /** 服务器最新包直链（始终硬链接到当前最新版，绝不留存旧包） */
  downloadUrl: string;
  /** 可选外部高速镜像直链（例如 GitHub Releases） */
  mirrorUrl?: string;
  /** 高速镜像按钮展示文案 */
  mirrorLabel?: string;
  /** 服务器签名更新清单地址，实时读取最新版本号、大小、更新说明与 SHA-256 */
  manifestUrl?: string;
  /** 当清单请求失败时的兜底版本号 */
  fallbackVersion: string;
  /** 兜底文件大小展示 */
  fallbackSizeText?: string;
  /** 安装步骤指引 */
  installSteps: string[];
  /** 核心功能亮点 */
  features: string[];
}

export interface PortalAppItem {
  /** URL 路由标识（如 hongguo） */
  id: string;
  /** 软件名称 */
  name: string;
  /** 副标题/定位 */
  subtitle: string;
  /** 软件分类标签 */
  category: string;
  /** 图标相对路径 */
  icon: string;
  /** 详细简介 */
  description: string;
  /** 全站亮点标签 */
  highlights: string[];
  /** 支持的各平台最新版安装包配置 */
  platforms: PlatformArtifactConfig[];
}

export interface PortalSiteConfig {
  /** 站点主标题 */
  title: string;
  /** 站点副标题 */
  tagline: string;
  /** 友情打赏配置（全自愿、不强制） */
  reward: {
    title: string;
    subtitle: string;
    qrImageUrl: string;
    notice: string;
  };
}

export interface PortalCatalogData {
  site: PortalSiteConfig;
  apps: PortalAppItem[];
}

export interface LiveManifestSummary {
  versionName: string;
  versionCode?: number;
  sizeBytes?: number;
  sha256?: string;
  notes?: string;
  mirrorUrl?: string;
  liveLoaded: boolean;
}
