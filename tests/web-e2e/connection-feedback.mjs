// SPDX-License-Identifier: GPL-3.0-only
// Optional Chromium coverage of the production connection form and its local feedback.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { listen, closeServer } from './resources.mjs';

const { chromium } = createRequire(import.meta.url)('playwright-core');
const root = fileURLToPath(new URL('../../site/play/', import.meta.url));
const css = await readFile(resolve(root, 'style.css'), 'utf8');
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.wasm': 'application/wasm', '.json': 'application/json' };
// Only the data transport is stubbed. The page, validation, SRP client, HTTP fetch,
// connection callbacks and rendering are production code; no real phone is used.
const transportFixture = `
  export function gatherLocalOffer() { throw Error('not used by the fixture'); }
  export function createRtcMediaTransport(options) {
    return { async connect() {
      try { return await options.exchange('synthetic-offer'); }
      finally { window.__pairSettlements = (window.__pairSettlements || 0) + 1; }
    }, close() {},
      bye() { return Promise.resolve(); }, stats() { return {}; }, isConnected() { return false; } };
  }
`;
const pairing = [];
const server = createServer(async (request, response) => {
  try {
    const url = new URL(request.url, 'http://localhost');
    if (url.pathname === '/hello') {
      response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      response.end(JSON.stringify({ app: 'TiPlay', protocol: 1, videoTransport: 'webrtc-track-v1' }));
      return;
    }
    if (url.pathname === '/rtc/pair/start' && request.method === 'POST') {
      pairing.push(response); // held until this test sends a synthetic HTTP 401
      return;
    }
    const file = resolve(root, `.${url.pathname === '/' ? '/index.html' : url.pathname}`);
    assert.ok(file.startsWith(resolve(root) + sep));
    response.setHeader('Content-Type', types[extname(file)] || 'application/octet-stream');
    response.setHeader('Cache-Control', 'no-store');
    response.end(await readFile(file));
  } catch { if (!response.headersSent) response.writeHead(404); response.end(); }
});

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitForPairing(index) {
  for (let i = 0; i < 400 && pairing.length <= index; i++) await delay(25);
  assert.ok(pairing[index], `pairing request ${index} did not reach the loopback fixture`);
  return pairing[index];
}
function rejectPairing(response) {
  if (!response.writableEnded) response.writeHead(401, { 'Content-Type': 'application/json' }).end('{}');
}
function inside(rect, safe) {
  return rect.top >= safe.top - 1 && rect.bottom <= safe.bottom + 1 &&
    rect.left >= safe.left - 1 && rect.right <= safe.right + 1;
}
async function bounds(locator) {
  return locator.evaluate(element => {
    const r = element.getBoundingClientRect();
    return { top: r.top, bottom: r.bottom, left: r.left, right: r.right, height: r.height };
  });
}
async function safeViewport(page) {
  return page.evaluate(() => {
    const panel = document.querySelector('#panel'), box = panel.getBoundingClientRect();
    const style = getComputedStyle(panel), visual = window.visualViewport;
    const scale = panel.clientHeight ? box.height / panel.clientHeight : 1;
    const top = (visual?.offsetTop ?? 0) + (parseFloat(style.scrollPaddingTop) || 0) * scale;
    const bottom = (visual?.offsetTop ?? 0) + Math.min(box.height, visual?.height ?? innerHeight) -
      (parseFloat(style.scrollPaddingBottom) || 0) * scale;
    const left = (visual?.offsetLeft ?? 0) + (parseFloat(style.paddingLeft) || 0) * scale;
    const right = (visual?.offsetLeft ?? 0) + Math.min(box.width, visual?.width ?? innerWidth) -
      (parseFloat(style.paddingRight) || 0) * scale;
    return { top, bottom, left, right, scale };
  });
}

let browser;
try {
  await listen(server, '127.0.0.1');
  const origin = `http://127.0.0.1:${server.address().port}`;
  const phone = `127.0.0.1:${server.address().port}`;
  browser = await chromium.launch({ executablePath: process.env.CHROMIUM || '/usr/bin/chromium', headless: true,
    args: ['--no-sandbox', '--no-proxy-server', '--disable-dev-shm-usage'] });

  async function open({ viewport = { width: 320, height: 180 }, locale = 'en-US', insets = {}, zoom = 1,
                        stubRtc = false, unabortableFirstPair = false } = {}) {
    const context = await browser.newContext({ viewport, locale, serviceWorkers: 'block' });
    const blocked = [], errors = [];
    if (unabortableFirstPair) await context.addInitScript(() => {
      const fetchOriginal = window.fetch.bind(window); let first = true;
      window.fetch = (input, init = {}) => {
        if (first && new URL(input, location.href).pathname === '/rtc/pair/start') {
          first = false;
          // Force one response to arrive after retirement, even though the app
          // correctly aborts the real request; all other fetches keep their signal.
          const { signal: _signal, ...uncancellable } = init;
          return fetchOriginal(input, uncancellable);
        }
        return fetchOriginal(input, init);
      };
    });
    await context.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) { blocked.push('external request blocked'); await route.abort(); return; }
      if (stubRtc && url.pathname === '/webrtc-transport.js') {
        await route.fulfill({ status: 200, contentType: 'text/javascript', body: transportFixture }); return;
      }
      if (url.pathname === '/style.css' && (Object.keys(insets).length || zoom !== 1)) {
        let body = css;
        for (const side of ['top', 'bottom', 'left', 'right'])
          body = body.replaceAll(`env(safe-area-inset-${side})`, `${insets[side] ?? 0}px`);
        if (zoom !== 1) body += `\nbody { zoom: ${zoom}; }\n`;
        await route.fulfill({ status: 200, contentType: 'text/css', body }); return;
      }
      await route.continue();
    });
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.name));
    await page.goto(`${origin}/`, { waitUntil: 'load' });
    await page.waitForFunction(() => Boolean(document.querySelector('#connect').textContent.trim()));
    return { context, page, blocked, errors };
  }

  const views = [
    { viewport: { width: 320, height: 180 } },
    { viewport: { width: 320, height: 180 }, insets: { top: 44, right: 44, bottom: 0, left: 0 } },
    { viewport: { width: 320, height: 180 }, insets: { top: 10, right: 10, bottom: 30, left: 44 }, zoom: 1.5 },
    { viewport: { width: 320, height: 240 }, insets: { top: 20, right: 20, bottom: 20, left: 20 } },
    // Smaller CSS viewport approximates zoom; insets are correspondingly scaled.
    { viewport: { width: 213, height: 120 }, insets: { top: 29, right: 29 } },
  ];
  for (const locale of ['en-US', 'zh-CN']) for (const view of views)
    for (const field of ['code', 'host']) for (const action of ['enter', 'click']) {
      const { context, page, blocked, errors } = await open({ ...view, locale });
      const viewport = view.viewport, inset = view.insets ?? {};
      try {
        await page.locator('#code').fill(field === 'code' ? '' : '1234');
        await page.locator('#host').fill(field === 'host' ? 'invalid' : '');
        if (action === 'enter') { await page.locator(`#${field}`).focus(); await page.keyboard.press('Enter'); }
        else await page.locator('#connect').click();
        const input = page.locator(`#${field}`), jump = page.locator(`#${field}-error-link`), message = page.locator('#message');
        const label = `${locale} ${viewport.width}x${viewport.height} ${field} ${action}`;
        assert.equal(await input.evaluate(el => document.activeElement === el), true, `${label}: focus stays editable`);
        assert.equal(await input.getAttribute('aria-invalid'), 'true', `${label}: error state is associated with field`);
        assert.match(await input.getAttribute('aria-describedby'), /\bmessage\b/, `${label}: field describes the error`);
        if (field === 'host') assert.match(await input.getAttribute('aria-describedby'), /\bhost-help\b/);
        let safe = await safeViewport(page);
        assert.ok(inside(await bounds(input), safe), `${label}: focused field is fully within the safe viewport`);
        assert.equal(await jump.isVisible(), true, `${label}: error navigation is rendered`);
        assert.ok((await jump.textContent()).trim(), `${label}: navigation has a label`);
        assert.ok((await message.textContent()).trim(), `${label}: the original error is present`);
        assert.equal(await page.evaluate(() => Boolean(document.querySelector('#connect').compareDocumentPosition(
          document.querySelector('#message')) & Node.DOCUMENT_POSITION_FOLLOWING)), true, `${label}: error follows Connect`);
        const group = await bounds(page.locator(`#${field}`).locator('..'));
        if (group.height <= safe.bottom - safe.top)
          assert.ok(inside(await bounds(jump), safe), `${label}: fitting error link is visible with the field`);
        if (locale === 'en-US' && field === 'code' && action === 'enter' && view.zoom === 1.5 && inset.top > 0) {
          // Negative control: move the real input into the strip between the raw
          // inset and its zoom-scaled safe edge. The check must reject that strip.
          const original = await page.locator('#panel').evaluate(panel => panel.scrollTop);
          const target = (inset.top + safe.top) / 2;
          const under = await input.evaluate((element, { target, scale }) => {
            const panel = document.querySelector('#panel');
            panel.scrollBy({ top: (element.getBoundingClientRect().top - target) / scale, behavior: 'auto' });
            const r = element.getBoundingClientRect();
            return { top: r.top, bottom: r.bottom, left: r.left, right: r.right };
          }, { target, scale: safe.scale });
          assert.ok(under.top >= inset.top - 1 && under.top < safe.top - 1, `${label}: negative control enters the unsafe strip`);
          assert.equal(inside(under, safe), false, `${label}: zoom-scaled inset rejects the unsafe strip`);
          await page.locator('#panel').evaluate((panel, top) => { panel.scrollTop = top; }, original);
          safe = await safeViewport(page);
          assert.ok(inside(await bounds(input), safe), `${label}: restoring scroll restores safe focus`);
        }
        await page.keyboard.press('Tab');
        assert.equal(await jump.evaluate(el => document.activeElement === el), true, `${label}: Tab reaches error navigation`);
        safe = await safeViewport(page);
        assert.ok(inside(await bounds(jump), safe), `${label}: focused navigation is in the safe viewport`);
        await page.keyboard.press('Enter');
        assert.equal(await message.evaluate(el => document.activeElement === el), true, `${label}: navigation focuses the original error`);
        let rect = await bounds(message);
        const connect = await bounds(page.locator('#connect'));
        assert.ok(rect.top >= connect.bottom - 1, `${label}: error is visually below Connect`);
        safe = await safeViewport(page);
        assert.ok(rect.top >= safe.top - 1 && rect.top < safe.bottom && rect.left >= safe.left - 1 && rect.right <= safe.right + 1,
          `${label}: error begins below the safe top`);
        // Long text may exceed the viewport: keyboard scroll must reach the end.
        for (let i = 0; i < 18 && rect.bottom > safe.bottom + 1; i++) {
          await page.keyboard.press('ArrowDown'); await page.waitForTimeout(50); rect = await bounds(message);
          safe = await safeViewport(page);
        }
        assert.ok(rect.bottom <= safe.bottom + 1, `${label}: error end can be read`);
        const other = field === 'code' ? 'host' : 'code';
        await page.locator(`#${other}`).fill(other === 'host' ? '192.0.2.1' : '2345');
        assert.ok((await message.textContent()).trim(), `${label}: unrelated field edit keeps current error`);
        await input.fill(field === 'code' ? '1234' : '192.0.2.1');
        assert.equal(await message.textContent(), '', `${label}: editing the invalid field clears its error`);
        assert.equal(await input.getAttribute('aria-invalid'), 'false');
        assert.equal(await jump.isHidden(), true);
        assert.deepEqual(blocked, [], `${label}: no external request`);
        assert.deepEqual(errors, [], `${label}: no unhandled page error`);
      } finally { await context.close(); }
    }

  async function startPair(page, code) {
    const index = pairing.length;
    await page.locator('#code').fill(code);
    await page.locator('#host').fill(phone);
    await page.locator('#connect').click();
    return waitForPairing(index);
  }
  async function openSettings(page) {
    await page.locator('#reconnect-settings').click();
    assert.equal(await page.locator('#panel').isVisible(), true);
  }
  async function expectBadCode(page) {
    await page.waitForFunction(() => document.querySelector('#code').getAttribute('aria-invalid') === 'true');
    assert.ok((await page.locator('#message').textContent()).trim());
  }
  // A real SRP HTTP 401 returns to the editable field and can be cleared by a new phone address.
  {
    const insets = { top: 44, right: 44 };
    const { context, page, blocked, errors } = await open({ stubRtc: true, insets });
    try {
      const pending = await startPair(page, '1234'); rejectPairing(pending); await expectBadCode(page);
      assert.equal(await page.locator('#code').evaluate(el => document.activeElement === el), true);
      assert.match(await page.locator('#code').getAttribute('aria-describedby'), /\bmessage\b/);
      assert.equal(await page.locator('#code-error-link').isVisible(), true);
      const safe = await safeViewport(page);
      assert.ok(inside(await bounds(page.locator('#code')), safe));
      assert.ok(inside(await bounds(page.locator('#code-error-link')), safe));
      await page.locator('#host').fill('192.0.2.2');
      assert.equal(await page.locator('#message').textContent(), '');
      assert.equal(await page.locator('#code').getAttribute('aria-invalid'), 'false');
      assert.deepEqual(blocked, []); assert.deepEqual(errors, []);
    } finally { await context.close(); }
  }
  // A user already focused in settings must not lose focus when the 401 arrives.
  {
    const { context, page, blocked, errors } = await open({ stubRtc: true });
    try {
      const pending = await startPair(page, '1234'); await openSettings(page);
      await page.locator('#diagnostics').evaluate(el => { el.open = true; });
      await page.locator('#stats-toggle').focus(); rejectPairing(pending); await expectBadCode(page);
      assert.equal(await page.locator('#stats-toggle').evaluate(el => document.activeElement === el), true);
      assert.deepEqual(blocked, []); assert.deepEqual(errors, []);
    } finally { await context.close(); }
  }
  // Retire one pending authentication and start a newer one before the old 401 returns.
  {
    const { context, page, blocked, errors } = await open({ stubRtc: true, unabortableFirstPair: true });
    try {
      const old = await startPair(page, '1234'); await openSettings(page);
      await page.locator('#disconnect').click();
      const current = await startPair(page, '4321');
      const oldResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/rtc/pair/start' && response.status() === 401);
      rejectPairing(old); await oldResponse;
      await page.waitForFunction(() => window.__pairSettlements >= 1);
      assert.equal(await page.locator('#panel').isHidden(), true, 'retired 401 cannot stop the replacement');
      assert.equal(await page.locator('#message').textContent(), '');
      assert.equal(await page.locator('#code').inputValue(), '4321');
      rejectPairing(current); await expectBadCode(page);
      assert.equal(await page.locator('#code').inputValue(), '4321');
      assert.deepEqual(blocked, []); assert.deepEqual(errors, []);
    } finally { await context.close(); }
  }
  console.log('[connection-feedback-e2e] checks passed');
} finally { await browser?.close(); await closeServer(server); }
