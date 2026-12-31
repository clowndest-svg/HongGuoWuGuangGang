<template>
  <!-- 自动更新弹窗（检查、新版本提示、下载进度与错误重试） -->
  <div v-if="visible" role="dialog" aria-modal="true" aria-labelledby="update-modal-title" class="modal-mask" @click.self="emit('close')">
    <div class="modal card">
      <div class="modal-head">
        <h3 id="update-modal-title">{{ modalTitle }}</h3>
        <button type="button" class="win-btn" aria-label="关闭更新弹窗" @click="emit('close')">
          <UiIcon name="close" :size="15" />
        </button>
      </div>
      <p class="row-sub update-notes">{{ updateStatus.update?.notes || updateStatus.message }}</p>
      <div v-if="updateStatus.status === 'downloading'" class="update-progress-track">
        <div class="update-progress-fill" :style="{ width: `${updateStatus.progress ?? 0}%` }" />
      </div>
      <div class="modal-foot">
        <button
          v-if="(updateStatus.status === 'available' || updateStatus.status === 'error') && updateStatus.update"
          class="btn btn-primary"
          @click="emit('install')"
        >
          {{ updateStatus.status === 'error' ? '重试下载并安装' : '立即下载并安装' }}
        </button>
        <button v-if="updateStatus.status === 'error'" class="btn" @click="emit('checkManual')">重新检查更新</button>
        <button class="btn" @click="emit('close')">稍后</button>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
export interface UpdateStatusState {
  status: 'checking' | 'available' | 'latest' | 'downloading' | 'ready' | 'error';
  message: string;
  progress: number;
  update?: {
    versionCode: number;
    versionName: string;
    notes: string;
    size: number;
  };
}
</script>

<script setup lang="ts">
import { computed } from 'vue';
import UiIcon from './UiIcon.vue';

const props = defineProps<{
  visible: boolean;
  updateStatus: UpdateStatusState;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'install'): void;
  (e: 'checkManual'): void;
}>();

const modalTitle = computed(() => {
  switch (props.updateStatus.status) {
    case 'error':
      return '更新失败';
    case 'checking':
      return '正在检查更新';
    case 'downloading':
      return '正在下载更新';
    default:
      return `发现新版本 v${props.updateStatus.update?.versionName ?? ''}`;
  }
});
</script>

<style scoped>
.update-notes {
  margin: 10px 0;
  white-space: pre-wrap;
  line-height: 1.6;
}
.update-progress-track {
  height: 6px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: 999px;
  overflow: hidden;
  margin-bottom: 10px;
}
.update-progress-fill {
  height: 100%;
  background: linear-gradient(90deg, var(--accent-ink) 0%, var(--bili-blue) 100%);
  border-radius: 999px;
  transition: width 0.2s ease;
}
</style>
