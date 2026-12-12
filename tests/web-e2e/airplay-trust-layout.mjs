// SPDX-License-Identifier: GPL-3.0-only
// Optional real Chromium checks for the production AirPlay consent component.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { listen, closeServer } from './resources.mjs';

const { chromium } = createRequire(import.meta.url)('playwright-core');
const root = fileURLToPath(new URL('../../site/play/', import.meta.url));
const contentTypes = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.wasm': 'application/wasm', '.json': 'application/json' };
const server = createServer(async (request, response) => {
  try {
    const url = new URL(request.url, 'http://localhost');
    const file = resolve(root, `.${url.pathname === '/' ? '/index.html' : url.pathname}`);
    assert.ok(file.startsWith(resolve(root) + sep));
    response.setHeader('Content-Type', contentTypes[extname(file)] || 'application/octet-stream');
    response.setHeader('Cache-Control', 'no-store');
    response.end(await readFile(file));
  } catch { response.writeHead(404); response.end(); }
});

let browser;
try {
  await listen(server, '127.0.0.1');
  const origin = `http://127.0.0.1:${server.address().port}`;
  browser = await chromium.launch({ executablePath: process.env.CHROMIUM || undefined, headless: true,
    args: ['--no-sandbox', '--no-proxy-server', '--disable-dev-shm-usage'] });
  const styles = Object.fromEntries(await Promise.all(['style.css', 'airplay-trust.css'].map(async path =>
    [path, await readFile(resolve(root, path), 'utf8')])));

  async function open({ viewport = { width: 360, height: 220 }, locale = 'en-US', insets = {} } = {}) {
    const context = await browser.newContext({ viewport, locale, serviceWorkers: 'block' });
    await context.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) { await route.abort(); return; }
      const name = url.pathname.slice(1);
      if (Object.hasOwn(styles, name) && Object.keys(insets).length) {
        let css = styles[name];
        for (const side of ['top', 'bottom', 'left', 'right'])
          css = css.replaceAll(`env(safe-area-inset-${side})`, `${insets[side] ?? 0}px`);
        await route.fulfill({ status: 200, contentType: 'text/css', body: css });
      } else await route.continue();
    });
    const page = await context.newPage();
    await page.goto(`${origin}/`, { waitUntil: 'load' });
    // The real app is loaded, but this isolated producer provides deterministic consent events.
    await page.evaluate(async () => {
      const { createAirPlayTrustNotification } = await import('/airplay-trust.js');
      window.consentResults = [];
      window.openConsent = (prompt, language = 'en', useTestClock = false) => {
        window.consent?.clear();
        let now = 0, nextId = 0;
        const timers = new Map();
        const clock = useTestClock ? {
          now: () => now,
          setTimer: (fn, delay) => { const id = ++nextId; timers.set(id, { fn, deadline: now + delay }); return id; },
          clearTimer: id => timers.delete(id),
        } : {};
        window.advanceConsent = delta => {
          now += delta;
          for (const [id, timer] of timers) if (timer.deadline <= now) { timers.delete(id); timer.fn(); }
        };
        window.consent = createAirPlayTrustNotification(document.querySelector('#airplay-trust'),
          event => window.consentResults.push(event), language, clock);
        window.consent.update(prompt);
      };
    });
    return { context, page };
  }
  const prompt = (id, remainingMillis = 5000) => ({ id, name: '国'.repeat(80), mediaType: 'mirror', verified: true, remainingMillis });
  const visibleInStack = rect => rect.top >= rect.stackTop - .1 && rect.bottom <= rect.stackBottom + .1 &&
    rect.left >= rect.stackLeft - .1 && rect.right <= rect.stackRight + .1;
  async function bounds(locator) {
    return locator.evaluate(element => {
      const r = element.getBoundingClientRect(), s = document.querySelector('.notification-stack').getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, left: r.left, right: r.right,
        stackTop: s.top, stackBottom: s.bottom, stackLeft: s.left, stackRight: s.right };
    });
  }

  async function rendered(locator) {
    return locator.evaluate(element => {
      for (let node = element; node; node = node.parentElement) {
        const style = getComputedStyle(node);
        if (style.display === 'none' || style.visibility !== 'visible' || Number(style.opacity) <= 0) return false;
      }
      return element.getBoundingClientRect().width > 0 && element.getBoundingClientRect().height > 0;
    });
  }
  const tabOrder = ['#airplay-trust-name', '[data-trust-allow]', '[data-trust-once]', '[data-trust-reject]'];
  async function checkTabs(page, label) {
    for (const selector of tabOrder) {
      await page.keyboard.press('Tab');
      const target = page.locator(selector);
      assert.equal(await target.evaluate(el => document.activeElement === el), true, `${label}: ${selector} receives focus`);
      assert.equal(await rendered(target), true, `${label}: ${selector} is rendered`);
      assert.ok(visibleInStack(await bounds(target)), `${label}: ${selector} is within the visible stack`);
    }
  }

  // Effective CSS viewport dimensions approximate browser zoom; env() substitutions approximate insets.
  for (const language of ['en', 'zh']) for (const scale of [1, 1.25, 1.5]) for (const safe of [0, 20]) {
    const viewport = { width: Math.floor(320 / scale), height: Math.floor(180 / scale) };
    const { page, context } = await open({ viewport, locale: language === 'zh' ? 'zh-CN' : 'en-US',
      insets: { top: safe / scale, bottom: safe / scale } });
    try {
      await page.evaluate(({ input, language }) => openConsent(input, language), { input: prompt('long-name'), language });
      const name = page.locator('#airplay-trust-name'), card = page.locator('#airplay-trust');
      const size = await name.evaluate(el => ({ text: el.textContent, client: el.clientHeight, height: el.scrollHeight,
        line: parseFloat(getComputedStyle(el).lineHeight), horizontal: el.scrollWidth > el.clientWidth }));
      assert.equal((size.text.match(/国/g) || []).length, 80, 'displayed identity retains the full fixture name');
      assert.ok(size.client >= size.line - .5, `at least one line must be readable: ${JSON.stringify({ viewport, safe, size })}`);
      assert.equal(size.horizontal, false, 'names wrap rather than requiring horizontal scrolling');
      assert.equal(await card.locator('[data-trust-name-scroll]').isVisible(), size.height > size.client);
      const timing = card.locator('[data-trust-timing]');
      assert.equal(await rendered(name), true);
      assert.equal(await rendered(timing), true);
      assert.ok(visibleInStack(await bounds(timing)));
      const buttons = card.locator('button:visible');
      assert.equal(await buttons.count(), 3, 'verified sender must expose all three actions');
      for (const button of await buttons.all()) {
        assert.equal(await rendered(button), true, 'action and ancestors must be visibly rendered');
        assert.ok((await button.textContent()).trim(), 'action must have a visible label');
        assert.ok(visibleInStack(await bounds(button)));
      }
      const cdp = await context.newCDPSession(page);
      const document = await cdp.send('DOM.getDocument');
      async function ax(selector) {
        const query = await cdp.send('DOM.querySelector', { nodeId: document.root.nodeId, selector });
        const node = await cdp.send('DOM.describeNode', { nodeId: query.nodeId });
        return JSON.stringify((await cdp.send('Accessibility.getPartialAXTree',
          { backendNodeId: node.node.backendNodeId, fetchRelatives: false })).nodes);
      }
      assert.ok((await ax('#airplay-trust')).includes('国'.repeat(80)), 'accessible description retains the whole name');
      assert.match(await ax('#airplay-trust-name'), language === 'zh' ? /设备名称可滚动查看/ : /Scroll to read the full device name/);
      await name.focus();
      for (let i = 0; i < 15; i++) await page.keyboard.press('ArrowDown');
      await page.waitForTimeout(350); // Chromium's keyboard scrolling can animate.
      const scroll = await name.evaluate(el => ({ top: el.scrollTop, client: el.clientHeight, height: el.scrollHeight }));
      if (scroll.height > scroll.client) assert.ok(scroll.top > 0 && scroll.top + scroll.client >= scroll.height - 1,
        'keyboard can reach the end of the identity');
    } finally { await context.close(); }
  }

  for (const [left, right] of [[44, 14], [14, 44], [44, 20], [20, 44]]) {
    const { page, context } = await open({ viewport: { width: 320, height: 180 }, insets: { left, right } });
    try {
      await page.evaluate(input => openConsent(input), prompt('asymmetric'));
      const stack = await page.locator('.notification-stack').boundingBox();
      assert.ok(stack.x >= left && stack.x + stack.width <= 320 - right, `safe insets ${left}/${right}`);
      await checkTabs(page, `safe insets ${left}/${right}`);
    } finally { await context.close(); }
  }

  // Tiny viewports need vertical card and horizontal action scrolling. Keyboard focus stays in view.
  for (const viewport of [{ width: 150, height: 90 }, { width: 180, height: 110 }]) {
    const { page, context } = await open({ viewport });
    try {
      await page.evaluate(input => openConsent(input), prompt('tiny'));
      await checkTabs(page, `tiny viewport ${JSON.stringify(viewport)}`);
    } finally { await context.close(); }
  }

  for (const mode of ['expire', 'answer', 'scroll']) {
    const { page, context } = await open();
    try {
      const initial = await page.evaluate(async ({ input }) => {
        const stack = document.querySelector('.notification-stack'), card = document.querySelector('#browser-notice');
        const root = document.querySelector('#airplay-trust');
        const initialDisplay = getComputedStyle(root).display;
        card.hidden = false;
        card.querySelector('button').textContent = 'Close';
        card.querySelector('p').textContent = 'Existing notice.';
        for (let i = 0; i < 8; i++) { const node = card.cloneNode(true); node.id = `notice-${i}`; stack.append(node); }
        stack.scrollTop = 400;
        const target = [...stack.querySelectorAll('button')].find(button => {
          const r = button.getBoundingClientRect(), s = stack.getBoundingClientRect();
          return r.top >= s.top && r.bottom <= s.bottom;
        });
        target.focus({ preventScroll: true });
        window.originalFocus = target;
        const result = { display: initialDisplay, top: stack.scrollTop, y: target.getBoundingClientRect().top };
        openConsent(input, 'en', true);
        return result;
      }, { input: prompt(mode) });
      assert.equal(initial.display, 'none');
      assert.notEqual(await page.locator('#airplay-trust').evaluate(el => getComputedStyle(el).display), 'none');
      if (mode === 'expire') await page.evaluate(() => advanceConsent(5000));
      if (mode === 'answer') await page.locator('[data-trust-allow]').click();
      let anchorY;
      if (mode === 'scroll') {
        const stack = page.locator('.notification-stack'), box = await stack.boundingBox();
        await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
        await page.mouse.wheel(0, 220);
        await page.waitForFunction(() => document.querySelector('.notification-stack').scrollTop > 0);
        anchorY = await page.locator('#notice-0').evaluate(el => el.getBoundingClientRect().top);
        await page.evaluate(() => consent.clear());
      }
      const end = await page.evaluate(() => ({ display: getComputedStyle(document.querySelector('#airplay-trust')).display,
        scroll: document.querySelector('.notification-stack').scrollTop, y: originalFocus.getBoundingClientRect().top,
        original: document.activeElement === originalFocus, anchorY: document.querySelector('#notice-0').getBoundingClientRect().top,
        focusVisible: (() => { const r = document.activeElement.getBoundingClientRect(), s = document.querySelector('.notification-stack').getBoundingClientRect();
          return r.top >= s.top && r.bottom <= s.bottom && r.left >= s.left && r.right <= s.right; })(), sent: consentResults }));
      assert.equal(end.display, 'none');
      assert.equal(end.sent.length, mode === 'answer' ? 1 : 0);
      if (mode === 'answer') assert.equal(end.sent[0].allow, true);
      if (mode === 'scroll') {
        assert.ok(Math.abs(end.anchorY - anchorY) < 1, 'user-scrolled content stays in place');
        assert.ok(end.focusVisible, 'focus does not move to an offscreen control');
      } else {
        assert.equal(end.scroll, initial.top);
        assert.ok(Math.abs(end.y - initial.y) < 1, 'old visible content returns to its original position');
        assert.equal(end.original, true);
      }
    } finally { await context.close(); }
  }
  console.log('[airplay-trust-layout-e2e] checks passed');
} finally { await browser?.close(); await closeServer(server); }
