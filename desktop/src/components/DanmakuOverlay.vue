<template>
  <!-- 定时弹幕叠加层（全屏自适应字号、高清描边、防碰撞分轨） -->
  <div
    v-if="enabled"
    ref="layerRef"
    class="danmaku-layer"
    :class="'danmaku-style-' + prefs.style"
  >
    <div
      v-for="item in activeDanmaku"
      :key="item.uid"
      class="danmaku-item"
      :style="{
        top: `${item.topPx}px`,
        fontSize: `${item.fontSizePx}px`,
        opacity: prefs.opacity,
        animationPlayState: isPlaying && !isBuffering ? 'running' : 'paused',
        animationDuration: `${item.durationSec}s`,
      }"
      @animationend="removeComment(item.uid)"
    >
      {{ item.text }}
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { danmakuIndex } from '../api/bridge';
import type { DanmakuItem } from '../api/bridge';
import { renderBracketEmojis } from '../utils/emoji';
import {
  DanmakuLaneScheduler,
  resolveDanmakuMetrics,
  type DanmakuPrefs,
  type ScheduledComment,
} from '../composables/danmakuScheduler';

const props = defineProps<{
  enabled: boolean;
  danmaku: DanmakuItem[];
  prefs: DanmakuPrefs;
  isPlaying: boolean;
  isBuffering: boolean;
  isFullscreen?: boolean;
  currentTimeMs: number;
}>();

const layerRef = ref<HTMLDivElement | null>(null);
const viewportSize = reactive({ w: 960, h: 540 });
const activeDanmaku = ref<ScheduledComment[]>([]);
const scheduler = new DanmakuLaneScheduler();
let cursor = 0;
let measureCtx: CanvasRenderingContext2D | null = null;
let layerObserver: ResizeObserver | null = null;
let viewportSyncTimer = 0;

const metrics = computed(() =>
  resolveDanmakuMetrics(viewportSize.w, viewportSize.h, Boolean(props.isFullscreen), props.prefs),
);

function measureDanmakuWidth(text: string, fontSizePx: number): number {
  if (!measureCtx && typeof document !== 'undefined') {
    measureCtx = document.createElement('canvas').getContext('2d');
  }
  if (!measureCtx) return text.length * fontSizePx;
  measureCtx.font = `700 ${fontSizePx}px "Microsoft YaHei UI", "PingFang SC", system-ui, sans-serif`;
  return measureCtx.measureText(text).width + (props.prefs.style === 'pill' ? 22 : 6);
}

function syncLayerViewport() {
  const el = layerRef.value;
  if (!el) return;
  const rect = el.getBoundingClientRect();
  if (rect.width > 0 && rect.height > 0) {
    viewportSize.w = rect.width;
    viewportSize.h = rect.height;
  }
}

function bindObserver(el: HTMLDivElement | null) {
  layerObserver?.disconnect();
  layerObserver = null;
  if (!el) return;
  syncLayerViewport();
  if (typeof ResizeObserver !== 'undefined') {
    layerObserver = new ResizeObserver(syncLayerViewport);
    layerObserver.observe(el);
  }
}

/** 清空在屏弹幕并按目标播放时间重新定位游标 */
function reset(targetMs = props.currentTimeMs) {
  activeDanmaku.value = [];
  scheduler.reset();
  cursor = danmakuIndex(props.danmaku, targetMs - 300);
}

/** 按当前媒体时间推进并调度待上屏弹幕 */
function feedAt(mediaMs: number, playbackRate = 1) {
  if (!props.enabled) return;
  const curMetrics = metrics.value;
  while (cursor < props.danmaku.length && props.danmaku[cursor].timeMS <= mediaMs + 200) {
    const d = props.danmaku[cursor++];
    if (d.timeMS >= mediaMs - 600 && activeDanmaku.value.length < 28) {
      const rendered = { ...d, text: renderBracketEmojis(d.text) };
      const scheduled = scheduler.schedule(
        rendered,
        mediaMs,
        viewportSize.w,
        curMetrics,
        measureDanmakuWidth,
        playbackRate,
      );
      if (scheduled) activeDanmaku.value.push(scheduled);
    }
  }
}

function removeComment(id: string) {
  const index = activeDanmaku.value.findIndex(row => row.uid === id);
  if (index >= 0) activeDanmaku.value.splice(index, 1);
}

watch(layerRef, (el) => {
  bindObserver(el);
});

watch(() => [props.enabled, props.danmaku], () => {
  reset();
});

watch(
  () => props.prefs,
  () => {
    reset();
  },
  { deep: true },
);

watch(() => props.isFullscreen, () => {
  clearTimeout(viewportSyncTimer);
  viewportSyncTimer = window.setTimeout(syncLayerViewport, 60);
});

onMounted(() => {
  bindObserver(layerRef.value);
  reset();
});

onBeforeUnmount(() => {
  layerObserver?.disconnect();
  layerObserver = null;
  clearTimeout(viewportSyncTimer);
});

defineExpose({ feedAt, reset });
</script>

<style scoped>
.danmaku-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
  overflow: hidden;
  z-index: 4;
  container-type: inline-size;
}
@keyframes fly {
  from { transform: translate3d(0, 0, 0); }
  to { transform: translate3d(calc(-100cqw - 100%), 0, 0); }
}
.danmaku-item {
  left: 100%;
  animation: fly 9s linear forwards;
  position: absolute;
  color: #fff;
  font-size: 18px;
  font-weight: 700;
  letter-spacing: 0.02em;
  line-height: 1.3;
  white-space: nowrap;
  will-change: transform;
  user-select: none;
}
.danmaku-style-outline .danmaku-item {
  -webkit-text-stroke: 1.25px rgba(0, 0, 0, 0.92);
  paint-order: stroke fill;
  text-shadow:
    0 1px 2px rgba(0, 0, 0, 0.98),
    0 2px 6px rgba(0, 0, 0, 0.92),
    -1px 0 2px rgba(0, 0, 0, 0.88),
    1px 0 2px rgba(0, 0, 0, 0.88);
}
.danmaku-style-pill .danmaku-item {
  background: rgba(8, 10, 16, 0.62);
  border: 1px solid rgba(255, 255, 255, 0.14);
  padding: 2px 11px;
  border-radius: 999px;
  text-shadow: 0 1px 3px rgba(0, 0, 0, 0.9);
}
</style>
