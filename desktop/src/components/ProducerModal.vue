<template>
  <!-- 出品方及其关联作品弹窗 -->
  <div v-if="visible" role="dialog" aria-modal="true" aria-labelledby="producer-modal-title" class="modal-mask" @click.self="emit('close')">
    <div class="modal card">
      <div class="modal-head">
        <h3 id="producer-modal-title">出品方：{{ name }}</h3>
        <button type="button" class="win-btn" aria-label="关闭出品方弹窗" @click="emit('close')">
          <UiIcon name="close" :size="15" />
        </button>
      </div>
      <div class="row-list producer-works-list">
        <button
          v-for="w in works"
          :key="w.id"
          type="button"
          class="row-card producer-work-card"
          @click="onSelectWork(w)"
        >
          <div class="row-title">{{ w.title }}</div>
          <div class="row-sub">{{ w.badge || '—' }}</div>
        </button>
      </div>
      <div class="modal-foot">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { SeriesItem } from '../api/bridge';
import UiIcon from './UiIcon.vue';

defineProps<{
  visible: boolean;
  name: string;
  works: SeriesItem[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'selectWork', work: SeriesItem): void;
}>();

function onSelectWork(work: SeriesItem) {
  emit('close');
  emit('selectWork', work);
}
</script>

<style scoped>
.producer-works-list {
  max-height: 360px;
  overflow-y: auto;
  margin: 10px 0;
}
.producer-work-card {
  width: 100%;
  text-align: left;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  color: var(--text-main);
  cursor: pointer;
}
.producer-work-card:hover {
  border-color: var(--accent-ink);
}
</style>
