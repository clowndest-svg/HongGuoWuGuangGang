// SPDX-License-Identifier: GPL-3.0-only

import { computed, reactive, ref, type Ref } from 'vue';
import {
  bridgeApi,
  mergeHistory,
  mergeSeries,
  type BookmarkRecord,
  type CloudReservationItem,
  type HistoryRecord,
  type RelatedWorkItem,
  type SeriesItem,
  type SeriesOverrideConfig,
} from '../api/bridge';
import { normalizeReservationId } from '../utils/emoji';
import { mergeCloudReservationsList, validateRelayPort } from '../utils/appState';

export interface UseAccountLibraryOptions {
  busy: Set<string>;
  guarded: (key: string, action: () => Promise<void>) => Promise<void>;
  failedCovers: Set<string>;
  notifyToast: (msg: string) => void;
  message: (err: unknown) => string;
  onRequireLogin: () => void;
  onSwitchToRelay: () => void;
}

/**
 * 统一管理红果账号云端同步、本地收藏/历史/书签/隐藏列表、专属跳过配置、
 * 出品方弹窗、电视画质伴机与局域网一键投屏。
 */
export function useAccountLibrary(opts: UseAccountLibraryOptions) {
  const account = reactive({ signedIn: false, nickname: '' });
  const cloudLoading = ref(false);
  const cloudFavorites = ref<SeriesItem[]>([]);
  const cloudHistory = ref<HistoryRecord[]>([]);
  const cloudReservations = ref<CloudReservationItem[]>([]);
  const optimisticReservations = reactive(new Map<string, CloudReservationItem>());
  const recentUnreservedUntil = new Map<string, number>();
  const reservationsHasMore = ref(false);

  const localFavorites = ref<SeriesItem[]>([]);
  const localHistory = ref<HistoryRecord[]>([]);
  const bookmarks = ref<BookmarkRecord[]>([]);
  const hiddenList = ref<SeriesItem[]>([]);
  const overridesMap = ref<Record<string, SeriesOverrideConfig>>({});
  const tvConsoleUrl = ref('');

  const relayInfo = reactive({ running: false, port: 46521, host: '', hosts: [] as string[] });
  const relayPort = ref<number | string>(46521);
  const relayToken = ref(
    Array.from(crypto.getRandomValues(new Uint8Array(8)), (b) => b.toString(16).padStart(2, '0')).join(''),
  );

  const producerModal = reactive({ visible: false, name: '', works: [] as SeriesItem[] });

  const hiddenIds = computed(() => new Set(hiddenList.value.map(s => s.id)));
  const activeFavorites = computed(() =>
    (account.signedIn ? cloudFavorites.value : localFavorites.value).filter(s => !hiddenIds.value.has(s.id)),
  );
  const activeHistory = computed(() =>
    mergeHistory(cloudHistory.value, localHistory.value, hiddenIds.value, account.signedIn),
  );
  const localHistoryIds = computed(() => new Set(localHistory.value.map(h => h.series.id)));

  const reservedIds = computed(() => {
    const set = new Set<string>();
    if (!account.signedIn) return set;
    for (const r of cloudReservations.value) {
      const k1 = normalizeReservationId(r.series.id);
      if (k1) set.add(k1);
      const k2 = normalizeReservationId(r.itemId ?? '');
      if (k2) set.add(k2);
    }
    for (const [k, r] of optimisticReservations.entries()) {
      if (k) set.add(k);
      const k1 = normalizeReservationId(r.series.id);
      if (k1) set.add(k1);
    }
    return set;
  });

  function isSeriesReserved(seriesId: string): boolean {
    const key = normalizeReservationId(seriesId);
    return Boolean(key && reservedIds.value.has(key));
  }

  function mergeCloudReservations(rows: CloudReservationItem[], pruneAbsentUnreserved = true): CloudReservationItem[] {
    return mergeCloudReservationsList(
      rows,
      optimisticReservations,
      recentUnreservedUntil,
      Date.now(),
      pruneAbsentUnreserved,
    );
  }

  let accountSeq = 0;
  let onlineOffset = 0;
  let pendingOffset = 0;
  let lastAccountSyncAt = 0;
  const saveQueues = new Map<string, Promise<void>>();
  let overrideRevision = 0;

  function invalidateAccountSync() {
    accountSeq++;
  }

  async function refreshAllAccountAndExtras(force = true) {
    if (!force && lastAccountSyncAt > 0 && Date.now() - lastAccountSyncAt < 15000) return;
    if (force) opts.failedCovers.clear();
    const seq = ++accountSeq;
    const revision = overrideRevision;
    cloudLoading.value = true;
    try {
      const [st, ex] = await Promise.all([bridgeApi.accountStatus(), bridgeApi.getExtrasState()]);
      if (seq !== accountSeq) return;
      account.signedIn = st.signedIn;
      account.nickname = st.profile?.nickname ?? '';
      localFavorites.value = ex.localFavorites;
      localHistory.value = ex.localHistory;
      bookmarks.value = ex.bookmarks;
      hiddenList.value = ex.hidden;
      if (revision === overrideRevision && !saveQueues.size) overridesMap.value = ex.overrides;
      tvConsoleUrl.value = ex.tvConsoleUrl;
      if (!st.signedIn) {
        cloudFavorites.value = [];
        cloudHistory.value = [];
        cloudReservations.value = [];
        optimisticReservations.clear();
        recentUnreservedUntil.clear();
        reservationsHasMore.value = false;
        lastAccountSyncAt = Date.now();
        return;
      }
      const cloud = await bridgeApi.getCloud();
      if (seq !== accountSeq) return;
      if (cloud.partial) opts.notifyToast('部分云端数据未同步，请稍后刷新');
      if (cloud.favoritesOk !== false) cloudFavorites.value = cloud.favorites;
      if (cloud.historyOk !== false) cloudHistory.value = cloud.history;
      if (cloud.onlineReservationsOk !== false || cloud.pendingReservationsOk !== false) {
        cloudReservations.value = mergeCloudReservations(cloud.reservations);
        onlineOffset = cloud.onlineOffset;
        pendingOffset = cloud.pendingOffset;
        reservationsHasMore.value = cloud.reservationsHasMore;
      }
      lastAccountSyncAt = Date.now();
    } catch (err) {
      if (seq === accountSeq) opts.notifyToast(opts.message(err));
    } finally {
      if (seq === accountSeq) cloudLoading.value = false;
    }
  }

  async function logoutAccount() {
    await opts.guarded('logout', async () => {
      await bridgeApi.logout();
      lastAccountSyncAt = 0;
      await refreshAllAccountAndExtras(true);
      opts.notifyToast('已退出红果账号');
    });
  }

  function removeFavoriteItem(series: SeriesItem) {
    void opts.guarded('favorite:' + series.id, async () => {
      const res = await bridgeApi.toggleFavorite(series, false);
      if (account.signedIn) {
        if (res.confirmed && res.favorites) cloudFavorites.value = res.favorites;
        else cloudFavorites.value = cloudFavorites.value.filter(f => f.id !== series.id);
      } else {
        localFavorites.value = localFavorites.value.filter(f => f.id !== series.id);
      }
      opts.notifyToast(`已取消收藏《${series.title}》`);
    });
  }

  function toggleSeriesFavorite(series: SeriesItem | null, add: boolean, isStillCurrent: (id: string) => boolean) {
    if (!series || hiddenIds.value.has(series.id)) return;
    const id = series.id;
    void opts.guarded('favorite:' + id, async () => {
      const res = await bridgeApi.toggleFavorite(series, add);
      if (account.signedIn) {
        if (res.confirmed && res.favorites) {
          cloudFavorites.value = res.favorites;
        } else if (add) {
          cloudFavorites.value = mergeSeries([series], cloudFavorites.value, new Set());
        } else {
          cloudFavorites.value = cloudFavorites.value.filter(f => f.id !== id);
        }
      } else {
        if (add) localFavorites.value = mergeSeries([series], localFavorites.value, new Set());
        else localFavorites.value = localFavorites.value.filter(f => f.id !== id);
      }
      if (isStillCurrent(id)) opts.notifyToast(add ? '已加入追剧' : '已取消追剧');
    });
  }

  function upsertLocalHistoryMemory(series: SeriesItem, epId: string, epIdx: number, posMs: number) {
    const updatedAt = Date.now();
    const next = localHistory.value.filter(h => h.series.id !== series.id);
    next.unshift({ series, episodeId: epId, episodeIndex: epIdx, positionMs: posMs, updatedAt, source: 'local' });
    localHistory.value = next;
  }

  function deleteHistoryItem(seriesId: string) {
    void opts.guarded('history:' + seriesId, async () => {
      await bridgeApi.removeLocalHistory(seriesId);
      localHistory.value = localHistory.value.filter(h => h.series.id !== seriesId);
      opts.notifyToast('已删除该条本机观看记录');
    });
  }

  function clearLocalHistoryItems() {
    void opts.guarded('history:clear', async () => {
      await bridgeApi.clearLocalHistory();
      localHistory.value = [];
      opts.notifyToast('已清空本机观看历史');
    });
  }

  function openProducerForSeries(id: string, isStillOwner: () => boolean) {
    void opts.guarded('producer:' + id, async () => {
      const res = await bridgeApi.getProducer(id);
      if (!isStillOwner()) return;
      producerModal.name = res.producer?.name ?? '未知出品方';
      producerModal.works = res.works;
      producerModal.visible = true;
    });
  }

  function hideSeriesRecord(series: SeriesItem, onHidden: () => void) {
    void opts.guarded('hide:' + series.id, async () => {
      await bridgeApi.hideSeries(series);
      hiddenList.value = mergeSeries(hiddenList.value, [series], new Set());
      onHidden();
    });
  }

  // 先合并局部设置，再按剧串行提交，不从异步完成时的选中项取 ID。
  function saveSeriesOverride(o: SeriesOverrideConfig, id: string, currentSeriesId: Ref<string | undefined>) {
    if (currentSeriesId.value !== id) return;
    const merged = { ...overridesMap.value[id], ...o };
    overridesMap.value[id] = merged;
    overrideRevision++;
    const task: Promise<void> = (saveQueues.get(id) ?? Promise.resolve())
      .then(async () => {
        await bridgeApi.saveSeriesOverride(id, merged);
      })
      .catch(err => opts.notifyToast(opts.message(err)))
      .finally(() => {
        if (saveQueues.get(id) === task) saveQueues.delete(id);
      });
    saveQueues.set(id, task);
  }

  function addBookmarkRecord(series: SeriesItem, epIdx: number, epId: string, posMs: number) {
    void opts.guarded(`bookmark-add:${epId}`, async () => {
      const record: BookmarkRecord = {
        series,
        episodeIndex: epIdx,
        episodeId: epId,
        positionMs: Math.max(0, Math.round(posMs)),
        createdAt: Date.now(),
      };
      await bridgeApi.addBookmark(record);
      bookmarks.value = [
        record,
        ...bookmarks.value.filter((x) => !(x.episodeId === record.episodeId && x.createdAt === record.createdAt)),
      ];
      opts.notifyToast('已添加精彩场景书签');
    });
  }

  function deleteBookmark(b: BookmarkRecord) {
    void opts.guarded(`bookmark:${b.episodeId}-${b.createdAt}`, async () => {
      await bridgeApi.removeBookmark(b.createdAt, b.episodeId);
      bookmarks.value = bookmarks.value.filter(x => !(x.episodeId === b.episodeId && x.createdAt === b.createdAt));
      opts.notifyToast('已删除该精彩场景书签');
    });
  }

  function restoreHidden(id: string) {
    void opts.guarded('unhide:' + id, async () => {
      await bridgeApi.unhideSeries(id);
      hiddenList.value = hiddenList.value.filter(s => s.id !== id);
      opts.notifyToast('已恢复该剧显示');
    });
  }

  function reserveWork(work: RelatedWorkItem, isValidWork: boolean) {
    if (hiddenIds.value.has(work.series.id) || !work.upcoming || !isValidWork) return;
    if (!account.signedIn) {
      opts.onRequireLogin();
      opts.notifyToast('请先登录红果账号后再预约新季');
      return;
    }
    const key = normalizeReservationId(work.series.id);
    if (!key || isSeriesReserved(key)) return;
    void opts.guarded('reserve:' + key, async () => {
      const res = await bridgeApi.reserve(work);
      recentUnreservedUntil.delete(key);
      const placeholder: CloudReservationItem = {
        series: { ...work.series, badge: '待上线' },
        online: false,
        publishAt: 0,
        publishText: '待上线 · 已预约',
        itemId: key,
        itemType: 3,
      };
      const confirmedInPending = Boolean(
        res.confirmed &&
          res.pendingReservations?.some(
            r => normalizeReservationId(r.series.id) === key || normalizeReservationId(r.itemId ?? '') === key,
          ),
      );
      if (confirmedInPending && res.pendingReservations) {
        optimisticReservations.delete(key);
        const onlineRows = cloudReservations.value.filter(r => r.online);
        cloudReservations.value = mergeCloudReservations([...onlineRows, ...res.pendingReservations]);
      } else {
        optimisticReservations.set(key, placeholder);
        cloudReservations.value = mergeCloudReservations(cloudReservations.value);
      }
      opts.notifyToast(confirmedInPending ? `已预约《${work.series.title}》` : `已预约《${work.series.title}》，上线后自动提醒`);
    });
  }

  function cancelReservation(row: CloudReservationItem) {
    const key = normalizeReservationId(row.series.id);
    const itemKey = normalizeReservationId(row.itemId ?? '');
    void opts.guarded('reserve:' + key, async () => {
      await bridgeApi.unreserve(row.series.id, row.itemId, row.itemType);
      const expireAt = Date.now() + 15_000;
      if (key) {
        recentUnreservedUntil.set(key, expireAt);
        optimisticReservations.delete(key);
      }
      if (itemKey) {
        recentUnreservedUntil.set(itemKey, expireAt);
        optimisticReservations.delete(itemKey);
      }
      cloudReservations.value = cloudReservations.value.filter((r) => {
        const rk1 = normalizeReservationId(r.series.id);
        const rk2 = normalizeReservationId(r.itemId ?? '');
        return rk1 !== key && rk2 !== key && (!itemKey || (rk1 !== itemKey && rk2 !== itemKey));
      });
      opts.notifyToast(`已取消预约《${row.series.title}》`);
    });
  }

  function loadMoreRes() {
    void opts.guarded('reservations', async () => {
      const seq = accountSeq;
      const res = await bridgeApi.loadMoreReservations(onlineOffset, pendingOffset);
      if (seq !== accountSeq) return;
      cloudReservations.value = mergeCloudReservations([...cloudReservations.value, ...res.rows], false);
      onlineOffset = res.onlineOffset;
      pendingOffset = res.pendingOffset;
      reservationsHasMore.value = res.hasMore;
    });
  }

  function castSeriesToTv(series: SeriesItem | null) {
    if (!series) return;
    const url = tvConsoleUrl.value.trim();
    if (!url) {
      opts.onSwitchToRelay();
      opts.notifyToast('请先配置局域网电视控制台地址');
      return;
    }
    void opts.guarded('cast:' + series.id, async () => {
      const res = await bridgeApi.castToTv(url, series);
      opts.notifyToast(res.message);
    });
  }

  function saveTvUrl() {
    void opts.guarded('tv-url', async () => {
      await bridgeApi.saveTvConsoleUrl(tvConsoleUrl.value.trim());
      opts.notifyToast('电视控制台地址已保存');
    });
  }

  function toggleRelay() {
    void opts.guarded('relay:toggle', async () => {
      if (relayInfo.running) {
        await bridgeApi.stopRelay();
        relayInfo.running = false;
      } else {
        const token = relayToken.value.trim();
        if (!token) {
          opts.notifyToast('请输入伴机认证令牌');
          return;
        }
        const validPort = validateRelayPort(relayPort.value);
        if (validPort === null) {
          opts.notifyToast('伴机端口需为 1024~65535 之间的整数');
          return;
        }
        const res = await bridgeApi.startRelay(validPort, token);
        relayInfo.running = res.running;
        relayInfo.port = res.port;
        relayPort.value = res.port;
        relayInfo.hosts = res.hosts;
        relayInfo.host = res.host;
      }
    });
  }

  return {
    account,
    cloudLoading,
    cloudReservations,
    reservationsHasMore,
    localHistory,
    localHistoryIds,
    bookmarks,
    hiddenList,
    hiddenIds,
    overridesMap,
    tvConsoleUrl,
    relayInfo,
    relayPort,
    relayToken,
    producerModal,
    activeFavorites,
    activeHistory,
    reservedIds,
    isSeriesReserved,
    invalidateAccountSync,
    refreshAllAccountAndExtras,
    logoutAccount,
    removeFavoriteItem,
    toggleSeriesFavorite,
    upsertLocalHistoryMemory,
    deleteHistoryItem,
    clearLocalHistoryItems,
    openProducerForSeries,
    hideSeriesRecord,
    saveSeriesOverride,
    addBookmarkRecord,
    deleteBookmark,
    restoreHidden,
    reserveWork,
    cancelReservation,
    loadMoreRes,
    castSeriesToTv,
    saveTvUrl,
    toggleRelay,
  };
}
