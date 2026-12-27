// SPDX-License-Identifier: GPL-3.0-only

import { computed, onBeforeUnmount, onMounted, reactive, ref, type ComputedRef, type Ref } from 'vue';
import { bridgeApi, mergeSeries, type SeriesItem } from '../api/bridge';
import { fetchWaterfallBatch, isAbortError, shouldReportHomeLoadError } from '../utils/appState';
import type { HomeChannelKey } from '../components/HomeView.vue';
import type { RankBoardKey } from '../components/RankingView.vue';

export interface HomeViewExpose {
  scrollToTop: () => void;
  checkAutoLoad: () => void;
}

export interface UseHomeAndCatalogOptions {
  nav: Ref<string>;
  hiddenIds: ComputedRef<Set<string>>;
  failedCovers: Set<string>;
  homeViewRef: Ref<HomeViewExpose | null>;
  notifyToast: (msg: string) => void;
  message: (err: unknown) => string;
  onSwitchToTheater: () => void;
}

/**
 * 统一管理首页频道瀑布流与轮播、剧场分类筛选与搜索联想、以及热播榜单状态。
 */
export function useHomeAndCatalog(opts: UseHomeAndCatalogOptions) {
  // ===== 1. 首页推荐与轮播 =====
  const homeChannels: Array<{ id: HomeChannelKey; label: string }> = [
    { id: 'recommend', label: '推荐' },
    { id: 'real-drama', label: '真人短剧' },
    { id: 'comic-drama', label: '精品漫剧' },
    { id: 'hot', label: '热门' },
    { id: 'ai', label: 'AI 短剧' },
  ];
  const homeChannel = ref<HomeChannelKey>('recommend');
  const homeItems = ref<SeriesItem[]>([]);
  const homeRankPool = ref<SeriesItem[]>([]);
  const homeLoading = ref(false);
  const homeHasMore = ref(true);
  const homeLoadError = ref('');
  const heroIndex = ref(0);
  const heroHovered = ref(false);
  let homeSeq = 0;
  let heroTimer: number | null = null;
  let homeAutoLoadTimer = 0;
  const HOME_RANK_BATCH = 18;

  const homeSectionTitle = computed(() => {
    switch (homeChannel.value) {
      case 'real-drama':
        return '真人短剧推荐';
      case 'comic-drama':
        return '精品漫剧推荐';
      case 'hot':
        return '全站热播榜';
      case 'ai':
        return 'AI 短剧热推';
      default:
        return '热门推荐';
    }
  });

  const homeVisibleItems = computed(() => homeItems.value.filter(s => !opts.hiddenIds.value.has(s.id)));
  const homeHeroSlides = computed(() => homeVisibleItems.value.slice(0, 5));
  const activeHeroSlide = computed(() => homeHeroSlides.value[heroIndex.value] ?? homeHeroSlides.value[0] ?? null);
  const homeSpotlightCards = computed(() => homeVisibleItems.value.slice(5, 11));
  const homeGridCards = computed(() => homeVisibleItems.value.slice(11));

  function stepHero(delta: number) {
    const total = homeHeroSlides.value.length;
    if (total <= 1) return;
    heroIndex.value = (heroIndex.value + delta + total) % total;
  }

  function clearHomeAutoLoadTimer() {
    clearTimeout(homeAutoLoadTimer);
  }

  async function loadHomeFeed(reset = false) {
    if (!reset && (homeLoading.value || !homeHasMore.value)) return;
    const seq = ++homeSeq;
    const ch = homeChannel.value;
    homeLoading.value = true;
    homeLoadError.value = '';
    if (reset) {
      heroIndex.value = 0;
      homeHasMore.value = true;
      homeItems.value = [];
      homeRankPool.value = [];
    }
    try {
      if (ch === 'hot' || ch === 'ai') {
        if (reset || !homeRankPool.value.length) {
          const res = await bridgeApi.getRanking(ch === 'hot' ? 'ALL' : 'AI', reset, 'home-ranking');
          if (seq !== homeSeq) return;
          homeRankPool.value = mergeSeries([], res.items, opts.hiddenIds.value);
        }
        const nextEnd = Math.min(homeRankPool.value.length, reset ? 29 : homeItems.value.length + HOME_RANK_BATCH);
        homeItems.value = homeRankPool.value.slice(0, nextEnd);
        homeHasMore.value = nextEnd < homeRankPool.value.length;
      } else {
        // 首次至少拉满 29 部（5 轮播 + 6 宫格 + 18 张 3 行整齐瀑布流），后续每次触底至少追加 12 部；连续无新增则停止自动触底。
        const targetCount = reset ? 29 : homeItems.value.length + 12;
        const batch = await fetchWaterfallBatch({
          existing: homeItems.value,
          hidden: opts.hiddenIds.value,
          targetCount,
          maxLoops: 4,
          fetchPage: (loopIdx) => bridgeApi.getFeed(ch, reset && loopIdx === 0, 'home-feed'),
          isCurrent: () => seq === homeSeq,
        });
        if (batch.aborted || seq !== homeSeq) return;
        homeItems.value = batch.items;
        homeHasMore.value = batch.hasMore;
      }
    } catch (err) {
      if (seq === homeSeq) {
        if (!shouldReportHomeLoadError(err, opts.nav.value)) return;
        homeLoadError.value = opts.message(err);
        if (reset) opts.notifyToast(homeLoadError.value);
      }
    } finally {
      if (seq === homeSeq) {
        homeLoading.value = false;
        clearTimeout(homeAutoLoadTimer);
        homeAutoLoadTimer = window.setTimeout(() => {
          if (opts.nav.value === 'home') opts.homeViewRef.value?.checkAutoLoad();
        }, 120);
      }
    }
  }

  function refreshHomeChannel() {
    opts.failedCovers.clear();
    opts.homeViewRef.value?.scrollToTop();
    void loadHomeFeed(true);
  }

  function switchHomeChannel(ch: HomeChannelKey) {
    if (homeChannel.value === ch && homeItems.value.length) return;
    homeChannel.value = ch;
    opts.homeViewRef.value?.scrollToTop();
    void loadHomeFeed(true);
  }

  // ===== 2. 剧场筛选与搜索 =====
  const theaterMode = ref<'discovery' | 'search'>('discovery');
  const theaterLoading = ref(false);
  const searchText = ref('');
  const searchKeyword = ref('');
  const searchPage = ref(1);
  const searchItems = ref<SeriesItem[]>([]);
  const searchHasMore = ref(false);
  const suggestions = ref<string[]>([]);
  const discoveryParams = reactive<Record<string, string>>({});
  const discoveryGroups = ref<Array<{ type: string; label: string; options: Array<{ id: string; label: string }> }>>([]);
  const discoveryItems = ref<SeriesItem[]>([]);
  const discoveryNext = ref<{ offset: number; session: string; page: number } | null>(null);

  let suggestTimer = 0;
  let searchSeq = 0;
  let discoverySeq = 0;
  let rankSeq = 0;
  let searching = false;
  let discovering = false;

  function clearSuggestions() {
    clearTimeout(suggestTimer);
    bridgeApi.cancel('/api/suggest');
    suggestions.value = [];
  }

  function onSearchInput() {
    clearSuggestions();
    const kw = searchText.value.trim();
    if (kw) {
      suggestTimer = window.setTimeout(() => {
        void bridgeApi
          .suggest(kw)
          .then(res => {
            if (searchText.value.trim() === kw) suggestions.value = res.items.slice(0, 8);
          })
          .catch(() => undefined);
      }, 180);
    }
  }

  async function runSearch(kw: string, page: number) {
    const q = kw.trim().slice(0, 80);
    if (!q || (searching && (page > 1 || q === searchKeyword.value))) return;
    const seq = ++searchSeq;
    clearSuggestions();
    searching = true;
    theaterLoading.value = true;
    searchText.value = searchKeyword.value = q;
    opts.onSwitchToTheater();
    theaterMode.value = 'search';
    if (page === 1) {
      searchItems.value = [];
      searchHasMore.value = false;
    }
    try {
      const res = await bridgeApi.search(q, page);
      if (seq !== searchSeq) return;
      searchPage.value = page;
      searchItems.value = mergeSeries(searchItems.value, res.items, opts.hiddenIds.value);
      searchHasMore.value = res.hasMore && page < 100;
    } catch (err) {
      if (seq === searchSeq) opts.notifyToast(opts.message(err) + '，点击搜索刷新首页');
    } finally {
      if (seq === searchSeq) {
        searching = false;
        theaterLoading.value = false;
      }
    }
  }

  async function loadDiscovery(reset: boolean) {
    if (!reset && (discovering || !discoveryNext.value)) return;
    const seq = ++discoverySeq;
    discovering = true;
    theaterLoading.value = true;
    if (reset) {
      opts.failedCovers.clear();
      discoveryItems.value = [];
      discoveryNext.value = null;
    }
    try {
      const res = await bridgeApi.getDiscovery({ ...discoveryParams, ...discoveryNext.value });
      if (seq !== discoverySeq) return;
      if (res.groups.length) discoveryGroups.value = res.groups;
      discoveryItems.value = mergeSeries(discoveryItems.value, res.items, opts.hiddenIds.value);
      discoveryNext.value = res.nextCursor;
    } catch (err) {
      if (seq === discoverySeq) opts.notifyToast(opts.message(err));
    } finally {
      if (seq === discoverySeq) {
        discovering = false;
        theaterLoading.value = false;
      }
    }
  }

  function backToDiscovery() {
    theaterMode.value = 'discovery';
    if (!discoveryItems.value.length) void loadDiscovery(true);
  }

  function chooseDiscoveryFilter(type: string, id: string) {
    if (type === 'genre') {
      Object.keys(discoveryParams).forEach((k) => delete discoveryParams[k]);
    }
    if (discoveryParams[type] === id) delete discoveryParams[type];
    else discoveryParams[type] = id;
    void loadDiscovery(true);
  }

  function loadMoreTheater() {
    if (theaterLoading.value) return;
    if (theaterMode.value === 'discovery' && discoveryNext.value) {
      void loadDiscovery(false);
    } else if (theaterMode.value === 'search' && searchHasMore.value) {
      void runSearch(searchKeyword.value, searchPage.value + 1);
    }
  }

  const theaterItems = computed(() => (theaterMode.value === 'search' ? searchItems.value : discoveryItems.value));
  const theaterHasMore = computed(() =>
    theaterMode.value === 'discovery' ? Boolean(discoveryNext.value) : searchHasMore.value,
  );

  // ===== 3. 热播榜单 =====
  const rankBoards: Array<{ id: RankBoardKey; label: string }> = [
    { id: 'ALL', label: '综合榜' },
    { id: 'REAL', label: '真人榜' },
    { id: 'COMIC', label: '漫剧榜' },
    { id: 'AI', label: 'AI 榜' },
  ];
  const rankBoard = ref<RankBoardKey>('ALL');
  const rankLoading = ref(false);
  const rankItems = ref<SeriesItem[]>([]);
  const rankTopics = ref<string[]>([]);
  const rankTopic = ref('');
  const rankPositions = ref<Record<string, { rank: number | null; heat: string; metrics: string }>>({});

  const filteredRankItems = computed(() =>
    rankTopic.value ? rankItems.value.filter((i) => i.tags.includes(rankTopic.value)) : rankItems.value,
  );

  async function loadRanking(board: RankBoardKey) {
    rankBoard.value = board;
    rankTopic.value = '';
    const seq = ++rankSeq;
    rankLoading.value = true;
    rankTopics.value = [];
    rankItems.value = [];
    const res = await bridgeApi.getRanking(board, false, 'tab-ranking').catch(err => {
      if (seq === rankSeq && !isAbortError(err)) opts.notifyToast(opts.message(err));
    });
    if (seq === rankSeq) rankLoading.value = false;
    if (!res || seq !== rankSeq) return;
    rankItems.value = mergeSeries([], res.items, opts.hiddenIds.value);
    rankTopics.value = res.topics;
    rankPositions.value = res.positions;
  }

  function pruneHiddenFromCatalog(seriesId: string) {
    for (const list of [discoveryItems, searchItems, rankItems]) {
      list.value = list.value.filter(s => s.id !== seriesId);
    }
  }

  onMounted(() => {
    heroTimer = window.setInterval(() => {
      if (opts.nav.value === 'home' && !heroHovered.value && homeHeroSlides.value.length > 1) stepHero(1);
    }, 6000);
  });

  onBeforeUnmount(() => {
    if (heroTimer) {
      clearInterval(heroTimer);
      heroTimer = null;
    }
    clearTimeout(homeAutoLoadTimer);
    clearSuggestions();
  });

  return {
    homeChannels,
    homeChannel,
    homeItems,
    homeLoading,
    homeHasMore,
    homeLoadError,
    heroIndex,
    heroHovered,
    homeSectionTitle,
    homeVisibleItems,
    homeHeroSlides,
    activeHeroSlide,
    homeSpotlightCards,
    homeGridCards,
    stepHero,
    clearHomeAutoLoadTimer,
    loadHomeFeed,
    refreshHomeChannel,
    switchHomeChannel,
    theaterMode,
    theaterLoading,
    searchText,
    searchKeyword,
    suggestions,
    discoveryParams,
    discoveryGroups,
    discoveryItems,
    theaterItems,
    theaterHasMore,
    clearSuggestions,
    onSearchInput,
    runSearch,
    loadDiscovery,
    backToDiscovery,
    chooseDiscoveryFilter,
    loadMoreTheater,
    rankBoards,
    rankBoard,
    rankLoading,
    rankItems,
    rankTopics,
    rankTopic,
    rankPositions,
    filteredRankItems,
    loadRanking,
    pruneHiddenFromCatalog,
  };
}
