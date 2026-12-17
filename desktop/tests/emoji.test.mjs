// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import test from 'node:test';
import { normalizeReservationId, renderBracketEmojis } from '../src/utils/emoji.ts';

test('renderBracketEmojis converts HongGuo bracket emojis and keeps unknown tags intact', () => {
  assert.equal(
    renderBracketEmojis('感觉这老头是王敦[笑哭]起码认字了[捂脸][赞][爱慕][爽][偷笑]'),
    '感觉这老头是王敦😂起码认字了🤦👍😍🤩🤭',
  );
  assert.equal(renderBracketEmojis('没毛病[OK] 好的[ok]\uFFFC'), '没毛病👌 好的👌');
  assert.equal(renderBracketEmojis('保留未知[不存在的表情]原样'), '保留未知[不存在的表情]原样');
  assert.equal(renderBracketEmojis('普通纯文本弹幕'), '普通纯文本弹幕');
});

test('normalizeReservationId strips reservation namespace prefix', () => {
  assert.equal(normalizeReservationId('reservation:751234567890'), '751234567890');
  assert.equal(normalizeReservationId('751234567890'), '751234567890');
  assert.equal(normalizeReservationId('  reservation:123  '), '123');
});
