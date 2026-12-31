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
      <button type="button" class="btn back-btn" @click="emit('back')">
        <svg class="icon-svg" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="m15 6-6 6 6 6" />
        </svg>
        <span>返回应用列表</span>
      </button>
      <span class="breadcrumb-meta tabular-nums">已同步 {{ app.platforms.length }} 端官方签名版本</span>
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
        <div
          v-for="plat in app.platforms"
          :key="plat.key"
          class="dl-card"
          :class="{ 'dl-card-featured': plat.key === 'desktop' }"
        >
          <div class="dl-card-head">
            <div>
              <h3>{{ plat.label }}</h3>
              <p class="device-tip">{{ plat.deviceSupport }}</p>
            </div>
            <span class="ver-chip tabular-nums">v{{ manifestFor(plat)?.versionName ?? plat.fallbackVersion }}</span>
          </div>

          <div class="meta-row tabular-nums">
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
                    : '复制失败，请手动选中校验码'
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
              class="btn dl-btn"
              :class="plat.key === 'desktop' ? 'btn-primary' : 'btn-accent-soft'"
              :href="plat.downloadUrl"
              download
              @click="handlePrimaryDownload(plat)"
            >
              <svg class="icon-svg" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M12 4v11m0 0-4-4m4 4 4-4" />
                <path d="M4 19h16" />
              </svg>
              <span>{{ mirrorUrlFor(plat) ? '免费下载最新版（国内直连）' : '免费下载最新版' }}</span>
            </a>
            <button
              v-else
              type="button"
              class="btn dl-btn dl-btn-disabled"
              :class="plat.key === 'desktop' ? 'btn-primary' : 'btn-accent-soft'"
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
              <svg class="icon-svg" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <polygon points="13,2 4,14 11,14 10,22 20,10 13,10" />
              </svg>
              <span>{{ plat.mirrorLabel ?? 'GitHub 极速下载（有外网推荐）' }}</span>
            </a>
            <p class="mirror-hint">
              {{
                mirrorUrlFor(plat)
                  ? '国内用户推荐上方直连（免翻墙保底）；有外网环境推荐 GitHub 极速下载。'
                  : '官方 HTTPS 直连下载，应用内置 RSA-2048 签名联网检测更新。'
              }}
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
  padding: 20px 0 8px;
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.breadcrumb {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.breadcrumb-meta {
  font-size: 12px;
  color: var(--text-muted);
}
.app-banner {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 20px;
  display: flex;
  gap: 16px;
  align-items: flex-start;
}
.detail-icon {
  width: 64px;
  height: 64px;
  border-radius: var(--radius-lg);
  object-fit: cover;
  flex-shrink: 0;
  box-shadow: 0 6px 18px rgba(0, 0, 0, 0.32);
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
  font-size: clamp(20px, 3vw, 24px);
  font-weight: 800;
  overflow-wrap: anywhere;
}
.banner-sub {
  margin-top: 4px;
  font-size: 14px;
  color: var(--text);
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
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-muted);
}
.dl-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr));
  gap: 16px;
}
.dl-card {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.dl-card-featured {
  border-color: var(--border-accent);
}
.dl-card-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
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
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-secondary);
  overflow-wrap: anywhere;
}
.ver-chip {
  flex-shrink: 0;
  white-space: nowrap;
  padding: 2px 10px;
  border-radius: 999px;
  background: var(--success-soft);
  color: var(--success-ink);
  border: 1px solid var(--success-border);
  font-size: 12px;
  font-weight: 700;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.meta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}
.copy-btn {
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text);
  font-size: 12px;
  border-radius: var(--radius-sm);
  padding: 4px 8px;
  transition: background 0.15s ease, border-color 0.15s ease, color 0.15s ease;
}
.copy-btn-ok {
  border-color: var(--success-border);
  background: var(--success-soft);
  color: var(--success-ink);
}
.copy-btn-err {
  border-color: var(--border-accent);
  background: var(--accent-soft);
  color: var(--accent-ink);
}
.sha-preview {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 8px;
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  border: 1px solid var(--border);
  font-size: 12px;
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
  background: var(--success-soft);
  border: 1px solid var(--success-border);
  color: var(--success-ink);
  font-weight: 600;
}
.btn-mirror:hover {
  background: rgba(52, 211, 153, 0.24);
  border-color: var(--success);
}
.mirror-hint {
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-muted);
}
.guide-panel {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 16px 20px;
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
  padding: 8px 16px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 13px;
}
.guide-tab.active {
  background: var(--accent-soft);
  border-color: var(--border-accent);
  color: var(--accent-ink);
  font-weight: 600;
}
.guide-cols {
  margin-top: 16px;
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
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  padding: 10px 12px;
}

@media (max-width: 640px) {
  .app-banner {
    flex-direction: column;
    padding: 16px;
    gap: 12px;
  }
  .detail-icon {
    width: 56px;
    height: 56px;
    border-radius: var(--radius-lg);
  }
  .dl-grid,
  .guide-cols {
    grid-template-columns: 1fr;
  }
  .guide-panel {
    padding: 16px;
  }
}
</style>
