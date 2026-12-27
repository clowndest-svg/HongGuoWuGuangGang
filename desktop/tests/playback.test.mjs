// SPDX-License-Identifier: GPL-3.0-only
import test from 'node:test';
import assert from 'node:assert/strict';
import { bridgeApi, BridgeError, visibleRelated, mergeSeries, mergeHistory, resolveCoverUrl, danmakuIndex, clampOffset, completedPlayback } from '../src/api/bridge.ts';
import { VideoEffectPipeline } from '../src/composables/useWebGlCas.ts';

test('保留 4A 季序，过滤隐藏及重复预约，推荐翻页指向新增作品', () => {
  const rows = ['1', '2', '10', '11', '2'].map(id => ({ series: { id }, upcoming: id === '11' }));
  const visible = visibleRelated(rows, rows[3], new Set());
  assert.deepEqual(visible.rows.map(w => w.series.id), ['1', '2', '10']);
  assert.equal(visible.next, rows[3]);
  assert.equal(visibleRelated(rows, rows[3], new Set(['11'])).next, null);
  assert.equal(mergeSeries([{ id: '1' }], rows.map(w => w.series), new Set(['2']))[1].id, '10');
});

test('末帧钳制、早停、无帧及过期转码不能完播', () => {
  assert.equal(clampOffset(120, 120000), 119.9);
  assert.equal(clampOffset(119.5, 120000), 119.5);
  assert.equal(completedPlayback(true, 8, 120), false);
  assert.equal(completedPlayback(false, 120, 120), false);
  assert.equal(completedPlayback(true, 120, 120, { state: 'cancelled' }), false);
  assert.equal(completedPlayback(true, 119.98, 120, { state: 'completed' }), true);
});

test('弹幕回退定位首个可见项', () => {
  const items = [15, 40, 40, 60].map(timeMS => ({ timeMS }));
  assert.equal(danmakuIndex(items, 61), 4);
  assert.equal(danmakuIndex(items, 40), 1);
});

test('旧详情被取消，重连换端口和密钥，状态与取消接口匹配', async t => {
  let port = 5000;
  globalThis.window = { location: { search: '' }, hongguoDesktop: {
    getBridgeConfig: async () => ({ baseUrl: 'http://127.0.0.1:' + port, token: String(port) }),
  } };
  t.after(() => { delete globalThis.window; });
  const requests = [];
  t.mock.method(globalThis, 'fetch', async (url, opts) => {
    requests.push({ url, opts });
    return Response.json({ state: 'streaming', generation: 5 });
  });
  const first = bridgeApi.getDetail('A');
  await Promise.all([assert.rejects(first, { name: 'AbortError' }), bridgeApi.getDetail('B')]);
  assert.match(requests[0].url, /includeRelated=0&seriesId=B/);
  port++;
  assert.equal((await bridgeApi.getPlayStatus('s')).generation, 5);
  assert.equal(requests[1].url, 'http://127.0.0.1:5001/api/play/status?streamId=s');
  assert.equal(requests[1].opts.headers.get('X-Bridge-Token'), '5001');
  await bridgeApi.cancelLogin('abc');
  assert.equal(requests[2].opts.method, 'POST');
  assert.deepEqual(JSON.parse(requests[2].opts.body), { loginId: 'abc' });
});

test('WebGL 不可用时回到原生画面且可重复销毁', () => {
  const pipeline = new VideoEffectPipeline();
  let fallback = 0;
  assert.equal(pipeline.setCasLevel('standard', {}, { getContext: () => null }, () => fallback++), false);
  assert.equal(fallback, 1);
  pipeline.destroy();
  pipeline.destroy();
});

test('封面地址代理重写与双端观看历史合并排序去重', () => {
  assert.equal(
    resolveCoverUrl('https://p3-reading-sign.fqnovelpic.com/a.heic?x=1&y=2', 'http://127.0.0.1:4567', 'covtok'),
    'http://127.0.0.1:4567/api/cover?url=https%3A%2F%2Fp3-reading-sign.fqnovelpic.com%2Fa.heic%3Fx%3D1%26y%3D2&token=covtok',
  );
  assert.equal(resolveCoverUrl('https://p3-reading-sign.fqnovelpic.com/a.heic', '', ''), '');
  assert.equal(resolveCoverUrl('data:image/png;base64,AAA', '', ''), 'data:image/png;base64,AAA');

  const cloud = [
    { series: { id: '1', title: '剧1', cover: 'https://c/1.jpg', description: '', badge: '', tags: '' }, episodeIndex: 1, episodeId: '10', positionMs: 12000, updatedAt: 100 },
    { series: { id: '2', title: '剧2', cover: 'https://c/2.jpg', description: '', badge: '', tags: '' }, episodeIndex: 2, episodeId: '20', positionMs: 30000, updatedAt: 500 },
  ];
  const local = [
    { series: { id: '1', title: '剧1', cover: '', description: '', badge: '共10集', tags: '' }, episodeIndex: 3, episodeId: '12', positionMs: 45000, updatedAt: 600 },
    { series: { id: '3', title: '隐藏剧', cover: '', description: '', badge: '', tags: '' }, episodeIndex: 0, episodeId: '30', positionMs: 5000, updatedAt: 900 },
  ];
  const merged = mergeHistory(cloud, local, new Set(['3']), true);
  assert.deepEqual(merged.map(r => r.series.id), ['1', '2']);
  assert.equal(merged[0].episodeIndex, 3);
  assert.equal(merged[0].series.cover, 'https://c/1.jpg');
  assert.equal(merged[0].source, 'local');
  assert.equal(merged[1].source, 'cloud');

  const guestOnly = mergeHistory(cloud, local, new Set(['3']), false);
  assert.deepEqual(guestOnly.map(r => r.series.id), ['1']);
});

test('BridgeClient 按调用作用域隔离 LatestRequest，拦截非 JSON 5xx 响应，并支持同步 keepalive 上报进度', async (t) => {
  let configCalls = 0;
  globalThis.window = {
    location: { search: '' },
    hongguoDesktop: {
      getBridgeConfig: async () => {
        configCalls++;
        return { baseUrl: 'http://127.0.0.1:5050', token: 'tok-5050' };
      },
    },
  };
  t.after(() => {
    bridgeApi.setBridgeConfig(null);
    delete globalThis.window;
  });

  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, opts) => {
    calls.push({ url: String(url), opts });
    if (String(url).includes('/api/feed?source=real-drama')) {
      return new Response('<html>502 Bad Gateway</html>', {
        status: 502,
        headers: { 'Content-Type': 'text/html' },
      });
    }
    return Response.json({ items: [], hasMore: false, board: 'ALL', topics: [], positions: {} });
  });

  // 1) home-feed 与 tab-feed 作用域隔离，互不取消；同作用域仍取消旧请求
  const homeFeedPromise = bridgeApi.getFeed('recommend', true, 'home-feed');
  const tabFeedPromise = bridgeApi.getFeed('comic-drama', true, 'tab-feed');
  const [homeRes, tabRes] = await Promise.all([homeFeedPromise, tabFeedPromise]);
  assert.deepEqual(homeRes.items, []);
  assert.deepEqual(tabRes.items, []);

  const homeRank1 = bridgeApi.getRanking('ALL', true, 'home-ranking');
  const tabRank = bridgeApi.getRanking('AI', false, 'tab-ranking');
  await Promise.all([homeRank1, tabRank]);

  const sameScopeFirst = bridgeApi.getFeed('recommend', false, 'home-feed');
  const sameScopeSecond = bridgeApi.getFeed('comic-drama', false, 'home-feed');
  await Promise.all([assert.rejects(sameScopeFirst, { name: 'AbortError' }), sameScopeSecond]);

  // 2) 非 JSON 502 响应返回可读 BridgeError 而非 SyntaxError
  await assert.rejects(
    bridgeApi.getFeed('real-drama', false, 'tab-feed'),
    (err) => err instanceof BridgeError && err.failure.code === 'HTTP_502' && err.failure.retryable === true,
  );

  // 3) 同步 keepalive 进度上报不触发异步 getBridgeConfig()
  const callsBeforeKeepalive = configCalls;
  const series = { id: 's1', title: '测试短剧', cover: '', description: '', badge: '', tags: '' };
  const sent = bridgeApi.uploadProgressKeepalive(series, 'ep1', 2, 42000, 120000, 60);
  assert.equal(sent, true);
  assert.equal(configCalls, callsBeforeKeepalive, 'keepalive flush must use synchronous cached config');
  const lastCall = calls[calls.length - 1];
  assert.equal(lastCall.url, 'http://127.0.0.1:5050/api/account/progress');
  assert.equal(lastCall.opts.keepalive, true);
  assert.equal(lastCall.opts.headers.get('X-Bridge-Token'), 'tok-5050');
  assert.equal(JSON.parse(lastCall.opts.body).positionMs, 42000);

  // 清除缓存后返回 false
  bridgeApi.setBridgeConfig(null);
  assert.equal(bridgeApi.uploadProgressKeepalive(series, 'ep1', 2, 42000, 120000, 60), false);
});
