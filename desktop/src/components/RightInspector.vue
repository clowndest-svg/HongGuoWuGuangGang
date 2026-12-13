<template>
  <aside class="inspector">
    <div class="tabs">
      <button
        v-for="tab in tabs"
        :key="tab.id"
        class="tab-btn"
        :class="{ active: activeTab === tab.id }"
        @click="activeTab = tab.id"
      >
        {{ tab.label }}
      </button>
    </div>

    <div class="tab-body">
      <!-- 详情 -->
      <div v-if="activeTab === 'detail'" class="section">
        <div class="cover-row">
          <img
            v-if="effectiveCover"
            :src="effectiveCover"
            class="cover"
            alt=""
            referrerpolicy="no-referrer"
            @error="coverFailed = true"
          />
          <div v-else class="cover cover-placeholder">
            <span>{{ series.title }}</span>
          </div>
          <div class="meta">
            <h3>{{ series.title }}</h3>
            <p class="sub">{{ series.badge || `共 ${episodes.length} 集` }}</p>
            <p v-if="series.tags" class="tags">{{ series.tags }}</p>
          </div>
        </div>
        <p class="desc">{{ series.description || '暂无简介' }}</p>
        <div class="actions-grid">
          <button class="btn btn-primary" :disabled="busy.has('favorite:' + series.id)" @click="emit('toggleFavorite', series.id)">
            {{ isFavorite ? '已加入追剧 ✓' : '+ 加入追剧' }}
          </button>
          <button class="btn" @click="emit('openProducer', series.id)">查看出品方作品</button>
          <button class="btn" @click="emit('hideSeries', series.id)">隐藏此剧</button>
        </div>
      </div>

      <!-- 选集与跳过定制 -->
      <div v-else-if="activeTab === 'episodes'" class="section">
        <div class="override-box card">
          <div class="override-title">本剧专属设置</div>
          <div class="override-row">
            <label>
              跳过片头(秒)
              <select :value="override.skipIntroSeconds ?? 0" @change="onIntroChange">
                <option v-for="s in [0, 5, 10, 15, 20]" :key="s" :value="s">{{ s }}</option>
              </select>
            </label>
            <label>
              跳过片尾(秒)
              <select :value="override.skipOutroSeconds ?? 0" @change="onOutroChange">
                <option v-for="s in [0, 5, 10, 15, 20]" :key="s" :value="s">{{ s }}</option>
              </select>
            </label>
          </div>
        </div>
        <div v-if="episodeRanges.length > 1" class="ep-ranges">
          <button
            v-for="(r, rIdx) in episodeRanges"
            :key="r.start"
            class="chip"
            :class="{ active: rIdx === epPage }"
            @click="epPage = rIdx"
          >
            {{ r.label }}
          </button>
        </div>
        <div class="ep-grid">
          <button
            v-for="row in visibleEpisodes"
            :key="row.id"
            class="ep-btn"
            :class="{ current: row.idx === episodeIndex }"
            @click="emit('selectEpisode', row.idx)"
          >
            {{ row.idx + 1 }}
          </button>
        </div>
      </div>

      <!-- 评论与弹幕 -->
      <div v-else-if="activeTab === 'comments'" class="section">
        <div class="comment-toolbar">
          <button class="btn" @click="emit('update:danmakuEnabled', !danmakuEnabled)">
            {{ danmakuEnabled ? '弹幕已开启 ✓' : '开启定时弹幕' }}
          </button>
          <button class="btn" @click="emit('refreshComments')">刷新评论</button>
        </div>
        <div v-if="!comments.length" class="empty-hint">暂无公开热评</div>
        <div v-for="c in comments" :key="c.id" class="comment-card card">
          <div class="c-author">{{ c.author || '剧友' }}</div>
          <div class="c-text">{{ c.content }}</div>
        </div>
      </div>

      <!-- 系列季与预约 -->
      <div v-else-if="activeTab === 'related'" class="section">
        <div v-if="nextUpcoming" class="upcoming-card card">
          <div class="up-title">待上线下一季：{{ nextUpcoming.series.title }}</div>
          <button class="btn btn-primary" @click="emit('reserveWork', nextUpcoming)">
            一键预约上线提醒
          </button>
        </div>
        <button v-if="relatedError" class="btn" @click="emit('retryRelated')">{{ relatedError }} · 重试</button>
        <div v-else-if="!related.length && !nextUpcoming"  class="empty-hint">暂无关联系列作品</div>
        <div v-for="w in related" :key="w.series.id" class="rel-item card">
          <div class="rel-title">{{ w.series.title }}</div>
          <div class="rel-sub">{{ w.label }}</div>
          <button
            v-if="w.upcoming"
            class="btn btn-primary"
            @click="emit('reserveWork', w)"
          >
            预约提醒
          </button>
          <button v-else class="btn" @click="emit('switchSeries', w.series)">立即观看</button>
        </div>
      </div>

      <!-- 画质与锐化 -->
      <div v-else-if="activeTab === 'quality'" class="section">
        <div class="sub-label">可用片源清晰度（含实时转码支持）</div>
        <div class="tier-list">
          <button
            v-for="tier in tiers"
            :key="tier.url"
            class="btn tier-btn" :disabled="opening"
            :class="{ 'btn-primary': tier.url === activeTierUrl }"
            @click="emit('selectTier', tier)"
          >
            {{ tier.label }}{{ tier.requiresTranscode ? ' (FFmpeg转码)' : '' }}
          </button>
        </div>
        <div class="sub-label" style="margin-top: 12px">CAS 画面自适应锐化</div>
        <div class="tier-list">
          <button
            v-for="opt in casOptions"
            :key="opt.id"
            class="chip"
            :class="{ active: casLevel === opt.id }"
            @click="emit('update:casLevel', opt.id)"
          >
            {{ opt.label }}
          </button>
        </div>
        <div class="sub-label" style="margin-top: 12px">人声清晰增益</div>
        <div class="tier-list">
          <button
            v-for="opt in audioOptions"
            :key="opt.id"
            class="chip"
            :class="{ active: audioLevel === opt.id }"
            @click="emit('update:audioLevel', opt.id)"
          >
            {{ opt.label }}
          </button>
        </div>
      </div>
    </div>
  </aside>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type {
  CommentItem,
  RelatedWorkItem,
  RenditionTier,
  SeriesItem,
  SeriesOverrideConfig,
} from '../api/bridge';
import type { AudioBoostLevel, CasLevel } from '../composables/useWebGlCas';

const props = defineProps<{
  opening: boolean;
  busy: Set<string>;
  relatedError: string;
  series: SeriesItem;
  coverSrc?: string;
  episodes: string[];
  episodeIndex: number;
  isFavorite: boolean;
  related: RelatedWorkItem[];
  nextUpcoming: RelatedWorkItem | null;
  comments: CommentItem[];
  danmakuEnabled: boolean;
  tiers: RenditionTier[];
  activeTierUrl: string;
  casLevel: CasLevel;
  audioLevel: AudioBoostLevel;
  override: SeriesOverrideConfig;
}>();

const emit = defineEmits<{
  (e: 'retryRelated'): void;
  (e: 'toggleFavorite', id: string): void;
  (e: 'openProducer', id: string): void;
  (e: 'hideSeries', id: string): void;
  (e: 'selectEpisode', index: number): void;
  (e: 'update:danmakuEnabled', v: boolean): void;
  (e: 'refreshComments'): void;
  (e: 'reserveWork', w: RelatedWorkItem): void;
  (e: 'switchSeries', s: SeriesItem): void;
  (e: 'selectTier', t: RenditionTier): void;
  (e: 'update:casLevel', v: CasLevel): void;
  (e: 'update:audioLevel', v: AudioBoostLevel): void;
  (e: 'saveOverride', o: SeriesOverrideConfig, id: string): void;
}>();

const tabs = [
  { id: 'detail', label: '详情' },
  { id: 'episodes', label: '选集' },
  { id: 'comments', label: '评论' },
  { id: 'related', label: '系列季' },
  { id: 'quality', label: '画质' },
] as const;

const activeTab = ref<(typeof tabs)[number]['id']>('detail');
const coverFailed = ref(false);
const effectiveCover = computed(() => {
  if (coverFailed.value) return '';
  return props.coverSrc || '';
});
watch(() => [props.series.id, props.coverSrc], () => {
  coverFailed.value = false;
});

const EP_PAGE_SIZE = 50;
const epPage = ref(0);
const episodeRanges = computed(() => {
  const total = props.episodes.length;
  const ranges: Array<{ start: number; end: number; label: string }> = [];
  for (let start = 0; start < total; start += EP_PAGE_SIZE) {
    const end = Math.min(total, start + EP_PAGE_SIZE);
    ranges.push({ start, end, label: `${start + 1}-${end}` });
  }
  return ranges;
});
watch(
  () => [props.series.id, props.episodeIndex, props.episodes.length],
  () => {
    epPage.value = Math.max(0, Math.floor(props.episodeIndex / EP_PAGE_SIZE));
  },
  { immediate: true },
);
const visibleEpisodes = computed(() => {
  const range = episodeRanges.value[epPage.value] ?? { start: 0, end: props.episodes.length };
  return props.episodes.slice(range.start, range.end).map((id, i) => ({
    id,
    idx: range.start + i,
  }));
});

const casOptions: Array<{ id: CasLevel; label: string }> = [
  { id: 'off', label: '关闭' },
  { id: 'light', label: '轻度' },
  { id: 'standard', label: '标准' },
];
const audioOptions: Array<{ id: AudioBoostLevel; label: string }> = [
  { id: 'off', label: '关闭' },
  { id: 'soft', label: '柔和 (+3.5dB)' },
  { id: 'clear', label: '清晰 (+6.5dB)' },
];

function onIntroChange(ev: Event) {
  emit('saveOverride', { skipIntroSeconds: Number((ev.target as HTMLSelectElement).value) }, props.series.id);
}

function onOutroChange(ev: Event) {
  emit('saveOverride', { skipOutroSeconds: Number((ev.target as HTMLSelectElement).value) }, props.series.id);
}
</script>

<style scoped>
.inspector {
  width: 310px;
  min-width: 280px;
  background: var(--bg-panel);
  border-left: 1px solid var(--border);
  display: flex;
  flex-direction: column;
}
.tabs {
  display: flex;
  border-bottom: 1px solid var(--border);
}
.tab-btn {
  flex: 1;
  background: transparent;
  border: none;
  color: var(--text-sub);
  padding: 10px 4px;
  cursor: pointer;
  font-size: 13px;
}
.tab-btn.active {
  color: var(--accent);
  border-bottom: 2px solid var(--accent);
  font-weight: 600;
}
.tab-body {
  flex: 1;
  overflow-y: auto;
  padding: 12px;
}
.cover-row {
  display: flex;
  gap: 10px;
  margin-bottom: 10px;
}
.cover {
  width: 72px;
  height: 104px;
  object-fit: cover;
  border-radius: 6px;
  display: block;
  flex-shrink: 0;
  background: var(--bg-surface);
}
.cover-placeholder {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 6px;
  text-align: center;
  font-size: 11px;
  color: var(--text-sub);
  background: linear-gradient(155deg, #252c3f, #151923);
  border: 1px solid var(--border);
  overflow: hidden;
}
.ep-ranges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 10px;
}
.meta h3 {
  font-size: 15px;
  margin-bottom: 4px;
}
.sub,
.tags {
  font-size: 12px;
  color: var(--text-sub);
}
.desc {
  font-size: 12px;
  color: var(--text-sub);
  line-height: 1.55;
  margin-bottom: 12px;
}
.actions-grid {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.override-box {
  padding: 10px;
  margin-bottom: 10px;
}
.override-title {
  font-size: 12px;
  color: var(--text-sub);
  margin-bottom: 6px;
}
.override-row {
  display: flex;
  gap: 10px;
  font-size: 12px;
}
.override-row select {
  background: var(--bg-surface);
  color: var(--text-main);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: 4px 8px;
  font-size: 12px;
  cursor: pointer;
}
.ep-grid {
  display: grid;
  grid-template-columns: repeat(5, 1fr);
  gap: 6px;
}
.ep-btn {
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-main);
  border-radius: var(--radius-sm);
  padding: 7px 0;
  cursor: pointer;
  font-size: 12px;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.ep-btn:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
}
.ep-btn.current {
  background: var(--accent-grad);
  border-color: transparent;
  color: #fff;
  font-weight: 600;
}
.comment-toolbar {
  display: flex;
  gap: 8px;
  margin-bottom: 10px;
}
.comment-card,
.upcoming-card,
.rel-item {
  padding: 10px;
  margin-bottom: 8px;
}
.c-author,
.up-title,
.rel-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 4px;
}
.c-text,
.rel-sub,
.empty-hint,
.sub-label {
  font-size: 12px;
  color: var(--text-sub);
}
.tier-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
}
.tier-btn {
  text-align: left;
}
</style>
