<template>
  <!-- 剧场（分类筛选片库 + 搜索结果，支持触底自动瀑布流加载） -->
  <div ref="scrollRef" class="page-scroll" @scroll="onScroll">
    <div class="section-head">
      <h2>{{ mode === 'search' ? `搜索「${searchKeyword}」` : '分类筛选剧库' }}</h2>
      <div class="row-actions">
        <span v-if="loading" class="loading-tag">加载中…</span>
        <button v-if="mode === 'search'" class="btn" @click="emit('backToDiscovery')">返回筛选片库</button>
      </div>
    </div>

    <div v-if="mode === 'discovery' && discoveryGroups.length" class="filters-box card">
      <div v-for="g in discoveryGroups.slice(0, 4)" :key="g.type" class="filter-row">
        <span class="filter-name">{{ g.label }}：</span>
        <button
          v-for="opt in g.options.slice(0, 14)"
          :key="opt.id"
          class="chip"
          :class="{ active: discoveryParams[g.type] === opt.id }"
          @click="emit('chooseFilter', g.type, opt.id)"
        >
          {{ opt.label }}
        </button>
      </div>
    </div>

    <div v-if="!loading && !items.length" class="hint-card card">
      {{ mode === 'search' ? '未找到相关短剧，换个关键词试试' : '暂无匹配剧集，点击上方筛选或稍后重试' }}
    </div>

    <div class="poster-grid">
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
        <div class="poster-sub">{{ item.badge || item.tags || '短剧作品' }}</div>
      </div>

      <template v-if="loading">
        <div v-for="n in 6" :key="'th-skel-' + n" class="bili-skeleton-card">
          <div class="bili-skeleton-cover" />
          <div class="bili-skeleton-line" />
          <div class="bili-skeleton-line short" />
        </div>
      </template>
    </div>

    <div class="bili-waterfall-footer">
      <template v-if="loading">
        <span class="bili-spinner" aria-hidden="true" />
        <span>正在自动加载更多作品…</span>
      </template>
      <template v-else-if="hasMore">
        <span>继续向下滚动自动加载下一页</span>
      </template>
      <template v-else-if="items.length">
        <span>已展示全部 {{ items.length }} 部作品</span>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import type { SeriesItem } from '../api/bridge';

const props = defineProps<{
  mode: 'discovery' | 'search';
  searchKeyword: string;
  loading: boolean;
  discoveryGroups: Array<{ type: string; label: string; options: Array<{ id: string; label: string }> }>;
  discoveryParams: Record<string, string>;
  items: SeriesItem[];
  hasMore: boolean;
  coverSrc: (rawUrl?: string) => string;
}>();

const emit = defineEmits<{
  (e: 'backToDiscovery'): void;
  (e: 'chooseFilter', type: string, id: string): void;
  (e: 'openSeries', series: SeriesItem): void;
  (e: 'coverError', rawUrl?: string): void;
  (e: 'loadMore'): void;
}>();

const scrollRef = ref<HTMLDivElement | null>(null);

function onScroll() {
  const el = scrollRef.value;
  if (!el || props.loading || !props.hasMore) return;
  const remaining = el.scrollHeight - el.scrollTop - el.clientHeight;
  if (remaining < 460) {
    emit('loadMore');
  }
}
</script>
