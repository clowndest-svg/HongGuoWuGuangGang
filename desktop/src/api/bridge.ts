// SPDX-License-Identifier: GPL-3.0-only

export interface SeriesItem {
  id: string;
  title: string;
  cover: string;
  description: string;
  badge: string;
  tags: string;
}

export interface RelatedWorkItem {
  series: SeriesItem;
  season: string;
  upcoming: boolean;
  seasonIndex: number;
  label: string;
}

export interface VideoThumbsInfo {
  urls: string[];
  count: number;
  cols: number;
  rows: number;
  cellWidth: number;
  cellHeight: number;
  interval: number;
}

export interface RenditionTier {
  quality: number;
  codec: string;
  bitrate: number;
  width: number;
  height: number;
  url: string;
  label: string;
  requiresTranscode: boolean;
}

export interface BridgeFailure {
  error: string;
  code?: string;
  retryable?: boolean;
  diagnosticId?: string;
  exitCode?: number | null;
  retrySeconds?: number;
  canRetryCode?: boolean;
}

export class BridgeError extends Error {
  failure: BridgeFailure;
  constructor(failure: BridgeFailure) {
    const isAuthFailure = Boolean(
      failure.code && /^(SMS_|INVALID_MOBILE|INVALID_CODE|LOGIN_|STALE_LOGIN)/.test(failure.code),
    );
    super(
      isAuthFailure
        ? failure.error
        : [
            failure.error,
            failure.code,
            failure.exitCode != null ? '退出码 ' + failure.exitCode : '',
            failure.diagnosticId,
            failure.retryable === false ? '请更换片源或画质' : '',
          ]
            .filter(Boolean)
            .join(' · '),
    );
    this.failure = failure;
  }
}

export interface PlaybackStatus {
  streamId: string;
  generation: number;
  state: 'ready' | 'starting' | 'streaming' | 'completed' | 'cancelled' | 'failed';
  offsetSec: number;
  durationMs: number;
  failure?: BridgeFailure | null;
}

export interface OpenedPlaySession {
  episodeId: string;
  mode: 'direct' | 'transcode';
  sourceCodec: string;
  bitrate: number;
  tracks: { fourcc: string; width: number; height: number; codecs?: string | null }[];
  subtitles: { label: string; url: string }[];
  streamId: string;
  playUrl: string;
  transcoded: boolean;
  codec?: string;
  quality?: number;
  durationMs?: number;
  activeTier: RenditionTier;
  tiers: RenditionTier[];
  thumbs: VideoThumbsInfo | null;
}

export interface DanmakuItem {
  id: string;
  text: string;
  timeMS: number;
}

export interface CommentItem {
  id: string;
  author: string;
  content: string;
  created: number;
  likes: number;
  rating?: number;
  scoreText?: string;
  isReview?: boolean;
}

export interface SeriesOverrideConfig {
  skipIntroSeconds?: number | null;
  skipOutroSeconds?: number | null;
  speed?: number | null;
}

export interface BookmarkRecord {
  series: SeriesItem;
  episodeIndex: number;
  episodeId: string;
  positionMs: number;
  createdAt: number;
}

export interface CloudReservationItem {
  series: SeriesItem;
  online: boolean;
  publishAt: number;
  publishText: string;
  itemId?: string;
  itemType?: number;
}

export interface HistoryRecord {
  series: SeriesItem;
  episodeIndex: number;
  episodeId: string;
  positionMs: number;
  updatedAt: number;
  source?: 'cloud' | 'local';
}

export function resolveCoverUrl(rawUrl: string, baseUrl: string, coverToken: string): string {
  const clean = (rawUrl || '').trim();
  if (!clean) return '';
  if (clean.startsWith('data:') || clean.startsWith('blob:') || /^http:\/\/127\.0\.0\.1:\d+\/api\/cover\b/i.test(clean)) {
    return clean;
  }
  if (!/^https?:\/\//i.test(clean)) return '';
  if (!baseUrl || !coverToken) return '';
  return `${baseUrl}/api/cover?url=${encodeURIComponent(clean)}&token=${encodeURIComponent(coverToken)}`;
}

export function mergeHistory(
  cloud: HistoryRecord[],
  local: HistoryRecord[],
  hidden: Set<string>,
  signedIn: boolean,
): HistoryRecord[] {
  const merged = new Map<string, HistoryRecord>();
  const feed: HistoryRecord[] = [
    ...(signedIn ? cloud.map(item => ({ ...item, source: 'cloud' as const })) : []),
    ...local.map(item => ({ ...item, source: 'local' as const })),
  ];
  for (const row of feed) {
    const id = row?.series?.id;
    if (!id || hidden.has(id)) continue;
    const prev = merged.get(id);
    if (!prev) {
      merged.set(id, { ...row, series: { ...row.series } });
      continue;
    }
    const useNew = (row.updatedAt ?? 0) >= (prev.updatedAt ?? 0);
    const primary = useNew ? row : prev;
    const fallback = useNew ? prev : row;
    merged.set(id, {
      ...primary,
      source: primary.source ?? fallback.source,
      series: {
        ...primary.series,
        title: primary.series.title || fallback.series.title,
        cover: primary.series.cover || fallback.series.cover,
        badge: primary.series.badge || fallback.series.badge,
        tags: primary.series.tags || fallback.series.tags,
        description: primary.series.description || fallback.series.description,
      },
    });
  }
  return Array.from(merged.values()).sort((a, b) => (b.updatedAt ?? 0) - (a.updatedAt ?? 0));
}

// 沿用 4A 的同系列优先与季序，从同一可见集合提取预约。
export function visibleRelated(rows: RelatedWorkItem[], upcoming: RelatedWorkItem | null, hidden: Set<string>) {
  const seen = new Set(hidden);
  const visible = rows.filter(({ series }) => !seen.has(series.id) && seen.add(series.id));
  const next = visible.find(w => w.upcoming && w.series.id === upcoming?.series.id) ?? null;
  return { next, rows: visible.filter(w => w !== next) };
}

export function mergeSeries(previous: SeriesItem[], page: SeriesItem[], hidden: Set<string>) {
  const seen = new Set(hidden);
  return previous.concat(page).filter(row => !seen.has(row.id) && seen.add(row.id));
}

// 同步 Kotlin seekOffset，保留最后 100ms 解码时间。
export function clampOffset(seconds: number, durationMs: number) {
  return Math.max(0, Math.min(86400, seconds, durationMs > 0 ? (durationMs - 100) / 1000 : Infinity));
}

export function completedPlayback(frame: boolean, position: number, duration: number, status?: PlaybackStatus) {
  return frame && position > 0 && (!duration || position >= duration - 0.5) &&
    (!status || status.state === 'completed');
}

export function danmakuIndex(items: DanmakuItem[], ms: number) {
  let lo = 0, hi = items.length;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (items[mid].timeMS < ms) lo = mid + 1;
    else hi = mid;
  }
  return lo;
}

/** 各查询独立取消，响应返回时仍校验所属代次。 */
export class LatestRequest {
  private active?: AbortController;
  begin() {
    this.cancel();
    this.active = new AbortController();
    return this.active.signal;
  }
  cancel() { this.active?.abort(); }
}

class BridgeClient {
  private pending = new Map<string, LatestRequest>();
  private cachedConfig: { baseUrl: string; token: string } | null = null;

  cancel(path: string) { this.pending.get(path)?.cancel(); }

  setBridgeConfig(cfg: { baseUrl: string; token: string } | null) {
    if (cfg && /^http:\/\/127\.0\.0\.1:\d+$/.test(cfg.baseUrl)) {
      this.cachedConfig = { baseUrl: cfg.baseUrl, token: cfg.token };
    } else {
      this.cachedConfig = null;
    }
  }

  getCachedBridgeConfig(): { baseUrl: string; token: string } | null {
    if (this.cachedConfig) return this.cachedConfig;
    if (typeof window !== 'undefined' && !window.hongguoDesktop) {
      const params = new URLSearchParams(window.location.search);
      const baseUrl = params.get('bridge') ?? 'http://127.0.0.1:46520';
      if (/^http:\/\/127\.0\.0\.1:\d+$/.test(baseUrl)) {
        return { baseUrl, token: params.get('token') ?? '' };
      }
    }
    return null;
  }

  private async request<T>(path: string, init?: RequestInit, slotKey?: string): Promise<T> {
    const route = path.split('?')[0];
    const replace = ['/api/feed', '/api/search', '/api/suggest', '/api/discovery', '/api/ranking',
      '/api/detail', '/api/related', '/api/danmaku', '/api/comments', '/api/account/qr/poll'].includes(route);
    const key = slotKey || route;
    const slot = this.pending.get(key) ?? new LatestRequest();
    if (replace || slotKey) this.pending.set(key, slot);
    const signal = slot.begin();
    // 每次取得当前端点，避免重启后向旧端口发送密钥，同时刷新同步缓存供 beforeunload keepalive 使用。
    const params = new URLSearchParams(window.location.search);
    const { baseUrl, token } = window.hongguoDesktop ? await window.hongguoDesktop.getBridgeConfig() :
      { baseUrl: params.get('bridge') ?? 'http://127.0.0.1:46520', token: params.get('token') ?? '' };
    signal.throwIfAborted();
    if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(baseUrl)) throw new Error('非法本地服务地址');
    this.cachedConfig = { baseUrl, token };
    const headers = new Headers(init?.headers);
    headers.set('X-Bridge-Token', token);
    if (init?.body) headers.set('Content-Type', 'application/json; charset=utf-8');
    const timeout = route === '/api/play/status' ? 5000 : route === '/api/account/cloud' ? 90000 : 45000;
    const resp = await fetch(baseUrl + path, { ...init, headers, redirect: 'error',
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeout)]) });
    let data: unknown;
    try {
      data = await resp.json();
    } catch {
      signal.throwIfAborted();
      if (!resp.ok) {
        throw new BridgeError({
          error: `本地服务返回异常响应 HTTP ${resp.status}`,
          code: `HTTP_${resp.status}`,
          retryable: resp.status >= 500,
        });
      }
      throw new Error(`本地服务响应解析失败 (HTTP ${resp.status})`);
    }
    signal.throwIfAborted();
    if (!data || typeof data !== 'object' || Array.isArray(data)) {
      if (!resp.ok) {
        throw new BridgeError({
          error: `本地服务返回异常响应 HTTP ${resp.status}`,
          code: `HTTP_${resp.status}`,
          retryable: resp.status >= 500,
        });
      }
      throw new Error('本地服务响应格式异常');
    }
    if (!resp.ok) {
      const record = data as Record<string, unknown>;
      throw new BridgeError({
        ...(record as Partial<BridgeFailure>),
        error: typeof record.error === 'string' && record.error ? record.error : '请求失败 HTTP ' + resp.status,
      });
    }
    return data as T;
  }

  getHealth() {
    return this.request<{
      ok: boolean;
      ffmpegOk: boolean;
      ffmpegVersion: string;
      relayRunning: boolean;
      relayPort: number;
      relayUrl: string;
      coverToken: string;
    }>('/api/health');
  }

  getFeed(source: 'recommend' | 'real-drama' | 'comic-drama', reset = false, scope?: string) {
    return this.request<{ items: SeriesItem[]; hasMore: boolean }>(
      `/api/feed?source=${encodeURIComponent(source)}&reset=${reset ? 1 : 0}`,
      undefined,
      scope ? `${scope}:/api/feed` : undefined,
    );
  }

  getDiscovery(params: Record<string, string | number>) {
    const qs = new URLSearchParams();
    Object.entries(params).forEach(([k, v]) => {
      if (v !== '' && v !== undefined) qs.set(k, String(v));
    });
    return this.request<{
      items: SeriesItem[];
      groups: Array<{ type: string; label: string; options: Array<{ id: string; label: string }> }>;
      nextCursor: { offset: number; session: string; page: number } | null;
    }>(`/api/discovery?${qs.toString()}`);
  }

  search(keyword: string, page = 1) {
    return this.request<{ items: SeriesItem[]; hasMore: boolean }>(
      `/api/search?keyword=${encodeURIComponent(keyword)}&page=${page}`,
    );
  }

  suggest(keyword: string) {
    return this.request<{ items: string[] }>(`/api/suggest?keyword=${encodeURIComponent(keyword)}`);
  }

  getRanking(board: 'ALL' | 'REAL' | 'COMIC' | 'AI', fresh = false, scope?: string) {
    return this.request<{
      board: string;
      items: SeriesItem[];
      topics: string[];
      positions: Record<string, { rank: number | null; heat: string; metrics: string }>;
    }>(
      `/api/ranking?board=${board}&fresh=${fresh ? 1 : 0}`,
      undefined,
      scope ? `${scope}:/api/ranking` : undefined,
    );
  }

  getDetail(seriesId: string, fresh = false) {
    return this.request<{
      series: SeriesItem;
      episodes: string[];
      related: RelatedWorkItem[];
      nextUpcomingSeason: RelatedWorkItem | null;
    }>(`/api/detail?includeRelated=0&seriesId=${encodeURIComponent(seriesId)}&fresh=${fresh ? 1 : 0}`);
  }

  getRelated(seriesId: string) {
    return this.request<{ seriesId: string; related: RelatedWorkItem[]; nextUpcomingSeason: RelatedWorkItem | null }>(
      '/api/related?seriesId=' + encodeURIComponent(seriesId));
  }

  getProducer(seriesId: string) {
    return this.request<{ producer: { id: string; name: string } | null; works: SeriesItem[] }>(
      `/api/producer?seriesId=${encodeURIComponent(seriesId)}`,
    );
  }

  getComments(seriesId: string, episodeId: string) {
    return this.request<{
      rating?: number;
      ratingCount?: number;
      reviews: { items: CommentItem[]; total: number };
      comments: { items: CommentItem[]; total: number };
    }>(`/api/comments?seriesId=${encodeURIComponent(seriesId)}&episodeId=${encodeURIComponent(episodeId)}`);
  }

  getDanmaku(seriesId: string, episodeId: string, startMs = 0, durationMs = 600000, cursor = '') {
    return this.request<{ items: DanmakuItem[]; nextMS: number; nextCursor: string; hasMore: boolean }>(
      `/api/danmaku?seriesId=${encodeURIComponent(seriesId)}&episodeId=${encodeURIComponent(episodeId)}&startMs=${startMs}&durationMs=${durationMs}&cursor=${encodeURIComponent(cursor)}`,
    );
  }

  openPlay(body: {
    episodeId: string;
    maxQuality?: number;
    exactUrl?: string;
    codec?: string;
    bitrate?: number;
    forceTranscode?: boolean;
    allowDirect?: boolean;
    allowDirectHevc?: boolean;
    avoidVvc?: boolean;
    nextEpisodeIds?: string[];
  }) {
    return this.request<OpenedPlaySession>('/api/play/open', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  }

  getPlayStatus(streamId: string) {
    return this.request<PlaybackStatus>('/api/play/status?streamId=' + encodeURIComponent(streamId));
  }

  closePlay(streamId: string) {
    return this.request('/api/play/close', {
      method: 'POST',
      body: JSON.stringify({ streamId }),
    });
  }

  accountStatus() {
    return this.request<{ signedIn: boolean; profile: { id: string; nickname: string } | null }>('/api/account/status');
  }

  qrStart() {
    return this.request<{ loginId: string; image: string; expiresIn: number; appUrl: string }>('/api/account/qr/start', {
      method: 'POST',
      body: '{}',
    });
  }

  cancelLogin(loginId?: string) {
    this.cancel('/api/account/qr/poll');
    return this.request('/api/account/login/cancel', { method: 'POST', body: JSON.stringify({ loginId }) });
  }

  qrPoll(loginId: string) {
    return this.request<{ signedIn: boolean; profile?: { id: string; nickname: string } }>('/api/account/qr/poll?loginId=' + encodeURIComponent(loginId));
  }

  smsSend(mobile: string) {
    return this.request<{ loginId: string; maskedMobile: string; retrySeconds: number }>('/api/account/sms/send', {
      method: 'POST',
      body: JSON.stringify({ mobile }),
    });
  }

  smsVerify(code: string, loginId: string) {
    return this.request<{ signedIn: boolean; profile: { id: string; nickname: string } }>('/api/account/sms/verify', {
      method: 'POST',
      body: JSON.stringify({ code, loginId }),
    });
  }

  logout() {
    return this.request('/api/account/logout', { method: 'POST', body: '{}' });
  }

  getCloud() {
    return this.request<{
      favorites: SeriesItem[];
      history: Array<{ series: SeriesItem; episodeIndex: number; episodeId: string; positionMs: number; updatedAt: number }>;
      reservations: CloudReservationItem[];
      onlineOffset: number; pendingOffset: number; partial: boolean;
      favoritesOk?: boolean;
      historyOk?: boolean;
      onlineReservationsOk?: boolean;
      pendingReservationsOk?: boolean;
      reservationsHasMore: boolean;
      newlyOnlineIds: string[];
    }>('/api/account/cloud');
  }

  loadMoreReservations(onlineCount: number, pendingCount: number) {
    return this.request<{ rows: CloudReservationItem[]; onlineOffset: number; pendingOffset: number; hasMore: boolean }>(
      `/api/account/reservations?onlineOffset=${onlineCount}&pendingOffset=${pendingCount}`,
    );
  }

  toggleFavorite(series: SeriesItem, add: boolean) {
    return this.request<{ ok: boolean; confirmed?: boolean; favorites?: SeriesItem[] }>('/api/account/favorite', {
      method: 'POST',
      body: JSON.stringify({ series, add }),
    });
  }

  reserve(work: RelatedWorkItem) {
    return this.request<{
      ok: boolean;
      confirmed?: boolean;
      seriesId?: string;
      pendingReservations?: CloudReservationItem[];
    }>('/api/account/reserve', {
      method: 'POST',
      body: JSON.stringify({ work }),
    });
  }

  unreserve(seriesId: string, itemId?: string, itemType?: number) {
    return this.request<{ ok: boolean; confirmed?: boolean; seriesId?: string }>('/api/account/unreserve', {
      method: 'POST',
      body: JSON.stringify({
        seriesId,
        ...(itemId ? { itemId } : {}),
        ...(itemType ? { itemType } : {}),
      }),
    });
  }

  uploadProgress(series: SeriesItem, episodeId: string, episodeIndex: number, positionMs: number, durationMs: number, episodeCount: number) {
    return this.request('/api/account/progress', {
      method: 'POST',
      body: JSON.stringify({ series, episodeId, episodeIndex, positionMs, durationMs, episodeCount }),
    });
  }

  /** 使用同步缓存的端口与令牌发起 keepalive 进度上报，供 beforeunload 无阻塞落盘。 */
  uploadProgressKeepalive(
    series: SeriesItem,
    episodeId: string,
    episodeIndex: number,
    positionMs: number,
    durationMs: number,
    episodeCount: number,
  ): boolean {
    const cfg = this.getCachedBridgeConfig();
    if (!cfg || !/^http:\/\/127\.0\.0\.1:\d+$/.test(cfg.baseUrl)) return false;
    try {
      const headers = new Headers();
      headers.set('X-Bridge-Token', cfg.token);
      headers.set('Content-Type', 'application/json; charset=utf-8');
      void fetch(cfg.baseUrl + '/api/account/progress', {
        method: 'POST',
        headers,
        body: JSON.stringify({ series, episodeId, episodeIndex, positionMs, durationMs, episodeCount }),
        keepalive: true,
        redirect: 'error',
      }).catch(() => undefined);
      return true;
    } catch {
      return false;
    }
  }

  getExtrasState() {
    return this.request<{
      localFavorites: SeriesItem[];
      localHistory: Array<{ series: SeriesItem; episodeIndex: number; episodeId: string; positionMs: number; updatedAt: number }>;
      bookmarks: BookmarkRecord[];
      hidden: SeriesItem[];
      overrides: Record<string, SeriesOverrideConfig>;
      tvConsoleUrl: string;
    }>('/api/extras/state');
  }

  saveSeriesOverride(seriesId: string, override: SeriesOverrideConfig | null) {
    return this.request('/api/extras/override', {
      method: 'POST',
      body: JSON.stringify({ seriesId, override }),
    });
  }

  addBookmark(bookmark: BookmarkRecord) {
    return this.request('/api/extras/bookmark/add', {
      method: 'POST',
      body: JSON.stringify(bookmark),
    });
  }

  removeBookmark(createdAt: number, episodeId: string) {
    return this.request('/api/extras/bookmark/remove', {
      method: 'POST',
      body: JSON.stringify({ createdAt, episodeId }),
    });
  }

  hideSeries(series: SeriesItem) {
    return this.request('/api/extras/hide', {
      method: 'POST',
      body: JSON.stringify({ series }),
    });
  }

  unhideSeries(seriesId: string) {
    return this.request('/api/extras/unhide', {
      method: 'POST',
      body: JSON.stringify({ seriesId }),
    });
  }

  removeLocalHistory(seriesId: string) {
    return this.request('/api/extras/history/remove', {
      method: 'POST',
      body: JSON.stringify({ seriesId }),
    });
  }

  clearLocalHistory() {
    return this.request('/api/extras/history/clear', {
      method: 'POST',
      body: '{}',
    });
  }

  saveTvConsoleUrl(url: string) {
    return this.request('/api/extras/tv-url', {
      method: 'POST',
      body: JSON.stringify({ url }),
    });
  }

  castToTv(consoleUrl: string, series: SeriesItem) {
    return this.request<{ message: string }>('/api/cast/tv', {
      method: 'POST',
      body: JSON.stringify({ consoleUrl, series }),
    });
  }

  startRelay(port = 46521, token = '') {
    return this.request<{ running: boolean; port: number; url: string; host: string; hosts: string[] }>('/api/relay/start', {
      method: 'POST',
      body: JSON.stringify({ port, token }),
    });
  }

  stopRelay() {
    return this.request<{ running: boolean }>('/api/relay/stop', { method: 'POST', body: '{}' });
  }

  relayStatus() {
    return this.request<{ running: boolean; port: number; url: string; host: string; hosts: string[] }>('/api/relay/status');
  }
}

export const bridgeApi = new BridgeClient();
