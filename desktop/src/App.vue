<template>
  <div class="shell">
    <!-- 顶部无边框桌面标题栏（对齐 DESIGN.md 统一矢量图标与键盘可达语义） -->
    <header class="topbar drag-region">
      <div class="brand-area no-drag">
        <button
          v-if="nav !== 'home'"
          type="button"
          class="nav-back-btn"
          title="返回首页"
          aria-label="返回首页"
          @click="selectNav('home')"
        >
          <UiIcon name="arrow-left" :size="15" />
        </button>
        <button type="button" class="brand" aria-label="返回红果短剧首页" @click="selectNav('home')">
          <span class="bili-tv-logo" aria-hidden="true">
            <UiIcon name="tv" :size="18" :stroke-width="2" />
          </span>
          <span class="brand-name">红果短剧</span>
          <span class="brand-tag">PC</span>
        </button>
      </div>

      <!-- 居中圆角胶囊搜索表单（原生回车提交） -->
      <div class="search-box no-drag">
        <form class="search-pill" role="search" @submit.prevent="catalog.runSearch(catalog.searchText.value, 1)">
          <input
            v-model="catalog.searchText.value"
            maxlength="80"
            type="search"
            aria-label="搜索短剧、主角或热门题材"
            placeholder="搜索短剧、主角或热门题材…"
            @input="catalog.onSearchInput"
          />
          <button
            v-if="catalog.searchText.value"
            type="button"
            class="search-clear-btn"
            title="清空"
            aria-label="清空搜索词"
            @click="catalog.searchText.value = ''; catalog.clearSuggestions()"
          >
            <UiIcon name="close" :size="13" />
          </button>
          <button
            type="submit"
            class="search-submit-btn"
            title="搜索"
            aria-label="执行搜索"
          >
            <UiIcon name="search" :size="16" :stroke-width="2.1" />
          </button>
        </form>
        <div v-if="catalog.suggestions.value.length" class="suggest-dropdown card" role="listbox" aria-label="搜索联想词">
          <button
            v-for="word in catalog.suggestions.value"
            :key="word"
            type="button"
            class="suggest-item"
            role="option"
            @click="catalog.runSearch(word, 1)"
          >
            <UiIcon name="search" :size="13" class="suggest-icon" />
            <span>{{ word }}</span>
          </button>
        </div>
      </div>

      <select
        class="compact-nav no-drag btn"
        :value="nav"
        aria-label="页面"
        @change="selectNav(($event.target as HTMLSelectElement).value as NavKey)"
      >
        <option v-for="item in navItems" :key="item.id" :value="item.id">{{ item.label }}</option>
      </select>

      <div class="top-tools no-drag">
        <button
          type="button"
          class="btn btn-subtle theme-toggle-btn"
          :title="themeMode === 'light' ? '切换深色暗夜模式' : '切换经典亮白模式'"
          @click="toggleTheme"
        >
          <UiIcon :name="themeMode === 'light' ? 'moon' : 'sun'" :size="14" />
          <span>{{ themeMode === 'light' ? '暗夜' : '亮白' }}</span>
        </button>
        <button
          type="button"
          class="btn btn-subtle"
          :class="{ 'btn-primary': updateStatus.status === 'available' }"
          @click="onUpdatePillClick"
        >
          {{ updatePillText }}
        </button>
        <button type="button" class="btn btn-subtle" @click="selectNav('relay')">
          伴机 {{ library.relayInfo.running ? '已开' : '未开' }}
        </button>
        <button
          type="button"
          class="btn keep-compact"
          :class="miniMode ? 'btn-accent-soft' : 'btn-subtle'"
          @click="toggleMini"
        >
          {{ miniMode ? '还原窗口' : '置顶小窗' }}
        </button>
        <button
          type="button"
          class="user-pill"
          @click="library.account.signedIn ? selectNav('profile') : (showLoginModal = true)"
        >
          <span class="user-avatar" :class="{ signed: library.account.signedIn }">
            {{ library.account.signedIn ? firstAvatarGlyph(library.account.nickname, '红') : '登' }}
          </span>
          <span class="user-name">{{ library.account.signedIn ? library.account.nickname : '登录' }}</span>
        </button>
        <div class="win-controls">
          <button type="button" class="win-btn" title="最小化" aria-label="最小化窗口" @click="winMin">
            <UiIcon name="minimize" :size="14" />
          </button>
          <button type="button" class="win-btn" title="最大化" aria-label="最大化或还原窗口" @click="winMax">
            <UiIcon name="maximize" :size="13" />
          </button>
          <button type="button" class="win-btn close" title="关闭" aria-label="关闭窗口" @click="winClose">
            <UiIcon name="close" :size="14" />
          </button>
        </div>
      </div>
    </header>

    <div class="workspace">
      <!-- 左侧 72px 紧凑矢量导航栏（适配 1280x720 完整展示不裁切） -->
      <nav class="rail" aria-label="主导航">
        <button
          v-for="item in navItems"
          :key="item.id"
          type="button"
          class="rail-btn"
          :class="{ active: nav === item.id }"
          :aria-current="nav === item.id ? 'page' : undefined"
          @click="selectNav(item.id)"
        >
          <UiIcon :name="item.icon" :size="18" class="rail-glyph" />
          <span class="rail-label">{{ item.label }}</span>
        </button>
      </nav>

      <!-- 主内容区 -->
      <main class="stage">
        <!-- 0. 首页 -->
        <HomeView
          v-if="nav === 'home'"
          ref="homeViewRef"
          :channels="catalog.homeChannels"
          :channel="catalog.homeChannel.value"
          :section-title="catalog.homeSectionTitle.value"
          :visible-items="catalog.homeVisibleItems.value"
          :hero-slides="catalog.homeHeroSlides.value"
          :active-hero-slide="catalog.activeHeroSlide.value"
          :spotlight-cards="catalog.homeSpotlightCards.value"
          :grid-cards="catalog.homeGridCards.value"
          :hero-index="catalog.heroIndex.value"
          :loading="catalog.homeLoading.value"
          :has-more="catalog.homeHasMore.value"
          :load-error="catalog.homeLoadError.value"
          :history="library.activeHistory.value"
          :cover-src="coverSrc"
          @switch-channel="catalog.switchHomeChannel"
          @refresh-channel="catalog.refreshHomeChannel"
          @load-more="catalog.loadHomeFeed(false)"
          @step-hero="catalog.stepHero"
          @set-hero-index="catalog.heroIndex.value = $event"
          @set-hero-hovered="catalog.heroHovered.value = $event"
          @open-series="(s, ep, ms) => playback.openSeries(s, ep, ms)"
          @open-history="selectNav('history')"
          @cover-error="onCoverError"
        />

        <!-- 1. 影院播放与随心看 -->
        <div v-else-if="nav === 'feed'" class="theatre-layout">
          <div class="theatre-main">
            <div class="subbar bili-watch-bar">
              <div class="watch-title-cluster">
                <span v-if="playback.currentSeries.value" class="watch-title" :title="playback.currentSeries.value.title">
                  {{ playback.currentSeries.value.title }}
                </span>
                <span v-if="playback.currentSeries.value && playback.currentEpisodes.value.length" class="watch-ep-pill">
                  第 {{ playback.episodeIndex.value + 1 }}/{{ playback.currentEpisodes.value.length }} 集
                </span>
                <span v-if="playback.seriesRating.value > 0" class="watch-score-pill tabular-nums">
                  <UiIcon name="star" :size="12" /> {{ playback.seriesRating.value.toFixed(1) }}
                </span>
                <button
                  v-if="playback.currentSeries.value"
                  class="btn watch-fav-btn"
                  :class="playback.isCurrentFavorite.value ? 'btn-subtle' : 'btn-primary'"
                  :disabled="busy.has('favorite:' + playback.currentSeries.value.id)"
                  @click="toggleCurrentFavorite(playback.currentSeries.value.id)"
                >
                  {{ playback.isCurrentFavorite.value ? '✓ 已追剧' : '+ 追剧' }}
                </button>
              </div>
              <div class="watch-actions-cluster">
                <select
                  class="btn watch-source-select"
                  :value="playback.feedSource.value"
                  aria-label="随心看频道"
                  @change="playback.switchFeedSource(($event.target as HTMLSelectElement).value as typeof playback.feedSource.value)"
                >
                  <option v-for="src in playback.feedSources" :key="src.id" :value="src.id">{{ src.label }}</option>
                </select>
                <button class="btn" @click="playback.loadFeed(true)">换一批</button>
                <button class="btn" :disabled="playback.feedIndex.value <= 0" @click="playback.stepFeed(-1)">上一部</button>
                <button class="btn" @click="playback.stepFeed(1)">下一部</button>
              </div>
            </div>

            <div ref="playerStageRef" class="player-stage" :class="{ fullscreen: isFullscreen }">
              <VideoTheatre
                v-if="playback.playSession.value && playback.currentSeries.value"
                ref="theatreRef"
                :key="playback.playSession.value.streamId"
                v-model:locked="screenLocked"
                :stream-id="playback.playSession.value.streamId"
                :subtitles="playback.playSession.value.subtitles"
                :blocked="showLoginModal || showUpdateModal || library.producerModal.visible"
                :series-title="playback.currentSeries.value.title"
                :episode-index="playback.episodeIndex.value"
                :total-episodes="playback.currentEpisodes.value.length"
                :play-url="playback.playSession.value.playUrl"
                :transcoded="playback.playSession.value.transcoded"
                :duration-ms="playback.playSession.value.durationMs ?? 0"
                :active-tier-label="playback.playSession.value.activeTier.label"
                :active-tier-url="playback.playSession.value.activeTier.url"
                :tiers="playback.playSession.value.tiers"
                :opening="playback.opening.value"
                :thumbs="playback.playSession.value.thumbs"
                :danmaku="playback.danmakuItems.value"
                :danmaku-enabled="playback.danmakuEnabled.value"
                :cas-level="playback.casLevel.value"
                :audio-level="playback.audioLevel.value"
                :skip-intro-seconds="playback.activeOverride.value.skipIntroSeconds ?? 0"
                :skip-outro-seconds="playback.activeOverride.value.skipOutroSeconds ?? 0"
                :speed-override="playback.activeOverride.value.speed ?? 1"
                :initial-position-ms="playback.pendingSeekMs.value"
                :resume="playback.resuming.value"
                :key-episode="playback.playSession.value.episodeId"
                :next-upcoming-title="playback.nextUpcomingSeason.value?.series.title ?? null"
                :next-upcoming-reserved="Boolean(playback.nextUpcomingSeason.value && library.isSeriesReserved(playback.nextUpcomingSeason.value.series.id))"
                :next-upcoming-busy="Boolean(playback.nextUpcomingSeason.value && busy.has('reserve:' + normalizeReservationId(playback.nextUpcomingSeason.value.series.id)))"
                :is-fullscreen="isFullscreen"
                :has-alternative-tier="playback.hasAlternativeTier.value"
                @ended="playback.onEpisodeEnded"
                @prev-episode="playback.playEpisode(playback.episodeIndex.value - 1)"
                @next-episode="playback.playEpisode(playback.episodeIndex.value + 1)"
                @select-episode="playback.playEpisode($event)"
                @select-tier="playback.switchQualityTier($event)"
                @toggle-fullscreen="togglePlayerFullscreen"
                @update:danmaku-enabled="playback.danmakuEnabled.value = $event"
                @update:cas-level="playback.casLevel.value = $event"
                @update:audio-level="playback.audioLevel.value = $event"
                @update:speed="onSpeedChange"
                @progress="playback.onPlayProgress"
                @add-bookmark="addCurrentBookmark"
                @cast-to-tv="castCurrentToTv"
                @reserve-upcoming="playback.nextUpcomingSeason.value && reserveWork(playback.nextUpcomingSeason.value)"
                @playback-error="playback.onTheatrePlaybackError"
                @retry-playback="playback.onTheatreRetry"
                @switch-compatible="playback.switchNextCompatibleTier"
              />
              <div v-else class="player-placeholder">
                <template v-if="playback.suspendedPlayback.value">
                  <span class="player-loading-text">
                    后台已暂停转码 · 第 {{ playback.suspendedPlayback.value.episodeIndex + 1 }} 集
                    {{ formatProgressTime(playback.suspendedPlayback.value.positionMs) }}
                  </span>
                  <div class="player-placeholder-actions">
                    <button class="btn btn-primary" @click="playback.resumeSuspendedPlayback">▶ 继续播放</button>
                    <button v-if="isFullscreen" class="btn" @click="togglePlayerFullscreen">退出全屏</button>
                  </div>
                </template>
                <template v-else>
                  <span v-if="!playback.openFailed.value" class="bili-spinner player-spinner" aria-hidden="true" />
                  <span class="player-loading-text">{{ playback.playerLoadingMsg.value || '正在加载精彩短剧…' }}</span>
                  <div class="player-placeholder-actions">
                    <button v-if="playback.openFailed.value" class="btn btn-primary" @click="playback.retryOpen">重试</button>
                    <button
                      v-if="playback.openFailed.value && playback.currentEpisodes.value.length"
                      class="btn"
                      @click="playback.forceCompatibleCurrentEpisode"
                    >
                      兼容转码
                    </button>
                    <button v-if="isFullscreen" class="btn" @click="togglePlayerFullscreen">退出全屏</button>
                  </div>
                </template>
              </div>
            </div>

            <!-- 播放器下方经典弹幕状态栏 -->
            <div v-if="!miniMode && playback.currentSeries.value" class="bili-danmaku-bar">
              <span class="dm-stat">
                已装填 <strong>{{ playback.danmakuItems.value.length }}</strong> 条弹幕 · 共
                <strong>{{ playback.commentsList.value.length + playback.reviewsList.value.length }}</strong> 条热评
              </span>
              <div class="dm-bar-actions">
                <button
                  type="button"
                  class="chip"
                  :class="{ active: playback.danmakuEnabled.value }"
                  @click="playback.danmakuEnabled.value = !playback.danmakuEnabled.value"
                >
                  {{ playback.danmakuEnabled.value ? '弹幕已开' : '弹幕已关' }}
                </button>
                <span class="dm-tip">空格暂停 · 长按 → 2倍速 · L 锁屏 · F 全屏</span>
              </div>
            </div>
          </div>

          <!-- 右侧栏折叠/展开边缘箭头按钮 -->
          <button
            v-if="playback.currentSeries.value && !miniMode"
            type="button"
            class="inspector-edge-toggle"
            :class="{ collapsed: inspectorCollapsed }"
            :title="inspectorCollapsed ? '展开右侧栏' : '收起右侧栏'"
            @click="toggleInspectorCollapsed"
          >
            {{ inspectorCollapsed ? '‹' : '›' }}
          </button>

          <RightInspector
            v-if="playback.currentSeries.value && !miniMode && !inspectorCollapsed"
            :key="playback.currentSeries.value.id"
            :related-error="playback.relatedError.value"
            :busy="busy"
            :opening="playback.opening.value"
            :series="playback.currentSeries.value"
            :cover-src="coverSrc(playback.currentSeries.value.cover)"
            :episodes="playback.currentEpisodes.value"
            :episode-index="playback.episodeIndex.value"
            :is-favorite="playback.isCurrentFavorite.value"
            :related="playback.relatedWorks.value"
            :next-upcoming="playback.nextUpcomingSeason.value"
            :reserved-ids="library.reservedIds.value"
            :comments="playback.commentsList.value"
            :reviews="playback.reviewsList.value"
            :series-rating="playback.seriesRating.value"
            :series-rating-count="playback.seriesRatingCount.value"
            :danmaku-enabled="playback.danmakuEnabled.value"
            :tiers="playback.playSession.value?.tiers ?? []"
            :active-tier-url="playback.playSession.value?.activeTier.url ?? ''"
            :cas-level="playback.casLevel.value"
            :audio-level="playback.audioLevel.value"
            :override="playback.activeOverride.value"
            @retry-related="playback.loadRelated"
            @toggle-favorite="toggleCurrentFavorite"
            @open-producer="openProducerForCurrent"
            @hide-series="hideCurrentSeries"
            @select-episode="playback.playEpisode($event)"
            @update:danmaku-enabled="playback.danmakuEnabled.value = $event"
            @refresh-comments="playback.loadCommentsAndDanmaku"
            @reserve-work="reserveWork($event)"
            @switch-series="playback.openSeries($event)"
            @select-tier="playback.switchQualityTier($event)"
            @update:cas-level="playback.casLevel.value = $event"
            @update:audio-level="playback.audioLevel.value = $event"
            @save-override="saveCurrentOverride"
          />
        </div>

        <!-- 2. 剧场（筛选发现 + 搜索） -->
        <TheaterView
          v-else-if="nav === 'theater'"
          :mode="catalog.theaterMode.value"
          :search-keyword="catalog.searchKeyword.value"
          :loading="catalog.theaterLoading.value"
          :discovery-groups="catalog.discoveryGroups.value"
          :discovery-params="catalog.discoveryParams"
          :items="catalog.theaterItems.value"
          :has-more="catalog.theaterHasMore.value"
          :cover-src="coverSrc"
          @back-to-discovery="catalog.backToDiscovery"
          @choose-filter="catalog.chooseDiscoveryFilter"
          @open-series="playback.openSeries($event)"
          @cover-error="onCoverError"
          @load-more="catalog.loadMoreTheater"
        />

        <!-- 3. 热播榜单 -->
        <RankingView
          v-else-if="nav === 'ranking'"
          :rank-loading="catalog.rankLoading.value"
          :rank-boards="catalog.rankBoards"
          :rank-board="catalog.rankBoard.value"
          :rank-topics="catalog.rankTopics.value"
          :rank-topic="catalog.rankTopic.value"
          :items="catalog.filteredRankItems.value"
          :rank-positions="catalog.rankPositions.value"
          :cover-src="coverSrc"
          @select-board="catalog.loadRanking"
          @update:rank-topic="catalog.rankTopic.value = $event"
          @open-series="playback.openSeries($event)"
          @cover-error="onCoverError"
        />

        <!-- 4~7. 收藏 / 历史 / 预约 / 书签与隐藏恢复 -->
        <LibraryView
          v-else-if="libraryTab"
          :tab="libraryTab"
          :signed-in="library.account.signedIn"
          :cloud-loading="library.cloudLoading.value"
          :favorites="library.activeFavorites.value"
          :history="library.activeHistory.value"
          :local-history-ids="library.localHistoryIds.value"
          :local-history-count="library.localHistory.value.length"
          :reservations="library.cloudReservations.value"
          :reservations-has-more="library.reservationsHasMore.value"
          :bookmarks="library.bookmarks.value"
          :hidden-list="library.hiddenList.value"
          :busy="busy"
          :cover-src="coverSrc"
          @open-series="(s, ep, ms) => playback.openSeries(s, ep, ms)"
          @cover-error="onCoverError"
          @refresh-cloud="library.refreshAllAccountAndExtras(true)"
          @open-login="showLoginModal = true"
          @go-nav="selectNav($event)"
          @remove-favorite="library.removeFavoriteItem"
          @clear-local-history="library.clearLocalHistoryItems"
          @delete-history="library.deleteHistoryItem"
          @cancel-reservation="library.cancelReservation"
          @load-more-reservations="library.loadMoreRes"
          @delete-bookmark="library.deleteBookmark"
          @restore-hidden="library.restoreHidden"
        />

        <!-- 8. 电视伴机与投屏 -->
        <RelayView
          v-else-if="nav === 'relay'"
          :relay-info="library.relayInfo"
          :relay-port="library.relayPort.value"
          :relay-token="library.relayToken.value"
          :ffmpeg-ok="health.ffmpegOk"
          :tv-console-url="library.tvConsoleUrl.value"
          :busy="busy"
          @update:relay-port="library.relayPort.value = $event"
          @update:relay-token="library.relayToken.value = $event"
          @update:tv-console-url="library.tvConsoleUrl.value = $event"
          @toggle-relay="library.toggleRelay"
          @save-tv-url="library.saveTvUrl"
        />

        <!-- 9. 系统设置、账号与更新 -->
        <SettingsView
          v-else
          :app-version="appVersion"
          :account="library.account"
          :health="health"
          :update-status="updateStatus"
          :theme-mode="themeMode"
          :cas-level="playback.casLevel.value"
          :audio-level="playback.audioLevel.value"
          :danmaku-enabled="playback.danmakuEnabled.value"
          :busy="busy"
          @open-login="showLoginModal = true"
          @sync-cloud="library.refreshAllAccountAndExtras(true)"
          @logout="library.logoutAccount"
          @check-update="checkUpdateManual"
          @open-update-modal="showUpdateModal = true"
          @update:theme-mode="applyTheme"
          @update:cas-level="playback.casLevel.value = $event"
          @update:audio-level="playback.audioLevel.value = $event"
          @update:danmaku-enabled="playback.danmakuEnabled.value = $event"
        />
      </main>
    </div>

    <div v-if="toastMsg" class="global-toast" role="alert">{{ toastMsg }}</div>
    <button v-if="bridgeFailed" type="button" class="global-toast reconnect-toast btn" @click="initialize">重连本地服务</button>

    <LoginModal
      :visible="showLoginModal"
      @close="showLoginModal = false"
      @logged-in="library.refreshAllAccountAndExtras()"
      @notify="notifyToast"
    />

    <UpdateModal
      :visible="showUpdateModal"
      :update-status="updateStatus"
      @close="showUpdateModal = false"
      @install="installNow"
      @check-manual="checkUpdateManual"
    />

    <ProducerModal
      :visible="library.producerModal.visible"
      :name="library.producerModal.name"
      :works="library.producerModal.works"
      @close="library.producerModal.visible = false"
      @select-work="playback.openSeries($event)"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  bridgeApi,
  resolveCoverUrl,
  type RelatedWorkItem,
  type SeriesOverrideConfig,
} from './api/bridge';
import HomeView from './components/HomeView.vue';
import LibraryView from './components/LibraryView.vue';
import LoginModal from './components/LoginModal.vue';
import ProducerModal from './components/ProducerModal.vue';
import RankingView from './components/RankingView.vue';
import RelayView from './components/RelayView.vue';
import RightInspector from './components/RightInspector.vue';
import SettingsView from './components/SettingsView.vue';
import TheaterView from './components/TheaterView.vue';
import UiIcon, { type UiIconName } from './components/UiIcon.vue';
import UpdateModal, { type UpdateStatusState } from './components/UpdateModal.vue';
import VideoTheatre from './components/VideoTheatre.vue';
import { useAccountLibrary } from './composables/useAccountLibrary';
import { useHomeAndCatalog, type HomeViewExpose } from './composables/useHomeAndCatalog';
import { usePlaybackController } from './composables/usePlaybackController';
import { normalizeReservationId } from './utils/emoji';
import { firstAvatarGlyph } from './utils/appState';

type NavKey = 'home' | 'feed' | 'theater' | 'ranking' | 'favorites' | 'history' | 'reservations' | 'extras' | 'relay' | 'profile';
type LibraryTabKey = 'favorites' | 'history' | 'reservations' | 'extras';

// 版本声明受 tools/test_release_contract.py 发布契约校验，须保留精确语义化版本回退字面量。
const appVersion = typeof __APP_VERSION__ !== 'undefined' ? __APP_VERSION__ : '1.0.19';
const nav = ref<NavKey>('home');
const navItems: Array<{ id: NavKey; icon: UiIconName; label: string }> = [
  { id: 'home', icon: 'home', label: '首页' },
  { id: 'feed', icon: 'play', label: '随心看' },
  { id: 'theater', icon: 'grid', label: '剧场' },
  { id: 'ranking', icon: 'ranking', label: '榜单' },
  { id: 'favorites', icon: 'heart', label: '收藏' },
  { id: 'history', icon: 'clock', label: '历史' },
  { id: 'reservations', icon: 'bell', label: '预约' },
  { id: 'extras', icon: 'bookmark', label: '书签' },
  { id: 'relay', icon: 'cast', label: '伴机' },
  { id: 'profile', icon: 'settings', label: '设置' },
];

const libraryTab = computed<LibraryTabKey | null>(() => {
  if (nav.value === 'favorites' || nav.value === 'history' || nav.value === 'reservations' || nav.value === 'extras') {
    return nav.value;
  }
  return null;
});

function readStoredPref(key: string): string | null {
  try {
    return typeof localStorage !== 'undefined' ? localStorage.getItem(key) : null;
  } catch {
    return null;
  }
}

function writeStoredPref(key: string, value: string) {
  try {
    if (typeof localStorage !== 'undefined') localStorage.setItem(key, value);
  } catch {
    /* ignore */
  }
}

const inspectorCollapsed = ref(readStoredPref('hg-bili-inspector-collapsed') === '1');
function toggleInspectorCollapsed() {
  inspectorCollapsed.value = !inspectorCollapsed.value;
  writeStoredPref('hg-bili-inspector-collapsed', inspectorCollapsed.value ? '1' : '0');
}

// B 站经典亮白 / 深色暗夜双主题
const savedTheme = readStoredPref('hg-bili-theme') === 'dark' ? 'dark' : 'light';
const themeMode = ref<'light' | 'dark'>(savedTheme);
function applyTheme(mode: 'light' | 'dark') {
  themeMode.value = mode;
  document.documentElement.dataset.theme = mode;
  writeStoredPref('hg-bili-theme', mode);
}
function toggleTheme() {
  applyTheme(themeMode.value === 'light' ? 'dark' : 'light');
}
applyTheme(savedTheme);

const homeViewRef = ref<HomeViewExpose | null>(null);
const playerStageRef = ref<HTMLDivElement | null>(null);
const theatreRef = ref<InstanceType<typeof VideoTheatre> | null>(null);
const isFullscreen = ref(false);
const screenLocked = ref(false);
const miniMode = ref(false);
const toastMsg = ref('');
const bridgeFailed = ref(false);
const showLoginModal = ref(false);
const showUpdateModal = ref(false);
const promptedUpdateCode = ref(0);
const manualCheckPending = ref(false);

const health = reactive({ ok: false, ffmpegOk: false, ffmpegVersion: '', relayRunning: false, relayPort: 46521, coverToken: '' });
const coverProxy = reactive({ baseUrl: '', token: '' });
const failedCovers = reactive(new Set<string>());
const busy = reactive(new Set<string>());

const updateStatus = reactive<UpdateStatusState>({
  status: 'latest',
  message: '',
  progress: 0,
  update: undefined,
});

const updatePillText = computed(() => {
  if (updateStatus.status === 'available' && updateStatus.update) return `发现新版 v${updateStatus.update.versionName}`;
  if (updateStatus.status === 'downloading') return `下载中 ${updateStatus.progress}%`;
  return `v${appVersion} · 检查更新`;
});

function message(err: unknown) {
  return err instanceof Error ? err.message.replace(/https?:\/\/\S+/gi, '[地址]') : '请求失败，请重试';
}

function notifyToast(msg: string) {
  msg = msg.replace(/https?:\/\/\S+/gi, '[地址]').replace(/(token|cookie|authorization)[=:]\S+/gi, '[已隐藏]');
  toastMsg.value = msg;
  window.setTimeout(() => {
    if (toastMsg.value === msg) toastMsg.value = '';
  }, 2600);
}

async function guarded(key: string, action: () => Promise<void>) {
  if (busy.has(key)) return;
  busy.add(key);
  try {
    await action();
  } catch (err) {
    notifyToast(message(err));
  } finally {
    busy.delete(key);
  }
}

function coverSrc(rawUrl?: string): string {
  if (!rawUrl || failedCovers.has(rawUrl)) return '';
  return resolveCoverUrl(rawUrl, coverProxy.baseUrl, coverProxy.token);
}

function onCoverError(rawUrl?: string) {
  if (rawUrl) failedCovers.add(rawUrl);
}

function formatProgressTime(ms: number): string {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

const library = useAccountLibrary({
  busy,
  guarded,
  failedCovers,
  notifyToast,
  message,
  onRequireLogin: () => {
    showLoginModal.value = true;
  },
  onSwitchToRelay: () => {
    nav.value = 'relay';
  },
});

const catalog = useHomeAndCatalog({
  nav,
  hiddenIds: library.hiddenIds,
  failedCovers,
  homeViewRef,
  notifyToast,
  message,
  onSwitchToTheater: () => {
    nav.value = 'theater';
  },
});

const playback = usePlaybackController({
  nav,
  screenLocked,
  theatreRef,
  hiddenIds: library.hiddenIds,
  activeFavorites: library.activeFavorites,
  activeHistory: library.activeHistory,
  overridesMap: library.overridesMap,
  readPref: readStoredPref,
  writePref: writeStoredPref,
  onUpsertLocalHistory: library.upsertLocalHistoryMemory,
  onClearProducerModal: () => {
    library.producerModal.visible = false;
  },
  notifyToast,
  message,
});

const currentSeriesId = computed(() => playback.currentSeries.value?.id);

function toggleCurrentFavorite(id: string) {
  const series = playback.currentSeries.value;
  if (!series || series.id !== id) return;
  library.toggleSeriesFavorite(series, !playback.isCurrentFavorite.value, (targetId) => playback.currentSeries.value?.id === targetId);
}

function openProducerForCurrent(id: string) {
  const seq = playback.getSeriesRequestSeq();
  if (id !== playback.currentSeries.value?.id) return;
  library.openProducerForSeries(id, () => playback.getSeriesRequestSeq() === seq);
}

function hideCurrentSeries(id: string) {
  const series = playback.currentSeries.value;
  const seq = playback.getSeriesRequestSeq();
  if (!series || series.id !== id) return;
  library.hideSeriesRecord(series, () => {
    catalog.pruneHiddenFromCatalog(id);
    playback.handleSeriesHidden(id, seq);
  });
}

function saveCurrentOverride(o: SeriesOverrideConfig, id: string) {
  library.saveSeriesOverride(o, id, currentSeriesId);
}

function onSpeedChange(speed: number) {
  if (playback.currentSeries.value) saveCurrentOverride({ speed }, playback.currentSeries.value.id);
}

function addCurrentBookmark(posMs: number, streamId: string) {
  const series = playback.currentSeries.value;
  const epIdx = playback.episodeIndex.value;
  const epId = playback.currentEpisodes.value[epIdx];
  if (!series || !epId || !playback.ownsStream(streamId)) return;
  library.addBookmarkRecord(series, epIdx, epId, posMs);
}

function reserveWork(work: RelatedWorkItem) {
  library.reserveWork(work, playback.isActiveRelatedWork(work));
}

function castCurrentToTv() {
  library.castSeriesToTv(playback.currentSeries.value);
}

function closeOverlay(ev: KeyboardEvent) {
  if (
    (ev.code === 'Space' || ev.code === 'KeyK') &&
    !ev.repeat &&
    nav.value === 'feed' &&
    playback.suspendedPlayback.value &&
    !showLoginModal.value &&
    !showUpdateModal.value &&
    !library.producerModal.visible &&
    !(ev.target instanceof Element && ev.target.closest('input,button,select,textarea,a,label,[contenteditable]'))
  ) {
    ev.preventDefault();
    playback.resumeSuspendedPlayback();
    return;
  }
  if (ev.key !== 'Escape') return;
  if (library.producerModal.visible) library.producerModal.visible = false;
  else if (showUpdateModal.value) showUpdateModal.value = false;
  else if (showLoginModal.value) showLoginModal.value = false;
  else catalog.clearSuggestions();
}

function reportError(event: Event) {
  notifyToast(message((event as CustomEvent).detail));
}
function winMin() { window.hongguoDesktop?.windowMinimize(); }
function winMax() { window.hongguoDesktop?.windowToggleMaximize(); }
function winClose() { window.hongguoDesktop?.windowClose(); }
async function toggleMini() {
  if (!window.hongguoDesktop) return;
  miniMode.value = await window.hongguoDesktop.toggleAlwaysOnTop();
}

function onUpdatePillClick() {
  if (updateStatus.status === 'available' || updateStatus.status === 'downloading') {
    showUpdateModal.value = true;
  } else {
    checkUpdateManual();
  }
}

function checkUpdateManual() {
  manualCheckPending.value = true;
  window.hongguoDesktop?.checkUpdate(true);
}

function installNow() {
  if ((updateStatus.status === 'available' || updateStatus.status === 'error') && updateStatus.update) {
    window.hongguoDesktop?.installUpdate();
  }
}

function selectNav(id: NavKey) {
  nav.value = id;
  if (id === 'home' && !catalog.homeItems.value.length && !catalog.homeLoading.value) void catalog.loadHomeFeed(true);
  if (id === 'theater' && !catalog.discoveryItems.value.length) void catalog.loadDiscovery(true);
  if (id === 'ranking' && !catalog.rankItems.value.length) void catalog.loadRanking(catalog.rankBoard.value);
  if (['favorites', 'history', 'reservations', 'extras', 'profile'].includes(id)) {
    void library.refreshAllAccountAndExtras(false);
  }
}

function onFullscreenChange() {
  isFullscreen.value = document.fullscreenElement === playerStageRef.value;
}

function togglePlayerFullscreen() {
  const el = playerStageRef.value;
  if (!el) return;
  if (!document.fullscreenElement) void el.requestFullscreen().catch(() => undefined);
  else void document.exitFullscreen().catch(() => undefined);
}

function onBeforeUnload() {
  playback.flushCurrentProgress(true);
}

watch(
  nav,
  (page, previous) => {
    if (page === 'home' || previous === 'home') {
      catalog.clearHomeAutoLoadTimer();
    }
    if (previous === 'feed') {
      if (document.fullscreenElement) void document.exitFullscreen().catch(() => undefined);
      playback.invalidateSeries();
    }
    catalog.clearSuggestions();
    if (page === 'feed') {
      queueMicrotask(() => {
        if (nav.value === 'feed' && !playback.currentSeries.value && !playback.opening.value && !playback.isFeedLoading()) {
          playback.retryOpen();
        }
      });
    }
  },
  { flush: 'sync' },
);

let unsubBridge: (() => void) | undefined;
let unsubUpdater: (() => void) | null = null;
let unsubWinHidden: (() => void) | null = null;
let initSeq = 0;

async function initialize() {
  const seq = ++initSeq;
  const owner = playback.getSeriesRequestSeq();
  bridgeFailed.value = false;
  try {
    const cfg = window.hongguoDesktop
      ? await window.hongguoDesktop.getBridgeConfig()
      : {
          baseUrl: new URLSearchParams(window.location.search).get('bridge') ?? 'http://127.0.0.1:46520',
          token: new URLSearchParams(window.location.search).get('token') ?? '',
        };
    bridgeApi.setBridgeConfig(cfg);
    const h = await bridgeApi.getHealth();
    if (seq !== initSeq) return;
    Object.assign(health, h);
    coverProxy.baseUrl = cfg.baseUrl;
    coverProxy.token = h.coverToken || '';
    failedCovers.clear();
    if (owner === playback.getSeriesRequestSeq() && nav.value === 'feed' && !playback.isFeedLoading()) {
      playback.retryOpen();
    }
    if (nav.value === 'home' && !catalog.homeLoading.value) void catalog.loadHomeFeed(true);
    void library.refreshAllAccountAndExtras(true);
    void bridgeApi
      .relayStatus()
      .then(rs => {
        if (seq === initSeq) {
          Object.assign(library.relayInfo, rs);
          library.relayPort.value = rs.port;
        }
      })
      .catch(err => notifyToast(message(err)));
  } catch (err) {
    if (seq !== initSeq) return;
    bridgeFailed.value = true;
    playback.playerLoadingMsg.value = message(err);
  }
}

onMounted(() => {
  window.addEventListener('keydown', closeOverlay);
  window.addEventListener('app-error', reportError);
  window.addEventListener('beforeunload', onBeforeUnload);
  document.addEventListener('fullscreenchange', onFullscreenChange);
  if (window.hongguoDesktop) {
    unsubWinHidden = window.hongguoDesktop.onWindowHidden(playback.handleWindowHidden);
    unsubUpdater = window.hongguoDesktop.onUpdateEvent((ev) => {
      updateStatus.status = ev.status;
      updateStatus.message = ev.message ?? '';
      updateStatus.progress = ev.progress ?? 0;
      if (ev.update) updateStatus.update = ev.update;
      else if (ev.status === 'checking') updateStatus.update = undefined;
      if (ev.status === 'available') {
        const nextCode = ev.update?.versionCode ?? 0;
        if (manualCheckPending.value || nextCode > promptedUpdateCode.value) {
          promptedUpdateCode.value = Math.max(promptedUpdateCode.value, nextCode);
          showUpdateModal.value = true;
        }
        manualCheckPending.value = false;
      } else if (ev.status === 'latest') {
        updateStatus.update = undefined;
        showUpdateModal.value = false;
        if (manualCheckPending.value && ev.message) notifyToast(ev.message);
        manualCheckPending.value = false;
      } else if (ev.status === 'error') {
        if (manualCheckPending.value || showUpdateModal.value || updateStatus.message.includes('安装')) {
          showUpdateModal.value = true;
        }
        notifyToast(ev.message || '更新失败');
        manualCheckPending.value = false;
      }
    });
  }
  unsubBridge = window.hongguoDesktop?.onBridgeLost(retry => {
    initSeq++;
    library.invalidateAccountSync();
    bridgeApi.setBridgeConfig(null);
    playback.playSession.value = null;
    playback.invalidateSeries();
    bridgeFailed.value = !retry;
    playback.playerLoadingMsg.value = retry ? '正在恢复本地服务…' : '本地服务已退出';
    if (retry) void initialize();
  });
  void initialize();
});

onBeforeUnmount(() => {
  initSeq++;
  library.invalidateAccountSync();
  playback.invalidateSeries();
  window.removeEventListener('keydown', closeOverlay);
  window.removeEventListener('app-error', reportError);
  window.removeEventListener('beforeunload', onBeforeUnload);
  document.removeEventListener('fullscreenchange', onFullscreenChange);
  unsubWinHidden?.();
  unsubUpdater?.();
  unsubBridge?.();
});
</script>

<style scoped>
.shell {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
}
.topbar {
  height: 56px;
  flex-shrink: 0;
  background: var(--bg-panel);
  border-bottom: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 16px;
  gap: 12px;
}
.brand-area {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.nav-back-btn {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-main);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.nav-back-btn:hover {
  border-color: var(--accent-ink);
  color: var(--accent-ink);
}
.brand {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: none;
  background: transparent;
  padding: 2px 4px;
  border-radius: var(--radius-md);
  color: var(--text-main);
  cursor: pointer;
}
.bili-tv-logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--radius-md);
  background: var(--accent-soft);
  color: var(--accent-ink);
}
.brand-name {
  font-weight: 800;
  font-size: 16px;
  letter-spacing: 0.01em;
  color: var(--text-main);
}
.brand-tag {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: var(--radius-sm);
  background: var(--accent-ink);
  color: #ffffff;
}
.search-box {
  position: relative;
  flex: 1;
  max-width: 460px;
  min-width: 180px;
}
.search-pill {
  display: flex;
  align-items: center;
  height: 36px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 999px;
  padding: 0 4px 0 14px;
  transition: border-color 0.15s ease, background 0.15s ease, box-shadow 0.15s ease;
}
.search-pill:focus-within {
  background: var(--bg-panel);
  border-color: var(--focus-ring);
  box-shadow: 0 0 0 3px var(--bili-blue-soft);
}
.search-pill input {
  flex: 1;
  min-width: 0;
  height: 100%;
  border: none;
  background: transparent;
  color: var(--text-main);
  font-size: 13px;
  outline: none;
}
.search-pill input::placeholder {
  color: var(--text-muted);
}
.search-clear-btn {
  width: 24px;
  height: 24px;
  border: none;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.search-clear-btn:hover {
  color: var(--text-main);
  background: var(--bg-hover);
}
.search-submit-btn {
  width: 30px;
  height: 28px;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--text-sub);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}
.search-submit-btn:hover {
  background: var(--accent-ink);
  color: #ffffff;
}
.suggest-dropdown {
  position: absolute;
  top: 42px;
  left: 0;
  right: 0;
  z-index: var(--z-dropdown);
  padding: 6px 0;
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.16);
}
.suggest-item {
  width: 100%;
  border: none;
  background: transparent;
  color: var(--text-main);
  text-align: left;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 14px;
  font-size: 13px;
  cursor: pointer;
}
.suggest-item:hover {
  background: var(--bg-surface);
  color: var(--accent-ink);
}
.suggest-icon {
  color: var(--text-muted);
}
.top-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.theme-toggle-btn {
  font-size: 12px;
  padding: 4px 10px;
}
.user-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 10px 0 4px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg-panel);
  color: var(--text-main);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}
.user-pill:hover {
  border-color: var(--accent-ink);
  background: var(--accent-soft);
}
.user-avatar {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--bili-blue-ink);
  color: #ffffff;
  font-size: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.user-avatar.signed {
  background: var(--accent-grad);
}
.user-name {
  max-width: 84px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.win-controls {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-left: 4px;
  padding-left: 8px;
  border-left: 1px solid var(--border);
}
.workspace {
  flex: 1;
  display: flex;
  min-height: 0;
  overflow: hidden;
}
.rail {
  width: 72px;
  flex-shrink: 0;
  background: var(--bg-panel);
  border-right: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  padding: 8px 6px;
  gap: 2px;
  overflow-y: auto;
}
.rail-btn {
  position: relative;
  background: transparent;
  border: none;
  color: var(--text-sub);
  border-radius: var(--radius-md);
  padding: 6px 4px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
  transition: background 0.15s ease, color 0.15s ease;
}
.rail-btn:hover {
  background: var(--bg-surface);
  color: var(--text-main);
}
.rail-btn.active {
  background: var(--accent-soft);
  color: var(--accent-ink);
  font-weight: 600;
}
.rail-btn.active::before {
  content: '';
  position: absolute;
  left: -6px;
  top: 22%;
  bottom: 22%;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--accent-ink);
}
.rail-label {
  font-size: 12px;
  line-height: 1.2;
}
.reconnect-toast {
  top: 112px;
}
.stage {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
}

/* ===== 播放影院样式 ===== */
.theatre-layout {
  position: relative;
  flex: 1;
  display: flex;
  min-width: 0;
}
.inspector-edge-toggle {
  position: relative;
  align-self: center;
  z-index: 15;
  width: 18px;
  height: 64px;
  margin-left: -18px;
  border: 1px solid rgba(255, 255, 255, 0.16);
  border-right: none;
  border-radius: 10px 0 0 10px;
  background: rgba(24, 27, 38, 0.82);
  color: #e6ebf5;
  font-size: 16px;
  font-weight: 700;
  line-height: 1;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  backdrop-filter: blur(6px);
  transition: background 0.16s ease, color 0.16s ease, border-color 0.16s ease, width 0.14s ease;
}
.inspector-edge-toggle:hover {
  width: 22px;
  margin-left: -22px;
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}
.inspector-edge-toggle.collapsed {
  box-shadow: -4px 0 14px rgba(0, 0, 0, 0.35);
}
.theatre-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.player-stage {
  flex: 1;
  min-height: 0;
  display: flex;
  background: #000;
}
.player-stage.fullscreen {
  width: 100%;
  height: 100%;
}
.bili-watch-bar {
  justify-content: space-between;
}
.watch-title-cluster {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.watch-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-main);
  max-width: 300px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.watch-ep-pill {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bili-blue-soft);
  color: var(--bili-blue-ink);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.watch-score-pill {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--warning-soft);
  color: var(--warning);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.watch-actions-cluster {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: nowrap;
  flex-shrink: 0;
}
.watch-fav-btn {
  min-height: 28px;
  padding: 3px 10px;
  font-size: 12px;
}
.watch-source-select {
  min-height: 30px;
  padding: 3px 10px;
  font-size: 12.5px;
}
.player-spinner {
  width: 28px;
  height: 28px;
  border-width: 3px;
}
.player-loading-text {
  font-size: 13.5px;
  color: #e5e9f2;
}
.player-placeholder-actions {
  display: flex;
  gap: 8px;
}
.bili-danmaku-bar {
  height: 44px;
  padding: 0 14px;
  background: var(--bg-panel);
  border-top: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.dm-stat {
  font-size: 12.5px;
  color: var(--text-sub);
}
.dm-stat strong {
  color: var(--text-main);
}
.dm-bar-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.dm-tip {
  font-size: 11.5px;
  color: var(--text-muted);
}
.player-placeholder {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 10px;
  align-items: center;
  justify-content: center;
  color: #cbd2e1;
}
</style>
