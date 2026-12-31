<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { LiveManifestSummary, PortalAppItem } from '../types/portal';

const props = defineProps<{
  app: PortalAppItem;
  manifests: Record<string, LiveManifestSummary>;
}>();

const emit = defineEmits<{
  (e: 'open', appId: string): void;
}>();

const iconLoadFailed = ref(false);

watch(
  () => props.app.icon,
  () => {
    iconLoadFailed.value = false;
  },
);

const appHref = computed(() => `#/app/${encodeURIComponent(props.app.id)}`);

const iconFallbackChar = computed(() => {
  const trimmed = props.app.name.trim();
  return Array.from(trimmed)[0] ?? 'A';
});

function handleCardClick(event: MouseEvent) {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) {
    return;
  }
  event.preventDefault();
  emit('open', props.app.id);
}
</script>

<template>
  <a
    :href="appHref"
    class="app-card"
    @click="handleCardClick"
    @keydown.space.prevent="emit('open', app.id)"
  >
    <div class="card-top">
      <img
        v-if="!iconLoadFailed && Boolean(app.icon)"
        :src="app.icon"
        :alt="`${app.name} 图标`"
        class="app-icon"
        loading="lazy"
        decoding="async"
        @error="iconLoadFailed = true"
      />
      <div v-else class="app-icon app-icon-fallback" aria-hidden="true">
        {{ iconFallbackChar }}
      </div>
      <div class="card-head">
        <div class="title-row">
          <h3>{{ app.name }}</h3>
          <span class="badge badge-accent">{{ app.category }}</span>
        </div>
        <p class="subtitle">{{ app.subtitle }}</p>
      </div>
    </div>

    <div class="plat-row">
      <div v-for="p in app.platforms" :key="p.key" class="plat-pill">
        <span class="plat-name">{{ p.label }}</span>
        <span class="plat-ver">v{{ manifests[`${app.id}:${p.key}`]?.versionName ?? p.fallbackVersion }}</span>
      </div>
    </div>

    <div class="card-foot">
      <span class="free-tag">最新版免费下载 · 含安装指引</span>
      <span class="enter-link" aria-hidden="true">进入 ›</span>
    </div>
  </a>
</template>

<style scoped>
.app-card {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  padding: 16px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 12px;
  transition: transform 0.15s ease, border-color 0.15s ease, background 0.15s ease, box-shadow 0.15s ease;
}
.app-card:hover {
  transform: translateY(-2px);
  background: var(--bg-card-hover);
  border-color: var(--border-accent);
}
.app-card:focus-visible {
  outline: 2px solid var(--focus-ring);
  outline-offset: 2px;
  transform: translateY(-2px);
  background: var(--bg-card-hover);
  border-color: var(--border-accent);
}
.card-top {
  display: flex;
  gap: 12px;
  align-items: center;
}
.app-icon {
  width: 52px;
  height: 52px;
  border-radius: var(--radius-lg);
  object-fit: cover;
  flex-shrink: 0;
  box-shadow: 0 4px 14px rgba(0, 0, 0, 0.32);
}
.app-icon-fallback {
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--accent-soft);
  border: 1px solid var(--border-accent);
  color: var(--accent-ink);
  font-size: 20px;
  font-weight: 800;
}
.card-head {
  min-width: 0;
  flex: 1;
}
.title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.title-row h3 {
  font-size: 16px;
  font-weight: 700;
}
.subtitle {
  margin-top: 4px;
  font-size: 13px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.plat-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.plat-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 8px;
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  border: 1px solid var(--border);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.plat-name {
  color: var(--text);
}
.plat-ver {
  color: var(--success-ink);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.card-foot {
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px solid var(--border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
}
.free-tag {
  color: var(--success-ink);
}
.enter-link {
  color: var(--accent-ink);
  font-weight: 600;
}

@media (max-width: 640px) {
  .app-card {
    padding: 14px;
  }
  .subtitle {
    white-space: normal;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    -webkit-box-orient: vertical;
  }
}
</style>
