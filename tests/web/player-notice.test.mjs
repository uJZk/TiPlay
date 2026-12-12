// SPDX-License-Identifier: GPL-3.0-only
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createBrowserNotice } from '../../site/play/browser-notice.js';

test('page playback failures remain at the top and respect dismissal and foreground transitions', () => {
  const nodes = Object.fromEntries(['heading', 'message', 'close'].map(k => [k, { textContent: '', addEventListener(_type, cb) { this.click = cb; } }]));
  const root = { hidden: true, querySelector(s) { return nodes[s.match(/data-browser-(\w+)/)[1]]; } };
  const underlying = createBrowserNotice(root, 'zh');
  const notice = { update(next) { if (!next) underlying.reset(); else { underlying.update(next); underlying.setVisible(next.visible); } } };
  notice.update({ id: 1, text: '播放不可用', visible: true }); assert.equal(root.hidden, false);
  nodes.close.click(); assert.equal(root.hidden, true);
  notice.update({ id: 1, text: '播放不可用', visible: false });
  notice.update({ id: 1, text: '播放不可用', visible: true }); assert.equal(root.hidden, true);
  notice.update({ id: 2, text: '照片不可用', visible: true }); assert.equal(root.hidden, false);
  notice.update(null); assert.equal(root.hidden, true);
  const html = readFileSync(new URL('../../site/play/index.html', import.meta.url), 'utf8');
  const stack = html.slice(html.indexOf('<div class="notification-stack">'), html.indexOf('<noscript>'));
  assert.ok(stack.indexOf('id="player-notice"') > stack.indexOf('id="airplay-trust"'));
  assert.ok(stack.includes('aria-live="polite"'));
});
