import assert from 'node:assert/strict';
import test from 'node:test';
import {
  DEFAULT_DANMAKU_PREFS,
  DanmakuLaneScheduler,
  danmakuDedupKey,
  filterNewDanmakuItems,
  resolveDanmakuMetrics,
} from '../src/composables/danmakuScheduler.ts';

test('fullscreen danmaku scales font cleanly and keeps comfortable pixel speed and safe top offset', () => {
  const windowed = resolveDanmakuMetrics(900, 520, false, DEFAULT_DANMAKU_PREFS);
  const fullscreen = resolveDanmakuMetrics(1920, 1080, true, DEFAULT_DANMAKU_PREFS);

  assert.ok(fullscreen.topOffsetPx >= 56, 'fullscreen top offset must clear top overlay bar');
  assert.ok(fullscreen.fontSizePx >= 21, 'fullscreen font size should be comfortably legible');
  assert.ok(fullscreen.fontSizePx > windowed.fontSizePx, 'fullscreen font should enlarge over windowed');

  const sampleTextWidth = 220;
  const windowedDuration = (900 + sampleTextWidth) / windowed.speedPxPerSec;
  const fullscreenDuration = (1920 + sampleTextWidth) / fullscreen.speedPxPerSec;
  assert.ok(
    fullscreenDuration > 11 && fullscreenDuration < 18,
    `expected fullscreen duration in 11..18s, got ${fullscreenDuration}s`,
  );
  assert.ok(fullscreenDuration > windowedDuration, 'longer fullscreen width must travel longer at constant speed');
});

test('lane scheduler prevents collisions deduplicates identical text and resets cleanly', () => {
  const scheduler = new DanmakuLaneScheduler();
  const metrics = resolveDanmakuMetrics(1280, 720, true, { ...DEFAULT_DANMAKU_PREFS, area: 'quarter' });
  const measure = (text, size) => text.length * size;

  const first = scheduler.schedule({ id: '1', text: '前方高能预警', timeMS: 1000 }, 1000, 1280, metrics, measure);
  const duplicate = scheduler.schedule({ id: '2', text: '前方高能预警', timeMS: 1200 }, 1200, 1280, metrics, measure);
  assert.ok(first !== null);
  assert.equal(duplicate, null, 'identical danmaku inside 5s window should be suppressed');

  const second = scheduler.schedule({ id: '3', text: '主角起飞了', timeMS: 1200 }, 1200, 1280, metrics, measure);
  assert.ok(second !== null);
  assert.notEqual(second.lane, first.lane, 'simultaneous comments must never share the same lane');

  // 填满所有轨道后，超出容量的并发弹幕应跳过避免叠加重合
  for (let i = 0; i < metrics.laneCount; i++) {
    scheduler.schedule({ id: `fill-${i}`, text: `测试不重叠弹幕${i}`, timeMS: 1300 }, 1300, 1280, metrics, measure);
  }
  const overflow = scheduler.schedule({ id: 'over', text: '溢出条目', timeMS: 1400 }, 1400, 1280, metrics, measure);
  assert.equal(overflow, null, 'saturated lanes must skip instead of overlapping');

  scheduler.reset();
  const afterReset = scheduler.schedule({ id: '1', text: '前方高能预警', timeMS: 1000 }, 1000, 1280, metrics, measure);
  assert.ok(afterReset !== null && afterReset.lane === 0);
});

test('lane scheduler generates unique monotonic uids on the same tick even with empty ids', () => {
  const scheduler = new DanmakuLaneScheduler();
  const metrics = resolveDanmakuMetrics(1280, 720, false, DEFAULT_DANMAKU_PREFS);
  const measure = (text, size) => text.length * size;

  const a = scheduler.schedule({ id: '', text: '第一条空id弹幕', timeMS: 5000 }, 5000, 1280, metrics, measure);
  const b = scheduler.schedule({ id: '', text: '第二条空id弹幕', timeMS: 5000 }, 5000, 1280, metrics, measure);
  const c = scheduler.schedule({ id: 'same', text: '第三条同id弹幕', timeMS: 5000 }, 5000, 1280, metrics, measure);
  const d = scheduler.schedule({ id: 'same', text: '第四条同id弹幕', timeMS: 5000 }, 5000, 1280, metrics, measure);

  assert.ok(a && b && c && d);
  const uids = new Set([a.uid, b.uid, c.uid, d.uid]);
  assert.equal(uids.size, 4, 'every scheduled comment on the same tick must get a distinct uid');
  assert.match(a.uid, /^dm-5000-\d+$/);
  assert.match(b.uid, /^dm-5000-\d+$/);

  scheduler.reset();
  const afterReset = scheduler.schedule({ id: '', text: '第一条空id弹幕', timeMS: 5000 }, 5000, 1280, metrics, measure);
  assert.ok(afterReset !== null);
  assert.notEqual(afterReset.uid, a.uid, 'uid counter stays monotonic across reset to avoid Vue key reuse');
});

test('danmakuDedupKey and filterNewDanmakuItems fall back to timeMS + text when id is empty', () => {
  assert.equal(danmakuDedupKey({ id: 'abc', timeMS: 1000, text: 'hello' }), 'id:abc');
  assert.equal(danmakuDedupKey({ id: '', timeMS: 1000, text: '  前方   高能 ' }), 't:1000:前方 高能');

  const existing = [
    { id: '1', timeMS: 1000, text: '有id弹幕' },
    { id: '', timeMS: 2000, text: '无id弹幕A' },
  ];
  const incoming = [
    { id: '1', timeMS: 1000, text: '有id弹幕重复' },
    { id: '', timeMS: 2000, text: '无id弹幕A' },
    { id: '', timeMS: 2000, text: '无id弹幕B' },
    { id: '', timeMS: 2000, text: '无id弹幕B' },
    { id: '', timeMS: 2500, text: '无id弹幕A' },
  ];
  const fresh = filterNewDanmakuItems(existing, incoming);
  assert.deepEqual(
    fresh.map((item) => `${item.timeMS}:${item.text}`),
    ['2000:无id弹幕B', '2500:无id弹幕A'],
  );
});

test('lane scheduler recovers automatically on backward seek without stalling lanes', () => {
  const scheduler = new DanmakuLaneScheduler();
  const metrics = resolveDanmakuMetrics(1280, 720, false, { ...DEFAULT_DANMAKU_PREFS, area: 'quarter' });
  const measure = (text, size) => text.length * size;

  const late = scheduler.schedule({ id: 'late', text: '高潮名场面', timeMS: 30000 }, 30000, 1280, metrics, measure);
  assert.ok(late !== null && late.lane === 0);

  // 回退拖动到 5000ms（无需显式 reset 也应自动清轨并允许同名弹幕重新上屏）
  const rewound = scheduler.schedule({ id: 'late', text: '高潮名场面', timeMS: 5000 }, 5000, 1280, metrics, measure);
  assert.ok(rewound !== null, 'backward seek must release occupied future lanes and recent-text map');
  assert.equal(rewound.lane, 0);
  assert.notEqual(rewound.uid, late.uid);
});
