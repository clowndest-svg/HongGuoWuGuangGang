<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { fetchPlatformLiveManifest, fetchPortalCatalog } from './api/manifest';
import RewardModal from './components/RewardModal.vue';
import AppDetailView from './views/AppDetailView.vue';
import AppListView from './views/AppListView.vue';
import type { LiveManifestSummary, PlatformArtifactConfig, PortalCatalogData } from './types/portal';

const SUPPRESS_STORAGE_KEY = 'portal_suppress_reward_prompt_v1';

const catalog = ref<PortalCatalogData | null>(null);
const manifests = ref<Record<string, LiveManifestSummary>>({});
const loadError = ref('');
const loading = ref(false);
const selectedAppId = ref<string | null>(null);

const rewardOpen = ref(false);
const rewardSource = ref<'download' | 'manual'>('manual');
const rewardDownloadedLabel = ref('');
let loadRequestId = 0;
let unmounted = false;

function readSuppressPref(): boolean {
  try {
    return window.localStorage.getItem(SUPPRESS_STORAGE_KEY) === '1';
  } catch {
    return false;
  }
}

const suppressAutoPrompt = ref(readSuppressPref());

function syncRouteFromHash() {
  const hash = window.location.hash || '#/';
  const match = hash.match(/^#\/app\/([A-Za-z0-9_-]+)$/);
  selectedAppId.value = match ? match[1] : null;
}

function openAppDetail(appId: string) {
  window.location.hash = `#/app/${appId}`;
  window.scrollTo({ top: 0, behavior: 'smooth' });
}

function goHome() {
  window.location.hash = '#/';
  window.scrollTo({ top: 0, behavior: 'smooth' });
}

function updateSuppressPreference(val: boolean) {
  suppressAutoPrompt.value = val;
  try {
    window.localStorage.setItem(SUPPRESS_STORAGE_KEY, val ? '1' : '0');
  } catch {
    // 浏览器禁用本地存储时降级为当前会话内存保存
  }
}

function handleDownloadClick(platform: PlatformArtifactConfig) {
  if (!platform.downloadUrl || platform.downloadUrl === '#') return;
  // <a> download 已在浏览器原生触发，绝不阻拦下载；仅做非强制友情提示。
  if (suppressAutoPrompt.value) return;
  rewardSource.value = 'download';
  rewardDownloadedLabel.value = platform.label;
  rewardOpen.value = true;
}

function openManualReward() {
  if (!catalog.value) return;
  rewardSource.value = 'manual';
  rewardDownloadedLabel.value = '';
  rewardOpen.value = true;
}

const currentApp = computed(() => {
  if (!catalog.value || !selectedAppId.value) return null;
  return catalog.value.apps.find((a) => a.id === selectedAppId.value) ?? null;
});

async function loadCatalog() {
  if (loading.value) return;
  const reqId = ++loadRequestId;
  loading.value = true;
  loadError.value = '';
  try {
    const data = await fetchPortalCatalog();
    if (unmounted || reqId !== loadRequestId) return;
    catalog.value = data;
    manifests.value = {};
    document.title = `${data.site.title} · 最新版免费下载`;

    const tasks: Array<Promise<void>> = [];
    for (const app of data.apps) {
      for (const plat of app.platforms) {
        const key = `${app.id}:${plat.key}`;
        tasks.push(
          fetchPlatformLiveManifest(plat).then((summary) => {
            if (unmounted || reqId !== loadRequestId) return;
            manifests.value = { ...manifests.value, [key]: summary };
          }),
        );
      }
    }
    await Promise.all(tasks);
  } catch (err) {
    if (unmounted || reqId !== loadRequestId) return;
    loadError.value = err instanceof Error ? err.message : '加载软件列表失败，请稍后重试';
  } finally {
    if (!unmounted && reqId === loadRequestId) {
      loading.value = false;
    }
  }
}

onMounted(() => {
  syncRouteFromHash();
  window.addEventListener('hashchange', syncRouteFromHash);
  void loadCatalog();
});

onBeforeUnmount(() => {
  unmounted = true;
  window.removeEventListener('hashchange', syncRouteFromHash);
});
</script>

<template>
  <header class="topbar">
    <div class="container topbar-inner">
      <a href="#/" class="brand" @click.prevent="goHome">
        <span class="brand-mark" aria-hidden="true">
          <svg class="icon-svg" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
            <path d="M7.5 3.5 10.5 7M16.5 3.5 13.5 7" />
            <rect x="3" y="7" width="18" height="13" rx="3.5" />
            <path d="M8.5 12.5 10.2 14.2M15.5 12.5 13.8 14.2" />
          </svg>
        </span>
        <span>{{ catalog?.site.title ?? '自研软件发布中心' }}</span>
      </a>
      <button
        type="button"
        class="btn btn-reward"
        :disabled="!catalog"
        @click="openManualReward"
      >
        <svg class="icon-svg" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M12 19.5c-5.8-4.1-8.5-7.6-7.3-10.7 1-2.5 4.2-3 7.3-.4 3.1-2.6 6.3-2.1 7.3.4 1.2 3.1-1.5 6.6-7.3 10.7Z" />
        </svg>
        <span>友情打赏</span>
      </button>
    </div>
  </header>

  <main class="container">
    <div v-if="loadError" class="load-box load-error-box" role="alert">
      <p class="load-error-text">{{ loadError }}</p>
      <button
        type="button"
        class="btn btn-primary retry-btn"
        :disabled="loading"
        @click="loadCatalog"
      >
        {{ loading ? '正在重试…' : '重新加载' }}
      </button>
    </div>
    <div v-else-if="!catalog" class="skeleton-wrap" role="status" aria-live="polite" aria-label="正在加载最新软件清单">
      <div class="skeleton-hero" />
      <div class="skeleton-grid">
        <div class="skeleton-card" />
        <div class="skeleton-card" />
      </div>
    </div>
    <AppDetailView
      v-else-if="currentApp"
      :app="currentApp"
      :manifests="manifests"
      @back="goHome"
      @download="handleDownloadClick"
      @open-reward="openManualReward"
    />
    <AppListView
      v-else
      :apps="catalog.apps"
      :manifests="manifests"
      :tagline="catalog.site.tagline"
      @open="openAppDetail"
    />
  </main>

  <footer class="footer container">
    全部软件永久免费下载 · 服务器仅保留最新稳定版，历史旧包自动清理 · 本站静态部署占用极低服务器资源
  </footer>

  <RewardModal
    v-if="catalog"
    :visible="rewardOpen"
    :site="catalog.site"
    :trigger-source="rewardSource"
    :downloaded-label="rewardDownloadedLabel"
    :suppress-auto-prompt="suppressAutoPrompt"
    @close="rewardOpen = false"
    @update:suppress-auto-prompt="updateSuppressPreference"
  />
</template>

<style scoped>
.load-box {
  margin-top: 32px;
  padding: 32px;
  border-radius: var(--radius-lg);
  background: var(--bg-elev);
  border: 1px solid var(--border);
  text-align: center;
  color: var(--text-secondary);
}
.skeleton-wrap {
  padding: 24px 0;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.skeleton-hero {
  height: 76px;
  border-radius: var(--radius-lg);
  background: var(--bg-elev);
  border: 1px solid var(--border);
}
.skeleton-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 320px), 1fr));
  gap: 16px;
}
.skeleton-card {
  height: 180px;
  border-radius: var(--radius-lg);
  background: var(--bg-elev);
  border: 1px solid var(--border);
}
.load-error-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
  border-color: var(--border-accent);
}
.load-error-text {
  color: var(--text);
  font-size: 14px;
}
.retry-btn:disabled,
.btn-reward:disabled {
  opacity: 0.55;
  cursor: not-allowed;
  transform: none;
}
</style>
