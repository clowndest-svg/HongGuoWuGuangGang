<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue';
import type { PortalSiteConfig } from '../types/portal';

const FOCUSABLE_SELECTOR = [
  'a[href]',
  'button:not([disabled])',
  'input:not([disabled]):not([type="hidden"])',
  'select:not([disabled])',
  'textarea:not([disabled])',
  '[tabindex]:not([tabindex="-1"])',
].join(', ');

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

const dialogRef = ref<HTMLElement | null>(null);
const closeBtnRef = ref<HTMLButtonElement | null>(null);
const qrLoadFailed = ref(false);

let previousActiveElement: HTMLElement | null = null;
let previousBodyOverflow: string | null = null;
let bodyOverflowLocked = false;
let keydownAttached = false;

function getFocusableElements(): HTMLElement[] {
  const root = dialogRef.value;
  if (!root) return [];
  return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR)).filter(
    (el) =>
      !el.hasAttribute('disabled') &&
      el.getAttribute('aria-hidden') !== 'true' &&
      el.getClientRects().length > 0,
  );
}

function handleKeydown(event: KeyboardEvent) {
  if (!props.visible) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation();
    emit('close');
    return;
  }
  if (event.key !== 'Tab') return;

  const focusables = getFocusableElements();
  if (focusables.length === 0) {
    event.preventDefault();
    dialogRef.value?.focus();
    return;
  }

  const first = focusables[0];
  const last = focusables[focusables.length - 1];
  const active = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const inside = active !== null && Boolean(dialogRef.value?.contains(active));

  if (event.shiftKey) {
    if (!inside || active === first || active === dialogRef.value) {
      event.preventDefault();
      last.focus();
    }
  } else if (!inside || active === last) {
    event.preventDefault();
    first.focus();
  }
}

function attachKeydown() {
  if (keydownAttached || typeof document === 'undefined') return;
  document.addEventListener('keydown', handleKeydown);
  keydownAttached = true;
}

function detachKeydown() {
  if (!keydownAttached || typeof document === 'undefined') return;
  document.removeEventListener('keydown', handleKeydown);
  keydownAttached = false;
}

function lockBodyScroll() {
  if (bodyOverflowLocked || typeof document === 'undefined' || !document.body) return;
  previousBodyOverflow = document.body.style.overflow;
  document.body.style.overflow = 'hidden';
  bodyOverflowLocked = true;
}

function unlockBodyScroll() {
  if (!bodyOverflowLocked || typeof document === 'undefined' || !document.body) return;
  document.body.style.overflow = previousBodyOverflow ?? '';
  previousBodyOverflow = null;
  bodyOverflowLocked = false;
}

function restoreFocus() {
  const target = previousActiveElement;
  previousActiveElement = null;
  if (target && target.isConnected && typeof target.focus === 'function') {
    target.focus();
  }
}

watch(
  () => props.site.reward.qrImageUrl,
  () => {
    qrLoadFailed.value = false;
  },
);

watch(
  () => props.visible,
  async (val) => {
    if (val) {
      qrLoadFailed.value = false;
      if (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement) {
        previousActiveElement = document.activeElement;
      } else {
        previousActiveElement = null;
      }
      lockBodyScroll();
      attachKeydown();
      await nextTick();
      if (!props.visible) return;
      const focusTarget = closeBtnRef.value ?? getFocusableElements()[0] ?? dialogRef.value;
      focusTarget?.focus();
    } else {
      detachKeydown();
      unlockBodyScroll();
      restoreFocus();
    }
  },
  { immediate: true },
);

onUnmounted(() => {
  detachKeydown();
  unlockBodyScroll();
  restoreFocus();
});

const heading = computed(() =>
  props.triggerSource === 'download'
    ? `已开始免费下载${props.downloadedLabel ? `（${props.downloadedLabel}）` : ''}`
    : props.site.reward.title,
);
</script>

<template>
  <div v-if="visible" class="modal-mask" @click.self="emit('close')">
    <div
      ref="dialogRef"
      class="modal-box"
      tabindex="-1"
      role="dialog"
      aria-modal="true"
      aria-labelledby="reward-title"
      aria-describedby="reward-sub"
    >
      <div class="reward-head">
        <span class="badge badge-green">完全免费 · 打赏自愿不强制</span>
        <button
          ref="closeBtnRef"
          class="close-btn"
          type="button"
          aria-label="关闭打赏窗口"
          @click="emit('close')"
        >
          <svg class="icon-svg" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="m6.5 6.5 11 11M17.5 6.5l-11 11" />
          </svg>
        </button>
      </div>

      <h3 id="reward-title" class="reward-title">{{ heading }}</h3>
      <p id="reward-sub" class="reward-sub">{{ site.reward.subtitle }}</p>

      <div class="qr-card">
        <img
          v-if="!qrLoadFailed && Boolean(site.reward.qrImageUrl)"
          :src="site.reward.qrImageUrl"
          alt="微信友情打赏收款码"
          class="qr-img"
          @error="qrLoadFailed = true"
        />
        <div v-else class="qr-fallback" role="status">
          <div class="qr-fallback-title">微信收款码暂未加载成功</div>
          <p class="qr-fallback-desc">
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
.modal-box:focus {
  outline: none;
}
.reward-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.close-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  background: transparent;
  border: 1px solid transparent;
  border-radius: var(--radius-md);
  color: var(--text-muted);
}
.close-btn:hover {
  background: var(--bg-surface);
  color: var(--text);
}
.close-btn:focus-visible,
.checkbox-label input:focus-visible,
.reward-foot .btn:focus-visible {
  outline: 2px solid var(--focus-ring);
  outline-offset: 2px;
}
.reward-title {
  margin-top: 12px;
  font-size: 18px;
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
  padding: 16px;
  background: var(--bg);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  display: flex;
  flex-direction: column;
  align-items: center;
}
.qr-img {
  width: 220px;
  max-width: 100%;
  border-radius: var(--radius-md);
  background: #ffffff;
  object-fit: contain;
}
.qr-fallback {
  padding: 28px 16px;
  text-align: center;
}
.qr-fallback-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text);
}
.qr-fallback-desc {
  font-size: 12px;
  color: var(--text-secondary);
  margin-top: 6px;
}
.qr-caption {
  margin-top: 10px;
  font-size: 12px;
  color: var(--success-ink);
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
