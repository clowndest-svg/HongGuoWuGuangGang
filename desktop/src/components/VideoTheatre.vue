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
      class="video-layer"
      :style="{ objectFit: fit }"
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
      class="video-layer"
      :style="{ objectFit: fit }"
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

    <!-- 定时弹幕叠加层 -->
    <DanmakuOverlay
      ref="danmakuOverlayRef"
      :enabled="danmakuEnabled"
      :danmaku="danmaku"
      :prefs="danmakuPrefs"
      :is-playing="isPlaying"
      :is-buffering="isBuffering"
      :is-fullscreen="isFullscreen"
      :current-time-ms="effectiveCurrentTimeMs"
    />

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

    <!-- 底部控制栏与抽屉/进度条 -->
    <div
      v-if="!locked"
      class="bottom-overlay"
      :class="{ faded: !controlsVisible }"
      @mouseenter="wakeControls(true)"
      @mouseleave="scheduleControlsHide(1200)"
    >
      <TheatreDrawers
        :episode-drawer-open="episodeDrawerOpen"
        :quality-menu-open="qualityMenuOpen"
        :danmaku-menu-open="danmakuMenuOpen"
        :total-episodes="totalEpisodes"
        :episode-index="episodeIndex"
        :tiers="tiers"
        :active-tier-url="activeTierUrl"
        :opening="opening"
        :danmaku-enabled="danmakuEnabled"
        :danmaku-prefs="danmakuPrefs"
        @close-episode-drawer="episodeDrawerOpen = false"
        @close-quality-menu="qualityMenuOpen = false"
        @close-danmaku-menu="danmakuMenuOpen = false"
        @select-episode="chooseEpisodeFromDrawer"
        @select-tier="chooseQualityTier"
        @update:danmaku-enabled="emit('update:danmakuEnabled', $event)"
        @update:danmaku-prefs="onUpdateDanmakuPrefs"
      />

      <ProgressScrubber
        ref="scrubberRef"
        :current-time="effectiveCurrentTime"
        :duration="effectiveDuration"
        :thumbs="thumbs"
        :locked="locked"
        @seek="seekToSeconds"
      />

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
            <option value="contain">自适应</option>
            <option value="cover">充满</option>
            <option value="fill">拉伸</option>
            <option value="scale-down">原始大小</option>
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

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { clampOffset } from '../api/bridge';
import type { DanmakuItem, OpenedPlaySession, RenditionTier, VideoThumbsInfo } from '../api/bridge';
import { AudioBoostLevel, CasLevel, VideoEffectPipeline } from '../composables/useWebGlCas';
import { loadDanmakuPrefs, saveDanmakuPrefs, type DanmakuPrefs } from '../composables/danmakuScheduler';
import { useTheatreInput } from '../composables/useTheatreInput';
import { usePlaybackWatchdog } from '../composables/usePlaybackWatchdog';
import DanmakuOverlay from './DanmakuOverlay.vue';
import TheatreDrawers from './TheatreDrawers.vue';
import ProgressScrubber from './ProgressScrubber.vue';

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
const danmakuOverlayRef = ref<InstanceType<typeof DanmakuOverlay> | null>(null);
const scrubberRef = ref<InstanceType<typeof ProgressScrubber> | null>(null);

let pipeline = new VideoEffectPipeline();
const isPlaying = ref(false);
const isBuffering = ref(true);
const casCanvasReady = ref(false);
const videoErrorText = ref('');
const currentTime = ref(0);
const duration = ref(0);
const syncText = ref('等待首帧');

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
const activeSpeed = ref(props.speedOverride || 1.0);
const outroTriggered = ref(false);
let appliedInitialOffset = props.transcoded;

// 抽屉开关与弹幕偏好
const episodeDrawerOpen = ref(false);
const qualityMenuOpen = ref(false);
const danmakuMenuOpen = ref(false);
const danmakuPrefs = ref<DanmakuPrefs>(loadDanmakuPrefs());

function onUpdateDanmakuPrefs(next: DanmakuPrefs) {
  danmakuPrefs.value = next;
  saveDanmakuPrefs({ ...next });
}

const shortQualityLabel = computed(() => {
  const m = (props.activeTierLabel || '').match(/\d{3,4}P/i);
  return m ? m[0].toUpperCase() : '画质';
});

const effectivePlayUrl = computed(() => {
  if (!props.playUrl) return '';
  if (!props.transcoded) return props.playUrl;
  const sep = props.playUrl.includes('?') ? '&' : '?';
  return `${props.playUrl}${sep}offsetSec=${transcodeOffsetSec.value.toFixed(3)}&_seek=${transcodeSeekNonce.value}`;
});

const effectiveCurrentTime = computed(() =>
  props.transcoded ? transcodeOffsetSec.value + currentTime.value : currentTime.value,
);
const effectiveCurrentTimeMs = computed(() => effectiveCurrentTime.value * 1000);

const effectiveDuration = computed(() => {
  const propSec = props.durationMs > 0 ? props.durationMs / 1000 : 0;
  return propSec || (!props.transcoded && Number.isFinite(duration.value) ? duration.value : 0);
});

const casLabel = computed(() =>
  props.casLevel === 'off' ? '关' : props.casLevel === 'light' ? '轻度' : '标准',
);
const audioLabel = computed(() =>
  props.audioLevel === 'off' ? '关' : props.audioLevel === 'soft' ? '柔和' : '清晰',
);

function closeAllDrawers() {
  episodeDrawerOpen.value = false;
  danmakuMenuOpen.value = false;
  qualityMenuOpen.value = false;
}

const {
  isDisposed,
  failPlayback,
  finishEpisode,
  confirmOutro,
  resetForSeek,
  resetOnVisibility,
  onPause,
  onVideoPlay,
  onVideoPlaying,
  onVideoEnded,
  onVideoError,
} = usePlaybackWatchdog({
  videoRef,
  streamId: () => props.streamId,
  transcoded: () => props.transcoded,
  initialPositionMs: () => props.initialPositionMs,
  transcodeSeekNonce,
  hasRenderedFrame,
  isPlaying,
  isBuffering,
  videoErrorText,
  outroTriggered,
  currentTime,
  effectiveCurrentTime,
  effectiveDuration,
  syncText,
  getAppliedInitialOffset: () => appliedInitialOffset,
  onEmitPlaybackError: (posMs, detail) => emit('playbackError', posMs, props.streamId, detail),
  onEmitEnded: () => emit('ended', props.streamId),
});

const {
  volume,
  isMuted,
  fit,
  holdingBoost,
  subtitleVisible,
  cues,
  subtitleText,
  controlsVisible,
  lockHudVisible,
  lockHintVisible,
  loadVtt,
  scheduleControlsHide,
  wakeControls,
  toggleLock,
  releaseBoost,
  onVolumeChange,
  toggleMute,
  toggleFullscreen,
  surfaceClick,
  surfaceDoubleClick,
  onWheel,
} = useTheatreInput({
  keyEpisode: props.keyEpisode,
  containerRef,
  videoRef,
  isPlaying,
  isBuffering,
  videoErrorText,
  activeSpeed,
  effectiveCurrentTime,
  syncText,
  isLocked: () => Boolean(props.locked),
  isBlocked: () => props.blocked,
  hasOpenDrawer: () => episodeDrawerOpen.value || danmakuMenuOpen.value || qualityMenuOpen.value,
  closeAllDrawers,
  hideScrubberPreview: () => scrubberRef.value?.hidePreview(),
  isDisposed,
  onLockChange: (locked) => emit('update:locked', locked),
  onTogglePlay: togglePlay,
  onSeekTo: seekToSeconds,
  onToggleFullscreen: () => emit('toggleFullscreen'),
  onPrevEpisode: () => emit('prevEpisode'),
  onNextEpisode: () => emit('nextEpisode'),
  onAddBookmark: (positionMs) => emit('addBookmark', positionMs, props.streamId),
  onVisibilityReset: resetOnVisibility,
});

function toggleEpisodeDrawer() {
  if (props.locked) return;
  danmakuMenuOpen.value = false;
  qualityMenuOpen.value = false;
  episodeDrawerOpen.value = !episodeDrawerOpen.value;
  if (episodeDrawerOpen.value) wakeControls(true);
  else scheduleControlsHide(3200);
}

function toggleDanmakuMenu() {
  if (props.locked) return;
  episodeDrawerOpen.value = false;
  qualityMenuOpen.value = false;
  danmakuMenuOpen.value = !danmakuMenuOpen.value;
  if (danmakuMenuOpen.value) wakeControls(true);
  else scheduleControlsHide(3200);
}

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

watch(() => props.casLevel, (lvl) => syncCasPipeline(lvl));

watch(() => props.audioLevel, (lvl) => {
  if (videoRef.value) pipeline.applyAudioBoost(videoRef.value, lvl);
});

watch(() => props.speedOverride, (val) => {
  activeSpeed.value = val || 1.0;
  if (videoRef.value && !holdingBoost.value) videoRef.value.playbackRate = activeSpeed.value;
});

function seekToSeconds(targetSec: number) {
  const v = videoRef.value;
  if (!v || videoErrorText.value) return;
  const clamped = clampOffset(targetSec, effectiveDuration.value * 1000);
  outroTriggered.value = hasRenderedFrame.value = false;
  syncText.value = '定位中';
  casCanvasReady.value = false;
  pipeline.stopRenderLoop();
  resetForSeek(props.transcoded);
  if (props.transcoded) {
    pipeline.destroy();
    pipeline = new VideoEffectPipeline();
    isBuffering.value = true;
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
  danmakuOverlayRef.value?.reset(clamped * 1000);
  emit('progress', Math.round(clamped * 1000), Math.round(effectiveDuration.value * 1000), props.streamId);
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
  const pos = effectiveCurrentTime.value;
  const total = effectiveDuration.value;
  const ms = Math.round(pos * 1000);
  emit('progress', ms, Math.round(total * 1000), props.streamId);
  if (
    props.skipOutroSeconds > 0 &&
    total > Math.max(15, props.skipOutroSeconds) &&
    hasRenderedFrame.value &&
    !isBuffering.value &&
    !v.paused &&
    !v.ended &&
    currentTime.value > 0.1 &&
    total - pos <= props.skipOutroSeconds &&
    props.episodeIndex + 1 < props.totalEpisodes
  ) {
    if (!props.transcoded) finishEpisode();
    else void confirmOutro();
  }
  danmakuOverlayRef.value?.feedAt(ms, activeSpeed.value);
}

function togglePlay() {
  const v = videoRef.value;
  if (!v) return;
  if (videoErrorText.value) { emit('retryPlayback', false, props.streamId); return; }
  if (v.ended) {
    seekToSeconds(0);
    if (props.transcoded) return;
  }
  if (v.paused) {
    void v.play().catch(() => {
      if (v === videoRef.value) failPlayback('播放失败，请重试');
    });
  } else {
    v.pause();
  }
}

/** 窗口隐藏至系统托盘时由父组件调用，确保后台静音暂停不继续跑转码。 */
function pausePlayback() {
  releaseBoost();
  const v = videoRef.value;
  if (v && !v.paused) v.pause();
}

function getCurrentPositionMs(): number {
  return Math.max(0, Math.round(effectiveCurrentTime.value * 1000));
}

defineExpose({ pausePlayback, getCurrentPositionMs });

function cycleSpeed() {
  const opts = [1, 1.25, 1.5, 2, 3, 0.75];
  const next = opts[(opts.indexOf(activeSpeed.value) + 1) % opts.length];
  activeSpeed.value = next;
  if (videoRef.value) videoRef.value.playbackRate = next;
  emit('update:speed', next);
}

function cycleCas() {
  const opts: CasLevel[] = ['off', 'light', 'standard'];
  emit('update:casLevel', opts[(opts.indexOf(props.casLevel) + 1) % opts.length]);
}

function cycleAudio() {
  const opts: AudioBoostLevel[] = ['off', 'soft', 'clear'];
  emit('update:audioLevel', opts[(opts.indexOf(props.audioLevel) + 1) % opts.length]);
}

function formatSec(sec: number): string {
  const s = Math.max(0, Math.floor(sec));
  const m = Math.floor(s / 60);
  const r = s % 60;
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
}

onBeforeUnmount(() => {
  pipeline.destroy();
  const v = videoRef.value;
  if (v) {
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
  min-height: 0;
  background: #000;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  container-type: inline-size;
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
.subtitle {
  position: absolute;
  bottom: 24%;
  z-index: 5;
  text-align: center;
  white-space: pre-line;
  color: white;
  font-size: clamp(16px, 2vw, 30px);
  background: #0009;
  pointer-events: none;
}
.top-overlay {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  z-index: 5;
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
  right: 26px;
  top: 38%;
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
.floating-lock-btn:hover,
.floating-lock-btn.hud-dim:hover {
  background: rgba(214, 51, 108, 0.92);
  border-color: var(--accent);
  opacity: 1;
}
.floating-lock-btn.locked {
  border-color: rgba(251, 114, 153, 0.65);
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
  color: #e8ecf5;
  font-size: 12px;
  cursor: pointer;
  padding: 2px 4px;
}
.mute-btn:hover {
  color: #ffffff;
  background: rgba(255, 255, 255, 0.12);
  border-radius: 4px;
}
.quality-pill-btn {
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.quality-pill-btn:hover:not(:disabled) {
  background: rgba(251, 114, 153, 0.38);
  border-color: rgba(251, 114, 153, 0.82);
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
  color: #ffffff;
  text-shadow: 0 1px 3px rgba(0, 0, 0, 0.65);
}
.quality-pill {
  background: rgba(251, 114, 153, 0.24);
  color: #ffd0de;
  border: 1px solid rgba(251, 114, 153, 0.52);
  border-radius: 6px;
  padding: 2px 8px;
  font-size: 11px;
}
.boost-toast {
  position: absolute;
  top: 64px;
  z-index: 5;
  background: rgba(15, 18, 28, 0.88);
  border: 1px solid var(--accent);
  color: #fff;
  padding: 6px 14px;
  border-radius: 20px;
  font-size: 13px;
}
.center-loading-pill {
  position: absolute;
  z-index: 5;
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
  border: 1px solid rgba(251, 114, 153, 0.5);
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
  color: #c4ccd9;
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
  z-index: 9;
  padding: 14px 16px 12px;
  background: linear-gradient(0deg, rgba(10, 12, 18, 0.92), transparent);
  transition: opacity 0.22s ease;
}
.theatre-wrap .btn:not(.btn-primary):not(.btn-reserved) {
  background: rgba(24, 27, 38, 0.78);
  border-color: rgba(255, 255, 255, 0.18);
  color: #f4f6fa;
}
.theatre-wrap .btn:not(.btn-primary):not(.btn-reserved):hover:not(:disabled) {
  background: rgba(42, 47, 64, 0.92);
  border-color: rgba(251, 114, 153, 0.65);
}
.theatre-wrap select.btn {
  color-scheme: dark;
}
.theatre-wrap select.btn option {
  background: #1a1d28;
  color: #f4f6fa;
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
  color: #e8ecf5;
  margin-left: 6px;
  font-variant-numeric: tabular-nums;
}
.vol-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: #e8ecf5;
}
.vol-wrap input {
  width: 68px;
}
.right-ctrls,
.left-ctrls,
.badge-group {
  flex-wrap: wrap;
}
.btn-reserved {
  background: rgba(52, 211, 153, 0.16);
  border-color: rgba(52, 211, 153, 0.48);
  color: #6ee7b7;
  cursor: default;
  opacity: 0.92;
}
@container (max-width: 620px) {
  .top-actions,
  .vol-wrap {
    display: none;
  }
  .btn {
    padding: 4px 6px;
    font-size: 12px;
  }
  .control-row {
    gap: 5px;
  }
}
</style>
