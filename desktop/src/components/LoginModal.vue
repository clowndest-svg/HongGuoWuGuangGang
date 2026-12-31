<template>
  <!-- 登录弹窗（短信验证码 + 红果 App 扫码登录） -->
  <div v-if="visible" role="dialog" aria-modal="true" aria-labelledby="login-modal-title" class="modal-mask" @click.self="emit('close')">
    <div class="modal modal-login card">
      <div class="modal-head">
        <div class="modal-title-group">
          <span class="modal-brand-badge">红果</span>
          <div>
            <h3 id="login-modal-title">登录红果账号</h3>
            <p class="modal-subtitle">云端同步追剧收藏、观看历史与新季上线提醒</p>
          </div>
        </div>
        <button type="button" class="win-btn" aria-label="关闭登录弹窗" @click="emit('close')">
          <UiIcon name="close" :size="15" />
        </button>
      </div>

      <div class="segmented-tabs" role="tablist" aria-label="登录方式">
        <button
          type="button"
          role="tab"
          :aria-selected="loginTab === 'sms'"
          class="seg-tab"
          :class="{ active: loginTab === 'sms' }"
          @click="switchLoginTab('sms')"
        >
          手机验证码登录
        </button>
        <button
          type="button"
          role="tab"
          :aria-selected="loginTab === 'qr'"
          class="seg-tab"
          :class="{ active: loginTab === 'qr' }"
          @click="switchLoginTab('qr')"
        >
          红果 App 扫码登录
        </button>
      </div>

      <div v-if="loginTab === 'sms'" class="login-pane">
        <div class="field-group">
          <label class="field-label">手机号码</label>
          <div class="phone-compose">
            <select v-model="smsCountry" class="country-select" aria-label="国家或地区区号">
              <option v-for="c in countryCodeOptions" :key="c.code" :value="c.code">
                +{{ c.code }} {{ c.name }}
              </option>
            </select>
            <input
              v-model="smsPhone"
              class="text-input phone-input"
              type="tel"
              maxlength="24"
              placeholder="输入手机号（大陆 11 位）"
              @keydown.enter="sendSmsCode"
            />
          </div>
        </div>

        <div class="field-group">
          <label class="field-label">短信验证码</label>
          <div class="code-compose">
            <input
              v-model="smsCode"
              class="text-input code-input"
              type="text"
              inputmode="numeric"
              maxlength="8"
              placeholder="输入 4~8 位短信验证码"
              @keydown.enter="verifySmsCode"
            />
            <button
              type="button"
              class="btn sms-send-btn"
              :disabled="smsSending || smsCooldown > 0"
              @click="sendSmsCode"
            >
              {{ smsSending ? '发送中…' : smsCooldown > 0 ? `${smsCooldown}s 后重发` : '获取验证码' }}
            </button>
          </div>
        </div>

        <button
          type="button"
          class="btn btn-primary login-submit-btn"
          :disabled="smsVerifying || smsSending"
          @click="verifySmsCode"
        >
          {{ smsVerifying ? '正在验证登录…' : '立即验证登录' }}
        </button>
      </div>

      <div v-else class="login-pane qr-pane">
        <div class="qr-stage">
          <div v-if="qrImg" class="qr-frame">
            <img :src="qrImg" class="qr-img" alt="红果登录二维码" />
          </div>
          <div v-else class="qr-placeholder">
            <span>{{ qrLoading ? '正在生成授权二维码…' : '点击下方按钮获取二维码' }}</span>
          </div>
        </div>
        <p class="qr-guide">打开手机红果 App：我的 → 右上角菜单 → 扫一扫，确认后自动登录</p>
        <button type="button" class="btn btn-primary login-submit-btn" :disabled="qrLoading" @click="startQrLogin">
          {{ qrLoading ? '正在刷新…' : qrImg ? '刷新二维码' : '获取登录二维码' }}
        </button>
      </div>

      <div
        v-if="loginHint"
        class="status-banner"
        :class="`is-${loginHintTone}`"
      >
        <span>{{ loginHint }}</span>
        <button
          v-if="loginTab === 'sms' && loginHint.includes('扫码')"
          type="button"
          class="banner-link"
          @click="switchLoginTab('qr')"
        >
          切换扫码登录 →
        </button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue';
import { bridgeApi, BridgeError } from '../api/bridge';
import UiIcon from './UiIcon.vue';

const props = defineProps<{
  visible: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'loggedIn'): void;
  (e: 'notify', msg: string): void;
}>();

const countryCodeOptions = [
  { code: '86', name: '中国大陆' },
  { code: '852', name: '中国香港' },
  { code: '853', name: '中国澳门' },
  { code: '886', name: '中国台湾' },
  { code: '65', name: '新加坡' },
  { code: '60', name: '马来西亚' },
  { code: '81', name: '日本' },
  { code: '82', name: '韩国' },
  { code: '1', name: '美国/加拿大' },
  { code: '44', name: '英国' },
  { code: '61', name: '澳大利亚' },
];

const loginTab = ref<'sms' | 'qr'>('sms');
const smsCountry = ref('86');
const qrImg = ref('');
const qrLoading = ref(false);
const smsPhone = ref('');
const smsCode = ref('');
const smsSending = ref(false);
const smsVerifying = ref(false);
const smsCooldown = ref(0);
const loginHint = ref('');
const loginHintTone = ref<'info' | 'success' | 'error'>('info');

let qrTimer: number | null = null;
let loginSeq = 0;
let loginId = '';
let smsAfter = 0;
let cancelPending = Promise.resolve();
let expiryTimer = 0;
let cooldownTimer = 0;

function syncSmsCooldown(seconds?: number) {
  if (seconds && seconds > 0) {
    smsAfter = Math.max(smsAfter, Date.now() + seconds * 1000);
  }
  const update = () => {
    const left = Math.max(0, Math.ceil((smsAfter - Date.now()) / 1000));
    smsCooldown.value = left;
    if (left <= 0 && cooldownTimer) {
      clearInterval(cooldownTimer);
      cooldownTimer = 0;
    }
  };
  update();
  if (smsCooldown.value > 0 && !cooldownTimer) {
    cooldownTimer = window.setInterval(update, 1000);
  }
}

function setLoginStatus(msg: string, tone: 'info' | 'success' | 'error' = 'info') {
  loginHint.value = msg;
  loginHintTone.value = tone;
}

function loginErrorText(err: unknown): string {
  if (err instanceof BridgeError) return err.failure.error;
  return err instanceof Error ? err.message.replace(/https?:\/\/\S+/gi, '[地址]') : '请求失败，请重试';
}

function cancelAttempt() {
  loginSeq++;
  if (qrTimer !== null) {
    clearTimeout(qrTimer);
    qrTimer = null;
  }
  clearTimeout(expiryTimer);
  qrImg.value = '';
  qrLoading.value = false;
  const id = loginId;
  loginId = '';
  // 新登录要等待先前的无 ID 取消请求完成，避免旧取消误伤新二维码。
  bridgeApi.cancel('/api/account/qr/poll');
  cancelPending = cancelPending
    .then(async () => {
      await bridgeApi.cancelLogin(id || undefined);
    })
    .catch(() => undefined);
  return cancelPending;
}

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      syncSmsCooldown();
      if (!loginHint.value) {
        setLoginStatus('优先推荐「获取验证码」或切换右侧红果 App 扫码登录', 'info');
      }
      if (loginTab.value === 'qr' && !qrImg.value) {
        void startQrLogin();
      }
    } else {
      void cancelAttempt();
      smsCode.value = smsPhone.value = loginHint.value = '';
      smsSending.value = false;
      smsVerifying.value = false;
    }
  },
  { flush: 'sync' },
);

function switchLoginTab(tab: 'sms' | 'qr') {
  if (loginTab.value === tab) return;
  loginTab.value = tab;
  if (tab === 'qr') {
    setLoginStatus('正在准备红果 App 授权二维码…', 'info');
    void startQrLogin();
  } else {
    void cancelAttempt();
    setLoginStatus('请输入手机号获取官方短信验证码', 'info');
  }
}

function completeLogin() {
  emit('close');
  emit('loggedIn');
}

async function startQrLogin() {
  if (qrLoading.value) return;
  qrLoading.value = true;
  setLoginStatus('正在获取授权二维码…', 'info');
  let seq = loginSeq;
  try {
    const cancel = cancelAttempt();
    seq = loginSeq;
    await cancel;
    if (seq !== loginSeq) return;
    qrLoading.value = true;
    const res = await bridgeApi.qrStart();
    if (seq !== loginSeq) {
      await bridgeApi.cancelLogin(res.loginId);
      return;
    }
    loginId = res.loginId;
    qrImg.value = res.image;
    qrLoading.value = false;
    setLoginStatus('请使用手机红果 App 扫码并确认授权', 'info');
    expiryTimer = window.setTimeout(() => {
      if (seq !== loginSeq) return;
      void cancelAttempt();
      setLoginStatus('二维码已过期，请点击下方按钮重新获取', 'error');
    }, res.expiresIn * 1000);
    const poll = async () => {
      if (seq !== loginSeq) return;
      try {
        const result = await bridgeApi.qrPoll(res.loginId);
        if (seq !== loginSeq) return;
        if (result.signedIn) completeLogin();
        else qrTimer = window.setTimeout(poll, 2000);
      } catch (err) {
        if (seq === loginSeq) {
          void cancelAttempt();
          setLoginStatus(loginErrorText(err), 'error');
        }
      }
    };
    qrTimer = window.setTimeout(poll, 2000);
  } catch (err) {
    if (seq === loginSeq) {
      qrLoading.value = false;
      setLoginStatus(loginErrorText(err), 'error');
    }
  }
}

async function sendSmsCode() {
  syncSmsCooldown();
  if (smsCooldown.value > 0) {
    setLoginStatus(`请 ${smsCooldown.value} 秒后再试，或直接切换红果 App 扫码登录`, 'error');
    return;
  }
  const raw = smsPhone.value.trim();
  if (!raw) {
    setLoginStatus('请输入手机号码', 'error');
    return;
  }
  const normalized = raw.startsWith('+') ? raw : smsCountry.value === '86' ? raw : `+${smsCountry.value} ${raw}`;
  if (smsSending.value) return;
  smsSending.value = true;
  setLoginStatus('正在发送短信验证码…', 'info');
  let seq = loginSeq;
  try {
    const cancel = cancelAttempt();
    seq = loginSeq;
    await cancel;
    if (seq !== loginSeq) return;
    const res = await bridgeApi.smsSend(normalized);
    if (seq !== loginSeq) {
      await bridgeApi.cancelLogin(res.loginId);
      return;
    }
    loginId = res.loginId;
    syncSmsCooldown(res.retrySeconds || 60);
    setLoginStatus(`验证码已发送至 ${res.maskedMobile}，请查收短信`, 'success');
  } catch (err) {
    if (seq === loginSeq) {
      if (err instanceof BridgeError && err.failure.retrySeconds) {
        syncSmsCooldown(err.failure.retrySeconds);
      }
      setLoginStatus(loginErrorText(err), 'error');
    }
  } finally {
    if (seq === loginSeq) smsSending.value = false;
  }
}

async function verifySmsCode() {
  if (qrImg.value || !loginId) {
    setLoginStatus('请先输入手机号并点击「获取验证码」', 'error');
    return;
  }
  const code = smsCode.value.trim();
  if (!/^\d{4,8}$/.test(code)) {
    setLoginStatus('请输入 4~8 位数字验证码', 'error');
    return;
  }
  if (smsVerifying.value) return;
  smsVerifying.value = true;
  const seq = loginSeq;
  setLoginStatus('正在校验验证码并同步云端账号…', 'info');
  try {
    await bridgeApi.smsVerify(code, loginId);
    if (seq === loginSeq) {
      emit('notify', '红果账号登录成功');
      completeLogin();
    }
  } catch (err) {
    if (seq === loginSeq) {
      if (err instanceof BridgeError) {
        if (err.failure.retrySeconds) syncSmsCooldown(err.failure.retrySeconds);
        if (err.failure.canRetryCode === false) loginId = '';
      }
      setLoginStatus(loginErrorText(err), 'error');
    }
  } finally {
    if (seq === loginSeq) smsVerifying.value = false;
  }
}

onBeforeUnmount(() => {
  if (cooldownTimer) {
    clearInterval(cooldownTimer);
    cooldownTimer = 0;
  }
  if (props.visible) void cancelAttempt();
});
</script>

<style scoped>
.modal-login {
  width: 430px;
}
.modal-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}
.modal-brand-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 4px 9px;
  border-radius: 8px;
  font-size: 12px;
  font-weight: 700;
  color: #fff;
  background: var(--accent-grad);
  flex-shrink: 0;
}
.modal-subtitle {
  margin-top: 3px;
  font-size: 12px;
  color: var(--text-sub);
}
.segmented-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 4px;
  margin: 16px 0 14px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
}
.seg-tab {
  border: none;
  background: transparent;
  color: var(--text-sub);
  border-radius: var(--radius-sm);
  padding: 8px 10px;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.16s ease, color 0.16s ease;
}
.seg-tab:hover {
  color: var(--text-main);
}
.seg-tab.active {
  background: var(--bg-panel);
  color: var(--accent-ink);
  font-weight: 700;
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.08);
}
.login-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.field-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.field-label {
  font-size: 12px;
  color: var(--text-sub);
  font-weight: 500;
}
.phone-compose,
.code-compose {
  display: flex;
  align-items: center;
  gap: 8px;
}
.country-select {
  min-height: 38px;
  max-width: 132px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-main);
  border-radius: var(--radius-md);
  padding: 0 8px;
  font-size: 13px;
  cursor: pointer;
}
.phone-input,
.code-input {
  flex: 1;
}
.sms-send-btn {
  min-height: 38px;
  min-width: 108px;
  white-space: nowrap;
}
.login-submit-btn {
  width: 100%;
  min-height: 42px;
  font-size: 14px;
  margin-top: 2px;
}
.qr-pane {
  align-items: center;
  text-align: center;
}
.qr-stage {
  display: flex;
  justify-content: center;
  padding: 6px 0 2px;
}
.qr-frame {
  padding: 10px;
  border-radius: 14px;
  background: #ffffff;
  border: 1px solid var(--border);
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.12);
}
.qr-img {
  display: block;
  width: 172px;
  height: 172px;
  border-radius: 6px;
}
.qr-placeholder {
  width: 192px;
  height: 192px;
  border-radius: 14px;
  border: 1px dashed var(--border-strong);
  background: var(--bg-surface);
  color: var(--text-sub);
  font-size: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}
.qr-guide {
  font-size: 12px;
  color: var(--text-sub);
  line-height: 1.5;
}
.status-banner {
  margin-top: 12px;
  padding: 9px 12px;
  border-radius: var(--radius-md);
  font-size: 12px;
  line-height: 1.5;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-sub);
}
.status-banner.is-success {
  background: var(--success-soft);
  border-color: var(--success-border);
  color: var(--success-ink);
}
.status-banner.is-error {
  background: var(--danger-soft);
  border-color: var(--danger-border);
  color: var(--danger);
}
.banner-link {
  border: none;
  background: transparent;
  color: var(--accent-ink);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.banner-link:hover {
  text-decoration: underline;
}
</style>
