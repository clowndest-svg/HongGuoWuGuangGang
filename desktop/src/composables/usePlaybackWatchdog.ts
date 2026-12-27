// SPDX-License-Identifier: GPL-3.0-only

import { onBeforeUnmount, onMounted, watch, type ComputedRef, type Ref } from 'vue';
import { bridgeApi, BridgeError, completedPlayback } from '../api/bridge';

export interface UsePlaybackWatchdogOptions {
  videoRef: Ref<HTMLVideoElement | null>;
  streamId: () => string;
  transcoded: () => boolean;
  initialPositionMs: () => number;
  transcodeSeekNonce: Ref<number>;
  hasRenderedFrame: Ref<boolean>;
  isPlaying: Ref<boolean>;
  isBuffering: Ref<boolean>;
  videoErrorText: Ref<string>;
  outroTriggered: Ref<boolean>;
  currentTime: Ref<number>;
  effectiveCurrentTime: ComputedRef<number>;
  effectiveDuration: ComputedRef<number>;
  syncText: Ref<string>;
  getAppliedInitialOffset: () => boolean;
  onEmitPlaybackError: (positionMs: number, detail: string) => void;
  onEmitEnded: () => void;
}

/**
 * 统一管理播放器首帧/卡顿看门狗、媒体时钟偏移监测、转码状态轮询以及片尾完播确认。
 */
export function usePlaybackWatchdog(opts: UsePlaybackWatchdogOptions) {
  let disposed = false;
  let checking = false;
  let paused = false;
  let checkingOutro = false;
  let frameCallback = 0;
  let watchdog = 0;
  let lastFrame = 0;
  let lastStatus = 0;
  let driftStart = 0;

  function failPlayback(detail: string) {
    if (disposed || opts.videoErrorText.value || opts.outroTriggered.value) return;
    driftStart = 0;
    opts.videoErrorText.value = detail;
    opts.isBuffering.value = false;
    opts.videoRef.value?.pause();
    const pos = opts.getAppliedInitialOffset()
      ? Math.round(opts.effectiveCurrentTime.value * 1000)
      : opts.initialPositionMs();
    opts.onEmitPlaybackError(pos, detail);
  }

  function finishEpisode() {
    if (opts.outroTriggered.value || opts.videoErrorText.value) return;
    opts.outroTriggered.value = true;
    opts.onEmitEnded();
  }

  function monitorFrames() {
    const v = opts.videoRef.value;
    if (!v) return;
    lastFrame = performance.now();
    const generation = opts.transcodeSeekNonce.value;
    const frame = (now: number, meta: VideoFrameCallbackMetadata) => {
      if (disposed || v !== opts.videoRef.value || generation !== opts.transcodeSeekNonce.value) return;
      if (
        v.videoWidth > 0 &&
        v.videoHeight > 0 &&
        !v.seeking &&
        !v.paused &&
        !opts.isBuffering.value &&
        !document.hidden
      ) {
        lastFrame = now;
        opts.hasRenderedFrame.value = true;
        // 媒体时钟差是展示延迟指标，不等同于音频硬件输出时间。
        const delta = Math.abs(v.currentTime - meta.mediaTime);
        if (delta > 0.5 * v.playbackRate) {
          driftStart ||= now;
          if (now - driftStart > 3000) {
            failPlayback('画面持续偏离媒体时钟，请重试');
            return;
          }
        } else {
          driftStart = 0;
        }
        opts.syncText.value = driftStart ? '画面延迟' : '画面跟随媒体时钟';
      } else if (v.paused || opts.isBuffering.value || v.seeking || document.hidden) {
        driftStart = 0;
      }
      frameCallback = v.requestVideoFrameCallback(frame);
    };
    frameCallback = v.requestVideoFrameCallback(frame);
  }

  async function checkPlayback(reason: 'watch' | 'ended' | 'error') {
    const v = opts.videoRef.value;
    if (disposed || !v || opts.videoErrorText.value || opts.outroTriggered.value) return;
    const nonce = opts.transcodeSeekNonce.value;
    const sid = opts.streamId();
    const valid = () => !disposed && nonce === opts.transcodeSeekNonce.value && v === opts.videoRef.value;
    const now = performance.now();
    if (reason === 'watch') {
      if (paused || document.hidden) return;
      if (now - lastFrame > (opts.hasRenderedFrame.value ? 8000 : 15000)) {
        failPlayback(v.videoWidth ? '画面输出超时，请重试' : '未解码出有效画面');
        return;
      }
      if (checking || !opts.transcoded() || now - lastStatus < 4000) return;
      lastStatus = now;
      checking = true;
    }
    try {
      const status = opts.transcoded() ? await bridgeApi.getPlayStatus(sid) : undefined;
      if (!valid() || opts.videoErrorText.value) return;
      if (status && (status.streamId !== sid || status.generation !== nonce)) {
        if (reason !== 'watch') failPlayback('转码定位未完成，请重试');
        return;
      }
      if (status?.failure) return failPlayback(new BridgeError(status.failure).message);
      if (status?.state === 'failed' || status?.state === 'cancelled') return failPlayback('转码中断，请重试');
      if (reason === 'error') return failPlayback('媒体加载或解码失败，错误码 ' + (v.error?.code ?? '未知'));
      if (reason === 'ended' && v.ended && !v.seeking) {
        opts.currentTime.value = v.currentTime;
        if (!completedPlayback(opts.hasRenderedFrame.value, opts.effectiveCurrentTime.value, opts.effectiveDuration.value, status)) {
          return failPlayback('播放流提前结束或未输出画面，请重试');
        }
        finishEpisode();
      }
    } catch (err) {
      if (valid() && (reason !== 'watch' || err instanceof BridgeError)) {
        failPlayback(err instanceof BridgeError ? err.message : '无法确认转码状态，请重试');
      }
    } finally {
      if (valid() && reason === 'watch') checking = false;
    }
  }

  async function confirmOutro() {
    if (checkingOutro) return;
    const generation = opts.transcodeSeekNonce.value;
    const sid = opts.streamId();
    checkingOutro = true;
    try {
      const status = await bridgeApi.getPlayStatus(sid);
      if (
        disposed ||
        generation !== opts.transcodeSeekNonce.value ||
        status.generation !== generation ||
        status.streamId !== sid ||
        !opts.hasRenderedFrame.value ||
        opts.videoRef.value?.seeking
      ) return;
      if (status.failure) failPlayback(new BridgeError(status.failure).message);
      else if (status.state === 'streaming' || status.state === 'completed') finishEpisode();
    } catch {
      // 无法确认状态时继续播放，交由自然结束事件再次验证。
    } finally {
      checkingOutro = false;
    }
  }

  function resetForSeek(cancelFrameCb: boolean) {
    lastFrame = performance.now();
    driftStart = 0;
    if (cancelFrameCb) {
      opts.videoRef.value?.cancelVideoFrameCallback(frameCallback);
      checking = false;
      paused = false;
    }
  }

  function resetOnVisibility() {
    lastFrame = performance.now();
    driftStart = 0;
  }

  function onPause(ev: Event) {
    if (ev.target !== opts.videoRef.value) return;
    paused = true;
    opts.isPlaying.value = false;
  }

  function onVideoPlay(ev: Event) {
    if (ev.target !== opts.videoRef.value) return;
    paused = false;
    lastFrame = performance.now();
    opts.isPlaying.value = true;
  }

  function onVideoPlaying(ev: Event) {
    if (ev.target !== opts.videoRef.value) return;
    opts.isPlaying.value = true;
    opts.isBuffering.value = false;
  }

  function onVideoEnded(ev: Event) {
    if (ev.target === opts.videoRef.value) void checkPlayback('ended');
  }

  function onVideoError(ev: Event) {
    if (ev.target === opts.videoRef.value) void checkPlayback('error');
  }

  watch(opts.transcodeSeekNonce, monitorFrames, { flush: 'post' });

  onMounted(() => {
    monitorFrames();
    watchdog = window.setInterval(() => void checkPlayback('watch'), 1000);
  });

  onBeforeUnmount(() => {
    disposed = true;
    clearInterval(watchdog);
    opts.videoRef.value?.cancelVideoFrameCallback(frameCallback);
  });

  return {
    isDisposed: () => disposed,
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
  };
}
