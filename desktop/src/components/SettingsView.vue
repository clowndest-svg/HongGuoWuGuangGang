<template>
  <!-- 系统设置、主题与播放偏好、账号与版本更新页面 -->
  <div class="page-scroll">
    <h2 class="page-heading">系统设置与版本更新</h2>

    <div class="card panel-card settings-card">
      <h3>红果账号与云端数据</h3>
      <p class="row-sub">
        {{
          account.signedIn
            ? `当前已登录：${account.nickname || '红果用户'}（收藏、观看历史与预约已开启云端同步）`
            : '当前未登录红果账号，收藏和观看历史将保存在本机'
        }}
      </p>
      <div class="row-actions settings-actions">
        <button v-if="!account.signedIn" class="btn btn-primary" @click="emit('openLogin')">扫码 / 短信登录</button>
        <template v-else>
          <button class="btn btn-primary" @click="emit('syncCloud')">立即同步云端数据</button>
          <button class="btn" :disabled="busy.has('logout')" @click="emit('logout')">退出登录</button>
        </template>
      </div>
    </div>

    <div class="card panel-card settings-card">
      <h3>界面主题与默认播放增强</h3>
      <div class="pref-row">
        <span class="pref-label">界面主题</span>
        <div class="row-actions">
          <button type="button" class="chip" :class="{ active: themeMode === 'light' }" @click="emit('update:themeMode', 'light')">
            <UiIcon name="sun" :size="14" />
            <span>经典亮白</span>
          </button>
          <button type="button" class="chip" :class="{ active: themeMode === 'dark' }" @click="emit('update:themeMode', 'dark')">
            <UiIcon name="moon" :size="14" />
            <span>深色暗夜</span>
          </button>
        </div>
      </div>
      <div class="pref-row">
        <span class="pref-label">CAS 画质锐化</span>
        <div class="row-actions">
          <button
            v-for="opt in casOptions"
            :key="opt.id"
            class="chip"
            :class="{ active: casLevel === opt.id }"
            @click="emit('update:casLevel', opt.id)"
          >{{ opt.label }}</button>
        </div>
      </div>
      <div class="pref-row">
        <span class="pref-label">人声对话增强</span>
        <div class="row-actions">
          <button
            v-for="opt in audioOptions"
            :key="opt.id"
            class="chip"
            :class="{ active: audioLevel === opt.id }"
            @click="emit('update:audioLevel', opt.id)"
          >{{ opt.label }}</button>
        </div>
      </div>
      <div class="pref-row">
        <span class="pref-label">默认开启弹幕</span>
        <div class="row-actions">
          <button class="chip" :class="{ active: danmakuEnabled }" @click="emit('update:danmakuEnabled', true)">开启</button>
          <button class="chip" :class="{ active: !danmakuEnabled }" @click="emit('update:danmakuEnabled', false)">关闭</button>
        </div>
      </div>
    </div>

    <div class="card panel-card">
      <h3>客户端与转码引擎状态</h3>
      <p class="row-sub tabular-nums">软件版本：红果短剧电脑版 v{{ appVersion }}（com.hongguotv.desktop）</p>
      <p class="row-sub">内置转码：{{ health.ffmpegOk ? `FFmpeg 已就绪 (${health.ffmpegVersion})` : '直连播放模式' }}</p>
      <p class="row-sub">更新通道：HTTPS 安全直连（RSA-2048 签名校验）</p>
      <div class="row-actions settings-actions">
        <button type="button" class="btn btn-accent-soft" @click="emit('checkUpdate')">检查服务器最新版本</button>
        <button v-if="updateStatus.status === 'available'" type="button" class="btn btn-primary" @click="emit('openUpdateModal')">
          立即更新 v{{ updateStatus.update?.versionName }}
        </button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { AudioBoostLevel, CasLevel } from '../composables/useWebGlCas';
import UiIcon from './UiIcon.vue';
import type { UpdateStatusState } from './UpdateModal.vue';

defineProps<{
  appVersion: string;
  account: { signedIn: boolean; nickname: string };
  health: { ffmpegOk: boolean; ffmpegVersion: string };
  updateStatus: UpdateStatusState;
  themeMode: 'light' | 'dark';
  casLevel: CasLevel;
  audioLevel: AudioBoostLevel;
  danmakuEnabled: boolean;
  busy: Set<string>;
}>();

const emit = defineEmits<{
  (e: 'openLogin'): void;
  (e: 'syncCloud'): void;
  (e: 'logout'): void;
  (e: 'checkUpdate'): void;
  (e: 'openUpdateModal'): void;
  (e: 'update:themeMode', mode: 'light' | 'dark'): void;
  (e: 'update:casLevel', level: CasLevel): void;
  (e: 'update:audioLevel', level: AudioBoostLevel): void;
  (e: 'update:danmakuEnabled', enabled: boolean): void;
}>();

const casOptions: Array<{ id: CasLevel; label: string }> = [
  { id: 'off', label: '关闭' },
  { id: 'light', label: '轻度' },
  { id: 'standard', label: '标准' },
];

const audioOptions: Array<{ id: AudioBoostLevel; label: string }> = [
  { id: 'off', label: '关闭' },
  { id: 'soft', label: '柔和' },
  { id: 'clear', label: '清晰' },
];
</script>

<style scoped>
.page-heading {
  margin-bottom: 12px;
}
.settings-card {
  margin-bottom: 12px;
}
.settings-actions {
  margin-top: 10px;
}
.pref-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 10px;
  margin-top: 10px;
  border-top: 1px solid var(--border);
  flex-wrap: wrap;
}
.pref-label {
  font-size: 13px;
  color: var(--text-sub);
  font-weight: 500;
}
</style>
