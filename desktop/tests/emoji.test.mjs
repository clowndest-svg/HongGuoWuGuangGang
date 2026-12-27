// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import test from 'node:test';
import { TAG_TO_EMOJI, normalizeReservationId, renderBracketEmojis } from '../src/utils/emoji.ts';

test('renderBracketEmojis converts HongGuo bracket emojis and keeps unknown tags intact', () => {
  assert.equal(
    renderBracketEmojis('感觉这老头是王敦[笑哭]起码认字了[捂脸][赞][爱慕][爽][偷笑]'),
    '感觉这老头是王敦😂起码认字了🤦👍😍🤩🤭',
  );
  assert.equal(renderBracketEmojis('没毛病[OK] 好的[ok]\uFFFC'), '没毛病👌 好的👌');
  assert.equal(renderBracketEmojis('保留未知[不存在的表情]原样'), '保留未知[不存在的表情]原样');
  assert.equal(renderBracketEmojis('普通纯文本弹幕'), '普通纯文本弹幕');
});

test('renderBracketEmojis supports fullwidth brackets and all 15 unified TV emoji tags', () => {
  assert.equal(renderBracketEmojis('全角测试［笑哭］【捂脸】【OK】［ok］\uFFFC'), '全角测试😂🤦👌👌');
  assert.equal(renderBracketEmojis('未知全角【不存在】［还是不存在］原样保留'), '未知全角【不存在】［还是不存在］原样保留');
  assert.equal(renderBracketEmojis('错配括号[笑哭】与【捂脸]原样保留'), '错配括号[笑哭】与【捂脸]原样保留');

  const tvUnifiedTags = [
    ['100', '💯'],
    ['叹气', '😮‍💨'],
    ['哈欠', '🥱'],
    ['小红花', '🌸'],
    ['抓狂', '😫'],
    ['来看我', '👀'],
    ['灵机一动', '💡'],
    ['牛', '🐮'],
    ['猫', '🐱'],
    ['看', '👀'],
    ['药丸', '💊'],
    ['衰', '😩'],
    ['钱', '💰'],
    ['闪电', '⚡'],
    ['OK', '👌'],
  ];
  for (const [tag, expected] of tvUnifiedTags) {
    assert.equal(TAG_TO_EMOJI[`[${tag}]`], expected, `missing/mismatched TAG_TO_EMOJI entry for [${tag}]`);
    assert.equal(renderBracketEmojis(`[${tag}]`), expected);
    assert.equal(renderBracketEmojis(`［${tag}］`), expected);
    assert.equal(renderBracketEmojis(`【${tag}】`), expected);
  }
});

test('normalizeReservationId strips reservation namespace prefix', () => {
  assert.equal(normalizeReservationId('reservation:751234567890'), '751234567890');
  assert.equal(normalizeReservationId('751234567890'), '751234567890');
  assert.equal(normalizeReservationId('  reservation:123  '), '123');
});
