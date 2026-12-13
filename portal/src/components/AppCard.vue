<script setup lang="ts">
import type { LiveManifestSummary, PortalAppItem } from '../types/portal';

defineProps<{
  app: PortalAppItem;
  manifests: Record<string, LiveManifestSummary>;
}>();

const emit = defineEmits<{
  (e: 'open', appId: string): void;
}>();
</script>

<template>
  <article class="app-card" tabindex="0" @click="emit('open', app.id)" @keydown.enter="emit('open', app.id)">
    <div class="card-top">
      <img :src="app.icon" :alt="app.name" class="app-icon" />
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
      <span class="enter-link">进入 ›</span>
    </div>
  </article>
</template>

<style scoped>
.app-card {
  background: var(--bg-card);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 16px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 12px;
  transition: transform 0.16s ease, border-color 0.16s ease, background 0.16s ease;
}
.app-card:hover,
.app-card:focus-visible {
  outline: none;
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
  border-radius: 12px;
  object-fit: cover;
  flex-shrink: 0;
  box-shadow: 0 4px 14px rgba(0, 0, 0, 0.32);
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
  font-size: 16.5px;
  font-weight: 700;
}
.subtitle {
  margin-top: 3px;
  font-size: 12.5px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.plat-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.plat-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 8px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.04);
  border: 1px solid var(--border);
  font-size: 12px;
}
.plat-name {
  color: var(--text);
}
.plat-ver {
  color: #6ee7b7;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.card-foot {
  margin-top: auto;
  padding-top: 9px;
  border-top: 1px solid var(--border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12.5px;
}
.free-tag {
  color: #6ee7b7;
}
.enter-link {
  color: #ff9e9f;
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
