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
const selectedAppId = ref<string | null>(null);

const rewardOpen = ref(false);
const rewardSource = ref<'download' | 'manual'>('manual');
const rewardDownloadedLabel = ref('');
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
  if (platform.downloadUrl === '#') return;
  // <a> download 已在浏览器原生触发，绝不阻拦下载；仅做非强制友情提示。
  if (suppressAutoPrompt.value) return;
  rewardSource.value = 'download';
  rewardDownloadedLabel.value = platform.label;
  rewardOpen.value = true;
}

function openManualReward() {
  rewardSource.value = 'manual';
  rewardDownloadedLabel.value = '';
  rewardOpen.value = true;
}

const currentApp = computed(() => {
  if (!catalog.value || !selectedAppId.value) return null;
  return catalog.value.apps.find((a) => a.id === selectedAppId.value) ?? null;
});

onMounted(async () => {
  syncRouteFromHash();
  window.addEventListener('hashchange', syncRouteFromHash);
  try {
    const data = await fetchPortalCatalog();
    catalog.value = data;
    document.title = `${data.site.title} · 最新版免费下载`;

    const tasks: Array<Promise<void>> = [];
    for (const app of data.apps) {
      for (const plat of app.platforms) {
        const key = `${app.id}:${plat.key}`;
        tasks.push(
          fetchPlatformLiveManifest(plat).then((summary) => {
            manifests.value = { ...manifests.value, [key]: summary };
          }),
        );
      }
    }
    await Promise.all(tasks);
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : '加载软件列表失败，请稍后刷新页面';
  }
});

onBeforeUnmount(() => {
  window.removeEventListener('hashchange', syncRouteFromHash);
});
</script>

<template>
  <header class="topbar">
    <div class="container topbar-inner">
      <a href="#/" class="brand" @click.prevent="goHome">
        <span class="brand-dot" />
        <span>{{ catalog?.site.title ?? '自研软件发布中心' }}</span>
      </a>
      <button type="button" class="btn btn-reward" @click="openManualReward">☕ 友情打赏</button>
    </div>
  </header>

  <main class="container">
    <div v-if="loadError" class="load-box">{{ loadError }}</div>
    <div v-else-if="!catalog" class="load-box">正在加载最新软件清单…</div>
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
  margin-top: 40px;
  padding: 32px;
  border-radius: 16px;
  background: var(--bg-elev);
  border: 1px solid var(--border);
  text-align: center;
  color: var(--text-secondary);
}
</style>
