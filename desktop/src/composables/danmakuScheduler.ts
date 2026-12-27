// SPDX-License-Identifier: GPL-3.0-only

export type DanmakuSizePreset = 'sm' | 'md' | 'lg';
export type DanmakuSpeedPreset = 'slow' | 'normal' | 'fast';
export type DanmakuAreaPreset = 'quarter' | 'half' | 'full';
export type DanmakuStylePreset = 'outline' | 'pill';

export interface DanmakuPrefs {
  size: DanmakuSizePreset;
  speed: DanmakuSpeedPreset;
  opacity: number;
  area: DanmakuAreaPreset;
  style: DanmakuStylePreset;
}

export const DEFAULT_DANMAKU_PREFS: DanmakuPrefs = {
  size: 'md',
  speed: 'normal',
  opacity: 0.92,
  area: 'half',
  style: 'outline',
};

const PREFS_KEY = 'hg_danmaku_prefs_v1';

export function loadDanmakuPrefs(): DanmakuPrefs {
  try {
    const raw = globalThis.localStorage?.getItem(PREFS_KEY);
    if (!raw) return { ...DEFAULT_DANMAKU_PREFS };
    const parsed = JSON.parse(raw) as Partial<DanmakuPrefs>;
    return {
      size: parsed.size === 'sm' || parsed.size === 'lg' ? parsed.size : 'md',
      speed: parsed.speed === 'slow' || parsed.speed === 'fast' ? parsed.speed : 'normal',
      opacity: typeof parsed.opacity === 'number' && parsed.opacity >= 0.3 && parsed.opacity <= 1
        ? Number(parsed.opacity.toFixed(2))
        : DEFAULT_DANMAKU_PREFS.opacity,
      area: parsed.area === 'quarter' || parsed.area === 'full' ? parsed.area : 'half',
      style: parsed.style === 'pill' ? 'pill' : 'outline',
    };
  } catch {
    return { ...DEFAULT_DANMAKU_PREFS };
  }
}

export function saveDanmakuPrefs(prefs: DanmakuPrefs): void {
  try {
    globalThis.localStorage?.setItem(PREFS_KEY, JSON.stringify(prefs));
  } catch {
    // 忽略受限存储环境异常
  }
}

export interface DanmakuMetrics {
  fontSizePx: number;
  lineHeightPx: number;
  topOffsetPx: number;
  laneCount: number;
  speedPxPerSec: number;
  gapPx: number;
}

/**
 * 根据当前播放器画布尺寸、全屏状态与用户偏好计算弹幕排版与恒定像素速度，
 * 确保全屏下字号清晰、速度从容且完全避开顶部信息栏。
 */
export function resolveDanmakuMetrics(
  viewportWidth: number,
  viewportHeight: number,
  isFullscreen: boolean,
  prefs: DanmakuPrefs,
): DanmakuMetrics {
  const w = Math.max(360, viewportWidth || 960);
  const h = Math.max(240, viewportHeight || 540);
  const baseFont = prefs.size === 'sm' ? 15 : prefs.size === 'lg' ? 20 : 17;
  const fullBoost = isFullscreen ? 1.32 : w >= 1200 ? 1.12 : 1;
  const fontSizePx = Math.round(baseFont * fullBoost);
  const lineHeightPx = Math.round(fontSizePx * 1.58);
  const topOffsetPx = isFullscreen ? 64 : 56;
  const bottomReservePx = isFullscreen ? 96 : 82;
  const usableHeight = Math.max(lineHeightPx * 2, h - topOffsetPx - bottomReservePx);
  const areaRatio = prefs.area === 'quarter' ? 0.34 : prefs.area === 'full' ? 0.92 : 0.56;
  const laneCount = Math.max(2, Math.min(10, Math.floor((usableHeight * areaRatio) / lineHeightPx)));

  const baseSpeed = prefs.speed === 'slow' ? 115 : prefs.speed === 'fast' ? 195 : 150;
  // 大屏仅温和提速，避免全屏时按固定百分比秒数出现“闪电糊屏”。
  const widthFactor = w > 1440 ? Math.min(1.16, 1 + (w - 1440) / 3600) : 1;
  const speedPxPerSec = Math.round(baseSpeed * widthFactor);
  const gapPx = Math.max(28, Math.round(fontSizePx * 1.8));
  return { fontSizePx, lineHeightPx, topOffsetPx, laneCount, speedPxPerSec, gapPx };
}

export interface ScheduledComment {
  uid: string;
  text: string;
  lane: number;
  topPx: number;
  fontSizePx: number;
  durationSec: number;
}

/** 弹幕去重键：优先服务端 id，id 为空时退回 timeMS + 规范化文本。 */
export function danmakuDedupKey(item: { id?: string; timeMS: number; text: string }): string {
  const id = (item.id || '').trim();
  if (id) return `id:${id}`;
  const cleanText = (item.text || '').replace(/\s+/g, ' ').trim();
  return `t:${Math.round(item.timeMS)}:${cleanText}`;
}

/** 过滤已存在的弹幕条目（含空 id 退回键去重与同批次去重），返回可原地 push 的新增条目。 */
export function filterNewDanmakuItems<T extends { id: string; text: string; timeMS: number }>(
  existing: readonly T[],
  incoming: readonly T[],
): T[] {
  const seen = new Set(existing.map(danmakuDedupKey));
  const fresh: T[] = [];
  for (const item of incoming) {
    const key = danmakuDedupKey(item);
    if (seen.has(key)) continue;
    seen.add(key);
    fresh.push(item);
  }
  return fresh;
}

export class DanmakuLaneScheduler {
  private laneFreeAtMs: number[] = [];
  private recentTexts = new Map<string, number>();
  private lastMediaMs = -Infinity;
  private uidSeq = 0;

  reset(): void {
    this.laneFreeAtMs = [];
    this.recentTexts.clear();
    this.lastMediaMs = -Infinity;
  }

  /**
   * 尝试为弹幕分配不重叠轨道；对 5 秒内完全相同的弹幕去重，无可用轨道时跳过。
   */
  schedule(
    input: { id: string; text: string; timeMS: number },
    mediaMs: number,
    viewportWidth: number,
    metrics: DanmakuMetrics,
    measureText: (text: string, fontSizePx: number) => number,
    playbackRate = 1,
  ): ScheduledComment | null {
    const clean = input.text.replace(/\s+/g, ' ').trim();
    if (!clean) return null;

    // 检测到明显回退拖动时自动释放旧轨道与去重窗口，避免回退后弹幕卡死。
    if (Number.isFinite(this.lastMediaMs) && mediaMs + 1000 < this.lastMediaMs) {
      this.laneFreeAtMs = [];
      this.recentTexts.clear();
    }
    this.lastMediaMs = mediaMs;

    // 清理过期的同文抑制记录
    for (const [key, expiresAt] of this.recentTexts.entries()) {
      if (expiresAt <= mediaMs) this.recentTexts.delete(key);
    }
    if (this.recentTexts.has(clean)) return null;

    if (this.laneFreeAtMs.length !== metrics.laneCount) {
      const next = new Array(metrics.laneCount).fill(-Infinity);
      for (let i = 0; i < Math.min(next.length, this.laneFreeAtMs.length); i++) {
        next[i] = this.laneFreeAtMs[i];
      }
      this.laneFreeAtMs = next;
    }

    const freeLane = this.laneFreeAtMs.findIndex((until) => until <= mediaMs);
    if (freeLane < 0) return null;

    const w = Math.max(360, viewportWidth || 960);
    const textWidth = Math.max(metrics.fontSizePx * 2, measureText(clean, metrics.fontSizePx));
    const speed = Math.max(80, metrics.speedPxPerSec);
    const durationSec = Number(((w + textWidth) / speed).toFixed(2));
    // 只有当前弹幕尾部完整进入屏幕并留出安全间距后，同轨才允许下一条上屏。
    const occupyMs = ((textWidth + metrics.gapPx) / speed) * 1000 * Math.max(0.5, playbackRate || 1);
    this.laneFreeAtMs[freeLane] = mediaMs + occupyMs;
    this.recentTexts.set(clean, mediaMs + 5000);

    const idPart = (input.id || '').trim() || 'dm';
    return {
      uid: `${idPart}-${Math.round(mediaMs)}-${this.uidSeq++}`,
      text: clean,
      lane: freeLane,
      topPx: metrics.topOffsetPx + freeLane * metrics.lineHeightPx,
      fontSizePx: metrics.fontSizePx,
      durationSec,
    };
  }
}
