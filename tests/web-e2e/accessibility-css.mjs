// SPDX-License-Identifier: GPL-3.0-only
// Optional Chromium check of production CSS; does not establish vehicle behavior.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
const { chromium } = createRequire(import.meta.url)('playwright-core');
const css = path => readFileSync(new URL(`../../site/play/${path}`, import.meta.url), 'utf8');
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM ?? '/usr/bin/chromium', args: ['--no-sandbox', '--no-proxy-server'] });
try {
  const page = await browser.newPage({ viewport: { width: 640, height: 240 } });
  await page.setContent(`<div class="notification-stack"><aside class="tiplay-notification"><div class="airplay-trust-actions"><button>Always allow</button><button>Allow once</button><button>Reject</button></div></aside></div><div class="airplay-player" data-preparing><media-container class="media-skin" data-theme="default"><div class="media-buffering-indicator" data-visible></div></media-container></div>`);
  for (const path of ['style.css', 'airplay-trust.css', 'airplay-controls.css', 'vendor/videojs/skin.min.css']) await page.addStyleTag({ content: css(path) });
  const buttons = page.locator('.airplay-trust-actions button');
  for (let i = 0; i < await buttons.count(); i++) {
    await buttons.nth(i).scrollIntoViewIfNeeded();
    assert.ok((await buttons.nth(i).boundingBox()).height >= 48);
  }
  const spinner = page.locator('.media-buffering-indicator');
  const animation = () => spinner.evaluate(el => getComputedStyle(el).getPropertyValue('--media-spinner-animation').trim());
  assert.match(await animation(), /media-spinner-fade/);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  assert.equal(await animation(), 'none');
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-reduced-transparency', value: 'reduce' }] });
  if (await page.evaluate(() => matchMedia('(prefers-reduced-transparency: reduce)').matches)) {
    const filters = await page.locator('.tiplay-notification').evaluate(el => {
      const style = getComputedStyle(el);
      return [style.backdropFilter, style.webkitBackdropFilter];
    });
    assert.ok(filters.every(value => !value || value === 'none'));
  } else console.log('Reduced transparency media query unsupported; check on a supported browser.');
  // Start with a real keyboard traversal, so :focus-visible follows user input.
  await page.keyboard.press('Tab');
  const focused = page.locator('.tiplay-notification button:focus-visible');
  assert.equal(await focused.count(), 1, 'keyboard focus must be visible on a notification action');
  const focusStyle = () => focused.evaluate(el => {
    const focus = getComputedStyle(el), card = getComputedStyle(el.closest('.tiplay-notification'));
    return { color: focus.outlineColor, style: focus.outlineStyle, width: parseFloat(focus.outlineWidth), background: card.backgroundColor };
  });
  const rgb = text => {
    const parts = text.match(/\d*\.?\d+/g)?.map(Number);
    assert.ok(parts && parts.length >= 3, `unrecognized color: ${text}`);
    return parts.slice(0, 3);
  };
  const luminance = channels => {
    const linear = channels.map(value => value / 255).map(value => value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4);
    return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2];
  };
  const contrast = (a, b) => {
    const values = [luminance(a), luminance(b)].sort((x, y) => x - y);
    return (values[1] + 0.05) / (values[0] + 0.05);
  };
  for (const scheme of ['light', 'dark']) {
    await cdp.send('Emulation.setEmulatedMedia', { features: [
      { name: 'prefers-color-scheme', value: scheme },
      { name: 'prefers-reduced-transparency', value: 'reduce' },
    ] });
    const style = await focusStyle();
    assert.notEqual(style.style, 'none');
    assert.ok(style.width >= 3, `${scheme}: missing focus outline`);
    if (await page.evaluate(() => matchMedia('(prefers-reduced-transparency: reduce)').matches)) {
      assert.ok(contrast(rgb(style.color), rgb(style.background)) >= 3,
        `${scheme}: focus ${style.color} against ${style.background}`);
    }
  }
  await cdp.send('Emulation.setEmulatedMedia', { features: [{ name: 'forced-colors', value: 'active' }] });
  if (await page.evaluate(() => matchMedia('(forced-colors: active)').matches)) {
    const forced = await focusStyle();
    const systemHighlight = await page.evaluate(() => {
      const probe = document.createElement('span');
      probe.style.color = 'Highlight';
      document.body.append(probe);
      const color = getComputedStyle(probe).color;
      probe.remove();
      return color;
    });
    assert.notEqual(forced.style, 'none');
    assert.ok(forced.width >= 3);
    assert.equal(forced.color, systemHighlight);
  } else console.log('Forced colors emulation unsupported; verify with a supported browser.');
  console.log('[accessibility-css-e2e] checks passed');
} finally { await browser.close(); }
