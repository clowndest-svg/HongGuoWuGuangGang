<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { formatBytes, resolvePlatformMirrorUrl } from '../api/manifest';
import type { LiveManifestSummary, PlatformArtifactConfig, PlatformKey, PortalAppItem } from '../types/portal';

const props = defineProps<{
  app: PortalAppItem;
  manifests: Record<string, LiveManifestSummary>;
}>();

const emit = defineEmits<{
  (e: 'back'): void;
  (e: 'download', platform: PlatformArtifactConfig): void;
  (e: 'openReward'): void;
}>();

const activeGuideKey = ref<PlatformKey>(props.app.platforms[0]?.key ?? 'tv');
const copiedShaKey = ref('');
const copyFeedbackStatus = ref<'success' | 'error' | ''>('');
let copyResetTimer: number | undefined;

watch(
  () => props.app.id,
  () => {
    activeGuideKey.value = props.app.platforms[0]?.key ?? 'tv';
  },
);

onBeforeUnmount(() => {
  if (copyResetTimer !== undefined) {
    window.clearTimeout(copyResetTimer);
    copyResetTimer = undefined;
  }
});

const activePlatform = computed(
  () => props.app.platforms.find((p) => p.key === activeGuideKey.value) ?? props.app.platforms[0],
);

function manifestFor(plat: PlatformArtifactConfig): LiveManifestSummary | undefined {
  return props.manifests[`${props.app.id}:${plat.key}`];
}

function mirrorUrlFor(plat: PlatformArtifactConfig): string | undefined {
  return resolvePlatformMirrorUrl(plat, manifestFor(plat));
}

function isValidDownloadUrl(url?: string): url is string {
  return Boolean(url && url !== '#');
}

function handlePrimaryDownload(plat: PlatformArtifactConfig) {
  if (!isValidDownloadUrl(plat.downloadUrl)) return;
  emit('download', plat);
}

function handleMirrorDownload(plat: PlatformArtifactConfig) {
  const mirrorUrl = mirrorUrlFor(plat);
  if (!isValidDownloadUrl(mirrorUrl)) return;
  emit('download', {
    ...plat,
    downloadUrl: mirrorUrl,
  });
}

async function copyTextWithFallback(text: string): Promise<boolean> {
  if (
    typeof navigator !== 'undefined' &&
    navigator.clipboard &&
    typeof navigator.clipboard.writeText === 'function'
  ) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // 非 HTTPS 安全上下文或权限受限时降级至 execCommand 方案
    }
  }
  if (typeof document === 'undefined' || !document.body) return false;
  const textarea = document.createElement('textarea');
  textarea.value = text;
  textarea.setAttribute('readonly', '');
  textarea.style.position = 'fixed';
  textarea.style.top = '-9999px';
  textarea.style.left = '-9999px';
  textarea.style.opacity = '0';
  document.body.appendChild(textarea);
  const selection = document.getSelection();
  const prevRange = selection && selection.rangeCount > 0 ? selection.getRangeAt(0) : null;
  try {
    textarea.focus();
    textarea.select();
    textarea.setSelectionRange(0, text.length);
    return document.execCommand('copy');
  } catch {
    return false;
  } finally {
    document.body.removeChild(textarea);
    if (selection && prevRange) {
      selection.removeAllRanges();
      selection.addRange(prevRange);
    }
  }
}

async function copySha(key: PlatformKey, sha?: string) {
  if (!sha) return;
  const ok = await copyTextWithFallback(sha);
  copiedShaKey.value = key;
  copyFeedbackStatus.value = ok ? 'success' : 'error';
  if (copyResetTimer !== undefined) {
    window.clearTimeout(copyResetTimer);
  }
  copyResetTimer = window.setTimeout(() => {
    if (copiedShaKey.value === key) {
      copiedShaKey.value = '';
      copyFeedbackStatus.value = '';
    }
    copyResetTimer = undefined;
  }, 2400);
}
</script>

<template>
  <div class="detail-wrap">
    <div class="breadcrumb">
      <button type="button" class="btn" @click="emit('back')">‹ 返回列表</button>
      <button type="button" class="btn btn-reward" @click="emit('openReward')">☕ 友情打赏</button>
    </div>

    <section class="app-banner">
      <img :src="app.icon" :alt="app.name" class="detail-icon" />
      <div class="banner-info">
        <div class="banner-title-row">
          <h1>{{ app.name }}</h1>
          <span class="badge badge-green">永久免费 · 仅存最新版</span>
        </div>
        <p class="banner-sub">{{ app.subtitle }}</p>
        <p class="banner-desc">{{ app.description }}</p>
      </div>
    </section>

    <section class="section">
      <div class="section-head">
        <h2>下载最新版安装包</h2>
        <span class="section-note">直接点击即可免费下载；应用自带联网检测更新（无新版不弹窗）。</span>
      </div>

      <div class="dl-grid">
        <div v-for="plat in app.platforms" :key="plat.key" class="dl-card">
          <div class="dl-card-head">
            <div>
              <h3>{{ plat.label }}</h3>
              <p class="device-tip">{{ plat.deviceSupport }}</p>
            </div>
            <span class="ver-chip">v{{ manifestFor(plat)?.versionName ?? plat.fallbackVersion }}</span>
          </div>

          <div class="meta-row">
            <span>大小：<strong>{{ formatBytes(manifestFor(plat)?.sizeBytes, plat.fallbackSizeText) }}</strong></span>
            <button
              v-if="manifestFor(plat)?.sha256"
              type="button"
              class="copy-btn"
              :class="{
                'copy-btn-ok': copiedShaKey === plat.key && copyFeedbackStatus === 'success',
                'copy-btn-err': copiedShaKey === plat.key && copyFeedbackStatus === 'error',
              }"
              aria-live="polite"
              @click="copySha(plat.key, manifestFor(plat)?.sha256)"
            >
              {{
                copiedShaKey === plat.key
                  ? copyFeedbackStatus === 'success'
                    ? '✓ 已复制 SHA-256'
                    : '复制失败，请手动选中下方校验码'
                  : '复制校验码'
              }}
            </button>
          </div>

          <div
            v-if="manifestFor(plat)?.sha256"
            class="sha-preview"
            title="点击可选中完整 SHA-256 校验码"
          >
            <span class="sha-label">SHA-256</span>
            <code class="sha-code">{{ manifestFor(plat)?.sha256 }}</code>
          </div>

          <p v-if="manifestFor(plat)?.notes" class="notes-text">{{ manifestFor(plat)?.notes }}</p>

          <div class="dl-actions">
            <a
              v-if="isValidDownloadUrl(plat.downloadUrl)"
              class="btn btn-primary dl-btn"
              :href="plat.downloadUrl"
              download
              @click="handlePrimaryDownload(plat)"
            >
              {{ mirrorUrlFor(plat) ? '免费下载最新版（国内直连）' : '免费下载最新版' }}
            </a>
            <button
              v-else
              type="button"
              class="btn btn-primary dl-btn dl-btn-disabled"
              disabled
              aria-disabled="true"
            >
              直连下载暂不可用
            </button>
            <a
              v-if="mirrorUrlFor(plat)"
              class="btn btn-mirror dl-btn"
              :href="mirrorUrlFor(plat)"
              target="_blank"
              rel="noopener noreferrer"
              @click="handleMirrorDownload(plat)"
            >
              ⚡ {{ plat.mirrorLabel ?? 'GitHub 极速下载（有外网推荐）' }}
            </a>
            <p v-if="mirrorUrlFor(plat)" class="mirror-hint">
              国内用户推荐上方直连（免翻墙保底）；若有外网环境强烈建议点 GitHub 极速下载（约 10~20 秒下完）。客户端内更新会自动优选 GitHub 并在 8 秒内无缝回退。
            </p>
          </div>
        </div>
      </div>
    </section>

    <section v-if="activePlatform" class="section guide-panel">
      <div class="guide-tabs">
        <button
          v-for="plat in app.platforms"
          :key="plat.key"
          type="button"
          class="guide-tab"
          :class="{ active: activeGuideKey === plat.key }"
          @click="activeGuideKey = plat.key"
        >
          {{ plat.label }}
        </button>
      </div>

      <div class="guide-cols">
        <div class="guide-block">
          <h3>安装方式（{{ activePlatform.label }}）</h3>
          <ol class="guide-list">
            <li v-for="(step, idx) in activePlatform.installSteps" :key="idx">{{ step }}</li>
          </ol>
        </div>
        <div class="guide-block">
          <h3>功能介绍（{{ activePlatform.label }}）</h3>
          <ul class="guide-list">
            <li v-for="(feat, idx) in activePlatform.features" :key="idx">{{ feat }}</li>
          </ul>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.detail-wrap {
  padding: 16px 0 8px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.breadcrumb {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.app-banner {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 18px;
  display: flex;
  gap: 16px;
  align-items: flex-start;
}
.detail-icon {
  width: 68px;
  height: 68px;
  border-radius: 16px;
  object-fit: cover;
  flex-shrink: 0;
  box-shadow: 0 8px 20px rgba(0, 0, 0, 0.35);
}
.banner-info {
  flex: 1;
  min-width: 0;
}
.banner-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.banner-title-row h1 {
  font-size: clamp(19px, 3vw, 23px);
  font-weight: 800;
  overflow-wrap: anywhere;
}
.banner-sub {
  margin-top: 4px;
  font-size: 13px;
  color: #cbd5e1;
}
.banner-desc {
  margin-top: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}
.section-head {
  margin-bottom: 12px;
}
.section-head h2 {
  font-size: 17px;
  font-weight: 700;
}
.section-note {
  display: block;
  margin-top: 3px;
  font-size: 12.5px;
  color: var(--text-muted);
}
.dl-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr));
  gap: 12px;
}
.dl-card {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 15px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.dl-card-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
}
.dl-card-head > div {
  flex: 1;
  min-width: 0;
}
.dl-card-head h3 {
  font-size: 16px;
  font-weight: 700;
}
.device-tip {
  margin-top: 3px;
  font-size: 12px;
  color: var(--text-secondary);
  overflow-wrap: anywhere;
}
.ver-chip {
  flex-shrink: 0;
  white-space: nowrap;
  padding: 3px 9px;
  border-radius: 999px;
  background: var(--success-soft);
  color: #6ee7b7;
  border: 1px solid rgba(52, 211, 153, 0.35);
  font-size: 12px;
  font-weight: 700;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.meta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-secondary);
}
.copy-btn {
  border: 1px solid var(--border);
  background: rgba(255, 255, 255, 0.05);
  color: #cbd5e1;
  font-size: 11.5px;
  border-radius: 6px;
  padding: 3px 8px;
  transition: all 0.16s ease;
}
.copy-btn-ok {
  border-color: rgba(52, 211, 153, 0.45);
  background: var(--success-soft);
  color: #6ee7b7;
}
.copy-btn-err {
  border-color: var(--border-accent);
  background: var(--accent-soft);
  color: #ff9e9f;
}
.sha-preview {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 8px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.03);
  border: 1px solid var(--border);
  font-size: 11px;
}
.sha-label {
  flex-shrink: 0;
  color: var(--text-muted);
  font-weight: 600;
}
.sha-code {
  flex: 1;
  min-width: 0;
  overflow-x: auto;
  white-space: nowrap;
  scrollbar-width: none;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  color: var(--text-secondary);
  user-select: all;
  -webkit-user-select: all;
}
.sha-code::-webkit-scrollbar {
  display: none;
}
.notes-text {
  font-size: 12px;
  color: var(--text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.dl-actions {
  margin-top: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.dl-btn {
  width: 100%;
  font-size: 14px;
}
.dl-btn-disabled {
  opacity: 0.5;
  cursor: not-allowed;
  pointer-events: none;
  box-shadow: none;
}
.btn-mirror {
  background: rgba(52, 211, 153, 0.14);
  border: 1px solid rgba(52, 211, 153, 0.38);
  color: #6ee7b7;
  font-weight: 600;
}
.btn-mirror:hover {
  background: rgba(52, 211, 153, 0.24);
}
.mirror-hint {
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--text-muted);
}
.guide-panel {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 16px;
}
.guide-tabs {
  display: flex;
  gap: 8px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--border);
  overflow-x: auto;
  scrollbar-width: none;
}
.guide-tabs::-webkit-scrollbar {
  display: none;
}
.guide-tab {
  flex-shrink: 0;
  padding: 7px 14px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-elev);
  color: var(--text-secondary);
  font-size: 13px;
}
.guide-tab.active {
  background: var(--accent-soft);
  border-color: var(--border-accent);
  color: #ff9e9f;
  font-weight: 600;
}
.guide-cols {
  margin-top: 14px;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr));
  gap: 16px;
}
.guide-block h3 {
  font-size: 15px;
  font-weight: 700;
  margin-bottom: 8px;
}
.guide-list {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}
.guide-list li {
  background: rgba(255, 255, 255, 0.025);
  border: 1px solid var(--border);
  border-radius: 9px;
  padding: 9px 11px;
}

@media (max-width: 640px) {
  .app-banner {
    padding: 14px;
    gap: 12px;
  }
  .detail-icon {
    width: 52px;
    height: 52px;
    border-radius: 12px;
  }
  .dl-grid,
  .guide-cols {
    grid-template-columns: 1fr;
  }
  .guide-panel {
    padding: 14px;
  }
}
</style>
