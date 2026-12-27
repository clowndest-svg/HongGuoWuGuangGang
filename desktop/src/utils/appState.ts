// SPDX-License-Identifier: GPL-3.0-only
import type { CloudReservationItem, SeriesItem } from '../api/bridge';

const VALID_QUALITY_MIN = 144;
const VALID_QUALITY_MAX = 4320;

/** 规范化预约 ID（剥离 reservation: 前缀），与 emoji.ts 保持一致。 */
function normalizeResId(id: string): string {
  return (id || '').trim().replace(/^reservation:/, '').trim();
}

/** 合并分页作品列表，过滤隐藏项并按 ID 去重。 */
function mergeUniqueSeries(previous: readonly SeriesItem[], page: readonly SeriesItem[], hidden: Set<string>): SeriesItem[] {
  const seen = new Set(hidden);
  const out: SeriesItem[] = [];
  for (const row of previous) {
    if (!seen.has(row.id)) {
      seen.add(row.id);
      out.push(row);
    }
  }
  for (const row of page) {
    if (!seen.has(row.id)) {
      seen.add(row.id);
      out.push(row);
    }
  }
  return out;
}

/** 判断异常是否为被主动取消的 AbortError。 */
export function isAbortError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false;
  return (err as { name?: unknown }).name === 'AbortError';
}

/** 首页加载异常是否应当展示错误提示（切走页面或 AbortError 静默忽略）。 */
export function shouldReportHomeLoadError(err: unknown, currentNav: string): boolean {
  if (currentNav !== 'home') return false;
  if (isAbortError(err)) return false;
  return true;
}

export interface WaterfallBatchResult {
  items: SeriesItem[];
  hasMore: boolean;
  addedCount: number;
  stalled: boolean;
  aborted: boolean;
}

/**
 * 首页瀑布流批次拉取：连续翻页无新增唯一作品时立即终止并将 hasMore 置为 false，
 * 避免 120ms 定时检查触发无限请求死循环。
 */
export async function fetchWaterfallBatch(options: {
  existing: readonly SeriesItem[];
  hidden: Set<string>;
  targetCount: number;
  maxLoops?: number;
  fetchPage: (loopIndex: number) => Promise<{ items: SeriesItem[]; hasMore: boolean }>;
  isCurrent?: () => boolean;
}): Promise<WaterfallBatchResult> {
  const maxLoops = Math.max(1, options.maxLoops ?? 4);
  let items = mergeUniqueSeries(options.existing, [], options.hidden);
  const initialLen = items.length;
  let more = true;
  let loops = 0;
  let stalled = false;

  while (more && items.length < options.targetCount && loops < maxLoops) {
    const res = await options.fetchPage(loops);
    if (options.isCurrent && !options.isCurrent()) {
      return {
        items,
        hasMore: more,
        addedCount: items.length - initialLen,
        stalled: false,
        aborted: true,
      };
    }
    const prevLen = items.length;
    items = mergeUniqueSeries(items, res.items ?? [], options.hidden);
    more = Boolean(res.hasMore);
    loops++;
    if (items.length === prevLen && loops >= 2) {
      stalled = true;
      break;
    }
  }

  const addedCount = items.length - initialLen;
  const hasMore = more && !stalled && addedCount > 0;
  return { items, hasMore, addedCount, stalled, aborted: false };
}

/**
 * 合并云端预约列表：支持 reservation: 前缀与 itemId 去重、乐观占位合并与 15 秒防复活窗口。
 * `pruneAbsentUnreserved` 在全量刷新（getCloud）时为 true，增量分页（loadMoreRes）时应传 false。
 */
export function mergeCloudReservationsList(
  rows: readonly CloudReservationItem[],
  optimisticReservations: Map<string, CloudReservationItem>,
  recentUnreservedUntil: Map<string, number>,
  now = Date.now(),
  pruneAbsentUnreserved = true,
): CloudReservationItem[] {
  for (const [k, until] of recentUnreservedUntil.entries()) {
    if (until <= now) recentUnreservedUntil.delete(k);
  }
  const returnedKeys = new Set<string>();
  for (const row of rows) {
    const k1 = normalizeResId(row.series.id);
    const k2 = normalizeResId(row.itemId ?? '');
    if (k1) returnedKeys.add(k1);
    if (k2) returnedKeys.add(k2);
  }
  for (const k of Array.from(optimisticReservations.keys())) {
    if (returnedKeys.has(k)) optimisticReservations.delete(k);
  }
  if (pruneAbsentUnreserved) {
    for (const k of Array.from(recentUnreservedUntil.keys())) {
      if (!returnedKeys.has(k)) recentUnreservedUntil.delete(k);
    }
  }
  const filteredServer = rows.filter((row) => {
    const k1 = normalizeResId(row.series.id);
    const k2 = normalizeResId(row.itemId ?? '');
    return !(k1 && (recentUnreservedUntil.get(k1) ?? 0) > now) && !(k2 && (recentUnreservedUntil.get(k2) ?? 0) > now);
  });
  const merged: CloudReservationItem[] = [];
  const seen = new Set<string>();
  for (const row of filteredServer) {
    const key = normalizeResId(row.series.id);
    const itemKey = normalizeResId(row.itemId ?? '');
    if (!key || seen.has(key) || (itemKey && seen.has(itemKey))) continue;
    seen.add(key);
    if (itemKey) seen.add(itemKey);
    merged.push(row);
  }
  for (const [key, row] of optimisticReservations.entries()) {
    const itemKey = normalizeResId(row.itemId ?? '');
    if (!key || seen.has(key) || (itemKey && seen.has(itemKey)) || (recentUnreservedUntil.get(key) ?? 0) > now) continue;
    seen.add(key);
    if (itemKey) seen.add(itemKey);
    merged.unshift(row);
  }
  return merged;
}

/** 校验并规范化持久化的目标清晰度（支持 360/480/540/720/1080/1440/2160 等有效正整数档位）。 */
export function normalizePreferredQuality(raw: unknown, fallback = 1080): number {
  const n = typeof raw === 'number' ? raw : typeof raw === 'string' && raw.trim() !== '' ? Number(raw.trim()) : NaN;
  if (!Number.isFinite(n)) return fallback;
  const rounded = Math.round(n);
  if (rounded < VALID_QUALITY_MIN || rounded > VALID_QUALITY_MAX) return fallback;
  return rounded;
}

/** 校验电视伴机服务端口必须在 1024..65535 整数范围内。 */
export function validateRelayPort(port: unknown): number | null {
  const n = typeof port === 'number' ? port : typeof port === 'string' && port.trim() !== '' ? Number(port.trim()) : NaN;
  if (!Number.isInteger(n) || n < 1024 || n > 65535) return null;
  return n;
}

/** 按 Unicode 码点安全提取头像首字符，避免 UTF-16 代理对表情被截断为乱码。 */
export function firstAvatarGlyph(name: string | null | undefined, fallback: string): string {
  const trimmed = (name || '').trim();
  if (!trimmed) return fallback;
  return Array.from(trimmed)[0] ?? fallback;
}

/**
 * 校验并净化进度条雪碧图 URL：仅放行 https:、本地 127.0.0.1 代理或相对 /api/cover 路径，
 * 严格拦截引号、括号、反斜杠、换行等 CSS url() 注入字符。
 */
export function sanitizeSpriteUrl(rawUrl: string): string {
  const trimmed = (rawUrl || '').trim();
  if (!trimmed) return '';
  if (/[\u0000-\u001F\u007F"'()\\<>\s]/.test(trimmed)) return '';
  if (trimmed.startsWith('/api/cover?') || trimmed.startsWith('/api/cover/')) {
    if (trimmed.includes('..')) return '';
    return trimmed;
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return '';
  }
  if (parsed.username || parsed.password) return '';
  const isHttps = parsed.protocol === 'https:';
  const isLoopbackHttp = parsed.protocol === 'http:' && parsed.hostname === '127.0.0.1';
  if (!isHttps && !isLoopbackHttp) return '';
  const href = parsed.href;
  if (/[\u0000-\u001F\u007F"'()\\<>\s]/.test(href)) return '';
  return href;
}

/**
 * 键盘方向键音量调节：保留 2 位小数消除浮点漂移，音量归零自动静音，
 * 仅 ArrowUp 解除静音，ArrowDown 绝不把已静音状态错误解除。
 */
export function stepVolumeFromKey(
  currentVolume: number,
  currentMuted: boolean,
  key: 'ArrowUp' | 'ArrowDown',
  step = 0.05,
): { volume: number; muted: boolean } {
  const safeCurrent = Number.isFinite(currentVolume) ? Math.min(1, Math.max(0, currentVolume)) : 0;
  const delta = key === 'ArrowUp' ? step : -step;
  const nextVolume = Number(Math.min(1, Math.max(0, safeCurrent + delta)).toFixed(2));
  if (nextVolume === 0) {
    return { volume: 0, muted: true };
  }
  if (key === 'ArrowUp') {
    return { volume: nextVolume, muted: false };
  }
  return { volume: nextVolume, muted: currentMuted };
}

export interface SubtitleCue {
  start: number;
  end: number;
  text: string;
}

/** 解析本地 WebVTT/SRT 字幕：兼容逗号毫秒并剥离 HTML/VTT 标签。 */
export function parseSubtitleCues(rawText: string): SubtitleCue[] {
  const parseStamp = (stamp: string): number => {
    const normalized = stamp.trim().replace(',', '.');
    const parts = normalized.split(':');
    if (parts.length < 2 || parts.length > 3) return NaN;
    let total = 0;
    for (const part of parts) {
      const num = Number(part);
      if (!Number.isFinite(num) || num < 0) return NaN;
      total = total * 60 + num;
    }
    return total;
  };
  const text = (rawText || '').replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n');
  return text.split(/\n\n+/).flatMap((block) => {
    const match = block.match(/^([\d:.,]+)\s+-->\s+([\d:.,]+).*\n([\s\S]+)/m);
    if (!match) return [];
    const start = parseStamp(match[1]);
    const end = parseStamp(match[2]);
    const clean = match[3].replace(/<[^>]+>/g, '').trim();
    if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start || !clean) return [];
    return [{ start, end, text: clean }];
  });
}

/** 弹幕拉取瞬时失败的指数退避毫秒数（3s -> 6s -> 12s -> 24s，上限 30s）。 */
export function computeDanmakuBackoffMs(failCount: number): number {
  const exponent = Math.max(0, Math.min(6, Math.floor(failCount) - 1));
  return Math.min(30_000, 3_000 * (2 ** exponent));
}

/** 按分集 + 具体流 URL 构造直出转码回退键，避免第 1 档失败后阻塞第 2 档直出回退。 */
export function fallbackKeyForSession(episodeId: string, streamUrl?: string): string {
  return `${episodeId}::${(streamUrl || '').trim()}`;
}
