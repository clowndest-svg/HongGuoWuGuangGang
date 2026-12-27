// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  computeDanmakuBackoffMs,
  fallbackKeyForSession,
  fetchWaterfallBatch,
  firstAvatarGlyph,
  isAbortError,
  mergeCloudReservationsList,
  normalizePreferredQuality,
  parseSubtitleCues,
  sanitizeSpriteUrl,
  shouldReportHomeLoadError,
  stepVolumeFromKey,
  validateRelayPort,
} from '../src/utils/appState.ts';

function makeSeries(id, title = `短剧${id}`) {
  return { id, title, cover: '', description: '', badge: '', tags: '' };
}

function makeResRow(id, opts = {}) {
  return {
    series: makeSeries(id, opts.title ?? `新季${id}`),
    online: Boolean(opts.online),
    publishAt: opts.publishAt ?? 0,
    publishText: opts.publishText ?? '待上线',
    itemId: opts.itemId,
    itemType: opts.itemType,
  };
}

test('fetchWaterfallBatch terminates zero-growth duplicate loops with hasMore=false', async () => {
  const existing = [makeSeries('1'), makeSeries('2')];
  let fetchCalls = 0;

  const stalledResult = await fetchWaterfallBatch({
    existing,
    hidden: new Set(),
    targetCount: 14,
    maxLoops: 4,
    fetchPage: async () => {
      fetchCalls++;
      // 服务端持续返回重复页且仍声称 hasMore=true
      return { items: [makeSeries('1'), makeSeries('2')], hasMore: true };
    },
  });

  assert.equal(fetchCalls, 2, 'must break after 2 zero-growth pages instead of looping');
  assert.equal(stalledResult.stalled, true);
  assert.equal(stalledResult.addedCount, 0);
  assert.equal(stalledResult.hasMore, false, 'zero-growth break must set hasMore=false to prevent 120ms infinite loop');
  assert.deepEqual(stalledResult.items.map((x) => x.id), ['1', '2']);

  // 第 1 页新增少量作品，第 2 页无新增 -> 仍应停止自动翻页并保留第 1 页新增内容
  let partialCalls = 0;
  const partialStall = await fetchWaterfallBatch({
    existing,
    hidden: new Set(['hidden-1']),
    targetCount: 14,
    maxLoops: 4,
    fetchPage: async (loop) => {
      partialCalls++;
      if (loop === 0) return { items: [makeSeries('3'), makeSeries('hidden-1')], hasMore: true };
      return { items: [makeSeries('3')], hasMore: true };
    },
  });
  assert.equal(partialCalls, 2);
  assert.equal(partialStall.stalled, true);
  assert.equal(partialStall.hasMore, false);
  assert.deepEqual(partialStall.items.map((x) => x.id), ['1', '2', '3']);

  // 正常新增达到目标数量时保留 hasMore=true
  const normal = await fetchWaterfallBatch({
    existing,
    hidden: new Set(),
    targetCount: 4,
    fetchPage: async () => ({ items: [makeSeries('3'), makeSeries('4')], hasMore: true }),
  });
  assert.equal(normal.hasMore, true);
  assert.equal(normal.stalled, false);
  assert.equal(normal.addedCount, 2);

  // 过期代次自动标记 aborted
  let active = true;
  const aborted = await fetchWaterfallBatch({
    existing,
    hidden: new Set(),
    targetCount: 10,
    fetchPage: async () => {
      active = false;
      return { items: [makeSeries('9')], hasMore: true };
    },
    isCurrent: () => active,
  });
  assert.equal(aborted.aborted, true);
});

test('isAbortError and shouldReportHomeLoadError suppress cross-tab and AbortError toasts', () => {
  const domAbort = new DOMException('The operation was aborted.', 'AbortError');
  const plainAbort = Object.assign(new Error('aborted'), { name: 'AbortError' });
  const networkErr = new Error('网络超时');

  assert.equal(isAbortError(domAbort), true);
  assert.equal(isAbortError(plainAbort), true);
  assert.equal(isAbortError(networkErr), false);
  assert.equal(isAbortError(null), false);

  assert.equal(shouldReportHomeLoadError(domAbort, 'home'), false);
  assert.equal(shouldReportHomeLoadError(plainAbort, 'home'), false);
  assert.equal(shouldReportHomeLoadError(networkErr, 'feed'), false);
  assert.equal(shouldReportHomeLoadError(networkErr, 'ranking'), false);
  assert.equal(shouldReportHomeLoadError(networkErr, 'home'), true);
});

test('mergeCloudReservationsList deduplicates reservation: prefixes and prevents loadMoreRes resurrection', () => {
  const optimistic = new Map();
  const recentUnreserved = new Map();
  const now = 100_000;

  // 用户刚刚取消了 777（处于 15 秒防复活窗口内），同时乐观预约了 888
  recentUnreserved.set('777', now + 15_000);
  optimistic.set('888', makeResRow('888', { itemId: '888' }));

  // 第 1 页全量数据包含 100 与尚未同步消失的 reservation:777
  const page1 = mergeCloudReservationsList(
    [makeResRow('100'), makeResRow('reservation:777', { itemId: '777' })],
    optimistic,
    recentUnreserved,
    now,
    true,
  );
  assert.deepEqual(page1.map((r) => r.series.id), ['888', '100']);
  assert.equal(recentUnreserved.has('777'), true, 'server still returned 777 so tombstone stays active');

  // 模拟 loadMoreRes 第 2 页：不含 777 但含重复的 reservation:100、itemId 冲突与新项 200
  const afterPage2 = mergeCloudReservationsList(
    [
      ...page1,
      makeResRow('reservation:100'),
      makeResRow('alt-id', { itemId: '100' }),
      makeResRow('200', { itemId: '200' }),
    ],
    optimistic,
    recentUnreserved,
    now + 1000,
    false,
  );
  assert.deepEqual(afterPage2.map((r) => r.series.id), ['888', '100', '200']);
  assert.equal(recentUnreserved.has('777'), true, 'incremental loadMoreRes must not prune active unreserve tombstones');

  // 模拟第 3 页延迟返回了已取消的 777 -> 仍被拦截不复活，同时确认返回了 888 -> 清理乐观占位且不重复
  const afterPage3 = mergeCloudReservationsList(
    [
      ...afterPage2,
      makeResRow('777'),
      makeResRow('reservation:888', { itemId: '888' }),
    ],
    optimistic,
    recentUnreserved,
    now + 2000,
    false,
  );
  assert.deepEqual(afterPage3.map((r) => r.series.id), ['888', '100', '200']);
  assert.equal(optimistic.size, 0, 'confirmed optimistic reservation should be cleared');

  // 15 秒窗口过期后，服务端若重新下发 777 则允许展示
  const afterExpiry = mergeCloudReservationsList(
    [makeResRow('777')],
    optimistic,
    recentUnreserved,
    now + 20_000,
    true,
  );
  assert.deepEqual(afterExpiry.map((r) => r.series.id), ['777']);
  assert.equal(recentUnreserved.size, 0);
});

test('normalizePreferredQuality preserves non-standard valid tiers and falls back cleanly', () => {
  assert.equal(normalizePreferredQuality('1080'), 1080);
  assert.equal(normalizePreferredQuality('720'), 720);
  assert.equal(normalizePreferredQuality('540'), 540);
  assert.equal(normalizePreferredQuality('480'), 480);
  assert.equal(normalizePreferredQuality('360'), 360);
  assert.equal(normalizePreferredQuality(2160), 2160);
  assert.equal(normalizePreferredQuality(null), 1080);
  assert.equal(normalizePreferredQuality(''), 1080);
  assert.equal(normalizePreferredQuality('0'), 1080);
  assert.equal(normalizePreferredQuality(-720), 1080);
  assert.equal(normalizePreferredQuality('invalid'), 1080);
  assert.equal(normalizePreferredQuality(99999), 1080);
  assert.equal(normalizePreferredQuality('bad', 720), 720);
});

test('sanitizeSpriteUrl allows safe https/loopback/cover proxy URLs and blocks CSS injection', () => {
  assert.equal(
    sanitizeSpriteUrl('https://p3-reading-sign.fqnovelpic.com/thumb/sheet-1.jpg?x=1&y=2'),
    'https://p3-reading-sign.fqnovelpic.com/thumb/sheet-1.jpg?x=1&y=2',
  );
  assert.equal(
    sanitizeSpriteUrl('http://127.0.0.1:46520/api/cover?url=https%3A%2F%2Fa.com%2Fb.jpg&token=tok'),
    'http://127.0.0.1:46520/api/cover?url=https%3A%2F%2Fa.com%2Fb.jpg&token=tok',
  );
  assert.equal(
    sanitizeSpriteUrl('/api/cover?url=https%3A%2F%2Fa.com%2Fb.jpg&token=tok'),
    '/api/cover?url=https%3A%2F%2Fa.com%2Fb.jpg&token=tok',
  );

  const blocked = [
    '',
    'https://cdn.example.com/a.jpg");background:url("https://evil.com/x.png',
    "https://cdn.example.com/a.jpg');color:red",
    'https://cdn.example.com/a\\b.jpg',
    'https://cdn.example.com/a\nb.jpg',
    'http://evil.com/sprite.jpg',
    'http://127.0.0.1.evil.com/sprite.jpg',
    'javascript:alert(1)',
    'data:image/svg+xml,<svg/>',
    'file:///C:/Windows/win.ini',
    '//evil.com/sprite.jpg',
    'https://user:pass@cdn.example.com/sprite.jpg',
    '/api/cover/../../etc/passwd',
    '/other/path.jpg',
  ];
  for (const url of blocked) {
    assert.equal(sanitizeSpriteUrl(url), '', `expected unsafe sprite URL to be blocked: ${url}`);
  }
});

test('stepVolumeFromKey rounds cleanly, mutes at zero, and never auto-unmutes on ArrowDown', () => {
  // 连续减音量无浮点漂移且降为 0 时自动静音
  let vol = 0.85;
  let muted = false;
  ({ volume: vol, muted } = stepVolumeFromKey(vol, muted, 'ArrowDown'));
  assert.equal(vol, 0.8);
  assert.equal(muted, false);

  ({ volume: vol, muted } = stepVolumeFromKey(0.05, false, 'ArrowDown'));
  assert.equal(vol, 0);
  assert.equal(muted, true);

  // 已静音且音量 > 0 时按 ArrowDown 不得误解除静音
  ({ volume: vol, muted } = stepVolumeFromKey(0.5, true, 'ArrowDown'));
  assert.equal(vol, 0.45);
  assert.equal(muted, true, 'ArrowDown while muted must keep muted=true');

  // 已静音时按 ArrowUp 应解除静音
  ({ volume: vol, muted } = stepVolumeFromKey(0.45, true, 'ArrowUp'));
  assert.equal(vol, 0.5);
  assert.equal(muted, false, 'ArrowUp should unmute');

  ({ volume: vol, muted } = stepVolumeFromKey(0, true, 'ArrowUp'));
  assert.equal(vol, 0.05);
  assert.equal(muted, false);

  // 上限钳制在 1
  ({ volume: vol, muted } = stepVolumeFromKey(0.98, false, 'ArrowUp'));
  assert.equal(vol, 1);
  assert.equal(muted, false);
});

test('relay port validation, UTF-16 emoji avatar glyph, VTT/SRT subtitle parsing, danmaku backoff, and per-stream fallback key', () => {
  assert.equal(validateRelayPort(46521), 46521);
  assert.equal(validateRelayPort(1024), 1024);
  assert.equal(validateRelayPort(65535), 65535);
  assert.equal(validateRelayPort(80), null);
  assert.equal(validateRelayPort(65536), null);
  assert.equal(validateRelayPort(46521.5), null);
  assert.equal(validateRelayPort('abc'), null);

  assert.equal(firstAvatarGlyph('🔥追剧达人', '红'), '🔥');
  assert.equal(firstAvatarGlyph('  😀用户', '剧'), '😀');
  assert.equal(firstAvatarGlyph('', '剧'), '剧');
  assert.equal(firstAvatarGlyph('   ', '红'), '红');

  const cues = parseSubtitleCues(
    '\uFEFFWEBVTT\r\n\r\n00:00:01,500 --> 00:00:03,250 align:middle\r\n<i>第一句</i><b>字幕</b>\r\n\r\n00:04.000 --> 00:06.500\r\n<c.yellow>第二句</c>\r\n\r\n00:07.000 --> 00:05.000\r\n倒置忽略',
  );
  assert.deepEqual(cues, [
    { start: 1.5, end: 3.25, text: '第一句字幕' },
    { start: 4, end: 6.5, text: '第二句' },
  ]);

  assert.equal(computeDanmakuBackoffMs(1), 3000);
  assert.equal(computeDanmakuBackoffMs(2), 6000);
  assert.equal(computeDanmakuBackoffMs(3), 12000);
  assert.equal(computeDanmakuBackoffMs(4), 24000);
  assert.equal(computeDanmakuBackoffMs(6), 30000);

  assert.notEqual(
    fallbackKeyForSession('ep1', 'https://cdn/tier1.mp4'),
    fallbackKeyForSession('ep1', 'https://cdn/tier2.mp4'),
  );
});
