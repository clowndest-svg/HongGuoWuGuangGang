<template>
  <!-- 全屏/窗口内置 50 集分段选集抽屉 -->
  <div v-if="episodeDrawerOpen" class="episode-drawer card" @click.stop>
    <div class="ep-drawer-head">
      <span>选集（共 {{ totalEpisodes }} 集）</span>
      <button type="button" class="win-btn" @click="emit('closeEpisodeDrawer')">✕</button>
    </div>
    <div v-if="drawerRanges.length > 1" class="ep-drawer-ranges">
      <button
        v-for="(r, rIdx) in drawerRanges"
        :key="r.start"
        class="chip"
        :class="{ active: rIdx === drawerPage }"
        @click="drawerPage = rIdx"
      >
        {{ r.label }}
      </button>
    </div>
    <div class="ep-drawer-grid">
      <button
        v-for="idx in visibleDrawerIndices"
        :key="idx"
        class="ep-drawer-btn"
        :class="{ current: idx === episodeIndex }"
        @click="emit('selectEpisode', idx)"
      >
        {{ idx + 1 }}
      </button>
    </div>
  </div>

  <!-- 清晰度切换浮层（窗口与全屏均可直接切换，无需翻找侧栏或设置） -->
  <div v-if="qualityMenuOpen" class="quality-drawer card" @click.stop>
    <div class="ep-drawer-head">
      <span>切换清晰度（共 {{ tiers.length }} 档）</span>
      <button type="button" class="win-btn" @click="emit('closeQualityMenu')">✕</button>
    </div>
    <div v-if="!tiers.length" class="quality-empty">当前片源暂无其他清晰度可选</div>
    <div v-else class="quality-list">
      <button
        v-for="tier in tiers"
        :key="tier.url"
        type="button"
        class="btn quality-opt-btn"
        :class="{ 'btn-primary': tier.url === activeTierUrl }"
        :disabled="opening"
        @click="emit('selectTier', tier)"
      >
        <span>{{ tier.label }}{{ tier.requiresTranscode ? ' · 兼容转码' : '' }}</span>
        <span v-if="tier.url === activeTierUrl" class="quality-cur-tag">当前 ✓</span>
      </button>
    </div>
  </div>

  <!-- 弹幕显示设置浮层（窗口与全屏均可直接调整） -->
  <div v-if="danmakuMenuOpen" class="danmaku-drawer card" @click.stop>
    <div class="ep-drawer-head">
      <span>弹幕显示设置</span>
      <button type="button" class="win-btn" @click="emit('closeDanmakuMenu')">✕</button>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">弹幕开关</span>
      <div class="dm-setting-opts">
        <button class="chip" :class="{ active: danmakuEnabled }" @click="emit('update:danmakuEnabled', true)">开启</button>
        <button class="chip" :class="{ active: !danmakuEnabled }" @click="emit('update:danmakuEnabled', false)">关闭</button>
      </div>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">字号大小</span>
      <div class="dm-setting-opts">
        <button
          v-for="opt in dmSizeOpts"
          :key="opt.id"
          class="chip"
          :class="{ active: danmakuPrefs.size === opt.id }"
          @click="patchDanmakuPrefs({ size: opt.id })"
        >{{ opt.label }}</button>
      </div>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">滚动速度</span>
      <div class="dm-setting-opts">
        <button
          v-for="opt in dmSpeedOpts"
          :key="opt.id"
          class="chip"
          :class="{ active: danmakuPrefs.speed === opt.id }"
          @click="patchDanmakuPrefs({ speed: opt.id })"
        >{{ opt.label }}</button>
      </div>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">显示区域</span>
      <div class="dm-setting-opts">
        <button
          v-for="opt in dmAreaOpts"
          :key="opt.id"
          class="chip"
          :class="{ active: danmakuPrefs.area === opt.id }"
          @click="patchDanmakuPrefs({ area: opt.id })"
        >{{ opt.label }}</button>
      </div>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">不透明度</span>
      <div class="dm-setting-opts">
        <button
          v-for="op in [0.55, 0.75, 0.92, 1]"
          :key="op"
          class="chip"
          :class="{ active: Math.abs(danmakuPrefs.opacity - op) < 0.02 }"
          @click="patchDanmakuPrefs({ opacity: op })"
        >{{ Math.round(op * 100) }}%</button>
      </div>
    </div>
    <div class="dm-setting-row">
      <span class="dm-setting-label">清晰样式</span>
      <div class="dm-setting-opts">
        <button
          class="chip"
          :class="{ active: danmakuPrefs.style === 'outline' }"
          @click="patchDanmakuPrefs({ style: 'outline' })"
        >粗黑描边</button>
        <button
          class="chip"
          :class="{ active: danmakuPrefs.style === 'pill' }"
          @click="patchDanmakuPrefs({ style: 'pill' })"
        >暗底衬框</button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { RenditionTier } from '../api/bridge';
import type {
  DanmakuAreaPreset,
  DanmakuPrefs,
  DanmakuSizePreset,
  DanmakuSpeedPreset,
} from '../composables/danmakuScheduler';

const DRAWER_PAGE_SIZE = 50;

const props = defineProps<{
  episodeDrawerOpen: boolean;
  qualityMenuOpen: boolean;
  danmakuMenuOpen: boolean;
  totalEpisodes: number;
  episodeIndex: number;
  tiers: RenditionTier[];
  activeTierUrl: string;
  opening?: boolean;
  danmakuEnabled: boolean;
  danmakuPrefs: DanmakuPrefs;
}>();

const emit = defineEmits<{
  (e: 'closeEpisodeDrawer'): void;
  (e: 'closeQualityMenu'): void;
  (e: 'closeDanmakuMenu'): void;
  (e: 'selectEpisode', index: number): void;
  (e: 'selectTier', tier: RenditionTier): void;
  (e: 'update:danmakuEnabled', v: boolean): void;
  (e: 'update:danmakuPrefs', v: DanmakuPrefs): void;
}>();

const drawerPage = ref(0);

const drawerRanges = computed(() => {
  const total = props.totalEpisodes;
  const rows: Array<{ start: number; end: number; label: string }> = [];
  for (let start = 0; start < total; start += DRAWER_PAGE_SIZE) {
    const end = Math.min(total, start + DRAWER_PAGE_SIZE);
    rows.push({ start, end, label: `${start + 1}-${end}` });
  }
  return rows;
});

const visibleDrawerIndices = computed(() => {
  const r = drawerRanges.value[drawerPage.value] ?? { start: 0, end: props.totalEpisodes };
  const list: number[] = [];
  for (let i = r.start; i < r.end; i++) list.push(i);
  return list;
});

watch(() => props.episodeDrawerOpen, (open) => {
  if (open) {
    drawerPage.value = Math.max(0, Math.floor(props.episodeIndex / DRAWER_PAGE_SIZE));
  }
});

const dmSizeOpts: Array<{ id: DanmakuSizePreset; label: string }> = [
  { id: 'sm', label: '标准' },
  { id: 'md', label: '清晰' },
  { id: 'lg', label: '大号' },
];
const dmSpeedOpts: Array<{ id: DanmakuSpeedPreset; label: string }> = [
  { id: 'slow', label: '舒缓' },
  { id: 'normal', label: '适中' },
  { id: 'fast', label: '较快' },
];
const dmAreaOpts: Array<{ id: DanmakuAreaPreset; label: string }> = [
  { id: 'quarter', label: '顶部' },
  { id: 'half', label: '半屏' },
  { id: 'full', label: '全屏' },
];

function patchDanmakuPrefs(patch: Partial<DanmakuPrefs>) {
  emit('update:danmakuPrefs', { ...props.danmakuPrefs, ...patch });
}
</script>

<style scoped>
.episode-drawer {
  position: absolute;
  left: 16px;
  bottom: 72px;
  width: min(440px, calc(100% - 32px));
  max-height: 320px;
  z-index: 10;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  background: rgba(20, 23, 32, 0.96);
  backdrop-filter: blur(12px);
  box-shadow: 0 14px 36px rgba(0, 0, 0, 0.65);
}
.danmaku-drawer,
.quality-drawer {
  position: absolute;
  right: 16px;
  bottom: 74px;
  width: min(360px, calc(100% - 32px));
  z-index: 11;
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: rgba(20, 23, 32, 0.96);
  backdrop-filter: blur(12px);
  box-shadow: 0 14px 36px rgba(0, 0, 0, 0.65);
}
.quality-drawer {
  width: min(320px, calc(100% - 32px));
  max-height: min(300px, 60vh);
}
.quality-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  overflow-y: auto;
}
.quality-opt-btn {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  text-align: left;
  font-size: 12px;
}
.quality-cur-tag {
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}
.quality-empty {
  font-size: 12px;
  color: #c4ccd9;
  padding: 6px 0;
}
.dm-setting-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.dm-setting-label {
  font-size: 12px;
  color: #e8ecf5;
  white-space: nowrap;
}
.dm-setting-opts {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 5px;
}
.ep-drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  font-weight: 600;
  color: #e8ecf5;
}
.ep-drawer-ranges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.ep-drawer-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(46px, 1fr));
  gap: 6px;
  overflow-y: auto;
  padding-right: 4px;
}
.ep-drawer-btn {
  border: 1px solid rgba(255, 255, 255, 0.14);
  background: rgba(34, 38, 52, 0.92);
  color: #f4f6fa;
  border-radius: 6px;
  padding: 6px 0;
  cursor: pointer;
  font-size: 12px;
}
.ep-drawer-btn:hover:not(.current) {
  background: rgba(54, 60, 82, 0.96);
  border-color: rgba(251, 114, 153, 0.55);
  color: #ffffff;
}
.ep-drawer-btn.current {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}
/* 保持深色影院浮层内按钮、标签在亮/暗双主题下的高对比度 */
.quality-drawer .btn:not(.btn-primary) {
  background: rgba(24, 27, 38, 0.78);
  border-color: rgba(255, 255, 255, 0.18);
  color: #f4f6fa;
}
.quality-drawer .btn:not(.btn-primary):hover:not(:disabled) {
  background: rgba(42, 47, 64, 0.92);
  border-color: rgba(251, 114, 153, 0.65);
}
.episode-drawer .chip,
.danmaku-drawer .chip {
  background: rgba(36, 40, 56, 0.92);
  border-color: rgba(255, 255, 255, 0.16);
  color: #e6ebf5;
}
.episode-drawer .chip:hover,
.danmaku-drawer .chip:hover {
  background: rgba(52, 58, 78, 0.96);
  border-color: rgba(255, 255, 255, 0.28);
  color: #ffffff;
}
.episode-drawer .chip.active,
.danmaku-drawer .chip.active {
  background: rgba(251, 114, 153, 0.24);
  border-color: var(--accent);
  color: #ffd0de;
}
.episode-drawer .win-btn,
.quality-drawer .win-btn,
.danmaku-drawer .win-btn {
  color: #d6dceb;
}
.episode-drawer .win-btn:hover,
.quality-drawer .win-btn:hover,
.danmaku-drawer .win-btn:hover {
  background: rgba(255, 255, 255, 0.14);
  color: #ffffff;
}
</style>
