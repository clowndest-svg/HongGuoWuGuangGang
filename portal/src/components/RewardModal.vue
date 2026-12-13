<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { PortalSiteConfig } from '../types/portal';

const props = defineProps<{
  visible: boolean;
  site: PortalSiteConfig;
  triggerSource: 'download' | 'manual';
  downloadedLabel?: string;
  suppressAutoPrompt: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'update:suppressAutoPrompt', val: boolean): void;
}>();

const qrLoadFailed = ref(false);

watch(
  () => props.visible,
  (val) => {
    if (val) qrLoadFailed.value = false;
  },
);

const heading = computed(() =>
  props.triggerSource === 'download'
    ? `已开始免费下载${props.downloadedLabel ? `（${props.downloadedLabel}）` : ''}`
    : props.site.reward.title,
);
</script>

<template>
  <div v-if="visible" class="modal-mask" @click.self="emit('close')">
    <div class="modal-box" role="dialog" aria-modal="true" aria-labelledby="reward-title">
      <div class="reward-head">
        <span class="badge badge-green">完全免费 · 打赏自愿不强制</span>
        <button class="close-btn" type="button" aria-label="关闭打赏窗口" @click="emit('close')">✕</button>
      </div>

      <h3 id="reward-title" class="reward-title">{{ heading }}</h3>
      <p class="reward-sub">{{ site.reward.subtitle }}</p>

      <div class="qr-card">
        <img
          v-if="!qrLoadFailed"
          :src="site.reward.qrImageUrl"
          alt="微信友情打赏收款码"
          class="qr-img"
          @error="qrLoadFailed = true"
        />
        <div v-else class="qr-fallback">
          <div style="font-size: 15px; font-weight: 600; color: #e2e8f0">长期微信收款码加载中</div>
          <p style="font-size: 12px; color: #94a3b8; margin-top: 6px">
            软件本身永久免费使用，您可直接关闭本弹窗，浏览器下载不受任何影响。
          </p>
        </div>
        <div class="qr-caption">微信扫一扫 · 心意随意，零压力</div>
      </div>

      <p class="reward-notice">
        {{ triggerSource === 'download' ? site.reward.notice : '温馨提示：本站全部软件免费下载使用，打赏完全自愿，无任何限制。' }}
      </p>

      <div class="reward-foot">
        <label class="checkbox-label">
          <input
            type="checkbox"
            :checked="suppressAutoPrompt"
            @change="emit('update:suppressAutoPrompt', ($event.target as HTMLInputElement).checked)"
          />
          <span>下次点击下载时不再自动弹出</span>
        </label>
        <button class="btn btn-primary" type="button" @click="emit('close')">免费继续使用</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.reward-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.close-btn {
  background: transparent;
  border: none;
  color: var(--text-muted);
  font-size: 18px;
  padding: 2px 6px;
}
.close-btn:hover {
  color: var(--text);
}
.reward-title {
  margin-top: 12px;
  font-size: 19px;
  font-weight: 700;
  color: var(--text);
}
.reward-sub {
  margin-top: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}
.qr-card {
  margin-top: 16px;
  padding: 14px;
  background: #0e131c;
  border: 1px solid var(--border);
  border-radius: 14px;
  display: flex;
  flex-direction: column;
  align-items: center;
}
.qr-img {
  width: 220px;
  max-width: 100%;
  border-radius: 10px;
  background: #fff;
  object-fit: contain;
}
.qr-fallback {
  padding: 28px 16px;
  text-align: center;
}
.qr-caption {
  margin-top: 10px;
  font-size: 12px;
  color: #6ee7b7;
  font-weight: 500;
}
.reward-notice {
  margin-top: 12px;
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
}
.reward-foot {
  margin-top: 16px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.checkbox-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  cursor: pointer;
}
</style>
