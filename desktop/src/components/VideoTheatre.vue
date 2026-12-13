<template>
  <div
    ref="containerRef"
    class="theatre-wrap"
    tabindex="-1"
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
        <button class="btn" @click="emit('retryPlayback', true, streamId)">强制兼容转码</button>
      </div>
    </div>
    <div v-else-if="isBuffering" class="center-loading-pill">
      {{ transcoded ? '正在极速加载转码画面…' : '正在缓冲高清视频流…' }}
    </div>

    <div v-if="subtitleVisible && subtitleText" class="subtitle">{{ subtitleText }}</div>
    <!-- 定时弹幕叠加层 -->
    <div v-if="danmakuEnabled" class="danmaku-layer">
      <div
        v-for="item in activeDanmaku"
        :key="item.uid"
        class="danmaku-item"
        :style="{ top: `${18 + item.lane * 30}px`, animationPlayState: isPlaying && !isBuffering ? 'running' : 'paused', animationDuration: (6 / activeSpeed) + 's' }"
        @animationend="removeComment(item.uid)"
      >
        {{ item.text }}
      </div>
    </div>

    <!-- 顶部浮层信息 & 下一季一键预约提醒 -->
    <div class="top-overlay">
      <div class="badge-group">
        <span class="title-pill">{{ seriesTitle }} · 第 {{ episodeIndex + 1 }}/{{ totalEpisodes }} 集</span>
        <span v-if="activeTierLabel" class="quality-pill">{{ activeTierLabel }}</span>
        <span class="quality-pill">{{ transcoded ? '转码' : '直出' }} · {{ syncText }}</span>
        <span v-if="speedOverride > 1.01" class="quality-pill">{{ speedOverride }}×</span>
      </div>
      <div class="top-actions">
        <button
          v-if="nextUpcomingTitle"
          class="btn btn-primary"
          @click="emit('reserveUpcoming')"
        >
          预约下一季：{{ nextUpcomingTitle }}
        </button>
        <button class="btn" @click="emit('castToTv')">一键投屏电视</button>
      </div>
    </div>

    <!-- 中央倍速提示 -->
    <div v-if="holdingBoost" class="boost-toast">2.0× 快放中（松开右方向键恢复）</div>

    <!-- 底部控制栏与雪碧图预览 -->
    <div class="bottom-overlay">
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
          <button class="btn" @click="cycleCas">CAS {{ casLabel }}</button>
          <button class="btn" @click="cycleAudio">人声 {{ audioLabel }}</button>
          <button class="btn" @click="emit('addBookmark', Math.floor(effectiveCurrentTime * 1000), streamId)">书签</button>
          <label class="vol-wrap">
            <span>音量</span>
            <input
              type="range"
              min="0"
              max="1"
              step="0.05"
              :value="volume"
              @input="onVolumeChange"
            />
          </label>
          <button class="btn" @click="toggleFullscreen">全屏</button>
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
import type { DanmakuItem, VideoThumbsInfo, OpenedPlaySession } from '../api/bridge';
import { AudioBoostLevel, CasLevel, VideoEffectPipeline } from '../composables/useWebGlCas';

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
}>();

const emit = defineEmits<{
  (e: 'ended', id: string): void;
  (e: 'prevEpisode'): void;
  (e: 'nextEpisode'): void;
  (e: 'update:casLevel', v: CasLevel): void;
  (e: 'update:audioLevel', v: AudioBoostLevel): void;
  (e: 'update:speed', v: number): void;
  (e: 'progress', positionMs: number, durationMs: number, id: string): void;
  (e: 'addBookmark', positionMs: number, id: string): void;
  (e: 'castToTv'): void;
  (e: 'reserveUpcoming'): void;
  (e: 'playbackError', currentPositionMs: number, id: string): void;
  (e: 'retryPlayback', forceTranscode: boolean, id: string): void;
}>();

const containerRef = ref<HTMLDivElement | null>(null);
const videoRef = ref<HTMLVideoElement | null>(null);
const canvasRef = ref<HTMLCanvasElement | null>(null);
const progressRef = ref<HTMLDivElement | null>(null);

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
const activeSpeed = ref(props.speedOverride || 1.0);
const holdingBoost = ref(false);
const outroTriggered = ref(false);
let appliedInitialOffset = props.transcoded;
const fit = ref(preferences.fit);
watch(fit, value => { preferences.fit = value; });
watch(volume, value => { preferences.volume = value; });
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

interface FloatingDanmaku {
  uid: string;
  text: string;
  lane: number;
}
const activeDanmaku = ref<FloatingDanmaku[]>([]);
let cursor = 0, lane = 0;
function resetComments() {
  activeDanmaku.value = [];
  cursor = danmakuIndex(props.danmaku, effectiveCurrentTime.value * 1000 - 300);
}
function removeComment(id: string) {
  const index = activeDanmaku.value.findIndex(row => row.uid === id);
  if (index >= 0) activeDanmaku.value.splice(index, 1);
}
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
  emit('playbackError', pos, props.streamId);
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
  while (cursor < props.danmaku.length && props.danmaku[cursor].timeMS <= ms + 200) {
    const d = props.danmaku[cursor++];
    if (d.timeMS >= ms - 800 && activeDanmaku.value.length < 16)
      activeDanmaku.value.push({ uid: d.id, text: d.text, lane: lane++ % 4 });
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
  if (videoRef.value) videoRef.value.volume = val;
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
  clearTimeout(clickTimer);
  clickTimer = window.setTimeout(togglePlay, 240);
}
function surfaceDoubleClick() {
  clearTimeout(clickTimer);
  toggleFullscreen();
}

function interactive(ev: Event) {
  return props.blocked || (ev.target instanceof Element &&
    !!ev.target.closest('input,button,select,textarea,a,label,[contenteditable],[role=dialog]'));
}

function onWheel(ev: WheelEvent) {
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
  const el = containerRef.value;
  if (!el) return;
  if (!document.fullscreenElement) void el.requestFullscreen();
  else void document.exitFullscreen();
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
      break;
    case 'KeyM': v.muted = !v.muted; break;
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
  if (ev.code !== 'ArrowRight') return;
  if (lastKeyDownRightAt && !holdingBoost.value && !interactive(ev)) seekToSeconds(effectiveCurrentTime.value + 5);
  releaseBoost();
}
function visibility() {
  releaseBoost();
  lastFrame = performance.now();
  driftStart = 0;
}
onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  window.addEventListener('keyup', onKeyUp);
  window.addEventListener('blur', releaseBoost);
  window.addEventListener('focusin', releaseBoost);
  document.addEventListener('visibilitychange', visibility);
  monitorFrames();
  watchdog = window.setInterval(() => void checkPlayback('watch'), 1000);
});

onBeforeUnmount(() => {
  disposed = true;
  window.removeEventListener('keydown', onKeyDown);
  window.removeEventListener('keyup', onKeyUp);
  window.removeEventListener('blur', releaseBoost);
  window.removeEventListener('focusin', releaseBoost);
  document.removeEventListener('visibilitychange', visibility);
  clearTimeout(clickTimer);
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
  from { transform: translateX(0); }
  to { transform: translateX(calc(-100cqw - 100%)); }
}
.danmaku-layer { container-type: inline-size; }
.danmaku-item {
  left: 100%;
  animation: fly 6s linear forwards;
  position: absolute;
  color: #fff;
  font-size: 16px;
  font-weight: 500;
  white-space: nowrap;
  text-shadow: 0 1px 4px rgba(0, 0, 0, 0.9);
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
.theatre-wrap { min-height: 0; container-type: inline-size; }
@container (max-width: 620px) {
  .top-actions, .vol-wrap { display: none; }
  .btn { padding: 4px 6px; font-size: 12px; }
  .control-row { gap: 5px; }
}
</style>
