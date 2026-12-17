<template>
  <div
    ref="containerRef"
    class="theatre-wrap"
    :class="{ 'controls-hidden': !locked && !controlsVisible, 'is-fullscreen': isFullscreen }"
    tabindex="-1"
    @mousemove="wakeControls(false)"
    @mouseleave="scheduleControlsHide(600)"
    @wheel.prevent="onWheel"
  >
    <video
      :key="transcodeSeekNonce"
      ref="videoRef"
      class="video-layer" :style="{ objectFit: fit }"
      :class="{ hidden: casLevel !== 'off' && casCanvasReady }"
      :src="effectivePlayUrl"
      crossorigin="anonymous"
      autoplay
      playsinline
      @play="onVideoPlay"
      @pause="onPause"
      @waiting="isBuffering = true"
      @canplay="isBuffering = false"
      @playing="onVideoPlaying"
      @error="onVideoError"
      @timeupdate="onTimeUpdate"
      @loadedmetadata="onLoadedMetadata"
      @ended="onVideoEnded"
      @click="surfaceClick"
      @dblclick="surfaceDoubleClick"
    />
    <canvas
      v-show="casLevel !== 'off' && casCanvasReady"
      ref="canvasRef"
      class="video-layer" :style="{ objectFit: fit }"
      @click="surfaceClick"
      @dblclick="surfaceDoubleClick"
    />

    <!-- 加载与异常兜底浮层 -->
    <div v-if="videoErrorText" class="center-status-card">
      <div class="status-title">播放遇到问题</div>
      <div class="status-desc">{{ videoErrorText }}</div>
      <div class="status-actions">
        <button class="btn btn-primary" @click="emit('retryPlayback', false, streamId)">重试播放</button>
        <button v-if="hasAlternativeTier" class="btn" @click="emit('switchCompatible')">切换兼容片源</button>
        <button class="btn" @click="emit('retryPlayback', true, streamId)">强制兼容转码</button>
      </div>
    </div>
    <div v-else-if="isBuffering" class="center-loading-pill">
      {{ transcoded ? '正在极速加载转码画面…' : '正在缓冲高清视频流…' }}
    </div>

    <div v-if="subtitleVisible && subtitleText" class="subtitle">{{ subtitleText }}</div>
    <!-- 定时弹幕叠加层（全屏自适应字号、高清描边、防碰撞分轨） -->
    <div
      v-if="danmakuEnabled"
      ref="danmakuLayerRef"
      class="danmaku-layer"
      :class="'danmaku-style-' + danmakuPrefs.style"
    >
      <div
        v-for="item in activeDanmaku"
        :key="item.uid"
        class="danmaku-item"
        :style="{
          top: `${item.topPx}px`,
          fontSize: `${item.fontSizePx}px`,
          opacity: danmakuPrefs.opacity,
          animationPlayState: isPlaying && !isBuffering ? 'running' : 'paused',
          animationDuration: `${item.durationSec}s`,
        }"
        @animationend="removeComment(item.uid)"
      >
        {{ item.text }}
      </div>
    </div>

    <!-- 顶部浮层信息 & 下一季一键预约提醒 -->
    <div v-if="!locked" class="top-overlay" :class="{ faded: !controlsVisible }">
      <div class="badge-group">
        <span class="title-pill">{{ seriesTitle }} · 第 {{ episodeIndex + 1 }}/{{ totalEpisodes }} 集</span>
        <button
          v-if="activeTierLabel"
          type="button"
          class="quality-pill quality-pill-btn"
          :disabled="opening || !tiers.length"
          title="点击切换清晰度"
          @click.stop="toggleQualityMenu"
        >
          {{ activeTierLabel }} ▾
        </button>
        <span class="quality-pill">{{ transcoded ? '转码' : '直出' }} · {{ syncText }}</span>
        <span v-if="speedOverride > 1.01" class="quality-pill">{{ speedOverride }}×</span>
      </div>
      <div class="top-actions">
        <button
          v-if="nextUpcomingTitle"
          class="btn"
          :class="nextUpcomingReserved ? 'btn-reserved' : 'btn-primary'"
          :disabled="nextUpcomingReserved || nextUpcomingBusy"
          @click="!nextUpcomingReserved && !nextUpcomingBusy && emit('reserveUpcoming')"
        >
          {{ nextUpcomingReserved ? `✓ 已预约下一季：${nextUpcomingTitle}` : nextUpcomingBusy ? '预约中…' : `预约下一季：${nextUpcomingTitle}` }}
        </button>
        <button class="btn" @click="emit('castToTv')">一键投屏电视</button>
      </div>
    </div>

    <!-- 红果同款右侧悬浮锁屏按钮（锁定时仅保留此按钮供解锁，全屏/普通均可一键防误触） -->
    <button
      v-if="locked || controlsVisible"
      type="button"
      class="floating-lock-btn"
      :class="{
        locked,
        'hud-bright': !locked || lockHudVisible,
        'hud-dim': locked && !lockHudVisible,
      }"
      :title="locked ? '点击解锁屏幕 (L)' : '锁屏防误触 (L)'"
      @click.stop="toggleLock"
    >
      <svg v-if="locked" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <rect x="4" y="11" width="16" height="10" rx="2" />
        <path d="M8 11V7a4 4 0 0 1 8 0v4" />
      </svg>
      <svg v-else viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <rect x="4" y="11" width="16" height="10" rx="2" />
        <path d="M8 11V7a4 4 0 0 1 7.6-1.7" />
      </svg>
      <span v-if="locked && lockHudVisible" class="lock-btn-text">已锁屏 · 点击解锁</span>
    </button>

    <div v-if="locked && lockHintVisible" class="boost-toast">
      画面已锁屏，点击右侧锁图标或按 L 键解锁
    </div>

    <!-- 中央倍速提示 -->
    <div v-if="holdingBoost && !locked" class="boost-toast">2.0× 快放中（松开右方向键恢复）</div>

    <!-- 底部控制栏与雪碧图预览 -->
    <div
      v-if="!locked"
      class="bottom-overlay"
      :class="{ faded: !controlsVisible }"
      @mouseenter="wakeControls(true)"
      @mouseleave="scheduleControlsHide(1200)"
    >
      <div v-if="episodeDrawerOpen" class="episode-drawer card" @click.stop>
        <div class="ep-drawer-head">
          <span>选集（共 {{ totalEpisodes }} 集）</span>
          <button type="button" class="win-btn" @click="episodeDrawerOpen = false">✕</button>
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
            @click="chooseEpisodeFromDrawer(idx)"
          >
            {{ idx + 1 }}
          </button>
        </div>
      </div>

      <!-- 清晰度切换浮层（窗口与全屏均可直接切换，无需翻找侧栏或设置） -->
      <div v-if="qualityMenuOpen" class="quality-drawer card" @click.stop>
        <div class="ep-drawer-head">
          <span>切换清晰度（共 {{ tiers.length }} 档）</span>
          <button type="button" class="win-btn" @click="qualityMenuOpen = false">✕</button>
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
            @click="chooseQualityTier(tier)"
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
          <button type="button" class="win-btn" @click="danmakuMenuOpen = false">✕</button>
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
              @click="danmakuPrefs.size = opt.id"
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
              @click="danmakuPrefs.speed = opt.id"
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
              @click="danmakuPrefs.area = opt.id"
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
              @click="danmakuPrefs.opacity = op"
            >{{ Math.round(op * 100) }}%</button>
          </div>
        </div>
        <div class="dm-setting-row">
          <span class="dm-setting-label">清晰样式</span>
          <div class="dm-setting-opts">
            <button class="chip" :class="{ active: danmakuPrefs.style === 'outline' }" @click="danmakuPrefs.style = 'outline'">粗黑描边</button>
            <button class="chip" :class="{ active: danmakuPrefs.style === 'pill' }" @click="danmakuPrefs.style = 'pill'">暗底衬框</button>
          </div>
        </div>
      </div>

      <div
        v-if="hoverPreview.visible && thumbs"
        class="thumb-preview"
        :style="{ left: `${hoverPreview.xPx}px` }"
      >
        <div
          class="thumb-crop"
          :style="thumbCropStyle"
        />
        <div class="thumb-time">{{ formatSec(hoverPreview.sec) }}</div>
      </div>

      <div
        ref="progressRef"
        class="progress-track"
        @mousemove="onProgressHover"
        @mouseleave="hoverPreview.visible = false"
        @click="onProgressSeek"
      >
        <div class="progress-fill" :style="{ width: `${progressPercent}%` }" />
      </div>

      <div class="control-row">
        <div class="left-ctrls">
          <button class="btn btn-primary" @click="togglePlay">{{ isPlaying ? '暂停' : '播放' }}</button>
          <button class="btn" :disabled="episodeIndex <= 0" @click="emit('prevEpisode')">上集</button>
          <button class="btn" :disabled="episodeIndex >= totalEpisodes - 1" @click="emit('nextEpisode')">下集</button>
          <button
            v-if="totalEpisodes > 0"
            class="btn"
            :class="{ 'btn-primary': episodeDrawerOpen }"
            @click.stop="toggleEpisodeDrawer"
          >
            选集
          </button>
          <span class="time-text">{{ formatSec(effectiveCurrentTime) }} / {{ formatSec(effectiveDuration) }}</span>
        </div>

        <div class="right-ctrls">
          <select v-model="fit" class="btn" aria-label="画面模式">
            <option value="contain">自适应</option><option value="cover">充满</option>
            <option value="fill">拉伸</option><option value="scale-down">原始大小</option>
          </select>
          <label class="btn">字幕<input hidden type="file" accept=".vtt,text/vtt" @change="loadVtt" /></label>
          <button v-if="cues.length" class="btn" @click="subtitleVisible = !subtitleVisible">{{ subtitleVisible ? '隐藏字幕' : '显示字幕' }}</button>
          <button class="btn" @click="cycleSpeed">倍速 {{ activeSpeed }}×</button>
          <button
            v-if="tiers.length"
            class="btn"
            :class="{ 'btn-primary': qualityMenuOpen }"
            :disabled="opening"
            title="直接切换当前视频清晰度"
            @click.stop="toggleQualityMenu"
          >
            {{ opening ? '切换中…' : shortQualityLabel }}
          </button>
          <button
            class="btn"
            :class="{ 'btn-primary': danmakuMenuOpen }"
            title="调整弹幕开关、字号、速度与清晰样式"
            @click.stop="toggleDanmakuMenu"
          >
            弹幕{{ danmakuEnabled ? '' : '(关)' }}
          </button>
          <button class="btn" @click="cycleCas">CAS {{ casLabel }}</button>
          <button class="btn" @click="cycleAudio">人声 {{ audioLabel }}</button>
          <button class="btn" @click="emit('addBookmark', Math.floor(effectiveCurrentTime * 1000), streamId)">书签</button>
          <button class="btn lock-inline-btn" title="锁屏防误触 (L)" @click="toggleLock">
            <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <rect x="4" y="11" width="16" height="10" rx="2" />
              <path d="M8 11V7a4 4 0 0 1 7.6-1.7" />
            </svg>
            <span>锁屏</span>
          </button>
          <label class="vol-wrap">
            <button type="button" class="mute-btn" @click.prevent="toggleMute">{{ isMuted ? '静音' : '音量' }}</button>
            <input
              type="range"
              min="0"
              max="1"
              step="0.05"
              :value="isMuted ? 0 : volume"
              @input="onVolumeChange"
            />
          </label>
          <button class="btn" @click="toggleFullscreen">{{ isFullscreen ? '退出全屏' : '全屏' }}</button>
        </div>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
// 换源时重建解码器，保留当前窗口的音量、铺设模式和同集字幕。
const preferences = {
  volume: 0.85,
  fit: 'contain' as 'contain' | 'cover' | 'fill' | 'scale-down',
  episode: '',
  cues: [] as Array<{ start: number; end: number; text: string }>,
};
</script>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { bridgeApi, BridgeError, clampOffset, completedPlayback, danmakuIndex } from '../api/bridge';
import type { DanmakuItem, VideoThumbsInfo, OpenedPlaySession, RenditionTier } from '../api/bridge';
import { AudioBoostLevel, CasLevel, VideoEffectPipeline } from '../composables/useWebGlCas';
import { renderBracketEmojis } from '../utils/emoji';
import {
  DanmakuLaneScheduler,
  loadDanmakuPrefs,
  resolveDanmakuMetrics,
  saveDanmakuPrefs,
  type DanmakuAreaPreset,
  type DanmakuPrefs,
  type DanmakuSizePreset,
  type DanmakuSpeedPreset,
  type ScheduledComment,
} from '../composables/danmakuScheduler';

const props = defineProps<{
  streamId: string;
  keyEpisode: string;
  resume: boolean;
  blocked: boolean;
  subtitles: OpenedPlaySession['subtitles'];
  seriesTitle: string;
  episodeIndex: number;
  totalEpisodes: number;
  playUrl: string;
  transcoded: boolean;
  durationMs: number;
  activeTierLabel: string;
  activeTierUrl: string;
  tiers: RenditionTier[];
  opening?: boolean;
  thumbs: VideoThumbsInfo | null;
  danmaku: DanmakuItem[];
  danmakuEnabled: boolean;
  casLevel: CasLevel;
  audioLevel: AudioBoostLevel;
  skipIntroSeconds: number;
  skipOutroSeconds: number;
  speedOverride: number;
  initialPositionMs: number;
  nextUpcomingTitle: string | null;
  nextUpcomingReserved?: boolean;
  nextUpcomingBusy?: boolean;
  isFullscreen?: boolean;
  locked?: boolean;
  hasAlternativeTier?: boolean;
}>();

const emit = defineEmits<{
  (e: 'ended', id: string): void;
  (e: 'prevEpisode'): void;
  (e: 'nextEpisode'): void;
  (e: 'selectEpisode', index: number): void;
  (e: 'selectTier', tier: RenditionTier): void;
  (e: 'update:casLevel', v: CasLevel): void;
  (e: 'update:audioLevel', v: AudioBoostLevel): void;
  (e: 'update:danmakuEnabled', v: boolean): void;
  (e: 'update:speed', v: number): void;
  (e: 'update:locked', v: boolean): void;
  (e: 'toggleFullscreen'): void;
  (e: 'progress', positionMs: number, durationMs: number, id: string): void;
  (e: 'addBookmark', positionMs: number, id: string): void;
  (e: 'castToTv'): void;
  (e: 'reserveUpcoming'): void;
  (e: 'playbackError', currentPositionMs: number, id: string, detail?: string): void;
  (e: 'retryPlayback', forceTranscode: boolean, id: string): void;
  (e: 'switchCompatible'): void;
}>();

const containerRef = ref<HTMLDivElement | null>(null);
const videoRef = ref<HTMLVideoElement | null>(null);
const canvasRef = ref<HTMLCanvasElement | null>(null);
const progressRef = ref<HTMLDivElement | null>(null);
const danmakuLayerRef = ref<HTMLDivElement | null>(null);

let pipeline = new VideoEffectPipeline();
const isPlaying = ref(false);
const isBuffering = ref(true);
const casCanvasReady = ref(false);
const videoErrorText = ref('');
const currentTime = ref(0);
const duration = ref(0);
function resolveInitialOffsetSec(): number {
  const startSec =
    props.resume || props.initialPositionMs > 0
      ? props.initialPositionMs / 1000
      : props.skipIntroSeconds > 0
        ? props.skipIntroSeconds
        : 0;
  if (!props.initialPositionMs && props.durationMs && startSec >= props.durationMs / 1000) return 0;
  return clampOffset(startSec, props.durationMs);
}

const transcodeOffsetSec = ref(props.transcoded ? resolveInitialOffsetSec() : 0);
const transcodeSeekNonce = ref(0);
const hasRenderedFrame = ref(false);
const volume = ref(preferences.volume);
const isMuted = ref(false);
const activeSpeed = ref(props.speedOverride || 1.0);
const holdingBoost = ref(false);
const outroTriggered = ref(false);
let appliedInitialOffset = props.transcoded;
const fit = ref(preferences.fit);
watch(fit, value => { preferences.fit = value; });
watch(volume, value => { preferences.volume = value; });

// 锁屏与控制栏显隐
const controlsVisible = ref(true);
const lockHudVisible = ref(false);
const lockHintVisible = ref(false);
let controlsHideTimer = 0;
let lockHudTimer = 0;
let lockHintTimer = 0;

function scheduleControlsHide(delayMs = 3200) {
  clearTimeout(controlsHideTimer);
  if (props.locked || !isPlaying.value || isBuffering.value || videoErrorText.value || episodeDrawerOpen.value || danmakuMenuOpen.value || qualityMenuOpen.value || props.blocked) {
    controlsVisible.value = true;
    return;
  }
  controlsHideTimer = window.setTimeout(() => {
    if (isPlaying.value && !isBuffering.value && !videoErrorText.value && !episodeDrawerOpen.value && !danmakuMenuOpen.value && !qualityMenuOpen.value && !props.locked) {
      controlsVisible.value = false;
    }
  }, delayMs);
}

function wakeControls(keepOpen = false) {
  controlsVisible.value = true;
  clearTimeout(controlsHideTimer);
  if (!keepOpen) scheduleControlsHide(3200);
}

function bumpLockHud(withHint = false) {
  lockHudVisible.value = true;
  clearTimeout(lockHudTimer);
  lockHudTimer = window.setTimeout(() => {
    lockHudVisible.value = false;
  }, 3000);
  if (withHint) {
    lockHintVisible.value = true;
    clearTimeout(lockHintTimer);
    lockHintTimer = window.setTimeout(() => {
      lockHintVisible.value = false;
    }, 3000);
  }
}

function toggleLock() {
  const next = !props.locked;
  emit('update:locked', next);
  if (next) {
    episodeDrawerOpen.value = false;
    danmakuMenuOpen.value = false;
    qualityMenuOpen.value = false;
    hoverPreview.visible = false;
    releaseBoost();
    bumpLockHud(false);
  } else {
    clearTimeout(lockHudTimer);
    clearTimeout(lockHintTimer);
    lockHudVisible.value = false;
    lockHintVisible.value = false;
    wakeControls();
  }
}

watch(() => props.locked, (isLocked) => {
  if (isLocked) {
    episodeDrawerOpen.value = false;
    danmakuMenuOpen.value = false;
    qualityMenuOpen.value = false;
    hoverPreview.visible = false;
    releaseBoost();
    bumpLockHud(false);
  } else {
    lockHudVisible.value = false;
    lockHintVisible.value = false;
    wakeControls();
  }
});

// 播放器内置选集抽屉（全屏模式亦可直接选集）
const DRAWER_PAGE_SIZE = 50;
const episodeDrawerOpen = ref(false);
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
function toggleEpisodeDrawer() {
  if (props.locked) return;
  danmakuMenuOpen.value = false;
  qualityMenuOpen.value = false;
  episodeDrawerOpen.value = !episodeDrawerOpen.value;
  if (episodeDrawerOpen.value) {
    drawerPage.value = Math.max(0, Math.floor(props.episodeIndex / DRAWER_PAGE_SIZE));
    wakeControls(true);
  } else {
    scheduleControlsHide(3200);
  }
}
function toggleDanmakuMenu() {
  if (props.locked) return;
  episodeDrawerOpen.value = false;
  qualityMenuOpen.value = false;
  danmakuMenuOpen.value = !danmakuMenuOpen.value;
  if (danmakuMenuOpen.value) wakeControls(true);
  else scheduleControlsHide(3200);
}
const qualityMenuOpen = ref(false);
const shortQualityLabel = computed(() => {
  const m = (props.activeTierLabel || '').match(/\d{3,4}P/i);
  return m ? m[0].toUpperCase() : '画质';
});
function toggleQualityMenu() {
  if (props.locked || props.opening || !props.tiers.length) return;
  episodeDrawerOpen.value = false;
  danmakuMenuOpen.value = false;
  qualityMenuOpen.value = !qualityMenuOpen.value;
  if (qualityMenuOpen.value) wakeControls(true);
  else scheduleControlsHide(3200);
}
function chooseQualityTier(tier: RenditionTier) {
  qualityMenuOpen.value = false;
  scheduleControlsHide(3200);
  if (tier.url === props.activeTierUrl || props.opening) return;
  emit('selectTier', tier);
}
function chooseEpisodeFromDrawer(idx: number) {
  episodeDrawerOpen.value = false;
  emit('selectEpisode', idx);
}
watch([isPlaying, isBuffering, videoErrorText], () => {
  if (!isPlaying.value || isBuffering.value || videoErrorText.value) wakeControls(true);
  else scheduleControlsHide(3200);
});
const syncText = ref('等待首帧');
const subtitleVisible = ref(true);
if (preferences.episode !== props.keyEpisode) {
  preferences.episode = props.keyEpisode;
  preferences.cues = [];
}
const cues = ref(preferences.cues);
const subtitleText = computed(() => cues.value.filter(c => c.start <= effectiveCurrentTime.value &&
  c.end > effectiveCurrentTime.value).map(c => c.text).join('\n'));

// 本地 WebVTT 只读取纯文本，不执行标记，始终按原片时间显示。
async function loadVtt(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  if (file.size > 2_000_000) { syncText.value = '字幕文件过大'; return; }
  const seconds = (stamp: string) => stamp.split(':').reduce((sum, part) => sum * 60 + Number(part), 0);
  const text = (await file.text()).replace(/\r/g, '');
  if (disposed) return;
  cues.value = preferences.cues = text.split(/\n\n+/).flatMap(block => {
    const match = block.match(/^([\d:.]+) +--> +([\d:.]+).*\n([\s\S]+)/m);
    return match ? [{ start: seconds(match[1]), end: seconds(match[2]), text: match[3] }] : [];
  });
  subtitleVisible.value = true;
  if (!cues.value.length) syncText.value = '未识别 WebVTT 字幕';
}

const hoverPreview = reactive({ visible: false, sec: 0, xPx: 0 });

const danmakuPrefs = reactive<DanmakuPrefs>(loadDanmakuPrefs());
const danmakuMenuOpen = ref(false);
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
const viewportSize = reactive({ w: 960, h: 540 });
const danmakuMetrics = computed(() =>
  resolveDanmakuMetrics(viewportSize.w, viewportSize.h, Boolean(props.isFullscreen), danmakuPrefs),
);
const activeDanmaku = ref<ScheduledComment[]>([]);
const danmakuScheduler = new DanmakuLaneScheduler();
let cursor = 0;
let measureCtx: CanvasRenderingContext2D | null = null;
function measureDanmakuWidth(text: string, fontSizePx: number): number {
  if (!measureCtx && typeof document !== 'undefined') {
    measureCtx = document.createElement('canvas').getContext('2d');
  }
  if (!measureCtx) return text.length * fontSizePx;
  measureCtx.font = `700 ${fontSizePx}px "Microsoft YaHei UI", "PingFang SC", system-ui, sans-serif`;
  return measureCtx.measureText(text).width + (danmakuPrefs.style === 'pill' ? 22 : 6);
}
function resetComments() {
  activeDanmaku.value = [];
  danmakuScheduler.reset();
  cursor = danmakuIndex(props.danmaku, effectiveCurrentTime.value * 1000 - 300);
}
function removeComment(id: string) {
  const index = activeDanmaku.value.findIndex(row => row.uid === id);
  if (index >= 0) activeDanmaku.value.splice(index, 1);
}
watch(danmakuPrefs, (val) => {
  saveDanmakuPrefs({ ...val });
  resetComments();
}, { deep: true });
let lastKeyDownRightAt = 0;

const effectivePlayUrl = computed(() => {
  if (!props.playUrl) return '';
  if (!props.transcoded) return props.playUrl;
  const sep = props.playUrl.includes('?') ? '&' : '?';
  return `${props.playUrl}${sep}offsetSec=${transcodeOffsetSec.value.toFixed(3)}&_seek=${transcodeSeekNonce.value}`;
});

const effectiveCurrentTime = computed(() =>
  props.transcoded ? transcodeOffsetSec.value + currentTime.value : currentTime.value,
);

const effectiveDuration = computed(() => {
  const propSec = props.durationMs > 0 ? props.durationMs / 1000 : 0;
  return propSec || (!props.transcoded && Number.isFinite(duration.value) ? duration.value : 0);
});

watch(() => [props.danmakuEnabled, props.danmaku], resetComments);
const casLabel = computed(() =>
  props.casLevel === 'off' ? '关' : props.casLevel === 'light' ? '轻度' : '标准',
);
const audioLabel = computed(() =>
  props.audioLevel === 'off' ? '关' : props.audioLevel === 'soft' ? '柔和' : '清晰',
);
const progressPercent = computed(() =>
  effectiveDuration.value > 0 ? Math.min(100, (effectiveCurrentTime.value / effectiveDuration.value) * 100) : 0,
);

const thumbCropStyle = computed(() => {
  const t = props.thumbs;
  if (!t || !t.urls.length || t.interval <= 0 || t.count <= 0) return {};
  const idx = Math.max(0, Math.min(t.count - 1, Math.floor(hoverPreview.sec / t.interval)));
  const perSheet = t.cols * t.rows;
  const sheetIdx = Math.max(0, Math.min(t.urls.length - 1, Math.floor(idx / perSheet)));
  const inSheet = idx % perSheet;
  const col = inSheet % t.cols;
  const row = Math.floor(inSheet / t.cols);
  const scale = 180 / Math.max(1, t.cellWidth);
  const renderW = Math.round(t.cellWidth * scale);
  const renderH = Math.round(t.cellHeight * scale);
  return {
    width: `${renderW}px`,
    height: `${renderH}px`,
    backgroundImage: `url("${t.urls[sheetIdx]}")`,
    backgroundRepeat: 'no-repeat',
    backgroundSize: `${renderW * t.cols}px ${renderH * t.rows}px`,
    backgroundPosition: `${-col * renderW}px ${-row * renderH}px`,
  };
});

function syncCasPipeline(lvl: CasLevel) {
  if (lvl === 'off') {
    casCanvasReady.value = false;
    pipeline.stopRenderLoop();
    return;
  }
  const started = pipeline.setCasLevel(
    lvl,
    videoRef.value,
    canvasRef.value,
    () => {
      casCanvasReady.value = false;
      emit('update:casLevel', 'off');
    },
    () => {
      casCanvasReady.value = true;
    },
  );
  if (!started) casCanvasReady.value = false;
}

watch(
  () => props.casLevel,
  (lvl) => {
    syncCasPipeline(lvl);
  },
);

watch(
  () => props.audioLevel,
  (lvl) => {
    if (videoRef.value) pipeline.applyAudioBoost(videoRef.value, lvl);
  },
);

watch(
  () => props.speedOverride,
  (val) => {
    activeSpeed.value = val || 1.0;
    if (videoRef.value && !holdingBoost.value) videoRef.value.playbackRate = activeSpeed.value;
  },
);

// 流切换由父级 streamId 键隔离，转码定位再用独立媒体元素和代次隔离旧事件。
let disposed = false, checking = false, paused = false;
let frameCallback = 0, watchdog = 0, lastFrame = 0, lastStatus = 0;
let driftStart = 0;
function monitorFrames() {
  const v = videoRef.value;
  if (!v) return;
  lastFrame = performance.now();
  const generation = transcodeSeekNonce.value;
  const frame = (now: number, meta: VideoFrameCallbackMetadata) => {
    if (disposed || v !== videoRef.value || generation !== transcodeSeekNonce.value) return;
    if (v.videoWidth > 0 && v.videoHeight > 0 && !v.seeking && !v.paused && !isBuffering.value && !document.hidden) {
      lastFrame = now;
      hasRenderedFrame.value = true;
      // 媒体时钟差是展示延迟指标，不等同于音频硬件输出时间。
      const delta = Math.abs(v.currentTime - meta.mediaTime);
      if (delta > 0.5 * v.playbackRate) {
        driftStart ||= now;
        if (now - driftStart > 3000) { failPlayback('画面持续偏离媒体时钟，请重试'); return; }
      } else driftStart = 0;
      syncText.value = driftStart ? '画面延迟' : '画面跟随媒体时钟';
    } else if (v.paused || isBuffering.value || v.seeking || document.hidden) {
      driftStart = 0;
    }
    frameCallback = v.requestVideoFrameCallback(frame);
  };
  frameCallback = v.requestVideoFrameCallback(frame);
}

function failPlayback(detail: string) {
  if (disposed || videoErrorText.value || outroTriggered.value) return;
  driftStart = 0;
  videoErrorText.value = detail;
  isBuffering.value = false;
  videoRef.value?.pause();
  const pos = appliedInitialOffset ? Math.round(effectiveCurrentTime.value * 1000) : props.initialPositionMs;
  emit('playbackError', pos, props.streamId, detail);
}

async function checkPlayback(reason: 'watch' | 'ended' | 'error') {
  const v = videoRef.value;
  if (disposed || !v || videoErrorText.value || outroTriggered.value) return;
  const nonce = transcodeSeekNonce.value;
  const valid = () => !disposed && nonce === transcodeSeekNonce.value && v === videoRef.value;
  const now = performance.now();
  if (reason === 'watch') {
    if (paused || document.hidden) return;
    if (now - lastFrame > (hasRenderedFrame.value ? 8000 : 15000)) {
      failPlayback(v.videoWidth ? '画面输出超时，请重试' : '未解码出有效画面');
      return;
    }
    if (checking || !props.transcoded || now - lastStatus < 4000) return;
    lastStatus = now;
    checking = true;
  }
  try {
    const status = props.transcoded ? await bridgeApi.getPlayStatus(props.streamId) : undefined;
    if (!valid() || videoErrorText.value) return;
    if (status && (status.streamId !== props.streamId || status.generation !== nonce)) {
      if (reason !== 'watch') failPlayback('转码定位未完成，请重试');
      return;
    }
    if (status?.failure) return failPlayback(new BridgeError(status.failure).message);
    if (status?.state === 'failed' || status?.state === 'cancelled') return failPlayback('转码中断，请重试');
    if (reason === 'error') return failPlayback('媒体加载或解码失败，错误码 ' + (v.error?.code ?? '未知'));
    if (reason === 'ended' && v.ended && !v.seeking) {
      currentTime.value = v.currentTime;
      if (!completedPlayback(hasRenderedFrame.value, effectiveCurrentTime.value, effectiveDuration.value, status))
        return failPlayback('播放流提前结束或未输出画面，请重试');
      finishEpisode();
    }
  } catch (err) {
    if (valid() && (reason !== 'watch' || err instanceof BridgeError))
      failPlayback(err instanceof BridgeError ? err.message : '无法确认转码状态，请重试');
  } finally {
    if (valid() && reason === 'watch') checking = false;
  }
}

let checkingOutro = false;
async function confirmOutro() {
  const generation = transcodeSeekNonce.value;
  checkingOutro = true;
  try {
    const status = await bridgeApi.getPlayStatus(props.streamId);
    if (disposed || generation !== transcodeSeekNonce.value || status.generation !== generation ||
        status.streamId !== props.streamId || !hasRenderedFrame.value || videoRef.value?.seeking) return;
    if (status.failure) failPlayback(new BridgeError(status.failure).message);
    else if (status.state === 'streaming' || status.state === 'completed') finishEpisode();
  } catch {
    // 无法确认状态时继续播放，交由自然结束事件再次验证。
  } finally { checkingOutro = false; }
}

function finishEpisode() {
  if (outroTriggered.value || videoErrorText.value) return;
  outroTriggered.value = true;
  emit('ended', props.streamId);
}

function seekToSeconds(targetSec: number) {
  const v = videoRef.value;
  if (!v || videoErrorText.value) return;
  const clamped = clampOffset(targetSec, effectiveDuration.value * 1000);
  outroTriggered.value = hasRenderedFrame.value = false;
  lastFrame = performance.now();
  driftStart = 0;
  syncText.value = '定位中';
  casCanvasReady.value = false;
  pipeline.stopRenderLoop();
  if (props.transcoded) {
    v.cancelVideoFrameCallback(frameCallback);
    pipeline.destroy();
    pipeline = new VideoEffectPipeline();
    isBuffering.value = true;
    checking = paused = false;
    videoErrorText.value = '';
    currentTime.value = 0;
    transcodeOffsetSec.value = clamped;
    transcodeSeekNonce.value++;
    v.pause();
    v.removeAttribute('src');
    v.load();
    isPlaying.value = false;
  } else {
    currentTime.value = v.currentTime = clamped;
    syncCasPipeline(props.casLevel);
  }
  resetComments();
  emit('progress', Math.round(clamped * 1000), Math.round(effectiveDuration.value * 1000), props.streamId);
}

watch(transcodeSeekNonce, monitorFrames, { flush: 'post' });
function onPause(ev: Event) {
  if (ev.target !== videoRef.value) return;
  paused = true;
  isPlaying.value = false;
}
function onVideoPlay(ev: Event) {
  if (ev.target !== videoRef.value) return;
  paused = false;
  lastFrame = performance.now();
  isPlaying.value = true;
}
function onVideoPlaying(ev: Event) {
  if (ev.target !== videoRef.value) return;
  isPlaying.value = true;
  isBuffering.value = false;
}
function onVideoEnded(ev: Event) {
  if (ev.target === videoRef.value) void checkPlayback('ended');
}
function onVideoError(ev: Event) {
  if (ev.target === videoRef.value) void checkPlayback('error');
}

function onLoadedMetadata(ev: Event) {
  const v = videoRef.value;
  if (!v || ev.target !== v) return;
  duration.value = Number.isFinite(v.duration) ? v.duration : 0;
  v.volume = volume.value;
  v.muted = isMuted.value;
  v.playbackRate = activeSpeed.value;
  if (!appliedInitialOffset) {
    appliedInitialOffset = true;
    const start = resolveInitialOffsetSec();
    if (start > 0) seekToSeconds(start);
  }
  syncCasPipeline(props.casLevel);
  if (props.audioLevel !== 'off') pipeline.applyAudioBoost(v, props.audioLevel);
}

function onTimeUpdate(ev: Event) {
  const v = videoRef.value;
  if (!v || ev.target !== v || !appliedInitialOffset || v.seeking || !v.readyState) return;
  if (videoErrorText.value) return;
  currentTime.value = v.currentTime || 0;
  if (Number.isFinite(v.duration) && v.duration > 0) duration.value = v.duration;
  const pos = effectiveCurrentTime.value, total = effectiveDuration.value;
  const ms = Math.round(pos * 1000);
  emit('progress', ms, Math.round(total * 1000), props.streamId);
  if (props.skipOutroSeconds > 0 && total > Math.max(15, props.skipOutroSeconds) &&
      hasRenderedFrame.value && !isBuffering.value && !v.paused && !v.ended && currentTime.value > 0.1 &&
      total - pos <= props.skipOutroSeconds && props.episodeIndex + 1 < props.totalEpisodes) {
    if (!props.transcoded) finishEpisode();
    else if (!checkingOutro) void confirmOutro();
  }
  if (!props.danmakuEnabled) return;
  const metrics = danmakuMetrics.value;
  while (cursor < props.danmaku.length && props.danmaku[cursor].timeMS <= ms + 200) {
    const d = props.danmaku[cursor++];
    if (d.timeMS >= ms - 600 && activeDanmaku.value.length < 28) {
      const rendered = { ...d, text: renderBracketEmojis(d.text) };
      const scheduled = danmakuScheduler.schedule(
        rendered,
        ms,
        viewportSize.w,
        metrics,
        measureDanmakuWidth,
        activeSpeed.value,
      );
      if (scheduled) activeDanmaku.value.push(scheduled);
    }
  }
}

function togglePlay() {
  const v = videoRef.value;
  if (!v) return;
  if (videoErrorText.value) { emit('retryPlayback', false, props.streamId); return; }
  if (v.ended) {
    seekToSeconds(0);
    if (props.transcoded) return;
  }
  if (v.paused) void v.play().catch(() => {
    if (v === videoRef.value) failPlayback('播放失败，请重试');
  });
  else v.pause();
}

function cycleSpeed() {
  const opts = [1, 1.25, 1.5, 2, 3, 0.75];
  const next = opts[(opts.indexOf(activeSpeed.value) + 1) % opts.length];
  activeSpeed.value = next;
  if (videoRef.value) videoRef.value.playbackRate = next;
  emit('update:speed', next);
}

function cycleCas() {
  const opts: CasLevel[] = ['off', 'light', 'standard'];
  const next = opts[(opts.indexOf(props.casLevel) + 1) % opts.length];
  emit('update:casLevel', next);
}

function cycleAudio() {
  const opts: AudioBoostLevel[] = ['off', 'soft', 'clear'];
  const next = opts[(opts.indexOf(props.audioLevel) + 1) % opts.length];
  emit('update:audioLevel', next);
}

function onVolumeChange(ev: Event) {
  const val = Number((ev.target as HTMLInputElement).value);
  volume.value = val;
  isMuted.value = val <= 0;
  if (videoRef.value) {
    videoRef.value.volume = val;
    videoRef.value.muted = isMuted.value;
  }
}

function toggleMute() {
  const v = videoRef.value;
  isMuted.value = !isMuted.value;
  if (v) v.muted = isMuted.value;
  if (!isMuted.value && volume.value <= 0) {
    volume.value = 0.5;
    if (v) v.volume = 0.5;
  }
}

function onProgressHover(ev: MouseEvent) {
  const el = progressRef.value;
  const total = effectiveDuration.value;
  if (!el || total <= 0) return;
  const rect = el.getBoundingClientRect();
  const ratio = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
  hoverPreview.sec = ratio * total;
  hoverPreview.xPx = Math.max(10, Math.min(rect.width - 190, ev.clientX - rect.left - 90));
  hoverPreview.visible = true;
}

function onProgressSeek(ev: MouseEvent) {
  const el = progressRef.value;
  const total = effectiveDuration.value;
  if (!el || total <= 0) return;
  const rect = el.getBoundingClientRect();
  const ratio = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
  seekToSeconds(ratio * total);
}

let clickTimer = 0, wheelDelta = 0, lastWheel = -1000, wheelAt = -1000;
function surfaceClick() {
  containerRef.value?.focus();
  if (props.locked) {
    bumpLockHud(true);
    return;
  }
  if (episodeDrawerOpen.value || danmakuMenuOpen.value || qualityMenuOpen.value) {
    episodeDrawerOpen.value = false;
    danmakuMenuOpen.value = false;
    qualityMenuOpen.value = false;
    scheduleControlsHide(3200);
    return;
  }
  wakeControls();
  clearTimeout(clickTimer);
  clickTimer = window.setTimeout(togglePlay, 240);
}
function surfaceDoubleClick() {
  if (props.locked) {
    bumpLockHud(true);
    return;
  }
  clearTimeout(clickTimer);
  toggleFullscreen();
}

function interactive(ev: Event) {
  return props.blocked || (ev.target instanceof Element &&
    !!ev.target.closest('input,button,select,textarea,a,label,[contenteditable],[role=dialog],.episode-drawer,.danmaku-drawer,.quality-drawer'));
}

function onWheel(ev: WheelEvent) {
  if (props.locked || episodeDrawerOpen.value || danmakuMenuOpen.value || qualityMenuOpen.value) return;
  const now = performance.now();
  if (interactive(ev) || now - lastWheel < 700) return;
  if (now - wheelAt > 180) wheelDelta = 0;
  wheelAt = now;
  wheelDelta += ev.deltaY * (ev.deltaMode ? 30 : 1);
  if (Math.abs(wheelDelta) < 80) return;
  lastWheel = now;
  if (wheelDelta > 0) emit('nextEpisode');
  else emit('prevEpisode');
  wheelDelta = 0;
}

function toggleFullscreen() {
  if (props.locked) {
    bumpLockHud(true);
    return;
  }
  emit('toggleFullscreen');
}

function formatSec(sec: number): string {
  const s = Math.max(0, Math.floor(sec));
  const m = Math.floor(s / 60);
  const r = s % 60;
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
}

function releaseBoost() {
  lastKeyDownRightAt = 0;
  holdingBoost.value = false;
  if (videoRef.value) videoRef.value.playbackRate = activeSpeed.value;
}
watch(() => props.blocked, releaseBoost);
function onKeyDown(ev: KeyboardEvent) {
  const v = videoRef.value;
  if (!v || interactive(ev) || ev.ctrlKey || ev.altKey || ev.metaKey || ev.isComposing) return;
  if (ev.code === 'KeyL' && !ev.repeat) {
    toggleLock();
    ev.preventDefault();
    return;
  }
  if (props.locked) return;
  if (ev.code === 'Escape' && (episodeDrawerOpen.value || danmakuMenuOpen.value || qualityMenuOpen.value)) {
    episodeDrawerOpen.value = false;
    danmakuMenuOpen.value = false;
    qualityMenuOpen.value = false;
    scheduleControlsHide(3200);
    ev.preventDefault();
    return;
  }
  if (ev.repeat && ev.code !== 'ArrowRight') return;
  switch (ev.code) {
    case 'Space': case 'KeyK': togglePlay(); break;
    case 'ArrowLeft': seekToSeconds(effectiveCurrentTime.value - 5); break;
    case 'ArrowRight':
      if (!ev.repeat) lastKeyDownRightAt = performance.now();
      if (lastKeyDownRightAt && performance.now() - lastKeyDownRightAt > 260) {
        holdingBoost.value = true;
        v.playbackRate = 2;
      }
      break;
    case 'ArrowUp': case 'ArrowDown':
      volume.value = v.volume = Math.min(1, Math.max(0, v.volume + (ev.code === 'ArrowUp' ? .05 : -.05)));
      if (volume.value > 0) isMuted.value = v.muted = false;
      break;
    case 'KeyM': toggleMute(); break;
    case 'KeyF': toggleFullscreen(); break;
    case 'PageUp': emit('prevEpisode'); break;
    case 'PageDown': emit('nextEpisode'); break;
    case 'KeyB': emit('addBookmark', Math.round(effectiveCurrentTime.value * 1000), props.streamId); break;
    case 'KeyC': subtitleVisible.value = !subtitleVisible.value; break;
    default: return;
  }
  ev.preventDefault();
}
function onKeyUp(ev: KeyboardEvent) {
  if (props.locked || ev.code !== 'ArrowRight') return;
  if (lastKeyDownRightAt && !holdingBoost.value && !interactive(ev)) seekToSeconds(effectiveCurrentTime.value + 5);
  releaseBoost();
}
function visibility() {
  releaseBoost();
  lastFrame = performance.now();
  driftStart = 0;
}
let layerObserver: ResizeObserver | null = null;
function syncLayerViewport() {
  const el = danmakuLayerRef.value ?? containerRef.value;
  if (!el) return;
  const rect = el.getBoundingClientRect();
  if (rect.width > 0 && rect.height > 0) {
    viewportSize.w = rect.width;
    viewportSize.h = rect.height;
  }
}
watch(() => props.isFullscreen, () => {
  window.setTimeout(syncLayerViewport, 60);
});

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  window.addEventListener('keyup', onKeyUp);
  window.addEventListener('blur', releaseBoost);
  window.addEventListener('focusin', releaseBoost);
  document.addEventListener('visibilitychange', visibility);
  syncLayerViewport();
  if (typeof ResizeObserver !== 'undefined' && containerRef.value) {
    layerObserver = new ResizeObserver(syncLayerViewport);
    layerObserver.observe(containerRef.value);
  }
  monitorFrames();
  watchdog = window.setInterval(() => void checkPlayback('watch'), 1000);
});

onBeforeUnmount(() => {
  disposed = true;
  layerObserver?.disconnect();
  layerObserver = null;
  window.removeEventListener('keydown', onKeyDown);
  window.removeEventListener('keyup', onKeyUp);
  window.removeEventListener('blur', releaseBoost);
  window.removeEventListener('focusin', releaseBoost);
  document.removeEventListener('visibilitychange', visibility);
  clearTimeout(clickTimer);
  clearTimeout(controlsHideTimer);
  clearTimeout(lockHudTimer);
  clearTimeout(lockHintTimer);
  clearInterval(watchdog);
  pipeline.destroy();
  const v = videoRef.value;
  if (v) {
    v.cancelVideoFrameCallback(frameCallback);
    v.pause();
    v.removeAttribute('src');
    v.load();
  }
});
</script>

<style scoped>
.theatre-wrap {
  position: relative;
  flex: 1;
  background: #000;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
}
.video-layer {
  max-width: 100%;
  max-height: 100%;
  width: 100%;
  height: 100%;
  object-fit: contain;
}
.video-layer.hidden {
  position: absolute;
  opacity: 0;
  pointer-events: none;
}
.danmaku-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
  overflow: hidden;
  z-index: 4;
  container-type: inline-size;
}
.subtitle {
  position: absolute;
  bottom: 24%;
  text-align: center;
  white-space: pre-line;
  color: white;
  font-size: clamp(16px, 2vw, 30px);
  background: #0009;
  pointer-events: none;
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
.top-overlay {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  padding: 12px 16px;
  background: linear-gradient(180deg, rgba(10, 12, 18, 0.85), transparent);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  transition: opacity 0.22s ease;
}
.top-overlay.faded,
.bottom-overlay.faded {
  opacity: 0;
  pointer-events: none;
}
.theatre-wrap.is-fullscreen.controls-hidden {
  cursor: none;
}
.floating-lock-btn {
  position: absolute;
  right: 16px;
  top: 50%;
  transform: translateY(-50%);
  z-index: 8;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 38px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid rgba(255, 255, 255, 0.22);
  background: rgba(14, 17, 25, 0.68);
  color: #f4f6fa;
  cursor: pointer;
  backdrop-filter: blur(6px);
  transition: opacity 0.22s ease, background 0.15s ease, border-color 0.15s ease;
}
.floating-lock-btn:hover {
  background: rgba(255, 79, 51, 0.85);
  border-color: var(--accent);
  opacity: 1 !important;
}
.floating-lock-btn.locked {
  border-color: rgba(255, 79, 51, 0.6);
  background: rgba(16, 19, 28, 0.82);
}
.floating-lock-btn.hud-dim {
  opacity: 0.34;
}
.lock-btn-text {
  font-size: 12px;
  white-space: nowrap;
}
.lock-inline-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.mute-btn {
  background: transparent;
  border: none;
  color: var(--text-sub);
  font-size: 12px;
  cursor: pointer;
  padding: 2px 4px;
}
.mute-btn:hover {
  color: var(--text-main);
}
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
  color: var(--text-sub);
  padding: 6px 0;
}
.quality-pill-btn {
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.quality-pill-btn:hover:not(:disabled) {
  background: rgba(255, 79, 51, 0.38);
  border-color: rgba(255, 110, 82, 0.75);
}
.dm-setting-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.dm-setting-label {
  font-size: 12px;
  color: var(--text-sub);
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
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--text-main);
  border-radius: 6px;
  padding: 6px 0;
  cursor: pointer;
  font-size: 12px;
}
.ep-drawer-btn:hover {
  background: var(--bg-hover);
}
.ep-drawer-btn.current {
  background: var(--accent);
  border-color: var(--accent);
  color: #fff;
}
.badge-group,
.top-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.title-pill {
  font-size: 14px;
  font-weight: 600;
}
.quality-pill {
  background: rgba(255, 79, 51, 0.25);
  color: #ff9f8e;
  border: 1px solid rgba(255, 79, 51, 0.45);
  border-radius: 6px;
  padding: 2px 8px;
  font-size: 11px;
}
.boost-toast {
  position: absolute;
  top: 64px;
  background: rgba(15, 18, 28, 0.88);
  border: 1px solid var(--accent);
  color: #fff;
  padding: 6px 14px;
  border-radius: 20px;
  font-size: 13px;
}
.center-loading-pill {
  position: absolute;
  padding: 8px 16px;
  border-radius: 20px;
  background: rgba(12, 14, 22, 0.78);
  border: 1px solid rgba(255, 255, 255, 0.14);
  color: #f4f6fa;
  font-size: 13px;
  pointer-events: none;
}
.center-status-card {
  position: absolute;
  max-width: 340px;
  padding: 18px 20px;
  border-radius: 14px;
  background: rgba(16, 19, 28, 0.94);
  border: 1px solid rgba(255, 79, 51, 0.45);
  text-align: center;
  z-index: 6;
}
.status-title {
  font-size: 15px;
  font-weight: 600;
  color: #fff;
  margin-bottom: 6px;
}
.status-desc {
  font-size: 12px;
  color: var(--text-sub);
  margin-bottom: 14px;
  line-height: 1.5;
}
.status-actions {
  display: flex;
  justify-content: center;
  gap: 8px;
}
.bottom-overlay {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  padding: 14px 16px 12px;
  background: linear-gradient(0deg, rgba(10, 12, 18, 0.92), transparent);
  transition: opacity 0.22s ease;
}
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
  color: var(--text-sub);
  margin-top: 2px;
}
.progress-track {
  height: 6px;
  background: rgba(255, 255, 255, 0.18);
  border-radius: 3px;
  cursor: pointer;
  margin-bottom: 10px;
}
.progress-fill {
  height: 100%;
  background: var(--accent);
  border-radius: 3px;
}
.control-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.left-ctrls,
.right-ctrls {
  display: flex;
  align-items: center;
  gap: 6px;
}
.time-text {
  font-size: 12px;
  color: var(--text-sub);
  margin-left: 6px;
}
.vol-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--text-sub);
}
.vol-wrap input {
  width: 68px;
}
.right-ctrls, .left-ctrls, .badge-group { flex-wrap: wrap; }
.btn-reserved {
  background: rgba(52, 211, 153, 0.16);
  border-color: rgba(52, 211, 153, 0.48);
  color: #6ee7b7;
  cursor: default;
  opacity: 0.92;
}
.theatre-wrap { min-height: 0; container-type: inline-size; }
@container (max-width: 620px) {
  .top-actions, .vol-wrap { display: none; }
  .btn { padding: 4px 6px; font-size: 12px; }
  .control-row { gap: 5px; }
}
</style>
