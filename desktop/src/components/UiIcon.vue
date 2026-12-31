<template>
  <!-- 桌面端统一内联矢量图标（24x24 viewBox，统一线宽与端点，替代杂乱 Emoji 与符号） -->
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    :stroke-width="strokeWidth"
    stroke-linecap="round"
    stroke-linejoin="round"
    class="ui-icon"
    aria-hidden="true"
  >
    <template v-if="name === 'home'">
      <path d="M3.5 11.2 12 4l8.5 7.2" />
      <path d="M6 10.2V19.5h12v-9.3" />
      <path d="M10 19.5v-5.2h4v5.2" />
    </template>
    <template v-else-if="name === 'play'">
      <circle cx="12" cy="12" r="9" />
      <polygon points="10,8.5 16.2,12 10,15.5" fill="currentColor" stroke="none" />
    </template>
    <template v-else-if="name === 'play-solid'">
      <polygon points="7,5 19,12 7,19" fill="currentColor" stroke="none" />
    </template>
    <template v-else-if="name === 'grid'">
      <rect x="4" y="4" width="6.5" height="6.5" rx="1.5" />
      <rect x="13.5" y="4" width="6.5" height="6.5" rx="1.5" />
      <rect x="4" y="13.5" width="6.5" height="6.5" rx="1.5" />
      <rect x="13.5" y="13.5" width="6.5" height="6.5" rx="1.5" />
    </template>
    <template v-else-if="name === 'ranking'">
      <path d="M5 19v-6" />
      <path d="M12 19V5" />
      <path d="M19 19v-9" />
    </template>
    <template v-else-if="name === 'heart'">
      <path d="M12 19.5c-5.8-4.1-8.5-7.6-7.3-10.7 1-2.5 4.2-3 7.3-.4 3.1-2.6 6.3-2.1 7.3.4 1.2 3.1-1.5 6.6-7.3 10.7Z" />
    </template>
    <template v-else-if="name === 'clock'">
      <circle cx="12" cy="12" r="8.5" />
      <path d="M12 7.5V12l3.2 2" />
    </template>
    <template v-else-if="name === 'bell'">
      <path d="M7 15.5V11a5 5 0 0 1 10 0v4.5" />
      <path d="M5 15.5h14" />
      <path d="M10.2 18.8a2 2 0 0 0 3.6 0" />
    </template>
    <template v-else-if="name === 'bookmark'">
      <path d="M6.5 4.5h11a1 1 0 0 1 1 1v14.5L12 16l-6.5 4V5.5a1 1 0 0 1 1-1Z" />
    </template>
    <template v-else-if="name === 'cast'">
      <rect x="3.5" y="5" width="17" height="12" rx="2.5" />
      <path d="M8.5 20h7" />
    </template>
    <template v-else-if="name === 'settings'">
      <circle cx="12" cy="12" r="3" />
      <path d="M12 3.8v2.1M12 18.1v2.1M4.9 7.9l1.8 1M17.3 15.1l1.8 1M4.9 16.1l1.8-1M17.3 8.9l1.8-1" />
    </template>
    <template v-else-if="name === 'sun'">
      <circle cx="12" cy="12" r="4.2" />
      <path d="M12 3.5v2M12 18.5v2M3.5 12h2M18.5 12h2M6 6l1.4 1.4M16.6 16.6 18 18M18 6l-1.4 1.4M7.4 16.6 6 18" />
    </template>
    <template v-else-if="name === 'moon'">
      <path d="M19.2 14.8A7.5 7.5 0 1 1 9.2 4.8a6 6 0 0 0 10 10Z" />
    </template>
    <template v-else-if="name === 'search'">
      <circle cx="11" cy="11" r="6.8" />
      <path d="m20 20-3.9-3.9" />
    </template>
    <template v-else-if="name === 'refresh'">
      <path d="M19.5 11.5a7.5 7.5 0 1 1-2.1-5.2" />
      <path d="M19.5 4.8v4h-4" />
    </template>
    <template v-else-if="name === 'arrow-left'">
      <path d="M15 6 9 12l6 6" />
    </template>
    <template v-else-if="name === 'arrow-up'">
      <path d="M12 19V5" />
      <path d="m6.5 10.5 5.5-5.5 5.5 5.5" />
    </template>
    <template v-else-if="name === 'chevron-left'">
      <path d="m14.5 6.5-5.5 5.5 5.5 5.5" />
    </template>
    <template v-else-if="name === 'chevron-right'">
      <path d="m9.5 6.5 5.5 5.5-5.5 5.5" />
    </template>
    <template v-else-if="name === 'close'">
      <path d="m6.5 6.5 11 11M17.5 6.5l-11 11" />
    </template>
    <template v-else-if="name === 'minimize'">
      <path d="M5.5 12h13" />
    </template>
    <template v-else-if="name === 'maximize'">
      <rect x="5.5" y="5.5" width="13" height="13" rx="1.8" />
    </template>
    <template v-else-if="name === 'thumbs-up'">
      <path d="M7 11v8.5H4.5A1.5 1.5 0 0 1 3 18v-5.5A1.5 1.5 0 0 1 4.5 11H7Zm0 0 3.2-6.2A1.6 1.6 0 0 1 13 5.7V9h5.2a2 2 0 0 1 1.9 2.6l-1.5 5.8a2.2 2.2 0 0 1-2.1 1.6H7" />
    </template>
    <template v-else-if="name === 'star'">
      <polygon points="12,3.5 14.6,8.8 20.4,9.6 16.2,13.7 17.2,19.5 12,16.7 6.8,19.5 7.8,13.7 3.6,9.6 9.4,8.8" fill="currentColor" stroke="none" />
    </template>
    <template v-else-if="name === 'tv'">
      <path d="M7.5 3.5 10.5 7M16.5 3.5 13.5 7" />
      <rect x="3" y="7" width="18" height="13" rx="3.5" />
      <path d="M8.5 12.5 10.2 14.2M15.5 12.5 13.8 14.2" />
    </template>
  </svg>
</template>

<script setup lang="ts">
export type UiIconName =
  | 'home'
  | 'play'
  | 'play-solid'
  | 'grid'
  | 'ranking'
  | 'heart'
  | 'clock'
  | 'bell'
  | 'bookmark'
  | 'cast'
  | 'settings'
  | 'sun'
  | 'moon'
  | 'search'
  | 'refresh'
  | 'arrow-left'
  | 'arrow-up'
  | 'chevron-left'
  | 'chevron-right'
  | 'close'
  | 'minimize'
  | 'maximize'
  | 'thumbs-up'
  | 'star'
  | 'tv';

withDefaults(
  defineProps<{
    name: UiIconName;
    size?: number;
    strokeWidth?: number;
  }>(),
  {
    size: 16,
    strokeWidth: 1.9,
  },
);
</script>

<style scoped>
.ui-icon {
  display: inline-block;
  flex-shrink: 0;
  vertical-align: middle;
}
</style>
