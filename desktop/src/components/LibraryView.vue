<template>
  <!-- 4. 我的收藏（追剧） -->
  <div v-if="tab === 'favorites'" class="page-scroll">
    <div class="section-head">
      <h2>我的收藏（{{ favorites.length }}）</h2>
      <div class="row-actions">
        <span v-if="cloudLoading" class="loading-tag">同步中…</span>
        <button v-if="signedIn" class="btn" @click="emit('refreshCloud')">刷新云端同步</button>
        <button v-else class="btn btn-primary" @click="emit('openLogin')">登录同步云端收藏</button>
      </div>
    </div>
    <div v-if="!favorites.length" class="hint-card card">
      <p class="row-title">暂无收藏短剧</p>
      <p class="row-sub">在观看详情栏点击「+ 加入追剧」，即可将喜欢的作品收藏到此处（未登录保存在本机，登录后自动同步云端）。</p>
      <div class="row-actions empty-actions">
        <button class="btn btn-primary" @click="emit('goNav', 'theater')">去剧场挑选</button>
      </div>
    </div>
    <div v-else class="poster-grid">
      <div
        v-for="item in favorites"
        :key="item.id"
        class="poster-card card"
        role="button"
        tabindex="0"
        :aria-label="`观看收藏短剧 ${item.title}`"
        @click="emit('openSeries', item)"
        @keydown.enter.prevent="emit('openSeries', item)"
        @keydown.space.prevent="emit('openSeries', item)"
      >
        <div class="poster-wrap">
          <img
            v-if="coverSrc(item.cover)"
            :src="coverSrc(item.cover)"
            class="poster-img"
            alt=""
            loading="lazy"
            decoding="async"
            referrerpolicy="no-referrer"
            @error="emit('coverError', item.cover)"
          />
          <div v-else class="poster-img poster-placeholder"><span>{{ item.title }}</span></div>
          <button
            type="button"
            class="card-corner-btn"
            title="取消收藏"
            :disabled="busy.has('favorite:' + item.id)"
            @click.stop="emit('removeFavorite', item)"
          >
            取消
          </button>
        </div>
        <div class="poster-title" :title="item.title">{{ item.title }}</div>
        <div class="poster-sub">{{ item.badge || item.tags || '点击继续观看' }}</div>
      </div>
    </div>
  </div>

  <!-- 5. 观看历史 -->
  <div v-else-if="tab === 'history'" class="page-scroll">
    <div class="section-head">
      <h2>观看历史（{{ history.length }}）</h2>
      <div class="row-actions">
        <span v-if="cloudLoading" class="loading-tag">同步中…</span>
        <button v-if="localHistoryCount > 0" class="btn" @click="emit('clearLocalHistory')">清空本机历史</button>
        <button v-if="signedIn" class="btn" @click="emit('refreshCloud')">刷新云端历史</button>
        <button v-else class="btn btn-primary" @click="emit('openLogin')">登录同步云端历史</button>
      </div>
    </div>
    <div v-if="!history.length" class="hint-card card">
      <p class="row-title">暂无观看历史记录</p>
      <p class="row-sub">开始观看短剧后，会自动记录您观看到的集数和精确时间点，支持一键断点续播。</p>
      <div class="row-actions empty-actions">
        <button class="btn btn-primary" @click="emit('goNav', 'feed')">去随心看</button>
      </div>
    </div>
    <div v-else class="row-list">
      <div
        v-for="h in history"
        :key="h.series.id"
        class="row-card card history-row"
        role="button"
        tabindex="0"
        :aria-label="`继续观看 ${h.series.title}`"
        @click="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
        @keydown.enter.prevent="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
        @keydown.space.prevent="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
      >
        <div class="row-media">
          <img
            v-if="coverSrc(h.series.cover)"
            :src="coverSrc(h.series.cover)"
            class="row-thumb"
            alt=""
            loading="lazy"
            decoding="async"
            referrerpolicy="no-referrer"
            @error="emit('coverError', h.series.cover)"
          />
          <div v-else class="row-thumb row-thumb-placeholder">剧</div>
          <div>
            <div class="row-title">
              {{ h.series.title }}
              <span class="source-pill">{{ h.source === 'cloud' ? '云端' : '本机' }}</span>
            </div>
            <div class="row-sub">
              看到第 {{ h.episodeIndex + 1 }} 集 · {{ formatProgressTime(h.positionMs) }} · {{ formatHistoryTime(h.updatedAt) }}
            </div>
          </div>
        </div>
        <div class="row-actions" @click.stop>
          <button type="button" class="btn btn-accent-soft" @click="emit('openSeries', h.series, h.episodeIndex, h.positionMs)">继续观看</button>
          <button
            v-if="localHistoryIds.has(h.series.id)"
            type="button"
            class="btn"
            :disabled="busy.has('history:' + h.series.id)"
            @click="emit('deleteHistory', h.series.id)"
          >
            删除本机
          </button>
        </div>
      </div>
    </div>
  </div>

  <!-- 6. 新季预约 -->
  <div v-else-if="tab === 'reservations'" class="page-scroll">
    <div class="section-head">
      <h2>新季预约（{{ reservations.length }}）</h2>
      <div class="row-actions">
        <span v-if="cloudLoading" class="loading-tag">同步中…</span>
        <button v-if="signedIn" class="btn" @click="emit('refreshCloud')">刷新云端预约</button>
      </div>
    </div>
    <div v-if="!signedIn" class="hint-card card">
      <p class="row-title">登录后查看新季预约</p>
      <p class="row-sub">新季预约及上线提醒保存在您的红果账号云端。登录即可查看待上线剧集、管理预约并在上线后一键开播。</p>
      <div class="row-actions empty-actions">
        <button class="btn btn-primary" @click="emit('openLogin')">立即登录红果账号</button>
      </div>
    </div>
    <div v-else-if="!reservations.length" class="hint-card card">
      <p class="row-title">暂无已预约的待上线新季</p>
      <p class="row-sub">在看剧时，若某部作品存在下一季计划，播放器顶部或右侧「系列季」栏会展示一键预约入口。</p>
    </div>
    <div v-else class="row-list">
      <div v-for="r in reservations" :key="r.series.id" class="row-card card">
        <div class="row-media">
          <img
            v-if="coverSrc(r.series.cover)"
            :src="coverSrc(r.series.cover)"
            class="row-thumb"
            alt=""
            loading="lazy"
            decoding="async"
            referrerpolicy="no-referrer"
            @error="emit('coverError', r.series.cover)"
          />
          <div v-else class="row-thumb row-thumb-placeholder">季</div>
          <div>
            <div class="row-title">
              {{ r.series.title }}
              <span class="source-pill" :class="{ online: r.online }">{{ r.online ? '已上线' : '待上线' }}</span>
            </div>
            <div class="row-sub">{{ r.online ? '已上线 · 可立即观看' : r.publishText || '待上线 · 已预约' }}</div>
          </div>
        </div>
        <div class="row-actions">
          <button v-if="r.online" type="button" class="btn btn-accent-soft" @click="emit('openSeries', r.series, 0, 0)">立即观看</button>
          <button
            type="button"
            class="btn"
            :disabled="busy.has('reserve:' + normalizeReservationId(r.series.id))"
            @click="emit('cancelReservation', r)"
          >
            {{ busy.has('reserve:' + normalizeReservationId(r.series.id)) ? '取消中…' : '取消预约' }}
          </button>
        </div>
      </div>
      <button v-if="reservationsHasMore" class="btn" @click="emit('loadMoreReservations')">加载更多预约</button>
    </div>
  </div>

  <!-- 7. 书签与隐藏恢复 -->
  <div v-else class="page-scroll">
    <h2 class="extras-heading">场景书签与隐藏管理</h2>
    <h3 class="sub-head">精彩场景书签（{{ bookmarks.length }}）</h3>
    <div v-if="!bookmarks.length" class="hint-card card extras-hint">
      <div class="row-sub">观看时点击播放器右下角「书签」或按 B 键，即可收藏高能名场面并一键空降回放。</div>
    </div>
    <div v-else class="row-list">
      <div v-for="b in bookmarks" :key="`${b.episodeId}-${b.createdAt}`" class="row-card card">
        <div>
          <div class="row-title">{{ b.series.title }} · 第 {{ b.episodeIndex + 1 }} 集</div>
          <div class="row-sub">定位时刻：{{ formatProgressTime(b.positionMs) }}</div>
        </div>
        <div class="row-actions">
          <button type="button" class="btn btn-accent-soft" @click="emit('openSeries', b.series, b.episodeIndex, b.positionMs)">空降播放</button>
          <button type="button" class="btn" :disabled="busy.has('bookmark:' + b.episodeId + '-' + b.createdAt)" @click="emit('deleteBookmark', b)">删除</button>
        </div>
      </div>
    </div>
    <h3 class="sub-head hidden-sub-head">已隐藏作品恢复（{{ hiddenList.length }}）</h3>
    <div v-if="!hiddenList.length" class="hint-card card">
      <div class="row-sub">暂无隐藏作品。</div>
    </div>
    <div v-else class="row-list">
      <div v-for="s in hiddenList" :key="s.id" class="row-card card">
        <div class="row-title">{{ s.title }}</div>
        <button class="btn" :disabled="busy.has('unhide:' + s.id)" @click="emit('restoreHidden', s.id)">恢复显示</button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type {
  BookmarkRecord,
  CloudReservationItem,
  HistoryRecord,
  SeriesItem,
} from '../api/bridge';
import { normalizeReservationId } from '../utils/emoji';

defineProps<{
  tab: 'favorites' | 'history' | 'reservations' | 'extras';
  signedIn: boolean;
  cloudLoading: boolean;
  favorites: SeriesItem[];
  history: HistoryRecord[];
  localHistoryIds: Set<string>;
  localHistoryCount: number;
  reservations: CloudReservationItem[];
  reservationsHasMore: boolean;
  bookmarks: BookmarkRecord[];
  hiddenList: SeriesItem[];
  busy: Set<string>;
  coverSrc: (rawUrl?: string) => string;
}>();

const emit = defineEmits<{
  (e: 'openSeries', series: SeriesItem, epIdx?: number, seekMs?: number): void;
  (e: 'coverError', rawUrl?: string): void;
  (e: 'refreshCloud'): void;
  (e: 'openLogin'): void;
  (e: 'goNav', target: 'theater' | 'feed'): void;
  (e: 'removeFavorite', series: SeriesItem): void;
  (e: 'clearLocalHistory'): void;
  (e: 'deleteHistory', seriesId: string): void;
  (e: 'cancelReservation', row: CloudReservationItem): void;
  (e: 'loadMoreReservations'): void;
  (e: 'deleteBookmark', bookmark: BookmarkRecord): void;
  (e: 'restoreHidden', id: string): void;
}>();

function formatProgressTime(ms: number): string {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function formatHistoryTime(ts: number): string {
  if (!ts || ts <= 0) return '最近观看';
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec < 60) return '刚刚';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`;
  const d = new Date(ts);
  return `${d.getMonth() + 1}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}
</script>

<style scoped>
.empty-actions {
  margin-top: 10px;
}
.extras-heading {
  margin-bottom: 12px;
}
.extras-hint {
  margin-bottom: 12px;
}
.hidden-sub-head {
  margin-top: 16px;
}
</style>
