// SPDX-License-Identifier: GPL-3.0-only

import { computed, onBeforeUnmount, onMounted, ref, watch, type ComputedRef, type Ref } from 'vue';
import { parseSubtitleCues, stepVolumeFromKey } from '../utils/appState';

export type VideoFitMode = 'contain' | 'cover' | 'fill' | 'scale-down';
export interface SubtitleCue {
  start: number;
  end: number;
  text: string;
}

// 换源与重启时保留用户音量、静音、铺设模式和同集字幕。
function loadStoredVolume(): number {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem('hg-bili-volume') : null;
    if (raw !== null) {
      const parsed = Number(raw);
      if (Number.isFinite(parsed) && parsed >= 0 && parsed <= 1) return parsed;
    }
  } catch { /* ignore */ }
  return 0.85;
}

function loadStoredMuted(): boolean {
  try {
    return typeof localStorage !== 'undefined' && localStorage.getItem('hg-bili-muted') === '1';
  } catch { return false; }
}

function loadStoredFit(): VideoFitMode {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem('hg-bili-fit') : null;
    if (raw === 'contain' || raw === 'cover' || raw === 'fill' || raw === 'scale-down') return raw;
  } catch { /* ignore */ }
  return 'contain';
}

const persistedPrefs = {
  volume: loadStoredVolume(),
  muted: loadStoredMuted(),
  fit: loadStoredFit(),
  episode: '',
  cues: [] as SubtitleCue[],
};

export interface UseTheatreInputOptions {
  keyEpisode: string;
  containerRef: Ref<HTMLDivElement | null>;
  videoRef: Ref<HTMLVideoElement | null>;
  isPlaying: Ref<boolean>;
  isBuffering: Ref<boolean>;
  videoErrorText: Ref<string>;
  activeSpeed: Ref<number>;
  effectiveCurrentTime: ComputedRef<number>;
  syncText: Ref<string>;
  isLocked: () => boolean;
  isBlocked: () => boolean;
  hasOpenDrawer: () => boolean;
  closeAllDrawers: () => void;
  hideScrubberPreview: () => void;
  isDisposed: () => boolean;
  onLockChange: (locked: boolean) => void;
  onTogglePlay: () => void;
  onSeekTo: (targetSec: number) => void;
  onToggleFullscreen: () => void;
  onPrevEpisode: () => void;
  onNextEpisode: () => void;
  onAddBookmark: (positionMs: number) => void;
  onVisibilityReset: () => void;
}

/**
 * 统一管理影院播放器交互状态：本地音量/画面/字幕偏好、锁屏与控制栏显隐、
 * 键鼠快捷键、长按右方向键 2× 加速与滚轮切集。
 */
export function useTheatreInput(opts: UseTheatreInputOptions) {
  const volume = ref(persistedPrefs.volume);
  const isMuted = ref(persistedPrefs.muted);
  const fit = ref<VideoFitMode>(persistedPrefs.fit);
  const holdingBoost = ref(false);

  watch(fit, (value) => {
    persistedPrefs.fit = value;
    try { localStorage.setItem('hg-bili-fit', value); } catch { /* ignore */ }
  });
  watch(volume, (value) => {
    persistedPrefs.volume = value;
    try { localStorage.setItem('hg-bili-volume', String(value)); } catch { /* ignore */ }
  });
  watch(isMuted, (value) => {
    persistedPrefs.muted = value;
    try { localStorage.setItem('hg-bili-muted', value ? '1' : '0'); } catch { /* ignore */ }
  });

  // 同集切换源时沿用已载入的外挂字幕
  const subtitleVisible = ref(true);
  if (persistedPrefs.episode !== opts.keyEpisode) {
    persistedPrefs.episode = opts.keyEpisode;
    persistedPrefs.cues = [];
  }
  const cues = ref<SubtitleCue[]>(persistedPrefs.cues);
  const subtitleText = computed(() =>
    cues.value
      .filter(c => c.start <= opts.effectiveCurrentTime.value && c.end > opts.effectiveCurrentTime.value)
      .map(c => c.text)
      .join('\n'),
  );

  // 本地 WebVTT/SRT 只读取纯文本，不执行标记，始终按原片时间显示。
  async function loadVtt(event: Event) {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file) return;
    if (file.size > 2_000_000) { opts.syncText.value = '字幕文件过大'; return; }
    try {
      const text = await file.text();
      if (opts.isDisposed()) return;
      cues.value = persistedPrefs.cues = parseSubtitleCues(text);
      subtitleVisible.value = true;
      if (!cues.value.length) opts.syncText.value = '未识别 WebVTT 字幕';
    } catch {
      if (!opts.isDisposed()) opts.syncText.value = '字幕文件读取失败';
    }
  }

  // 控制栏显隐与锁屏 HUD
  const controlsVisible = ref(true);
  const lockHudVisible = ref(false);
  const lockHintVisible = ref(false);
  let controlsHideTimer = 0;
  let lockHudTimer = 0;
  let lockHintTimer = 0;
  let clickTimer = 0;
  let lastKeyDownRightAt = 0;
  let wheelDelta = 0;
  let lastWheel = -1000;
  let wheelAt = -1000;

  function scheduleControlsHide(delayMs = 3200) {
    clearTimeout(controlsHideTimer);
    if (
      opts.isLocked() ||
      !opts.isPlaying.value ||
      opts.isBuffering.value ||
      opts.videoErrorText.value ||
      opts.hasOpenDrawer() ||
      opts.isBlocked()
    ) {
      controlsVisible.value = true;
      return;
    }
    controlsHideTimer = window.setTimeout(() => {
      if (
        opts.isPlaying.value &&
        !opts.isBuffering.value &&
        !opts.videoErrorText.value &&
        !opts.hasOpenDrawer() &&
        !opts.isLocked()
      ) {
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

  function releaseBoost() {
    lastKeyDownRightAt = 0;
    holdingBoost.value = false;
    if (opts.videoRef.value) opts.videoRef.value.playbackRate = opts.activeSpeed.value;
  }

  function applyLockedUi(isLocked: boolean) {
    if (isLocked) {
      opts.closeAllDrawers();
      opts.hideScrubberPreview();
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

  function toggleLock() {
    const next = !opts.isLocked();
    opts.onLockChange(next);
    applyLockedUi(next);
  }

  watch(opts.isLocked, (isLocked) => {
    applyLockedUi(isLocked);
  });

  watch(opts.isBlocked, releaseBoost);

  watch([opts.isPlaying, opts.isBuffering, opts.videoErrorText], () => {
    if (!opts.isPlaying.value || opts.isBuffering.value || opts.videoErrorText.value) wakeControls(true);
    else scheduleControlsHide(3200);
  });

  function onVolumeChange(ev: Event) {
    const raw = Number((ev.target as HTMLInputElement).value);
    const val = Number(Math.min(1, Math.max(0, Number.isFinite(raw) ? raw : 0)).toFixed(2));
    volume.value = val;
    isMuted.value = val === 0;
    if (opts.videoRef.value) {
      opts.videoRef.value.volume = val;
      opts.videoRef.value.muted = isMuted.value;
    }
  }

  function toggleMute() {
    const v = opts.videoRef.value;
    isMuted.value = !isMuted.value;
    if (v) v.muted = isMuted.value;
    if (!isMuted.value && volume.value <= 0) {
      volume.value = 0.5;
      if (v) v.volume = 0.5;
    }
  }

  function toggleFullscreen() {
    if (opts.isLocked()) {
      bumpLockHud(true);
      return;
    }
    opts.onToggleFullscreen();
  }

  function surfaceClick() {
    opts.containerRef.value?.focus();
    if (opts.isLocked()) {
      bumpLockHud(true);
      return;
    }
    if (opts.hasOpenDrawer()) {
      opts.closeAllDrawers();
      scheduleControlsHide(3200);
      return;
    }
    wakeControls();
    clearTimeout(clickTimer);
    clickTimer = window.setTimeout(opts.onTogglePlay, 240);
  }

  function surfaceDoubleClick() {
    if (opts.isLocked()) {
      bumpLockHud(true);
      return;
    }
    clearTimeout(clickTimer);
    toggleFullscreen();
  }

  function interactive(ev: Event) {
    return (
      opts.isBlocked() ||
      (ev.target instanceof Element &&
        !!ev.target.closest(
          'input,button,select,textarea,a,label,[contenteditable],[role=dialog],.episode-drawer,.danmaku-drawer,.quality-drawer',
        ))
    );
  }

  function onWheel(ev: WheelEvent) {
    if (opts.isLocked() || opts.hasOpenDrawer()) return;
    const now = performance.now();
    if (interactive(ev) || now - lastWheel < 700) return;
    if (now - wheelAt > 180) wheelDelta = 0;
    wheelAt = now;
    wheelDelta += ev.deltaY * (ev.deltaMode ? 30 : 1);
    if (Math.abs(wheelDelta) < 80) return;
    lastWheel = now;
    if (wheelDelta > 0) opts.onNextEpisode();
    else opts.onPrevEpisode();
    wheelDelta = 0;
  }

  function onKeyDown(ev: KeyboardEvent) {
    const v = opts.videoRef.value;
    if (!v || interactive(ev) || ev.ctrlKey || ev.altKey || ev.metaKey || ev.isComposing) return;
    if (ev.code === 'KeyL' && !ev.repeat) {
      toggleLock();
      ev.preventDefault();
      return;
    }
    if (opts.isLocked()) return;
    if (ev.code === 'Escape' && opts.hasOpenDrawer()) {
      opts.closeAllDrawers();
      scheduleControlsHide(3200);
      ev.preventDefault();
      return;
    }
    if (ev.repeat && ev.code !== 'ArrowRight') return;
    switch (ev.code) {
      case 'Space':
      case 'KeyK':
        opts.onTogglePlay();
        break;
      case 'ArrowLeft':
        opts.onSeekTo(opts.effectiveCurrentTime.value - 5);
        break;
      case 'ArrowRight':
        if (!ev.repeat) lastKeyDownRightAt = performance.now();
        if (lastKeyDownRightAt && performance.now() - lastKeyDownRightAt > 260) {
          holdingBoost.value = true;
          v.playbackRate = 2;
        }
        break;
      case 'ArrowUp':
      case 'ArrowDown': {
        const next = stepVolumeFromKey(volume.value, isMuted.value, ev.code);
        volume.value = v.volume = next.volume;
        isMuted.value = v.muted = next.muted;
        break;
      }
      case 'KeyM':
        toggleMute();
        break;
      case 'KeyF':
        toggleFullscreen();
        break;
      case 'PageUp':
        opts.onPrevEpisode();
        break;
      case 'PageDown':
        opts.onNextEpisode();
        break;
      case 'KeyB':
        opts.onAddBookmark(Math.round(opts.effectiveCurrentTime.value * 1000));
        break;
      case 'KeyC':
        subtitleVisible.value = !subtitleVisible.value;
        break;
      default:
        return;
    }
    ev.preventDefault();
  }

  function onKeyUp(ev: KeyboardEvent) {
    if (opts.isLocked() || ev.code !== 'ArrowRight') return;
    if (lastKeyDownRightAt && !holdingBoost.value && !interactive(ev)) {
      opts.onSeekTo(opts.effectiveCurrentTime.value + 5);
    }
    releaseBoost();
  }

  function onVisibilityChange() {
    releaseBoost();
    opts.onVisibilityReset();
  }

  onMounted(() => {
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    window.addEventListener('blur', releaseBoost);
    window.addEventListener('focusin', releaseBoost);
    document.addEventListener('visibilitychange', onVisibilityChange);
  });

  onBeforeUnmount(() => {
    window.removeEventListener('keydown', onKeyDown);
    window.removeEventListener('keyup', onKeyUp);
    window.removeEventListener('blur', releaseBoost);
    window.removeEventListener('focusin', releaseBoost);
    document.removeEventListener('visibilitychange', onVisibilityChange);
    clearTimeout(clickTimer);
    clearTimeout(controlsHideTimer);
    clearTimeout(lockHudTimer);
    clearTimeout(lockHintTimer);
  });

  return {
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
  };
}
