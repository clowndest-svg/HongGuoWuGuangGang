import assert from 'node:assert/strict';
import test from 'node:test';
import {
  DEFAULT_DANMAKU_PREFS,
  DanmakuLaneScheduler,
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
