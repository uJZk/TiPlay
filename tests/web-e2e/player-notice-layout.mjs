// SPDX-License-Identifier: GPL-3.0-only
// Optional real Chromium checks for asynchronous AirPlay playback notices.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { listen, closeServer } from './resources.mjs';

const { chromium } = createRequire(import.meta.url)('playwright-core');
const root = fileURLToPath(new URL('../../site/play/', import.meta.url));
const app = await readFile(resolve(root, 'app.js'), 'utf8');
const wiring = app.split('\n').find(line => line.startsWith('const airplayControls = createAirPlayControls('));
const onFailure = wiring?.match(/onFailure: (\(slot, result\) => \{.*\}) \}\);$/)?.[1];
assert.ok(onFailure, 'the production page must expose its current local notice callback for this fixture');
// Use the production callback body as an ES module, allowed by the real page CSP.
const fixture = `
  import { createAirPlayControls } from '/airplay-controls.js';
  import { createBrowserNotice } from '/browser-notice.js';
  import { createAirPlayTrustNotification } from '/airplay-trust.js';
  window.installPlayerFixture = language => {
    const playerNotice = createBrowserNotice(document.querySelector('#player-notice'), language);
    const playerControlsNotice = createBrowserNotice(document.querySelector('#player-controls-notice'), language);
    const receiverNotice = createBrowserNotice(document.querySelector('#receiver-notice'), language);
    const sent = [];
    const controls = createAirPlayControls(document.querySelector('#stage'), event => sent.push(event), language, {
      host: () => 'phone.invalid', credentials: () => ({ code: 'fixture', session: 'fixture' }),
      fetchPhone: async () => { throw Error('synthetic media unavailable'); },
      loadPlayer: async () => { throw Error('synthetic player unavailable'); },
      onFailure: ${onFailure},
    });
    // The consent clock is controlled by the test; this does not measure its real deadline.
    const trust = createAirPlayTrustNotification(document.querySelector('#airplay-trust'), () => {}, language,
      { now: () => 0, setTimer: () => 1, clearTimer: () => {} });
    window.playerFixture = { controls, receiverNotice, trust, sent };
  };
`;
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.wasm': 'application/wasm', '.json': 'application/json' };
const styles = Object.fromEntries(await Promise.all(['style.css', 'airplay-trust.css'].map(async name =>
  [name, await readFile(resolve(root, name), 'utf8')])));
const server = createServer(async (request, response) => {
  try {
    const url = new URL(request.url, 'http://localhost');
    if (url.pathname === '/notice-fixture.js') return response.writeHead(200, { 'Content-Type': 'text/javascript', 'Cache-Control': 'no-store' }).end(fixture);
    const file = resolve(root, `.${url.pathname === '/' ? '/index.html' : url.pathname}`);
    assert.ok(file.startsWith(resolve(root) + sep));
    const body = await readFile(file);
    response.writeHead(200, { 'Content-Type': types[extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' });
    response.end(body);
  } catch { if (!response.headersSent) response.writeHead(404); response.end(); }
});

let browser;
try {
  await listen(server, '127.0.0.1');
  const origin = `http://127.0.0.1:${server.address().port}`;
  browser = await chromium.launch({ executablePath: process.env.CHROMIUM || '/usr/bin/chromium', headless: true,
    args: ['--no-sandbox', '--no-proxy-server', '--disable-dev-shm-usage'] });

  async function open({ viewport, locale, insets = {} }) {
    const context = await browser.newContext({ viewport, locale, serviceWorkers: 'block' });
    await context.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) { await route.abort(); return; }
      const name = url.pathname.slice(1);
      // Suppress the page's main instance so its handlers do not share the fixture's DOM.
      if (name === 'app.js') { await route.fulfill({ status: 200, contentType: 'text/javascript', body: '/* component fixture */' }); return; }
      if (Object.hasOwn(styles, name) && Object.keys(insets).length) {
        let css = styles[name];
        for (const side of ['top', 'bottom', 'left', 'right'])
          css = css.replaceAll(`env(safe-area-inset-${side})`, `${insets[side] ?? 0}px`);
        await route.fulfill({ status: 200, contentType: 'text/css', body: css });
      } else await route.continue();
    });
    const page = await context.newPage(), failures = [];
    page.on('pageerror', error => failures.push(`pageerror: ${error.name}`));
    page.on('response', response => { if (response.status() >= 400) failures.push(`http: ${response.status()} ${new URL(response.url()).pathname}`); });
    page.on('requestfailed', request => { if (new URL(request.url()).origin === origin) failures.push(`request failed: ${new URL(request.url()).pathname}`); });
    await page.goto(`${origin}/`, { waitUntil: 'load' });
    await page.evaluate(async language => { await import('/notice-fixture.js'); window.installPlayerFixture(language); },
      locale.startsWith('zh') ? 'zh' : 'en');
    return { page, context, failures };
  }
  async function rectangle(locator) {
    return locator.evaluate(element => {
      const r = element.getBoundingClientRect(), s = document.querySelector('.notification-stack').getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, left: r.left, right: r.right,
        stackTop: s.top, stackBottom: s.bottom, stackLeft: s.left, stackRight: s.right,
        viewportWidth: innerWidth, viewportHeight: innerHeight };
    });
  }
  const contained = (r, insets = {}) => r.top >= r.stackTop - 1 && r.bottom <= r.stackBottom + 1 &&
    r.left >= r.stackLeft - 1 && r.right <= r.stackRight + 1 &&
    r.stackTop >= (insets.top ?? 0) - 1 && r.stackBottom <= r.viewportHeight - (insets.bottom ?? 0) + 1 &&
    r.stackLeft >= (insets.left ?? 0) - 1 && r.stackRight <= r.viewportWidth - (insets.right ?? 0) + 1 &&
    r.top >= (insets.top ?? 0) - 1 && r.bottom <= r.viewportHeight - (insets.bottom ?? 0) + 1 &&
    r.left >= (insets.left ?? 0) - 1 && r.right <= r.viewportWidth - (insets.right ?? 0) + 1;
  async function visibleAfterScroll(locator, label, insets) {
    await locator.scrollIntoViewIfNeeded();
    assert.equal(await locator.isVisible(), true, `${label}: content is rendered`);
    const opaque = await locator.evaluate(element => {
      for (let node = element; node; node = node.parentElement) {
        const style = getComputedStyle(node);
        if (style.display === 'none' || style.visibility !== 'visible' || Number(style.opacity) <= 0) return false;
      }
      return true;
    });
    assert.equal(opaque, true, `${label}: the content and ancestors are not transparent or hidden`);
    assert.ok(contained(await rectangle(locator), insets), `${label}: content fits the visible notice stack after scrolling`);
  }
  for (const language of ['en', 'zh']) for (const view of [
    { viewport: { width: 320, height: 180 }, insets: { left: 44, right: 14 } },
    { viewport: { width: 320, height: 360 } }, { viewport: { width: 800, height: 480 } },
  ]) {
    const { page, context, failures } = await open({ ...view, locale: language === 'zh' ? 'zh-CN' : 'en-US' });
    const video = { id: 40, kind: 'video', resource: 'fixture-video', revision: 1, playing: true };
    try {
      // Faults are synthetic asynchronous media/initialization errors, not button outcomes.
      await page.evaluate(value => playerFixture.controls.update(value), video);
      const visual = page.locator('#player-notice'), control = page.locator('#player-controls-notice');
      await visual.waitFor({ state: 'visible' });
      assert.equal(await visual.locator('p').textContent(), language === 'zh'
        ? '无法播放视频，请从 iPhone 重试。' : 'Unable to play video. Try again from your iPhone.');
      const first = await rectangle(visual);
      assert.ok(Math.abs(first.top - first.stackTop) <= 1, 'a single playback notice starts at the page notice stack top');
      assert.equal(await page.evaluate(() => playerFixture.sent.some(event => event.k === 'ap-state' && event.failed === true)), true);
      await visibleAfterScroll(visual.locator('p'), 'visual failure message', view.insets);
      await visibleAfterScroll(visual.locator('button'), 'visual failure close button', view.insets);
      // Generic receiver failure is independent, as the protocol does not correlate owners.
      await page.evaluate(() => playerFixture.receiverNotice.update({ id: 'synthetic-receiver', text: 'Receiver failure.' }));
      const receiver = page.locator('#receiver-notice');
      await receiver.waitFor({ state: 'visible' });
      // Retiring the visual resource can reveal an already-existing audio item, whose controls fail independently.
      await page.evaluate(() => { playerFixture.controls.update(null); playerFixture.controls.update({ id: 55, kind: 'audio' }); });
      await control.waitFor({ state: 'visible' });
      assert.equal(await control.locator('p').textContent(), language === 'zh'
        ? '无法显示 AirPlay 音频控制，请重新加载本页。' : 'Unable to show AirPlay audio controls. Reload this page.');
      await page.evaluate(() => { document.querySelector('.notification-stack').scrollTop = 0; });
      const order = await page.evaluate(() => ['#player-notice', '#player-controls-notice', '#receiver-notice'].map(selector => {
        const r = document.querySelector(selector).getBoundingClientRect(); return { top: r.top, bottom: r.bottom };
      }));
      assert.ok(order[0].bottom <= order[1].top + 1 && order[1].bottom <= order[2].top + 1,
        'independent visible notices never overlap');
      for (const [card, label] of [[visual, 'visual'], [control, 'audio controls'], [receiver, 'receiver']]) {
        await visibleAfterScroll(card.locator('p'), `${label} message`, view.insets);
        await visibleAfterScroll(card.locator('button'), `${label} close button`, view.insets);
      }
      // A time-limited consent takes priority above page notices and never dismisses them.
      await page.evaluate(() => playerFixture.trust.update({ id: 'fixture-consent', name: 'iPhone', mediaType: 'mirror', verified: true, remainingMillis: 5000 }));
      const trust = page.locator('#airplay-trust'); await trust.waitFor({ state: 'visible' });
      const priority = await rectangle(trust);
      assert.ok(Math.abs(priority.top - priority.stackTop) <= 1, 'approval stays at the top of the notice stack');
      await page.evaluate(() => playerFixture.trust.clear());
      assert.equal(await visual.isVisible(), true); assert.equal(await control.isVisible(), true);
      // Dismissing one card and later heartbeats cannot dismiss or resurrect the others.
      await visibleAfterScroll(visual.locator('button'), 'visual close after approval', view.insets);
      await visual.locator('button').click();
      assert.equal(await visual.isHidden(), true); assert.equal(await control.isVisible(), true);
      await page.evaluate(() => { playerFixture.controls.update(null); playerFixture.controls.update({ id: 55, kind: 'audio' }); });
      await control.waitFor({ state: 'visible' });
      assert.equal(await visual.isHidden(), true, 'retirement and same background item do not reopen dismissed visual error');
      assert.equal(await receiver.isVisible(), true, 'receiver fault remains independent');
      // A different photo is a new failure and is allowed to appear after dismissal.
      await page.evaluate(() => playerFixture.controls.update({ id: 56, kind: 'photo', resource: 'fixture-photo', outputAllowed: true }));
      await visual.waitFor({ state: 'visible' });
      assert.equal(await visual.locator('p').textContent(), language === 'zh'
        ? '无法显示照片，请从 iPhone 重试。' : 'Unable to display photo. Try again from your iPhone.');
      await page.evaluate(() => playerFixture.controls.update(null, { sessionEnded: true }));
      assert.equal(await visual.isHidden(), true);
      assert.equal(await control.isHidden(), true);
      assert.equal(await receiver.isVisible(), true, 'independent receiver notice is not cleared by the player');
      assert.deepEqual(failures, [], 'page and fixture must have no script errors or failing resource responses');
      console.log(`ok - ${language} ${view.viewport.width}x${view.viewport.height}: page-top player notice, scroll and independent lifecycle`);
    } finally { await context.close(); }
  }
  console.log('all player notice layout checks passed');
} finally {
  await browser?.close();
  await closeServer(server);
}
