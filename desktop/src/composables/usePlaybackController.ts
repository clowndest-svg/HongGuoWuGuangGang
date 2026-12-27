// SPDX-License-Identifier: GPL-3.0-only

import { computed, reactive, ref, watch, type ComputedRef, type Ref } from 'vue';
import {
  bridgeApi,
  BridgeError,
  mergeSeries,
  visibleRelated,
  type CommentItem,
  type DanmakuItem,
  type HistoryRecord,
  type OpenedPlaySession,
  type RelatedWorkItem,
  type RenditionTier,
  type SeriesItem,
  type SeriesOverrideConfig,
} from '../api/bridge';
import { filterNewDanmakuItems } from './danmakuScheduler';
import type { AudioBoostLevel, CasLevel } from './useWebGlCas';
import {
  computeDanmakuBackoffMs,
  fallbackKeyForSession,
  isAbortError,
  normalizePreferredQuality,
} from '../utils/appState';

export interface SuspendedPlaybackState {
  seriesId: string;
  episodeIndex: number;
  episodeId: string;
  positionMs: number;
  tier?: RenditionTier;
  forceTranscode: boolean;
}

export interface TheatreHandle {
  pausePlayback: () => void;
  getCurrentPositionMs: () => number;
}

export interface UsePlaybackControllerOptions {
  nav: Ref<string>;
  screenLocked: Ref<boolean>;
  theatreRef: Ref<TheatreHandle | null>;
  hiddenIds: ComputedRef<Set<string>>;
  activeFavorites: ComputedRef<SeriesItem[]>;
  activeHistory: ComputedRef<HistoryRecord[]>;
  overridesMap: Ref<Record<string, SeriesOverrideConfig>>;
  readPref: (key: string) => string | null;
  writePref: (key: string, value: string) => void;
  onUpsertLocalHistory: (series: SeriesItem, epId: string, epIdx: number, posMs: number) => void;
  onClearProducerModal: () => void;
  notifyToast: (msg: string) => void;
  message: (err: unknown) => string;
}

function detectDirectHevcSupport(): boolean {
  try {
    const v = document.createElement('video');
    return (
      v.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"') !== '' ||
      v.canPlayType('video/mp4; codecs="hev1.1.6.L93.B0"') !== ''
    );
  } catch {
    return false;
  }
}

function isVvcCodec(codec?: string): boolean {
  return /^(vvc|bvc2|bytevc2|vvc1|vvi1)$/i.test((codec || '').trim());
}

function pickNextCompatibleTier(
  tiers: RenditionTier[],
  excludeUrls: Set<string>,
  excludeActiveUrl?: string,
): RenditionTier | undefined {
  return [...tiers]
    .filter(t => t.url && t.url !== excludeActiveUrl && !excludeUrls.has(t.url))
    .sort((a, b) => {
      const aVvc = isVvcCodec(a.codec) ? 1 : 0;
      const bVvc = isVvcCodec(b.codec) ? 1 : 0;
      if (aVvc !== bVvc) return aVvc - bVvc;
      if (b.quality !== a.quality) return b.quality - a.quality;
      if (a.requiresTranscode !== b.requiresTranscode) return Number(a.requiresTranscode) - Number(b.requiresTranscode);
      return b.bitrate - a.bitrate;
    })[0];
}

function hevcTracks(session: OpenedPlaySession) {
  return session.tracks.filter(t => /^(hvc1|hev1|hevc|h265|bytevc1)$/i.test(t.fourcc));
}

/**
 * 统一管理随心看流、剧集播放会话、画质回退、弹幕分段拉取、评论/关联季以及托盘后台暂停恢复。
 */
export function usePlaybackController(opts: UsePlaybackControllerOptions) {
  const feedSources: Array<{ id: 'recommend' | 'real-drama' | 'comic-drama'; label: string }> = [
    { id: 'recommend', label: '精选推荐' },
    { id: 'real-drama', label: '真人短剧' },
    { id: 'comic-drama', label: '精品漫剧' },
  ];
  const feedSource = ref<'recommend' | 'real-drama' | 'comic-drama'>('recommend');
  const feedItems = ref<SeriesItem[]>([]);
  const feedIndex = ref(-1);

  const currentSeries = ref<SeriesItem | null>(null);
  const currentEpisodes = ref<string[]>([]);
  const episodeIndex = ref(0);
  const pendingSeekMs = ref(0);
  const resuming = ref(false);
  const playSession = ref<OpenedPlaySession | null>(null);
  const playerLoadingMsg = ref('');
  const openFailed = ref(false);
  const opening = ref(false);
  const relatedError = ref('');
  const relatedWorks = ref<RelatedWorkItem[]>([]);
  const nextUpcomingSeason = ref<RelatedWorkItem | null>(null);
  const commentsList = ref<CommentItem[]>([]);
  const reviewsList = ref<CommentItem[]>([]);
  const seriesRating = ref(0);
  const seriesRatingCount = ref(0);
  const danmakuItems = ref<DanmakuItem[]>([]);
  const suspendedPlayback = ref<SuspendedPlaybackState | null>(null);

  const savedCas = opts.readPref('hg-bili-cas');
  const savedAudio = opts.readPref('hg-bili-audio');
  const danmakuEnabled = ref(opts.readPref('hg-bili-danmaku') !== '0');
  const casLevel = ref<CasLevel>(savedCas === 'light' || savedCas === 'standard' ? savedCas : 'off');
  const audioLevel = ref<AudioBoostLevel>(savedAudio === 'soft' || savedAudio === 'clear' ? savedAudio : 'off');
  const allowDirectHevc = ref(detectDirectHevcSupport());
  const preferredMaxQuality = ref(normalizePreferredQuality(opts.readPref('hg-bili-quality')));

  watch(danmakuEnabled, (v) => opts.writePref('hg-bili-danmaku', v ? '1' : '0'));
  watch(casLevel, (v) => opts.writePref('hg-bili-cas', v));
  watch(audioLevel, (v) => opts.writePref('hg-bili-audio', v));
  watch(preferredMaxQuality, (v) => opts.writePref('hg-bili-quality', String(v)));

  const failedProfiles = new Set<string>();
  const failedTierUrls = reactive(new Set<string>());
  const avoidVvcSeriesIds = reactive(new Set<string>());
  const fallbackAttemptedKeys = new Set<string>();
  let activeEpisodeKey = '';
  let seriesRequestSeq = 0;
  let playRequestSeq = 0;
  let relatedSeq = 0;
  let feedSeq = 0;
  let feedMore = true;
  let feedLoading = false;
  let lastPosition = 0;
  let lastProgressSyncAt = 0;
  let intended: SeriesItem | null = null;
  let intendedIndex = 0;

  // 弹幕分段拉取与退避重试状态
  let windowSeq = 0;
  let nextMs = 0;
  let cursor = '';
  let loadingWindow = false;
  let danmakuFailCount = 0;
  let danmakuRetryAfter = 0;
  const DANMAKU_MAX_RETRIES = 4;

  const isCurrentFavorite = computed(() =>
    Boolean(currentSeries.value && opts.activeFavorites.value.some((f) => f.id === currentSeries.value?.id)),
  );
  const activeOverride = computed<SeriesOverrideConfig>(() =>
    currentSeries.value ? opts.overridesMap.value[currentSeries.value.id] ?? {} : {},
  );
  const hasAlternativeTier = computed(() => {
    const session = playSession.value;
    if (!session) return false;
    return Boolean(pickNextCompatibleTier(session.tiers, failedTierUrls, session.activeTier?.url));
  });

  function retire(session: OpenedPlaySession | null) {
    if (session) void bridgeApi.closePlay(session.streamId).catch(() => undefined);
  }

  function resetDanmaku() {
    windowSeq++;
    bridgeApi.cancel('/api/danmaku');
    nextMs = 0;
    cursor = '';
    loadingWindow = false;
    danmakuFailCount = 0;
    danmakuRetryAfter = 0;
    danmakuItems.value = [];
  }

  function ownsStream(id: string) {
    const session = playSession.value;
    return session?.streamId === id && session.episodeId === currentEpisodes.value[episodeIndex.value];
  }

  function flushCurrentProgress(useKeepalive = false) {
    const theatrePos = opts.theatreRef.value?.getCurrentPositionMs?.();
    if (typeof theatrePos === 'number' && theatrePos > 0) {
      lastPosition = theatrePos;
    }
    const series = currentSeries.value;
    const session = playSession.value;
    const epId = currentEpisodes.value[episodeIndex.value];
    if (!series || !epId || lastPosition <= 0 || (!session && !suspendedPlayback.value)) return;
    const durationMs = session?.durationMs ?? 0;
    opts.onUpsertLocalHistory(series, epId, episodeIndex.value, lastPosition);
    if (useKeepalive) {
      if (
        bridgeApi.uploadProgressKeepalive(
          series,
          epId,
          episodeIndex.value,
          lastPosition,
          durationMs,
          currentEpisodes.value.length,
        )
      ) {
        return;
      }
    }
    void bridgeApi
      .uploadProgress(series, epId, episodeIndex.value, lastPosition, durationMs, currentEpisodes.value.length)
      .catch(() => undefined);
  }

  function clearEpisode() {
    flushCurrentProgress();
    suspendedPlayback.value = null;
    playRequestSeq++;
    retire(playSession.value);
    playSession.value = null;
    commentsList.value = [];
    reviewsList.value = [];
    seriesRating.value = 0;
    seriesRatingCount.value = 0;
    resetDanmaku();
    opening.value = false;
    fallbackAttemptedKeys.clear();
    lastProgressSyncAt = 0;
  }

  function invalidateSeries() {
    opts.screenLocked.value = false;
    ++feedSeq;
    feedLoading = false;
    ++seriesRequestSeq;
    clearEpisode();
    currentSeries.value = null;
    currentEpisodes.value = [];
    episodeIndex.value = 0;
    relatedWorks.value = [];
    nextUpcomingSeason.value = null;
    relatedError.value = '';
    opts.onClearProducerModal();
    openFailed.value = false;
  }

  function handleWindowHidden() {
    const theatrePos = opts.theatreRef.value?.getCurrentPositionMs?.();
    if (typeof theatrePos === 'number' && theatrePos > 0) {
      lastPosition = theatrePos;
    }
    opts.theatreRef.value?.pausePlayback();
    flushCurrentProgress();
    const series = currentSeries.value;
    const session = playSession.value;
    const epId = currentEpisodes.value[episodeIndex.value];
    if (!series || !epId) return;
    if (session?.transcoded) {
      suspendedPlayback.value = {
        seriesId: series.id,
        episodeIndex: episodeIndex.value,
        episodeId: epId,
        positionMs: Math.max(0, lastPosition),
        tier: session.activeTier,
        forceTranscode: true,
      };
      playRequestSeq++;
      retire(session);
      playSession.value = null;
      opening.value = false;
      openFailed.value = false;
      playerLoadingMsg.value = '';
    } else if (!session && opening.value) {
      suspendedPlayback.value = {
        seriesId: series.id,
        episodeIndex: episodeIndex.value,
        episodeId: epId,
        positionMs: Math.max(0, lastPosition),
        forceTranscode: false,
      };
      playRequestSeq++;
      opening.value = false;
      openFailed.value = false;
      playerLoadingMsg.value = '';
    }
  }

  function resumeSuspendedPlayback() {
    const snap = suspendedPlayback.value;
    if (!snap || !currentSeries.value || currentSeries.value.id !== snap.seriesId) {
      suspendedPlayback.value = null;
      return;
    }
    suspendedPlayback.value = null;
    void playEpisode(snap.episodeIndex, snap.positionMs, snap.tier, snap.forceTranscode);
  }

  async function loadFeed(reset = false) {
    if (!reset && (feedLoading || !feedMore)) return;
    const seq = ++feedSeq;
    const source = feedSource.value;
    feedLoading = true;
    if (reset) {
      feedItems.value = [];
      feedIndex.value = -1;
      feedMore = true;
      openFailed.value = false;
    }
    const next = feedIndex.value + 1;
    try {
      // 连续空页或重复页最多追三次，保留下一页入口。
      for (let i = 0; i < 3 && feedMore; i++) {
        const res = await bridgeApi.getFeed(source, reset && !i, 'tab-feed');
        if (seq !== feedSeq || opts.nav.value !== 'feed') return;
        feedMore = res.hasMore;
        feedItems.value = mergeSeries(feedItems.value, res.items, opts.hiddenIds.value);
        const item = feedItems.value[next];
        if (item) {
          feedIndex.value = next;
          void openSeries(item, 0, 0);
          return;
        }
      }
      throw new Error(feedMore ? '暂未找到新作品，请继续翻页' : '没有更多推荐');
    } catch (err) {
      if (seq !== feedSeq || isAbortError(err)) return;
      if (playSession.value) opts.notifyToast(opts.message(err));
      else {
        playerLoadingMsg.value = opts.message(err);
        openFailed.value = true;
        intended = null;
      }
    } finally {
      if (seq === feedSeq) feedLoading = false;
    }
  }

  function switchFeedSource(src: typeof feedSource.value) {
    if (feedLoading && feedSource.value === src) return;
    feedSource.value = src;
    void loadFeed(true);
  }

  function stepFeed(delta: number) {
    const next = feedIndex.value + delta;
    if (next < 0 || feedLoading) return;
    if (next < feedItems.value.length) {
      feedIndex.value = next;
      void openSeries(feedItems.value[next], 0, 0);
    } else if (feedMore) {
      void loadFeed(false);
    } else {
      opts.notifyToast('没有更多推荐');
    }
  }

  function retryOpen() {
    if (intended) void openSeries(intended, intendedIndex, lastPosition);
    else void loadFeed(true);
  }

  async function loadRelated() {
    const id = currentSeries.value?.id;
    if (!id) return;
    const seq = seriesRequestSeq;
    const request = ++relatedSeq;
    relatedError.value = '';
    try {
      const res = await bridgeApi.getRelated(id);
      if (seq !== seriesRequestSeq || request !== relatedSeq || res.seriesId !== id) return;
      const visible = visibleRelated(res.related, res.nextUpcomingSeason, opts.hiddenIds.value);
      relatedWorks.value = visible.rows;
      nextUpcomingSeason.value = visible.next;
    } catch (err) {
      if (seq === seriesRequestSeq && request === relatedSeq) relatedError.value = opts.message(err);
    }
  }

  async function openSeries(series: SeriesItem, epIdx?: number, seekMs?: number) {
    if (opts.hiddenIds.value.has(series.id)) return opts.notifyToast('此剧已隐藏');
    let targetEp = epIdx ?? 0;
    let targetSeek = seekMs ?? 0;
    let autoResumed = false;
    if (epIdx === undefined && seekMs === undefined) {
      const hist = opts.activeHistory.value.find(h => h.series.id === series.id);
      if (hist && (hist.episodeIndex > 0 || hist.positionMs > 3000)) {
        targetEp = hist.episodeIndex;
        targetSeek = hist.positionMs;
        autoResumed = true;
      }
    }
    opts.nav.value = 'feed';
    invalidateSeries();
    const seq = seriesRequestSeq;
    intended = series;
    intendedIndex = targetEp;
    lastPosition = targetSeek;
    opening.value = true;
    playerLoadingMsg.value = '正在获取《' + series.title + '》剧集列表…';
    try {
      const detail = await bridgeApi.getDetail(series.id);
      if (seq !== seriesRequestSeq) return;
      if (detail.series.id !== series.id || !detail.episodes.length) throw new Error('未取得匹配的可播放剧集');
      currentSeries.value = detail.series;
      currentEpisodes.value = detail.episodes;
      const boundedEp = Math.max(0, Math.min(targetEp, detail.episodes.length - 1));
      if (autoResumed) opts.notifyToast(`已自动续播至第 ${boundedEp + 1} 集`);
      void playEpisode(boundedEp, targetSeek);
      void loadRelated();
    } catch (err) {
      if (seq !== seriesRequestSeq) return;
      opening.value = false;
      openFailed.value = true;
      playerLoadingMsg.value = opts.message(err);
    }
  }

  // 同集换源时保留旧流，只有已验证归属的替代流才能接管；返回是否成功接管播放。
  async function playEpisode(idx: number, seekMs = 0, tier?: RenditionTier, force = false): Promise<boolean> {
    const series = currentSeries.value;
    const episodeId = currentEpisodes.value[idx];
    if (!series || !episodeId || opts.hiddenIds.value.has(series.id)) return false;
    suspendedPlayback.value = null;
    if (episodeId !== activeEpisodeKey) {
      failedTierUrls.clear();
      activeEpisodeKey = episodeId;
    }
    const previous = playSession.value;
    const replacing = previous?.episodeId === episodeId && idx === episodeIndex.value;
    if (!replacing) {
      clearEpisode();
      lastPosition = seekMs;
      episodeIndex.value = intendedIndex = idx;
    }
    const seq = ++playRequestSeq;
    const owner = seriesRequestSeq;
    const current = () =>
      seq === playRequestSeq &&
      owner === seriesRequestSeq &&
      currentSeries.value?.id === series.id &&
      currentEpisodes.value[episodeIndex.value] === episodeId;
    opening.value = true;
    openFailed.value = false;
    playerLoadingMsg.value = '正在协商第 ' + (idx + 1) + ' 集播放流…';
    const request = {
      episodeId,
      maxQuality: tier?.quality || preferredMaxQuality.value,
      exactUrl: tier?.url,
      codec: tier?.codec,
      bitrate: tier?.bitrate,
      forceTranscode: force,
      allowDirectHevc: !force && allowDirectHevc.value,
      avoidVvc: !tier && avoidVvcSeriesIds.has(series.id),
      nextEpisodeIds: currentEpisodes.value.slice(idx + 1, idx + 3),
    };
    try {
      const opened = await bridgeApi.openPlay(request).catch(err => {
        if (!current() || !(err instanceof BridgeError) || err.failure.code !== 'SOURCE_EXPIRED') throw err;
        return bridgeApi.openPlay({ ...request, exactUrl: undefined });
      });
      if (!current() || opened.episodeId !== episodeId) {
        retire(opened);
        if (current()) throw new Error('播放流与选集不匹配');
        return false;
      }
      if (
        !force &&
        opened.mode === 'direct' &&
        hevcTracks(opened).some(
          t =>
            failedProfiles.has(t.codecs || t.fourcc) ||
            (t.codecs && !document.createElement('video').canPlayType('video/mp4; codecs="' + t.codecs + '"')),
        )
      ) {
        retire(opened);
        return await playEpisode(idx, lastPosition, opened.activeTier, true);
      }
      resuming.value = replacing || lastPosition > 0;
      pendingSeekMs.value = lastPosition;
      playSession.value = opened;
      if (replacing) retire(previous);
      playerLoadingMsg.value = '';
      void loadCommentsAndDanmaku();
      return true;
    } catch (err) {
      if (!current()) return false;
      if (replacing) opts.notifyToast('换源失败，已保留原播放流。' + opts.message(err));
      else {
        openFailed.value = true;
        playerLoadingMsg.value = opts.message(err);
      }
      return false;
    } finally {
      if (current()) opening.value = false;
    }
  }

  function onTheatrePlaybackError(pos: number, id: string, _detail?: string) {
    const session = playSession.value;
    if (!session || !ownsStream(id)) return;
    if (!session.transcoded) {
      for (const track of hevcTracks(session)) failedProfiles.add(track.codecs || track.fourcc);
      const fbKey = fallbackKeyForSession(session.episodeId, session.activeTier?.url || session.playUrl);
      if (!fallbackAttemptedKeys.has(fbKey)) {
        fallbackAttemptedKeys.add(fbKey);
        lastPosition = pos;
        opts.notifyToast('直出解码异常，正在切换兼容转码…');
        void playEpisode(episodeIndex.value, pos, session.activeTier, true);
        return;
      }
    }
    const activeUrl = session.activeTier?.url;
    if (activeUrl) failedTierUrls.add(activeUrl);
    if (currentSeries.value && (isVvcCodec(session.activeTier?.codec) || isVvcCodec(session.sourceCodec))) {
      avoidVvcSeriesIds.add(currentSeries.value.id);
    }
    const nextTier = pickNextCompatibleTier(session.tiers, failedTierUrls, activeUrl);
    if (!nextTier) return;
    lastPosition = pos;
    opts.notifyToast(`当前片源解码异常，已自动切换至 ${nextTier.label}`);
    void playEpisode(episodeIndex.value, pos, nextTier, nextTier.requiresTranscode);
  }

  function switchNextCompatibleTier() {
    const session = playSession.value;
    if (!session || opening.value) return;
    const activeUrl = session.activeTier?.url;
    if (activeUrl) failedTierUrls.add(activeUrl);
    const nextTier = pickNextCompatibleTier(session.tiers, failedTierUrls, activeUrl);
    if (!nextTier) {
      opts.notifyToast('暂无更多可切换的兼容片源');
      return;
    }
    void playEpisode(episodeIndex.value, lastPosition, nextTier, nextTier.requiresTranscode);
  }

  function onTheatreRetry(force: boolean, id: string) {
    if (!ownsStream(id) || opening.value) return;
    const session = playSession.value;
    if (session && !force) {
      fallbackAttemptedKeys.delete(fallbackKeyForSession(session.episodeId, session.activeTier?.url || session.playUrl));
    }
    void playEpisode(episodeIndex.value, lastPosition, session?.activeTier, force);
  }

  async function switchQualityTier(tier: RenditionTier) {
    if (opening.value || !playSession.value?.tiers.includes(tier)) return;
    if (tier.url === playSession.value.activeTier?.url) return;
    opts.notifyToast(`正在切换清晰度：${tier.label}…`);
    const ok = await playEpisode(episodeIndex.value, lastPosition, tier);
    if (ok && tier.quality > 0) {
      preferredMaxQuality.value = normalizePreferredQuality(tier.quality, preferredMaxQuality.value);
    }
  }

  function onEpisodeEnded(id: string) {
    if (!ownsStream(id) || opening.value) return;
    if (episodeIndex.value + 1 < currentEpisodes.value.length) {
      void playEpisode(episodeIndex.value + 1);
    } else {
      opts.notifyToast(`《${currentSeries.value?.title ?? '本剧'}》共 ${currentEpisodes.value.length} 集已全部播完`);
    }
  }

  function onPlayProgress(posMs: number, durMs: number, id: string) {
    if (!currentSeries.value || !ownsStream(id)) return;
    lastPosition = posMs;
    void loadDanmakuWindow();
    if (Date.now() - lastProgressSyncAt < 8000) return;
    lastProgressSyncAt = Date.now();
    const epId = currentEpisodes.value[episodeIndex.value];
    if (epId) opts.onUpsertLocalHistory(currentSeries.value, epId, episodeIndex.value, posMs);
    void bridgeApi
      .uploadProgress(currentSeries.value, epId, episodeIndex.value, posMs, durMs, currentEpisodes.value.length)
      .catch(() => undefined);
  }

  async function loadDanmakuWindow() {
    const session = playSession.value;
    const series = currentSeries.value;
    const end = Math.min(7200000, session?.durationMs && session.durationMs > 0 ? session.durationMs : 600000);
    if (
      !danmakuEnabled.value ||
      !session ||
      !series ||
      loadingWindow ||
      nextMs >= end ||
      nextMs > lastPosition + 10000 ||
      danmakuFailCount >= DANMAKU_MAX_RETRIES ||
      Date.now() < danmakuRetryAfter
    ) return;
    const seq = windowSeq;
    loadingWindow = true;
    try {
      const res = await bridgeApi.getDanmaku(series.id, session.episodeId, nextMs, end, cursor);
      if (seq !== windowSeq || !ownsStream(session.streamId) || !danmakuEnabled.value) return;
      const fresh = filterNewDanmakuItems(danmakuItems.value, res.items);
      if (fresh.length) danmakuItems.value.push(...fresh);
      cursor = res.hasMore ? res.nextCursor : '';
      nextMs = res.nextMS > nextMs ? res.nextMS : end;
      danmakuFailCount = 0;
      danmakuRetryAfter = 0;
    } catch (err) {
      if (seq === windowSeq) {
        if (isAbortError(err)) return;
        danmakuFailCount += 1;
        danmakuRetryAfter = Date.now() + computeDanmakuBackoffMs(danmakuFailCount);
        if (danmakuFailCount === 1 || danmakuFailCount >= DANMAKU_MAX_RETRIES) {
          opts.notifyToast(
            danmakuFailCount >= DANMAKU_MAX_RETRIES
              ? '弹幕连续加载失败，可刷新评论重试'
              : '弹幕加载失败，稍后将自动重试',
          );
        }
      }
    } finally {
      if (seq === windowSeq) loadingWindow = false;
    }
  }

  watch(danmakuEnabled, () => {
    resetDanmaku();
    void loadDanmakuWindow();
  });

  async function loadCommentsAndDanmaku() {
    const session = playSession.value;
    const series = currentSeries.value;
    if (!session || !series) return;
    resetDanmaku();
    void loadDanmakuWindow();
    try {
      const res = await bridgeApi.getComments(series.id, session.episodeId);
      if (ownsStream(session.streamId)) {
        commentsList.value = res.comments?.items ?? [];
        reviewsList.value = res.reviews?.items ?? [];
        seriesRating.value = res.rating ?? 0;
        seriesRatingCount.value = res.ratingCount ?? 0;
      }
    } catch (err) {
      if (ownsStream(session.streamId) && (err as Error).name !== 'AbortError') opts.notifyToast('评论加载失败');
    }
  }

  function handleSeriesHidden(id: string, ownerSeq: number) {
    const at = feedItems.value.findIndex(s => s.id === id);
    if (at >= 0) {
      feedItems.value.splice(at, 1);
      if (at <= feedIndex.value) feedIndex.value--;
    }
    if (ownerSeq !== seriesRequestSeq) {
      relatedWorks.value = relatedWorks.value.filter(w => w.series.id !== id);
      if (nextUpcomingSeason.value?.series.id === id) nextUpcomingSeason.value = null;
      return;
    }
    invalidateSeries();
    intended = null;
    opts.notifyToast('已隐藏此剧，可在「书签」页面恢复');
    if (!feedMore && feedIndex.value + 1 >= feedItems.value.length) void loadFeed(true);
    else stepFeed(1);
  }

  function forceCompatibleCurrentEpisode() {
    void playEpisode(episodeIndex.value, lastPosition, undefined, true);
  }

  return {
    feedSources,
    feedSource,
    feedItems,
    feedIndex,
    currentSeries,
    currentEpisodes,
    episodeIndex,
    pendingSeekMs,
    resuming,
    playSession,
    playerLoadingMsg,
    openFailed,
    opening,
    relatedError,
    relatedWorks,
    nextUpcomingSeason,
    commentsList,
    reviewsList,
    seriesRating,
    seriesRatingCount,
    danmakuItems,
    suspendedPlayback,
    danmakuEnabled,
    casLevel,
    audioLevel,
    isCurrentFavorite,
    activeOverride,
    hasAlternativeTier,
    getSeriesRequestSeq: () => seriesRequestSeq,
    isFeedLoading: () => feedLoading,
    ownsStream,
    isActiveRelatedWork: (work: RelatedWorkItem) =>
      relatedWorks.value.includes(work) || nextUpcomingSeason.value === work,
    flushCurrentProgress,
    handleWindowHidden,
    resumeSuspendedPlayback,
    invalidateSeries,
    loadFeed,
    switchFeedSource,
    stepFeed,
    retryOpen,
    openSeries,
    playEpisode,
    loadRelated,
    switchQualityTier,
    onTheatrePlaybackError,
    switchNextCompatibleTier,
    onTheatreRetry,
    onEpisodeEnded,
    onPlayProgress,
    loadCommentsAndDanmaku,
    handleSeriesHidden,
    forceCompatibleCurrentEpisode,
  };
}
