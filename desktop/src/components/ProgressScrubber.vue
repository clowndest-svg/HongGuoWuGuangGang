<template>
  <!-- 悬停雪碧图预览气泡 -->
  <div
    v-if="hoverPreview.visible && thumbs"
    class="thumb-preview"
    :style="{ left: `${hoverPreview.xPx}px` }"
  >
    <div class="thumb-crop" :style="thumbCropStyle" />
    <div class="thumb-time">{{ formatSec(hoverPreview.sec) }}</div>
  </div>

  <!-- 播放时间轴进度条 -->
  <div
    ref="progressRef"
    class="progress-track"
    @mousemove="onProgressHover"
    @mouseleave="hoverPreview.visible = false"
    @click="onProgressSeek"
  >
    <div class="progress-fill" :style="{ width: `${progressPercent}%` }" />
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import type { VideoThumbsInfo } from '../api/bridge';
import { sanitizeSpriteUrl } from '../utils/appState';

const props = defineProps<{
  currentTime: number;
  duration: number;
  thumbs: VideoThumbsInfo | null;
  locked?: boolean;
}>();

const emit = defineEmits<{
  (e: 'seek', targetSec: number): void;
}>();

const progressRef = ref<HTMLDivElement | null>(null);
const hoverPreview = reactive({ visible: false, sec: 0, xPx: 0 });

const progressPercent = computed(() =>
  props.duration > 0 ? Math.min(100, (props.currentTime / props.duration) * 100) : 0,
);

const thumbCropStyle = computed(() => {
  const t = props.thumbs;
  if (!t || !t.urls.length || t.interval <= 0 || t.count <= 0) return {};
  const idx = Math.max(0, Math.min(t.count - 1, Math.floor(hoverPreview.sec / t.interval)));
  const perSheet = t.cols * t.rows;
  const sheetIdx = Math.max(0, Math.min(t.urls.length - 1, Math.floor(idx / perSheet)));
  const safeUrl = sanitizeSpriteUrl(t.urls[sheetIdx] ?? '');
  if (!safeUrl) return {};
  const inSheet = idx % perSheet;
  const col = inSheet % t.cols;
  const row = Math.floor(inSheet / t.cols);
  const scale = 180 / Math.max(1, t.cellWidth);
  const renderW = Math.round(t.cellWidth * scale);
  const renderH = Math.round(t.cellHeight * scale);
  return {
    width: `${renderW}px`,
    height: `${renderH}px`,
    backgroundImage: `url("${safeUrl}")`,
    backgroundRepeat: 'no-repeat',
    backgroundSize: `${renderW * t.cols}px ${renderH * t.rows}px`,
    backgroundPosition: `${-col * renderW}px ${-row * renderH}px`,
  };
});

function formatSec(sec: number): string {
  const s = Math.max(0, Math.floor(sec));
  const m = Math.floor(s / 60);
  const r = s % 60;
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
}

function onProgressHover(ev: MouseEvent) {
  const el = progressRef.value;
  if (!el || props.duration <= 0) return;
  const rect = el.getBoundingClientRect();
  const ratio = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
  hoverPreview.sec = ratio * props.duration;
  hoverPreview.xPx = Math.max(10, Math.min(rect.width - 190, ev.clientX - rect.left - 90));
  hoverPreview.visible = true;
}

function onProgressSeek(ev: MouseEvent) {
  const el = progressRef.value;
  if (!el || props.duration <= 0) return;
  const rect = el.getBoundingClientRect();
  const ratio = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
  emit('seek', ratio * props.duration);
}

function hidePreview() {
  hoverPreview.visible = false;
}

watch(() => props.locked, (isLocked) => {
  if (isLocked) hoverPreview.visible = false;
});

defineExpose({ hidePreview });
</script>

<style scoped>
.thumb-preview {
  position: absolute;
  bottom: 72px;
  background: #141720;
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 4px;
  pointer-events: none;
  text-align: center;
}
.thumb-crop {
  border-radius: 4px;
}
.thumb-time {
  font-size: 11px;
  color: #c4ccd9;
  margin-top: 2px;
}
.progress-track {
  height: 5px;
  background: rgba(255, 255, 255, 0.22);
  border-radius: 999px;
  cursor: pointer;
  margin-bottom: 10px;
  transition: height 0.14s ease;
}
.progress-track:hover {
  height: 8px;
}
.progress-fill {
  height: 100%;
  background: linear-gradient(90deg, var(--accent) 0%, var(--bili-blue) 100%);
  border-radius: 999px;
}
</style>
