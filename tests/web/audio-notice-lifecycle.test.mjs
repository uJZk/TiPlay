// SPDX-License-Identifier: GPL-3.0-only
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createReceiverNoticeTracker } from '../../site/play/receiver-presentation.js';
import { createBrowserNotice } from '../../site/play/browser-notice.js';

const app = readFileSync(new URL('../../site/play/app.js', import.meta.url), 'utf8');
const extract = name => new RegExp(`function ${name}\\([^\\n]*\\) \\{([\\s\\S]*?)\\n\\}`).exec(app)[0];
const generation = /onVideoGeneration: (generation => \{[\s\S]*?\n      \}),/.exec(app)[1];

function fixture() {
  return new Function('createReceiverNoticeTracker', 'createBrowserNotice', `
    let active = true, streamId = 1, currentVideoGeneration = 1, config = { mode: 'airplay-mirror', epoch: 7 },
      live = true, videoError = null, unsupported = null, videoStats = {}, videoRestart = null, receiverFailure = false;
    let status = { videoSource: 'airplay', receivers: { carplay: { state: 'suspended' }, airplay: { state: 'audio-failed', revision: 5 } } };
    const receiverNotices = createReceiverNoticeTracker();
    const nodes = Object.fromEntries(['heading', 'message', 'close'].map(key => [key, { textContent: '', addEventListener(_, fn) { this.click = fn; } }]));
    const root = { hidden: true, querySelector(selector) { return nodes[selector.match(/data-browser-(\\w+)/)[1]]; } };
    const audioNotice = createBrowserNotice(root), browserNotice = { reset() {}, update() {} }, receiverNotice = { reset() {}, update() {} }, t = key => key;
    const sink = { resetGeneration() {}, delay() {} }, abort = new AbortController(), id = 1;
    const presentationSources = [], outbox = { setPresentationSource(source) { presentationSources.push(source); } };
    let mediaTiming;
    const timingFor = () => ({ plans: () => ({}) }), render = () => {};
    ${extract('updateReceiverNotice')}
    ${extract('onVideoMessage')}
    const onVideoGeneration = ${generation};
    return {
      poll() { updateReceiverNotice(); },
      beginGeneration() { onVideoGeneration(2); },
      config(epoch) { onVideoMessage({ type: 'config', id: 1, videoGeneration: 2, config: { mode: 'airplay-mirror', epoch } }); },
      nextFailure() { status = { ...status, receivers: { ...status.receivers, airplay: { state: 'audio-failed', revision: 6 } } }; updateReceiverNotice(); },
      dismiss() { nodes.close.click(); }, visible() { return !root.hidden; }, presentationSources,
    };
  `)(createReceiverNoticeTracker, createBrowserNotice);
}

test('same mirror epoch across RTC configuration gap retains the unresolved audio notice', () => {
  const f = fixture();
  f.poll(); assert.equal(f.visible(), true);
  f.beginGeneration(); f.poll();
  f.config(7); assert.equal(f.visible(), true, 'the same epoch must not clear the existing audio failure');
  f.config(8); assert.equal(f.visible(), false, 'a different epoch can retire the preceding attempt');
  assert.deepEqual(f.presentationSources, [null, { id: 1, generation: 2, epoch: 7 }, { id: 1, generation: 2, epoch: 8 }]);
  f.nextFailure(); assert.equal(f.visible(), true, 'a new failure revision for the replacement attempt remains reportable');
});

test('a dismissed audio notice stays dismissed across the same RTC configuration gap', () => {
  const f = fixture();
  f.poll(); f.dismiss();
  f.beginGeneration(); f.poll(); f.config(7); f.poll();
  assert.equal(f.visible(), false);
});

test('the first known mirror epoch does not retire an already reported audio fault', () => {
  const f = fixture();
  f.beginGeneration();
  f.poll(); assert.equal(f.visible(), true, 'fault is visible before the first configuration arrives');
  f.config(7); assert.equal(f.visible(), true, 'first identity completes the same unknown attempt, not a replacement');
});

test('a fault dismissed before the first known mirror epoch stays dismissed', () => {
  const f = fixture();
  f.beginGeneration(); f.poll(); f.dismiss();
  f.config(7); f.poll();
  assert.equal(f.visible(), false);
});
