<script setup lang="ts">
import { computed, ref } from 'vue';
import AppCard from '../components/AppCard.vue';
import type { LiveManifestSummary, PlatformKey, PortalAppItem } from '../types/portal';

const props = defineProps<{
  apps: PortalAppItem[];
  manifests: Record<string, LiveManifestSummary>;
  tagline: string;
}>();

const emit = defineEmits<{
  (e: 'open', appId: string): void;
}>();

const keyword = ref('');
const platformFilter = ref<'all' | PlatformKey>('all');
const tabRefs = ref<Array<HTMLButtonElement | null>>([]);
const appsPanelId = 'app-list-panel';

const filterTabs: Array<{ key: 'all' | PlatformKey; label: string }> = [
  { key: 'all', label: '全部' },
  { key: 'tv', label: '电视 TV' },
  { key: 'desktop', label: '电脑 PC' },
  { key: 'mobile', label: '安卓手机' },
];

const activeTabId = computed(() => `platform-tab-${platformFilter.value}`);

function setTabRef(el: unknown, index: number) {
  tabRefs.value[index] = el instanceof HTMLButtonElement ? el : null;
}

function handleTabKeydown(event: KeyboardEvent, currentIndex: number) {
  const count = filterTabs.length;
  let nextIndex = -1;
  if (event.key === 'ArrowRight') {
    nextIndex = (currentIndex + 1) % count;
  } else if (event.key === 'ArrowLeft') {
    nextIndex = (currentIndex - 1 + count) % count;
  } else if (event.key === 'Home') {
    nextIndex = 0;
  } else if (event.key === 'End') {
    nextIndex = count - 1;
  }
  if (nextIndex === -1) return;
  event.preventDefault();
  platformFilter.value = filterTabs[nextIndex].key;
  tabRefs.value[nextIndex]?.focus();
}

function resetFilters() {
  keyword.value = '';
  platformFilter.value = 'all';
}

const filteredApps = computed(() => {
  const q = keyword.value.trim().toLowerCase();
  return props.apps.filter((app) => {
    const matchPlat =
      platformFilter.value === 'all' || app.platforms.some((p) => p.key === platformFilter.value);
    if (!matchPlat) return false;
    if (!q) return true;
    return (
      (app.name ?? '').toLowerCase().includes(q) ||
      (app.subtitle ?? '').toLowerCase().includes(q) ||
      (app.category ?? '').toLowerCase().includes(q) ||
      (app.description ?? '').toLowerCase().includes(q) ||
      app.platforms.some(
        (p) =>
          (p.label ?? '').toLowerCase().includes(q) ||
          (p.deviceSupport ?? '').toLowerCase().includes(q) ||
          (p.key ?? '').toLowerCase().includes(q),
      )
    );
  });
});
</script>

<template>
  <section class="hero">
    <div class="hero-copy">
      <h1>应用下载中心</h1>
      <p>{{ tagline }}</p>
    </div>
    <div class="search-bar">
      <input
        v-model="keyword"
        class="search-input"
        type="search"
        aria-label="搜索软件名称、简介或适配平台"
        placeholder="搜索软件名称、简介或适配平台…"
      />
      <div class="tabs" role="tablist" aria-label="按平台筛选软件">
        <button
          v-for="(t, idx) in filterTabs"
          :id="`platform-tab-${t.key}`"
          :key="t.key"
          :ref="(el) => setTabRef(el, idx)"
          type="button"
          role="tab"
          class="tab-btn"
          :class="{ active: platformFilter === t.key }"
          :aria-selected="platformFilter === t.key"
          :aria-controls="appsPanelId"
          :tabindex="platformFilter === t.key ? 0 : -1"
          @click="platformFilter = t.key"
          @keydown="handleTabKeydown($event, idx)"
        >
          {{ t.label }}
        </button>
      </div>
    </div>
  </section>

  <div :id="appsPanelId" role="tabpanel" :aria-labelledby="activeTabId">
    <section v-if="filteredApps.length" class="grid">
      <AppCard
        v-for="app in filteredApps"
        :key="app.id"
        :app="app"
        :manifests="manifests"
        @open="emit('open', $event)"
      />

      <div class="coming-card">
        <div class="coming-plus" aria-hidden="true">+</div>
        <h3>更多软件持续上架中</h3>
        <p>新软件测试完成后将同步开放 TV / 电脑 / 安卓最新版下载。</p>
      </div>
    </section>

    <div v-else class="empty-box" role="status">
      <p>未找到匹配软件，请清空搜索关键词或切换平台筛选后重试。</p>
      <button
        v-if="keyword.trim() || platformFilter !== 'all'"
        type="button"
        class="btn reset-btn"
        @click="resetFilters"
      >
        重置筛选
      </button>
    </div>
  </div>
</template>

<style scoped>
.hero {
  padding: 20px 0 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.hero-copy h1 {
  font-size: clamp(22px, 3.6vw, 30px);
  line-height: 1.25;
  font-weight: 800;
}
.hero-copy p {
  margin-top: 6px;
  color: var(--text-secondary);
  font-size: 13.5px;
}
.search-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
  justify-content: space-between;
}
.search-input {
  flex: 1 1 240px;
  max-width: 380px;
  background: var(--bg-elev);
  border: 1px solid var(--border);
  color: var(--text);
  border-radius: 10px;
  padding: 9px 13px;
  font-size: 13.5px;
}
.search-input:focus {
  outline: none;
  border-color: var(--border-accent);
}
.search-input:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
.tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
}
.tab-btn {
  min-height: 36px;
  padding: 6px 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--bg-elev);
  color: var(--text-secondary);
  font-size: 13px;
  white-space: nowrap;
}
.tab-btn:focus-visible,
.reset-btn:focus-visible {
  outline: 2px solid var(--focus-ring);
  outline-offset: 2px;
}
.tab-btn.active {
  background: var(--accent-soft);
  border-color: var(--border-accent);
  color: var(--accent-ink);
  font-weight: 600;
}
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 300px), 1fr));
  gap: 16px;
}
.coming-card {
  border: 1px dashed var(--border-strong);
  border-radius: var(--radius-lg);
  padding: 20px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  color: var(--text-muted);
  min-height: 172px;
}
.coming-plus {
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.05);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 20px;
  color: var(--text-secondary);
  margin-bottom: 8px;
}
.coming-card h3 {
  font-size: 15px;
  color: var(--text-secondary);
}
.coming-card p {
  margin-top: 4px;
  font-size: 12.5px;
  max-width: 260px;
}
.empty-box {
  padding: 38px 16px;
  text-align: center;
  color: var(--text-muted);
  border: 1px solid var(--border);
  border-radius: 14px;
  background: var(--bg-elev);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
}

@media (max-width: 640px) {
  .hero {
    padding: 14px 0 12px;
    gap: 12px;
  }
  .search-input {
    max-width: 100%;
    width: 100%;
  }
  .tabs {
    width: 100%;
    flex-wrap: nowrap;
    overflow-x: auto;
    scrollbar-width: none;
  }
  .tabs::-webkit-scrollbar {
    display: none;
  }
  .tab-btn {
    flex-shrink: 0;
    min-height: 36px;
  }
  .grid {
    grid-template-columns: 1fr;
  }
  .coming-card {
    min-height: 130px;
  }
}
</style>
