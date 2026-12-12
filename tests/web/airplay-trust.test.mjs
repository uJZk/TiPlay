import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createAirPlayTrustNotification } from '../../site/play/airplay-trust.js';

function fixture(language = 'en') {
  let now = 0;
  const nodes = Object.fromEntries(['heading', 'name', 'name-help', 'name-scroll', 'details', 'timing', 'allow', 'once', 'reject'].map(key => [key, {
    textContent: '', listeners: {}, addEventListener(type, fn) { this.listeners[type] = fn; }, click() { this.listeners.click(); },
  }]));
  const doc = { activeElement: null };
  const previous = { isConnected: true, getClientRects: () => [1], focus() { doc.activeElement = this; } };
  doc.activeElement = previous;
  const root = { hidden: true, ownerDocument: doc,
    contains(element) { return element === this || Object.values(nodes).includes(element); },
    focus() { doc.activeElement = this; },
    querySelector(selector) { return nodes[selector.match(/data-trust-([\w-]+)/)[1]]; } };
  const timers = new Map(), sent = [];
  let nextTimer = 0;
  const notification = createAirPlayTrustNotification(root, event => sent.push(event), language, {
    now: () => now,
    setTimer(fn, delay) { const id = ++nextTimer; timers.set(id, { fn, deadline: now + delay }); return id; },
    clearTimer(id) { timers.delete(id); },
  });
  function tick(time) {
    now = time;
    for (const [id, timer] of timers) if (timer.deadline <= now) { timers.delete(id); timer.fn(); }
  }
  return { nodes, root, notification, sent, tick, doc, previous };
}

test('a five-second prompt disappears without granting or sending automatic consent', () => {
  const f = fixture();
  f.notification.update({ id: 'first', name: '<script>untrusted</script>', mediaType: 'video', remainingMillis: 5000 });
  assert.equal(f.root.hidden, false);
  assert.equal(f.nodes.name.textContent, 'From “<script>untrusted</script>”.');
  f.tick(4999); assert.equal(f.root.hidden, false);
  f.tick(5000); assert.equal(f.root.hidden, true);
  f.nodes.once.click();
  assert.deepEqual(f.sent, []);
  f.notification.update({ id: 'first', name: 'Retry', mediaType: 'video', remainingMillis: 5000 });
  assert.equal(f.root.hidden, true, 'an expired ID cannot reopen on a delayed poll');
});

test('a mirror prompt stays actionable past five seconds up to its original deadline', () => {
  const f = fixture();
  const prompt = { id: 'mirror', mediaType: 'mirror', remainingMillis: 15000 };
  f.notification.update(prompt);
  f.tick(6000);
  assert.equal(f.root.hidden, false);
  f.notification.update(prompt);
  f.tick(15000);
  assert.equal(f.root.hidden, true);
  assert.deepEqual(f.sent, []);
});

test('polls cannot extend the original deadline and forged durations are bounded', () => {
  const f = fixture();
  f.notification.update({ id: 'first', mediaType: 'video', remainingMillis: 999999 });
  f.tick(4000);
  f.notification.update({ id: 'first', mediaType: 'video', remainingMillis: 5000 });
  f.tick(5000);
  assert.equal(f.root.hidden, true);
  assert.deepEqual(f.sent, []);
});

test('only a click on the live prompt sends an explicit Allow or Reject over control', () => {
  const f = fixture();
  f.notification.update({ id: 'first', mediaType: 'video', remainingMillis: 5000 });
  f.nodes.once.click(); f.nodes.once.click();
  assert.deepEqual(f.sent, [{ k: 'ap-trust', id: 'first', allow: true, remember: false }]);
  assert.equal(f.root.hidden, true);
  f.notification.update({ id: 'second', mediaType: 'video', remainingMillis: 5000 });
  f.nodes.reject.click();
  assert.deepEqual(f.sent[1], { k: 'ap-trust', id: 'second', allow: false, remember: false });
  f.notification.update({ id: 'second', mediaType: 'video', remainingMillis: 3000 });
  assert.equal(f.root.hidden, true);
});

test('server cancellation and disconnect invalidate old UI actions', () => {
  const f = fixture();
  f.notification.update({ id: 'first', mediaType: 'video', remainingMillis: 5000 });
  f.notification.update(null);
  f.nodes.once.click(); assert.deepEqual(f.sent, []);
  f.notification.update({ id: 'second', mediaType: 'video', remainingMillis: 5000 });
  f.notification.clear();
  f.nodes.once.click(); assert.deepEqual(f.sent, []);
  assert.equal(f.root.hidden, true);
});

test('invalid status input never displays consent', () => {
  const f = fixture();
  for (const invalid of [null, {}, { id: 12, remainingMillis: 5000 }, { id: 'bad', remainingMillis: Infinity },
    { id: 'bad', remainingMillis: 0 }, { id: 'x'.repeat(65), remainingMillis: 5000 }]) {
    f.notification.update(invalid); assert.equal(f.root.hidden, true);
  }
});

test('only persistent identities offer always allow, while every sender can allow once', () => {
  const f = fixture();
  for (const verified of [true, false]) {
    const id = String(verified);
    f.notification.update({ id, remainingMillis: 5000, verified, mediaType: 'audio', name: 'iPhone' });
    assert.equal(f.nodes.allow.textContent, 'Always allow');
    assert.equal(f.nodes.allow.hidden, !verified);
    assert.equal(f.nodes.allow.disabled, !verified);
    assert.equal(f.nodes.once.textContent, 'Allow once');
    assert.equal(f.nodes.heading.textContent, 'Allow AirPlay audio');
    assert.equal(f.nodes.details.textContent, 'Plays audio.');
    f.nodes.once.click();
    assert.deepEqual(f.sent.at(-1), { k: 'ap-trust', id, allow: true, remember: false });
  }
});

test('always allow cannot promise persistence for an anonymous sender', () => {
  const f = fixture();
  for (const verified of [true, false]) {
    const id = String(verified);
    f.notification.update({ id, verified, mediaType: 'video', remainingMillis: 5000 });
    const previous = f.sent.length;
    f.nodes.allow.click();
    if (verified) assert.deepEqual(f.sent.at(-1), { k: 'ap-trust', id, allow: true, remember: true });
    else {
      assert.equal(f.sent.length, previous);
      assert.equal(f.root.hidden, false);
      f.nodes.once.click();
      assert.deepEqual(f.sent.at(-1), { k: 'ap-trust', id, allow: true, remember: false });
    }
  }
});

test('casting type explains screen takeover, and unknown values never invent a type', () => {
  const f = fixture();
  for (const [mediaType, title] of [['mirror', 'mirroring'], ['video', 'video'], ['photo', 'photos']]) {
    f.notification.update({ id: mediaType, mediaType, remainingMillis: 5000, verified: true });
    assert.ok(f.nodes.heading.textContent.includes(title));
    assert.match(f.nodes.details.textContent, /in place of the current picture/);
  }
  f.notification.update({ id: 'other', mediaType: '<video>', name: '\u0000\n', remainingMillis: 5000 });
  assert.equal(f.root.hidden, true);
});

test('Chinese consent titles describe the known media type without a generic prompt', () => {
  const f = fixture('zh');
  for (const [mediaType, title] of [['video', '允许 AirPlay 视频投屏'], ['mirror', '允许 AirPlay 镜像'],
    ['audio', '允许 AirPlay 音频投放'], ['photo', '允许 AirPlay 照片投放']]) {
    f.notification.update({ id: mediaType, mediaType, remainingMillis: 5000 });
    assert.equal(f.nodes.heading.textContent, title);
    assert.equal(f.root.hidden, false);
  }
  f.notification.update({ id: 'pending', mediaType: 'unknown', remainingMillis: 5000 });
  assert.equal(f.root.hidden, true);
});


test('consent descriptions use the media type without assuming a CarPlay session', () => {
  for (const [language, messages] of Object.entries({
    en: { audio: 'Plays audio.', mirror: 'Shows the device screen in place of the current picture.',
      video: 'Plays video in place of the current picture.', photo: 'Shows photos in place of the current picture.' },
    zh: { audio: '将播放音频。', mirror: '将显示设备屏幕，替换当前画面。',
      video: '将播放视频，替换当前画面。', photo: '将显示照片，替换当前画面。' },
  })) {
    const f = fixture(language);
    for (const [mediaType, expected] of Object.entries(messages)) {
      f.notification.update({ id: mediaType, mediaType, remainingMillis: 5000 });
      assert.equal(f.nodes.details.textContent, expected);
    }
  }
});


test('time-limited consent receives focus once and restores it without sending a decision', () => {
  for (const language of ['en', 'zh']) {
    const f = fixture(language);
    const prompt = { id: 'first', verified: true, mediaType: 'video', remainingMillis: 5000 };
    f.notification.update(prompt);
    assert.equal(f.doc.activeElement, f.root);
    assert.equal(f.nodes.timing.textContent, language === 'zh' ? '请在几秒内回应。' : 'Respond within a few seconds.');
    f.doc.activeElement = f.nodes.once;
    f.notification.update(prompt);
    assert.equal(f.doc.activeElement, f.nodes.once, 'polling must not steal focus from an action');
    f.tick(5000);
    assert.equal(f.doc.activeElement, f.previous);
    assert.deepEqual(f.sent, []);
  }
});

test('closing a prompt leaves focus alone if the user moved elsewhere', () => {
  const f = fixture();
  f.notification.update({ id: 'first', mediaType: 'video', remainingMillis: 5000 });
  const elsewhere = {};
  f.doc.activeElement = elsewhere;
  f.notification.clear();
  assert.equal(f.doc.activeElement, elsewhere);
  assert.deepEqual(f.sent, []);
});

test('consent dialog includes the time warning in its accessible description', () => {
  const html = readFileSync(new URL('../../site/play/index.html', import.meta.url), 'utf8');
  assert.match(html, /id="airplay-trust"[^>]*role="alertdialog"[^>]*tabindex="-1"[^>]*aria-describedby="airplay-trust-name airplay-trust-details airplay-trust-timing"/);
  assert.match(html, /id="airplay-trust-timing"[^>]*data-trust-timing/);
});


test('a timed consent takes priority and returns the notification stack to the top', () => {
  const html = readFileSync(new URL('../../site/play/index.html', import.meta.url), 'utf8');
  const stack = html.slice(html.indexOf('<div class="notification-stack">'));
  assert.ok(stack.indexOf('id="airplay-trust"') < stack.indexOf('id="browser-notice"'));
  assert.ok(stack.indexOf('id="airplay-trust"') < stack.indexOf('id="location-notice"'));
  const f = fixture();
  const container = { scrollTop: 180, contains: () => false, addEventListener() {}, removeEventListener() {} };
  f.root.closest = selector => { assert.equal(selector, '.notification-stack'); return container; };
  f.notification.update({ id: 'visible', mediaType: 'mirror', remainingMillis: 5000 });
  assert.equal(container.scrollTop, 0);
  container.scrollTop = 50;
  f.notification.update({ id: 'visible', mediaType: 'mirror', remainingMillis: 4000 });
  assert.equal(container.scrollTop, 50, 'repeat heartbeats do not prevent manual scrolling');
});

test('ending timed consent returns focus to its previous visible notice without undoing a user scroll', () => {
  for (const userScrolled of [false, true]) {
    const f = fixture();
    let listener;
    f.doc.defaultView = { innerWidth: 400, innerHeight: 240 };
    const fallback = { isConnected: true, getClientRects: () => [1],
      getBoundingClientRect: () => ({ left: 10, right: 100, top: 30, bottom: 70 }),
      focus: () => { f.doc.activeElement = fallback; } };
    const container = {
      scrollTop: 150,
      contains: el => el === f.previous || el === fallback,
      getBoundingClientRect: () => ({ left: 0, right: 400, top: 0, bottom: 240 }),
      addEventListener: (_type, fn) => { listener = fn; }, removeEventListener() {},
      querySelectorAll: () => [fallback], focus() { f.doc.activeElement = this; },
    };
    f.previous.getBoundingClientRect = () => container.scrollTop === 150
      ? { left: 10, right: 100, top: 30, bottom: 70 }
      : { left: 10, right: 100, top: 300, bottom: 340 };
    f.root.closest = () => container;
    f.notification.update({ id: 'fresh', mediaType: 'video', remainingMillis: 5000 });
    assert.equal(container.scrollTop, 0);
    if (userScrolled) { container.scrollTop = 80; listener(); }
    f.notification.clear();
    assert.equal(container.scrollTop, userScrolled ? 80 : 150);
    assert.equal(f.doc.activeElement, userScrolled ? fallback : f.previous);
  }
});

test('long sender names remain complete, keyboard reachable and explicitly marked as scrollable', () => {
  const html = readFileSync(new URL('../../site/play/index.html', import.meta.url), 'utf8');
  assert.match(html, /id="airplay-trust-name"[^>]*tabindex="0"[^>]*aria-describedby="airplay-trust-name-help"/);
  for (const language of ['en', 'zh']) {
    const f = fixture(language);
    f.nodes.name.clientHeight = 20;
    f.nodes.name.scrollHeight = 100;
    f.nodes.name.scrollTop = 70;
    const identity = '国'.repeat(80);
    f.notification.update({ id: 'long', name: identity, mediaType: 'mirror', remainingMillis: 5000 });
    assert.ok(f.nodes.name.textContent.includes(identity));
    assert.equal(f.nodes.name.scrollTop, 0);
    assert.equal(f.nodes['name-scroll'].hidden, false);
    assert.match(f.nodes['name-help'].textContent, language === 'zh' ? /滚动/ : /Scroll/);
    f.nodes.name.scrollHeight = 20;
    f.notification.update({ id: 'short', name: 'iPhone', mediaType: 'mirror', remainingMillis: 5000 });
    assert.equal(f.nodes['name-scroll'].hidden, true);
  }
});

test('the original scroll offset is captured before revealing the consent card', () => {
  const f = fixture();
  const stack = { scrollTop: 150, contains: e => e === f.previous,
    addEventListener() {}, removeEventListener() {}, querySelectorAll: () => [] };
  f.root.closest = () => stack;
  let hidden = true;
  Object.defineProperty(f.root, 'hidden', { get() { return hidden; }, set(value) {
    hidden = value;
    if (!value) stack.scrollTop += 100; // Browser scroll anchoring after insertion.
  } });
  f.notification.update({ id: 'anchored', mediaType: 'mirror', remainingMillis: 5000 });
  assert.equal(stack.scrollTop, 0);
  f.notification.clear();
  assert.equal(stack.scrollTop, 150, 'restore the position that existed before the card was inserted');
});
