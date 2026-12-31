<template>
  <!-- 热播风云榜视图（分类榜单 + 题材筛选 + 作品卡片） -->
  <div class="page-scroll">
    <div class="section-head">
      <h2>红果热播风云榜</h2>
      <div class="rank-boards-bar">
        <span v-if="rankLoading" class="loading-tag">加载中…</span>
        <button
          v-for="b in rankBoards"
          :key="b.id"
          type="button"
          class="chip"
          :class="{ active: rankBoard === b.id }"
          @click="emit('selectBoard', b.id)"
        >
          {{ b.label }}
        </button>
      </div>
    </div>

    <div v-if="rankTopics.length" class="filter-row rank-topics-row">
      <button type="button" class="chip" :class="{ active: rankTopic === '' }" @click="emit('update:rankTopic', '')">全部题材</button>
      <button
        v-for="t in rankTopics.slice(0, 14)"
        :key="t"
        type="button"
        class="chip"
        :class="{ active: rankTopic === t }"
        @click="emit('update:rankTopic', t)"
      >
        {{ t }}
      </button>
    </div>

    <div v-if="!rankLoading && !items.length" class="hint-card card">
      暂无榜单数据，可切换上方榜单分类或稍后重试。
    </div>

    <div v-else class="poster-grid">
      <div
        v-for="item in items"
        :key="item.id"
        class="poster-card card"
        role="button"
        tabindex="0"
        :aria-label="`观看 ${item.title}`"
        @click="emit('openSeries', item)"
        @keydown.enter.prevent="emit('openSeries', item)"
        @keydown.space.prevent="emit('openSeries', item)"
      >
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
        <div class="poster-title" :title="item.title">{{ item.title }}</div>
        <div class="poster-sub tabular-nums">
          TOP {{ rankPositions[item.id]?.rank ?? '—' }} · {{ rankPositions[item.id]?.heat || item.badge || '热播中' }}
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { SeriesItem } from '../api/bridge';

export type RankBoardKey = 'ALL' | 'REAL' | 'COMIC' | 'AI';

defineProps<{
  rankLoading: boolean;
  rankBoards: Array<{ id: RankBoardKey; label: string }>;
  rankBoard: RankBoardKey;
  rankTopics: string[];
  rankTopic: string;
  items: SeriesItem[];
  rankPositions: Record<string, { rank: number | null; heat: string; metrics: string }>;
  coverSrc: (rawUrl?: string) => string;
}>();

const emit = defineEmits<{
  (e: 'selectBoard', board: RankBoardKey): void;
  (e: 'update:rankTopic', topic: string): void;
  (e: 'openSeries', series: SeriesItem): void;
  (e: 'coverError', rawUrl?: string): void;
}>();
</script>

<style scoped>
.rank-boards-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.rank-topics-row {
  margin-bottom: 16px;
}
</style>
