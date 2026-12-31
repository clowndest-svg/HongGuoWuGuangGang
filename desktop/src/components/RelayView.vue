<template>
  <!-- 电视画质伴机与局域网一键投屏页面 -->
  <div class="page-scroll">
    <h2 class="page-heading">电视画质伴机 &amp; 局域网投屏</h2>
    <div class="card panel-card">
      <h3>电脑伴机转码服务（助力老旧电视播 ByteVC2 / 高码率流）</h3>
      <p class="row-sub">
        状态：{{ relayInfo.running ? `运行中 · 端口 ${relayInfo.port}` : '已停止' }} · FFmpeg 8 VVC：{{
          ffmpegOk ? '已就绪' : '未检测到'
        }}
      </p>
      <p v-if="relayInfo.running && relayInfo.host" class="row-sub">
        电视端「果映伴机」可填写地址：{{ relayInfo.host + ':' + relayInfo.port }}
      </p>
      <div class="row-actions relay-field-row">
        <span class="row-sub relay-label">伴机认证令牌：</span>
        <input
          :value="relayToken"
          class="text-input relay-token-input"
          :disabled="relayInfo.running"
          placeholder="默认 16 位随机安全令牌"
          @input="emit('update:relayToken', ($event.target as HTMLInputElement).value)"
        />
      </div>
      <div class="row-actions relay-action-row">
        <input
          :value="relayPort"
          type="number"
          min="1024"
          max="65535"
          class="text-input relay-port-input"
          aria-label="伴机端口"
          :disabled="relayInfo.running"
          @input="onPortInput"
        />
        <button class="btn btn-primary" :disabled="busy.has('relay:toggle')" @click="emit('toggleRelay')">
          {{ relayInfo.running ? '停止伴机服务' : '启动伴机服务' }}
        </button>
      </div>
    </div>

    <div class="card panel-card relay-cast-card">
      <h3>一键投屏到局域网电视</h3>
      <p class="row-sub">填写电视端「手机控制台」显示的完整 URL（http://IP:端口/令牌）</p>
      <div class="row-actions relay-field-row">
        <input
          type="password"
          :value="tvConsoleUrl"
          class="text-input"
          aria-label="局域网电视控制台地址"
          placeholder="http://192.168.1.25:38910/..."
          @input="emit('update:tvConsoleUrl', ($event.target as HTMLInputElement).value)"
        />
        <button type="button" class="btn btn-accent-soft" :disabled="busy.has('tv-url')" @click="emit('saveTvUrl')">保存地址</button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
defineProps<{
  relayInfo: {
    running: boolean;
    port: number;
    host: string;
    hosts: string[];
  };
  relayPort: number | string;
  relayToken: string;
  ffmpegOk: boolean;
  tvConsoleUrl: string;
  busy: Set<string>;
}>();

const emit = defineEmits<{
  (e: 'update:relayPort', port: number | string): void;
  (e: 'update:relayToken', token: string): void;
  (e: 'update:tvConsoleUrl', url: string): void;
  (e: 'toggleRelay'): void;
  (e: 'saveTvUrl'): void;
}>();

function onPortInput(ev: Event) {
  const raw = (ev.target as HTMLInputElement).value;
  emit('update:relayPort', raw === '' ? '' : Number(raw));
}
</script>

<style scoped>
.page-heading {
  margin-bottom: 12px;
}
.relay-field-row {
  margin-top: 8px;
}
.relay-action-row {
  margin-top: 10px;
}
.relay-label {
  margin: 0;
  white-space: nowrap;
}
.relay-token-input {
  max-width: 240px;
}
.relay-port-input {
  max-width: 140px;
}
.relay-cast-card {
  margin-top: 12px;
}
</style>
