<template>
  <!-- 哔哩哔哩 PC 风格首页（纯正首页子菜单 + 左轮播大图/右 6 宫格 + 继续观看 + 无感触底自动瀑布流） -->
  <div ref="scrollRef" class="page-scroll bili-home" @scroll="onScroll">
    <div class="bili-channel-bar">
      <div class="bili-channel-tabs">
        <button
          v-for="ch in channels"
          :key="ch.id"
          class="bili-channel-tab"
          :class="{ active: channel === ch.id }"
          @click="emit('switchChannel', ch.id)"
        >
          {{ ch.label }}
        </button>
      </div>
      <div class="bili-channel-actions">
        <span v-if="loading && !visibleItems.length" class="loading-tag">加载中…</span>
        <button type="button" class="btn" :disabled="loading" @click="emit('refreshChannel')">
          <UiIcon name="refresh" :size="14" />
          <span>换一换</span>
        </button>
      </div>
    </div>

    <!-- 首屏双栏：左侧 Hero 轮播图 + 右侧 3×2 热门视频卡 -->
    <section v-if="heroSlides.length" class="bili-hero-grid">
      <div
        class="bili-carousel"
        role="button"
        tabindex="0"
        :aria-label="activeHeroSlide ? `观看推荐短剧：${activeHeroSlide.title}` : '观看推荐短剧'"
        @mouseenter="emit('setHeroHovered', true)"
        @mouseleave="emit('setHeroHovered', false)"
        @click="activeHeroSlide && emit('openSeries', activeHeroSlide)"
        @keydown.enter.prevent="activeHeroSlide && emit('openSeries', activeHeroSlide)"
        @keydown.space.prevent="activeHeroSlide && emit('openSeries', activeHeroSlide)"
      >
        <img
          v-if="activeHeroSlide && coverSrc(activeHeroSlide.cover)"
          :src="coverSrc(activeHeroSlide.cover)"
          class="bili-carousel-img"
          alt=""
          referrerpolicy="no-referrer"
          @error="activeHeroSlide && emit('coverError', activeHeroSlide.cover)"
        />
        <div v-else class="bili-carousel-img poster-placeholder">
          <span>{{ activeHeroSlide?.title || '精彩短剧' }}</span>
        </div>
        <div class="bili-carousel-scrim">
          <div class="bili-carousel-meta">
            <span class="bili-hero-pill tabular-nums">
              {{
                channel === 'hot' || channel === 'ai'
                  ? `TOP ${heroIndex + 1} · ${activeHeroSlide?.badge || '热播榜'}`
                  : activeHeroSlide?.badge || '精选推荐'
              }}
            </span>
            <h2 class="bili-carousel-title">{{ activeHeroSlide?.title }}</h2>
            <p class="bili-carousel-desc">
              {{ activeHeroSlide?.description || activeHeroSlide?.tags || '高清无广告短剧 · 点击立即观看全集' }}
            </p>
          </div>
          <div class="bili-carousel-footer" @click.stop>
            <div class="bili-carousel-dots">
              <button
                v-for="(slide, idx) in heroSlides"
                :key="slide.id"
                type="button"
                class="bili-dot"
                :class="{ active: idx === heroIndex }"
                :title="slide.title"
                :aria-label="`切换到第 ${idx + 1} 张推荐：${slide.title}`"
                @click="emit('setHeroIndex', idx)"
              />
            </div>
            <div class="bili-carousel-arrows">
              <button type="button" class="bili-arrow-btn" aria-label="上一张推荐" @click="emit('stepHero', -1)">
                <UiIcon name="chevron-left" :size="15" />
              </button>
              <button type="button" class="bili-arrow-btn" aria-label="下一张推荐" @click="emit('stepHero', 1)">
                <UiIcon name="chevron-right" :size="15" />
              </button>
            </div>
          </div>
        </div>
      </div>

      <div class="bili-spotlight-grid">
        <div
          v-for="(item, sIdx) in spotlightCards"
          :key="item.id"
          class="bili-video-card"
          role="button"
          tabindex="0"
          :aria-label="`观看 ${item.title}`"
          @click="emit('openSeries', item)"
          @keydown.enter.prevent="emit('openSeries', item)"
          @keydown.space.prevent="emit('openSeries', item)"
        >
          <div class="bili-card-cover-wrap">
            <img
              v-if="coverSrc(item.cover)"
              :src="coverSrc(item.cover)"
              class="bili-card-cover"
              alt=""
              loading="lazy"
              decoding="async"
              referrerpolicy="no-referrer"
              @error="emit('coverError', item.cover)"
            />
            <div v-else class="bili-card-cover poster-placeholder"><span>{{ item.title }}</span></div>
            <span v-if="channel === 'hot' || channel === 'ai'" class="bili-rank-pill tabular-nums">
              TOP {{ sIdx + 6 }}
            </span>
            <div class="bili-card-gradient">
              <span class="bili-card-badge">{{ item.badge || '热播' }}</span>
            </div>
            <span class="bili-play-hover" aria-hidden="true">
              <UiIcon name="play-solid" :size="12" />
            </span>
          </div>
          <div class="bili-card-title" :title="item.title">{{ item.title }}</div>
          <div class="bili-card-sub">{{ item.tags || '精选短剧' }}</div>
        </div>
      </div>
    </section>

    <!-- 最近观看续播条 -->
    <section v-if="history.length" class="bili-section">
      <div class="bili-section-head">
        <h3>继续观看</h3>
        <button type="button" class="btn btn-subtle" @click="emit('openHistory')">
          <span>查看全部历史</span>
          <UiIcon name="chevron-right" :size="14" />
        </button>
      </div>
      <div class="bili-resume-strip">
        <div
          v-for="h in history.slice(0, 5)"
          :key="h.series.id"
          class="bili-resume-card card"
          role="button"
          tabindex="0"
          :aria-label="`继续观看 ${h.series.title} 第 ${h.episodeIndex + 1} 集`"
          @click="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
          @keydown.enter.prevent="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
          @keydown.space.prevent="emit('openSeries', h.series, h.episodeIndex, h.positionMs)"
        >
          <img
            v-if="coverSrc(h.series.cover)"
            :src="coverSrc(h.series.cover)"
            class="bili-resume-thumb"
            alt=""
            referrerpolicy="no-referrer"
            @error="emit('coverError', h.series.cover)"
          />
          <div v-else class="bili-resume-thumb row-thumb-placeholder">剧</div>
          <div class="bili-resume-info">
            <div class="bili-resume-title" :title="h.series.title">{{ h.series.title }}</div>
            <div class="bili-resume-sub tabular-nums">第 {{ h.episodeIndex + 1 }} 集 · {{ formatProgressTime(h.positionMs) }}</div>
          </div>
        </div>
      </div>
    </section>

    <!-- 主推荐无限滚动瀑布流网格（触底自动加载 + 骨架屏 + 悬浮回顶） -->
    <section class="bili-section">
      <div class="bili-section-head">
        <div class="bili-section-title-group">
          <h3>{{ sectionTitle }}</h3>
          <span v-if="visibleItems.length" class="bili-section-count tabular-nums">已加载 {{ visibleItems.length }} 部</span>
        </div>
        <span class="bili-waterfall-hint">向下滚动自动加载更多</span>
      </div>
      <div v-if="!loading && !gridCards.length && !heroSlides.length" class="hint-card card">
        正在准备当前频道推荐内容，可点击右上角「换一换」刷新。
      </div>
      <div class="poster-grid bili-feed-grid">
        <div
          v-for="(item, idx) in gridCards"
          :key="item.id"
          class="bili-video-card bili-tall-card"
          role="button"
          tabindex="0"
          :aria-label="`观看 ${item.title}`"
          @click="emit('openSeries', item)"
          @keydown.enter.prevent="emit('openSeries', item)"
          @keydown.space.prevent="emit('openSeries', item)"
        >
          <div class="bili-card-cover-wrap bili-tall-wrap">
            <img
              v-if="coverSrc(item.cover)"
              :src="coverSrc(item.cover)"
              class="bili-card-cover"
              alt=""
              loading="lazy"
              decoding="async"
              referrerpolicy="no-referrer"
              @error="emit('coverError', item.cover)"
            />
            <div v-else class="bili-card-cover poster-placeholder"><span>{{ item.title }}</span></div>
            <span v-if="channel === 'hot' || channel === 'ai'" class="bili-rank-pill tabular-nums">
              TOP {{ idx + 12 }}
            </span>
            <div class="bili-card-gradient">
              <span class="bili-card-badge">{{ item.badge || '热播中' }}</span>
            </div>
            <span class="bili-play-hover" aria-hidden="true">
              <UiIcon name="play-solid" :size="12" />
            </span>
          </div>
          <div class="bili-card-title" :title="item.title">{{ item.title }}</div>
          <div class="bili-card-sub">{{ item.tags || '短剧作品' }}</div>
        </div>

        <!-- 自动瀑布流骨架屏占位卡片 -->
        <template v-if="loading">
          <div v-for="n in 6" :key="'home-skel-' + n" class="bili-skeleton-card">
            <div class="bili-skeleton-cover" />
            <div class="bili-skeleton-line" />
            <div class="bili-skeleton-line short" />
          </div>
        </template>
      </div>

      <!-- 瀑布流底部状态条 -->
      <div class="bili-waterfall-footer">
        <template v-if="loading">
          <span class="bili-spinner" aria-hidden="true" />
          <span>正在加载更多精彩短剧…</span>
        </template>
        <template v-else-if="loadError">
          <span class="waterfall-err">{{ loadError }}</span>
          <button class="btn" @click="emit('loadMore')">点击重试</button>
        </template>
        <template v-else-if="hasMore">
          <span>继续向下滚动自动加载下一批</span>
        </template>
        <template v-else-if="visibleItems.length">
          <span class="tabular-nums">已经到底啦 · 共 {{ visibleItems.length }} 部作品</span>
          <button type="button" class="btn btn-subtle" @click="emit('refreshChannel')">
            <UiIcon name="refresh" :size="14" />
            <span>换一批新推荐</span>
          </button>
        </template>
      </div>
    </section>

    <!-- 右下角悬浮快捷操作（换一换 + 回到顶部） -->
    <div v-if="scrollTop > 260" class="bili-floating-dock">
      <button
        type="button"
        class="bili-dock-btn"
        title="换一换并回到顶部"
        :disabled="loading"
        @click="emit('refreshChannel')"
      >
        <UiIcon name="refresh" :size="15" />
        <small>刷新</small>
      </button>
      <button
        type="button"
        class="bili-dock-btn"
        title="回到顶部"
        @click="scrollToTop"
      >
        <UiIcon name="arrow-up" :size="15" />
        <small>顶部</small>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import type { HistoryRecord, SeriesItem } from '../api/bridge';
import UiIcon from './UiIcon.vue';

export type HomeChannelKey = 'recommend' | 'real-drama' | 'comic-drama' | 'hot' | 'ai';

const props = defineProps<{
  channels: Array<{ id: HomeChannelKey; label: string }>;
  channel: HomeChannelKey;
  sectionTitle: string;
  visibleItems: SeriesItem[];
  heroSlides: SeriesItem[];
  activeHeroSlide: SeriesItem | null;
  spotlightCards: SeriesItem[];
  gridCards: SeriesItem[];
  heroIndex: number;
  loading: boolean;
  hasMore: boolean;
  loadError: string;
  history: HistoryRecord[];
  coverSrc: (rawUrl?: string) => string;
}>();

const emit = defineEmits<{
  (e: 'switchChannel', ch: HomeChannelKey): void;
  (e: 'refreshChannel'): void;
  (e: 'loadMore'): void;
  (e: 'stepHero', delta: number): void;
  (e: 'setHeroIndex', idx: number): void;
  (e: 'setHeroHovered', hovered: boolean): void;
  (e: 'openSeries', series: SeriesItem, epIdx?: number, seekMs?: number): void;
  (e: 'openHistory'): void;
  (e: 'coverError', rawUrl?: string): void;
}>();

const scrollRef = ref<HTMLDivElement | null>(null);
const scrollTop = ref(0);

function formatProgressTime(ms: number): string {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function scrollToTop() {
  scrollRef.value?.scrollTo({ top: 0, behavior: 'smooth' });
}

function checkAutoLoad() {
  const el = scrollRef.value;
  if (!el || props.loading || !props.hasMore || props.loadError) return;
  const remaining = el.scrollHeight - el.scrollTop - el.clientHeight;
  if (remaining < 460) {
    emit('loadMore');
  }
}

function onScroll() {
  const el = scrollRef.value;
  if (!el) return;
  scrollTop.value = el.scrollTop;
  checkAutoLoad();
}

defineExpose({ scrollToTop, checkAutoLoad });
</script>

<style scoped>
.bili-home {
  padding: 16px 24px 32px;
}
.bili-channel-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 12px;
  margin-bottom: 16px;
  border-bottom: 1px solid var(--border);
}
.bili-channel-tabs {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.bili-channel-tab {
  position: relative;
  border: none;
  background: transparent;
  color: var(--text-sub);
  padding: 8px 12px 10px;
  border-radius: var(--radius-md);
  font-size: 15px;
  font-weight: 500;
  cursor: pointer;
  transition: color 0.15s ease, background 0.15s ease;
}
.bili-channel-tab:hover {
  color: var(--text-main);
  background: var(--bg-surface);
}
.bili-channel-tab.active {
  color: var(--accent-ink);
  font-weight: 700;
}
.bili-channel-tab.active::after {
  content: '';
  position: absolute;
  left: 50%;
  bottom: 1px;
  transform: translateX(-50%);
  width: 24px;
  height: 3px;
  border-radius: 999px;
  background: var(--accent-ink);
}
.bili-channel-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.bili-hero-grid {
  display: grid;
  grid-template-columns: minmax(320px, 1.35fr) minmax(380px, 1.95fr);
  gap: 16px;
  margin-bottom: 24px;
}
.bili-carousel {
  position: relative;
  border-radius: var(--radius-lg);
  overflow: hidden;
  min-height: 316px;
  cursor: pointer;
  background: #141720;
  box-shadow: var(--card-shadow);
}
.bili-carousel:focus-visible {
  outline: 2px solid var(--focus-ring);
  outline-offset: 2px;
}
.bili-carousel-img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  object-position: center;
  transition: transform 0.3s ease;
}
.bili-carousel:hover .bili-carousel-img {
  transform: scale(1.03);
}
.bili-carousel-scrim {
  position: absolute;
  inset: 0;
  background: linear-gradient(
    180deg,
    rgba(15, 17, 24, 0.06) 18%,
    rgba(15, 17, 24, 0.32) 50%,
    rgba(15, 17, 24, 0.94) 86%,
    #0f1118 100%
  );
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  padding: 20px;
  color: #ffffff;
}
.bili-hero-pill {
  display: inline-block;
  padding: 2px 8px;
  border-radius: var(--radius-sm);
  background: #d6336c;
  color: #ffffff;
  font-size: 12px;
  font-weight: 700;
  margin-bottom: 8px;
}
.bili-carousel-title {
  font-size: 20px;
  font-weight: 800;
  line-height: 1.3;
  text-shadow: 0 2px 8px rgba(0, 0, 0, 0.55);
}
.bili-carousel-desc {
  margin-top: 4px;
  font-size: 13px;
  color: rgba(255, 255, 255, 0.88);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.bili-carousel-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 12px;
}
.bili-carousel-dots {
  display: flex;
  align-items: center;
  gap: 6px;
}
.bili-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  border: none;
  background: rgba(255, 255, 255, 0.45);
  cursor: pointer;
  transition: width 0.2s ease, background 0.2s ease;
}
.bili-dot.active {
  width: 24px;
  background: #ffffff;
}
.bili-carousel-arrows {
  display: flex;
  gap: 8px;
}
.bili-arrow-btn {
  width: 28px;
  height: 28px;
  border-radius: var(--radius-md);
  border: 1px solid rgba(255, 255, 255, 0.16);
  background: rgba(15, 17, 24, 0.54);
  color: #ffffff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  backdrop-filter: blur(6px);
}
.bili-arrow-btn:hover {
  background: #d6336c;
  border-color: #d6336c;
}
.bili-spotlight-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.bili-video-card {
  cursor: pointer;
  display: flex;
  flex-direction: column;
  min-width: 0;
  border-radius: var(--radius-md);
}
.bili-video-card:focus-visible {
  outline: 2px solid var(--focus-ring);
  outline-offset: 2px;
}
.bili-card-cover-wrap {
  position: relative;
  border-radius: var(--radius-md);
  overflow: hidden;
  aspect-ratio: 16 / 10;
  background: var(--bg-surface);
  box-shadow: var(--card-shadow);
}
.bili-tall-wrap {
  aspect-ratio: 3 / 4;
}
.bili-card-cover {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
  transition: transform 0.25s ease;
}
.bili-video-card:hover .bili-card-cover {
  transform: scale(1.04);
}
.bili-card-gradient {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  padding: 20px 8px 6px;
  background: linear-gradient(180deg, transparent, rgba(0, 0, 0, 0.76));
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
}
.bili-card-badge {
  font-size: 12px;
  font-weight: 600;
  color: #ffffff;
  text-shadow: 0 1px 2px rgba(0, 0, 0, 0.6);
}
.bili-play-hover {
  position: absolute;
  right: 8px;
  bottom: 8px;
  width: 28px;
  height: 28px;
  border-radius: 50%;
  background: #d6336c;
  color: #ffffff;
  display: flex;
  align-items: center;
  justify-content: center;
  opacity: 0;
  transform: translateY(4px);
  transition: opacity 0.16s ease, transform 0.16s ease;
}
.bili-video-card:hover .bili-play-hover {
  opacity: 1;
  transform: translateY(0);
}
.bili-card-title {
  margin-top: 8px;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.38;
  color: var(--text-main);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  transition: color 0.15s ease;
}
.bili-video-card:hover .bili-card-title {
  color: var(--accent-ink);
}
.bili-card-sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.bili-section {
  margin-bottom: 24px;
}
.bili-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}
.bili-section-head h3 {
  font-size: 16px;
  font-weight: 700;
  color: var(--text-main);
}
.bili-section-title-group {
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.bili-section-count,
.bili-waterfall-hint {
  font-size: 12px;
  color: var(--text-muted);
}
.bili-rank-pill {
  position: absolute;
  top: 8px;
  left: 8px;
  padding: 2px 8px;
  border-radius: var(--radius-sm);
  background: rgba(15, 17, 24, 0.82);
  color: #ffffff;
  font-size: 12px;
  font-weight: 700;
  backdrop-filter: blur(4px);
}
.bili-floating-dock {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: var(--z-sticky);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.bili-dock-btn {
  width: 44px;
  height: 44px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-strong);
  background: var(--bg-panel);
  color: var(--text-main);
  box-shadow: var(--card-shadow-hover);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  transition: border-color 0.15s ease, color 0.15s ease, transform 0.14s ease;
}
.bili-dock-btn small {
  font-size: 12px;
  line-height: 1;
  color: var(--text-sub);
}
.bili-dock-btn:hover:not(:disabled) {
  border-color: var(--accent-ink);
  color: var(--accent-ink);
  transform: translateY(-1px);
}
.bili-dock-btn:hover:not(:disabled) small {
  color: var(--accent-ink);
}
.bili-resume-strip {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(210px, 1fr));
  gap: 12px;
}
.bili-resume-card {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px;
  cursor: pointer;
  min-width: 0;
  transition: border-color 0.15s ease, transform 0.14s ease;
}
.bili-resume-card:hover,
.bili-resume-card:focus-visible {
  border-color: var(--accent-ink);
  transform: translateY(-2px);
}
.bili-resume-thumb {
  width: 48px;
  height: 64px;
  border-radius: var(--radius-sm);
  object-fit: cover;
  flex-shrink: 0;
}
.bili-resume-info {
  min-width: 0;
  flex: 1;
}
.bili-resume-title {
  font-size: 14px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.bili-resume-sub {
  font-size: 12px;
  color: var(--text-sub);
  margin-top: 4px;
}
@media (max-width: 1080px) {
  .bili-hero-grid {
    grid-template-columns: 1fr;
  }
  .bili-carousel {
    min-height: 260px;
  }
}
</style>
