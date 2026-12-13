// SPDX-License-Identifier: GPL-3.0-only

export type CasLevel = 'off' | 'light' | 'standard';
export type AudioBoostLevel = 'off' | 'soft' | 'clear';

/**
 * 桌面端 WebGL2 对比度自适应锐化（CAS）实时渲染器与 Web Audio 人声增益控制器。
 */
export class VideoEffectPipeline {
  private gl: WebGL2RenderingContext | null = null;
  private program: WebGLProgram | null = null;
  private texture: WebGLTexture | null = null;
  private buffer: WebGLBuffer | null = null;
  private texel: WebGLUniformLocation | null = null;
  private strength: WebGLUniformLocation | null = null;
  private stop?: () => void;
  private width = 0;
  private height = 0;
  private sharpness = 0;

  private audioCtx: AudioContext | null = null;
  private sourceNode: MediaElementAudioSourceNode | null = null;
  private vocalFilter: BiquadFilterNode | null = null;
  private gainNode: GainNode | null = null;

  private resetGlResources(): void {
    this.gl?.deleteBuffer(this.buffer);
    this.gl?.deleteTexture(this.texture);
    this.gl?.deleteProgram(this.program);
    this.width = this.height = 0;
    this.texel = this.strength = this.buffer = null;
    this.gl = null;
    this.program = null;
    this.texture = null;
  }

  initGl(canvas: HTMLCanvasElement): boolean {
    this.resetGlResources();
    const gl = canvas.getContext('webgl2', { alpha: false, preserveDrawingBuffer: false });
    if (!gl) return false;

    const vsSrc = `#version 300 es
      in vec2 aPos;
      out vec2 vUv;
      void main() {
        vUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
        gl_Position = vec4(aPos, 0.0, 1.0);
      }`;
    const fsSrc = `#version 300 es
      precision mediump float;
      uniform sampler2D uTex;
      uniform vec2 uTexel;
      uniform float uSharpness;
      in vec2 vUv;
      out vec4 fragColor;
      void main() {
        vec4 c = texture(uTex, vUv);
        vec3 n = texture(uTex, vUv + vec2(0.0, -uTexel.y)).rgb;
        vec3 s = texture(uTex, vUv + vec2(0.0, uTexel.y)).rgb;
        vec3 w = texture(uTex, vUv + vec2(-uTexel.x, 0.0)).rgb;
        vec3 e = texture(uTex, vUv + vec2(uTexel.x, 0.0)).rgb;
        vec3 mn = min(c.rgb, min(min(n, s), min(w, e)));
        vec3 mx = max(c.rgb, max(max(n, s), max(w, e)));
        vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(0.001)), 0.0, 1.0);
        vec3 lw = sqrt(amp) * (-0.18 * uSharpness);
        vec3 outRgb = (c.rgb + (n + s + w + e) * lw) / (1.0 + 4.0 * lw);
        fragColor = vec4(clamp(outRgb, 0.0, 1.0), c.a);
      }`;

    const vs = this.compileShader(gl, gl.VERTEX_SHADER, vsSrc);
    const fs = this.compileShader(gl, gl.FRAGMENT_SHADER, fsSrc);
    if (!vs || !fs) {
      if (vs) gl.deleteShader(vs);
      if (fs) gl.deleteShader(fs);
      return false;
    }

    const prog = gl.createProgram();
    if (!prog) {
      gl.deleteShader(vs);
      gl.deleteShader(fs);
      return false;
    }
    gl.attachShader(prog, vs);
    gl.attachShader(prog, fs);
    gl.linkProgram(prog);
    gl.deleteShader(vs);
    gl.deleteShader(fs);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      gl.deleteProgram(prog);
      return false;
    }

    const buf = gl.createBuffer();
    const loc = gl.getAttribLocation(prog, 'aPos');
    if (!buf || loc < 0) {
      if (buf) gl.deleteBuffer(buf);
      gl.deleteProgram(prog);
      return false;
    }
    gl.bindBuffer(gl.ARRAY_BUFFER, buf);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(loc);
    gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);

    const tex = gl.createTexture();
    if (!tex) {
      gl.deleteBuffer(buf);
      gl.deleteProgram(prog);
      return false;
    }
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

    this.gl = gl;
    this.program = prog;
    this.texture = tex;
    this.buffer = buf;
    gl.useProgram(prog);
    this.texel = gl.getUniformLocation(prog, 'uTexel');
    this.strength = gl.getUniformLocation(prog, 'uSharpness');
    gl.uniform1i(gl.getUniformLocation(prog, 'uTex'), 0);
    return true;
  }

  private compileShader(gl: WebGL2RenderingContext, type: number, src: string): WebGLShader | null {
    const s = gl.createShader(type);
    if (!s) return null;
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) {
      gl.deleteShader(s);
      return null;
    }
    return s;
  }

  setCasLevel(
    level: CasLevel,
    video: HTMLVideoElement | null,
    canvas: HTMLCanvasElement | null,
    onFallback?: () => void,
    onFrameRendered?: () => void,
  ): boolean {
    this.sharpness = level === 'standard' ? 0.65 : level === 'light' ? 0.35 : 0;
    this.stopRenderLoop();
    if (this.sharpness <= 0 || !video || !canvas) return false;
    try {
      if ((!this.gl || !this.program || !this.texture) && !this.initGl(canvas)) {
        this.resetGlResources();
        onFallback?.();
        return false;
      }
    } catch {
      this.resetGlResources();
      onFallback?.();
      return false;
    }

    let notified = false, active = true, frame = 0, raf = 0, last = -1;
    const cancel = () => {
      if (frame) video.cancelVideoFrameCallback(frame);
      if (raf) cancelAnimationFrame(raf);
      frame = raf = 0;
    };
    const fallback = () => {
      this.stopRenderLoop();
      this.resetGlResources();
      onFallback?.();
    };
    const draw = () => {
      const gl = this.gl;
      if (!active || document.hidden || !gl || video.readyState < 2 || !video.videoWidth || !video.videoHeight) return;
      try {
        const resize = this.width !== video.videoWidth || this.height !== video.videoHeight;
        if (resize) {
          this.width = canvas.width = video.videoWidth;
          this.height = canvas.height = video.videoHeight;
          gl.viewport(0, 0, this.width, this.height);
          gl.uniform2f(this.texel, 1 / this.width, 1 / this.height);
          gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, video);
        } else {
          gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, gl.RGBA, gl.UNSIGNED_BYTE, video);
        }
        gl.uniform1f(this.strength, this.sharpness);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
        if ((!notified || resize) && gl.getError() !== gl.NO_ERROR) return fallback();
        if (!notified) {
          notified = true;
          onFrameRendered?.();
        }
      } catch { fallback(); }
    };
    // 帧回调只在有新帧时执行，旧运行时退回到解码帧计数。
    const schedule = () => {
      if (!active || document.hidden || video.paused || video.ended || frame || raf) return;
      if (typeof video.requestVideoFrameCallback === 'function') {
        frame = video.requestVideoFrameCallback((_now, meta) => {
          frame = 0;
          if (meta.presentedFrames !== last) { last = meta.presentedFrames; draw(); }
          schedule();
        });
      } else {
        raf = requestAnimationFrame(() => {
          raf = 0;
          const count = video.getVideoPlaybackQuality().totalVideoFrames;
          if (count !== last) { last = count; draw(); }
          schedule();
        });
      }
    };
    const refresh = () => {
      cancel();
      if (document.hidden) return;
      if (video.paused) draw();
      else schedule();
    };
    const lost = (event: Event) => {
      event.preventDefault();
      fallback();
    };
    // 丢失后回到原生画面，恢复后用户再开启时重新编译资源。
    canvas.addEventListener('webglcontextlost', lost);
    video.addEventListener('playing', schedule);
    video.addEventListener('pause', cancel);
    video.addEventListener('seeked', refresh);
    document.addEventListener('visibilitychange', refresh);
    this.stop = () => {
      active = false;
      cancel();
      canvas.removeEventListener('webglcontextlost', lost);
      video.removeEventListener('playing', schedule);
      video.removeEventListener('pause', cancel);
      video.removeEventListener('seeked', refresh);
      document.removeEventListener('visibilitychange', refresh);
    };
    refresh();
    return active;
  }

  stopRenderLoop(): void {
    this.stop?.();
    this.stop = undefined;
  }

  applyAudioBoost(video: HTMLVideoElement, level: AudioBoostLevel): void {
    try {
      if (!this.audioCtx && level === 'off') return;
      if (!this.audioCtx) {
        this.audioCtx = new AudioContext();
        this.sourceNode = this.audioCtx.createMediaElementSource(video);
        this.vocalFilter = this.audioCtx.createBiquadFilter();
        this.vocalFilter.type = 'peaking';
        this.vocalFilter.frequency.value = 2400;
        this.vocalFilter.Q.value = 1.1;
        this.gainNode = this.audioCtx.createGain();
        const compressor = this.audioCtx.createDynamicsCompressor();

        this.vocalFilter.connect(this.gainNode);
        this.gainNode.connect(compressor);
        compressor.connect(this.audioCtx.destination);
      }
      if (this.audioCtx.state === 'suspended') {
        void this.audioCtx.resume();
      }
      if (this.vocalFilter && this.gainNode) {
        this.sourceNode?.disconnect();
        if (level === 'off') {
          this.sourceNode?.connect(this.audioCtx.destination);
          return;
        }
        this.sourceNode?.connect(this.vocalFilter);
        if (level === 'soft') {
          this.vocalFilter.gain.value = 3.5;
          this.gainNode.gain.value = 1.25;
        } else {
          this.vocalFilter.gain.value = 6.5;
          this.gainNode.gain.value = 1.55;
        }
      }
    } catch {
      if (this.sourceNode && this.audioCtx) {
        this.sourceNode.disconnect();
        this.sourceNode.connect(this.audioCtx.destination);
      }
    }
  }

  destroy(): void {
    this.stopRenderLoop();
    this.resetGlResources();
    this.sourceNode?.disconnect();
    if (this.audioCtx) {
      void this.audioCtx.close().catch(() => undefined);
      this.audioCtx = null;
    }
  }
}
