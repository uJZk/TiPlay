// SPDX-License-Identifier: GPL-3.0-only
// The page must work from any path and offline once cached.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { APP_VERSION } from '../../site/play/app-version.js';
import { DEFAULT_HOST, abortable, isCode, normalizeHost } from '../../site/play/link.js';
import { browserDiagnosticEvents, PAGE_VERSION } from '../../site/play/browser-diagnostics.js';
import { createBrowserDiagnosticLog } from '../../site/play/browser-diagnostic-log.js';
import { createBrowserNotice } from '../../site/play/browser-notice.js';
import { phoneSupportsRtcVideo } from '../../site/play/rtc-video.js';
import { createRtcMediaTransport, RTC_TRANSPORT, RTC_FRAGMENT_BYTES } from '../../site/play/webrtc-transport.js';
import { decoderStatsMatch } from '../../site/play/video-diagnostics.js';
import { rtcFailureSummary } from '../../site/play/rtc-diagnostics.js';
import { airPlayContext, airPlayFailed, createReceiverNoticeTracker, videoProblemFor, videoReadyFor, videoSourceFor } from '../../site/play/receiver-presentation.js';

const play = new URL('../../site/play/', import.meta.url);
const read = name => readFileSync(new URL(name, play), 'utf8');

test('host input associates its address instructions with the field', () => {
  const html = read('index.html');
  assert.match(html, /<input\b[^>]*\bid="host"[^>]*\baria-describedby="host-help"/);
  assert.match(html, /<p\b[^>]*\bid="host-help"[^>]*\bdata-i18n="hostHelp"/);
});

test('source replacement requests video-only renegotiation once and ignores old generation messages', async () => {
  const source = /function onVideoMessage\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  const h = new Function(`
    const active = true, streamId = 4, currentVideoGeneration = 2;
    let config = { epoch: 7 }, live = true, videoStats = {}, videoError = null, videoRestart = null, restarts = 0, reject;
    let rtcMedia = { restartVideo() { restarts++; return new Promise((_resolve, no) => { reject = no; }); } };
    const render = () => {};
    ${source}
    return { send: onVideoMessage, state: () => ({ live, restarts, videoError }), retire: () => { rtcMedia = {}; }, reject: error => reject(error) };
  `)();
  h.send({ type: 'video-error', id: 4, videoGeneration: 1, reason: 'video-renegotiation-required' });
  assert.deepEqual(h.state(), { live: true, restarts: 0, videoError: null });
  h.send({ type: 'video-error', id: 4, videoGeneration: 2, reason: 'video-renegotiation-required' });
  h.send({ type: 'video-error', id: 4, videoGeneration: 2, reason: 'video-renegotiation-required' });
  assert.deepEqual(h.state(), { live: false, restarts: 1, videoError: null });
  h.retire(); h.reject(Object.assign(Error('old reply'), { reason: 'old-failure' }));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(h.state().videoError, null, 'a retired video-only exchange cannot update the next owner');
});

test('rejected audio blocks request compact diagnostics only for a first source fault', () => {
  const callback = /onSourceDeadline: (\(\{ first \}\) => \{[\s\S]*?\n  \}),/.exec(read('app.js'))[1];
  const events = []; let snapshots = 0;
  const log = createBrowserDiagnosticLog();
  const report = new Function('faultDiagnostics', 'browserDiagnosticEvents', 'pageStats', 'appearance', 'observeDiagnosticSummary', `return ${callback}`)(
    { report: event => events.push(event) }, browserDiagnosticEvents,
    () => { snapshots++; return { audio: { sourceDeadlineState: 'violated', sourceDeadlineRejectedFrames: 128,
      debug: { contextState: 'running', privateLargeDebug: 'not part of the fault summary' } } }; }, { matches: false }, summary => log.observeSummary(summary));
  report({ first: true });
  for (let i = 0; i < 1000; i++) report({ first: false });
  assert.equal(snapshots, 1); assert.equal(events.length, 1); assert.equal(events[0].k, 'st');
  assert.equal(events[0].v['audio.sourceDeadlineState'], 'violated');
  assert.equal(events[0].v['audio.sourceDeadlineRejectedFrames'], 128);
  assert.ok(!JSON.stringify(events).includes('privateLargeDebug'));
});

test('a media terminal records its current reason before cleanup and cannot retry the same owner twice', () => {
  const source = /function streamEnded\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  const events = [];
  const run = new Function('events', 'failLog', `
    let streamId = 9, terminalDiagnosticId = null, live = true;
    let lastError = Object.assign(new Error('prior connection'), { reason: 'ice-failed' });
    const outbox = { setPresentationSource: value => { if (value !== null) throw Error('expected retirement'); events.push('retire-proof'); } };
    const faultDiagnostics = { reset: () => events.push('fault-reset') };
    const videoAbort = { abort: () => events.push('abort') }, rtcMedia = { close: () => events.push('close') };
    const sink = { stop: () => events.push('sink-stop') }, releaseTouches = () => {};
    const reportDiagnostics = () => { events.push(['diagnostic', lastError.reason]); if (failLog) throw new Error('diagnostic failed'); };
    const scheduleRetry = () => events.push('retry'), backoffDelay = () => 100, stop = () => {};
    let attempt = 0;
    ${source}
    streamEnded('timeout'); streamEnded('network');
    return lastError.reason;
  `);
  assert.equal(run(events), 'timeout');
  assert.deepEqual(events, ['retire-proof', 'fault-reset', ['diagnostic', 'timeout'], 'abort', 'close', 'sink-stop', 'retry']);
  const failed = [];
  assert.equal(run(failed, true), 'timeout');
  assert.deepEqual(failed, events, 'a failed diagnostic cannot bypass any cleanup or create a second retry');
});

test('the terminal decoder snapshot reaches page diagnostics before stream retirement', () => {
  const source = /function onVideoMessage\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  const run = new Function('decoderStatsMatch', `
    const active = true, streamId = 3, config = { epoch: 8 }; let videoStats = { codec: 'old', decodeInFlightFrames: 0 };
    const performanceStats = value => value, render = () => {};
    let terminal;
    const streamEnded = reason => { terminal = { reason, stats: { ...videoStats } }; };
    ${source}
    onVideoMessage({ type: 'end', id: 3, reason: 'decode-stalled', stats: { streamGeneration: 3, codec: 'hvc1.1.6.L93.B0', epoch: 8, decodeInFlightFrames: 48 } });
    return terminal;
  `);
  assert.deepEqual(run(decoderStatsMatch), { reason: 'decode-stalled', stats: { streamGeneration: 3, codec: 'hvc1.1.6.L93.B0', epoch: 8, decodeInFlightFrames: 48 } });
});

test('a queued old worker or codec snapshot cannot refresh the current decoder sample age', () => {
  const source = /function onVideoMessage\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  const run = new Function('decoderStatsMatch', `
    const active = true, streamId = 3, config = { epoch: 8 }; let videoStats = {};
    const performanceStats = value => value, render = () => {};
    ${source}
    onVideoMessage({ type: 'stats', id: 3, stats: { streamGeneration: 3, epoch: 8, decoderStatsSampledAtMs: 100 } });
    onVideoMessage({ type: 'stats', id: 2, stats: { streamGeneration: 2, epoch: 8, decoderStatsSampledAtMs: 300 } });
    onVideoMessage({ type: 'stats', id: 3, stats: { streamGeneration: 3, epoch: 7, decoderStatsSampledAtMs: 500 } });
    return videoStats;
  `);
  assert.deepEqual(run(decoderStatsMatch), { streamGeneration: 3, epoch: 8, decoderStatsSampledAtMs: 100 });
});

test('decoder setup precedes pairing and the first authenticated clock reaches video and audio before media opens', async () => {
  const connect = /async function connectVideo\(\) \{([\s\S]*?)\n\}/.exec(read('app.js'))[0];
  let finishSetup;
  const codecsReady = new Promise(resolve => { finishSetup = resolve; });
  const events = [];
  const run = new Function('codecsReady', 'events', 'abortable', 'createReceiverNoticeTracker', 'createBrowserNotice', `
    let streamId = 0, sink = null, retryTimer, retryCountdownTimer, videoAbort, live, phase, lastViewport, rtcMedia, lastError, videoError, videoRestart, currentVideoGeneration = 1;
    const faultDiagnostics = { reset() {} };
    let rtcProgress, resourceToken, controlClock, outbox = null, heartbeatTimer, mediaTiming;
    const controlWaiters = new Set();
    const link = { code: '1234' }, session = 'owner', PROTOCOL = 1, videoPath = {};
    const clock = { offset: 10, rtt: 2, at: 100 };
    let authenticated = false;
    const tracker = createReceiverNoticeTracker(), receiverTracker = createReceiverNoticeTracker();
    const receiverNodes = Object.fromEntries(['heading', 'message', 'close'].map(key => [key, { textContent: '', addEventListener(_, fn) { this.click = fn; } }]));
    const receiverRoot = { hidden: true, querySelector(selector) { return receiverNodes[selector.match(/data-browser-(\\w+)/)[1]]; } };
    const receiverNotice = createBrowserNotice(receiverRoot);
    const nodes = Object.fromEntries(['heading', 'message', 'close'].map(key => [key, { textContent: '', addEventListener(_, fn) { this.click = fn; } }]));
    const root = { hidden: true, querySelector(selector) { return nodes[selector.match(/data-browser-(\\w+)/)[1]]; } };
    const audioNotice = createBrowserNotice(root);
    const failure = { videoSource: 'airplay', receivers: { carplay: { state: 'suspended' }, airplay: { state: 'audio-failed', revision: 5 } } };
    function reportFailure() { const result = tracker.observe(failure, { mode: 'airplay-mirror', epoch: 1 }); if (result.noticeId) audioNotice.update({ id: result.noticeId, text: 'audio-failed' }); }
    function reportReceiverFailure() { const state = { ...failure, receivers: { ...failure.receivers, airplay: { state: 'playback-failed', revision: 6 } } }; const result = receiverTracker.observe(state, { mode: 'airplay-mirror', epoch: 1 }); if (result.noticeId) receiverNotice.update({ id: result.noticeId, text: 'playback-failed' }); }
    const phoneFetch = () => { throw new Error('No unauthenticated HTTP media/control or clock request is allowed.'); };
    const authenticateRtcOffer = async options => {
      if (options.session !== 'owner' || options.code !== '1234' || options.offer !== 'offer') throw new Error('wrong pairing owner');
      events.push(['pairing', options.session]); return { sdp: 'verified-answer', epoch: 7 };
    };
    const hello = { app: 'TiPlay', protocol: 1, audio: true, transport: 'webrtc-datachannel-v1' };
    const createRtcMediaTransport = options => {
      events.push(['peer-created']);
      return {
        video: null, close() {}, connect: async () => { await options.exchange('offer'); authenticated = true; events.push(['authenticated']); },
        resourceToken: () => 'random-resource-capability', clockSample: () => ({ serverMs: 100, started: 90, ended: 110 }),
        hello: () => hello, openAudio() {},
      };
    };
    const browserAudio = { attach(_signal, value) { events.push(['audio-attach', value]); }, clock: value => events.push(['audio-clock', value]) };
    const mediaTimings = new Map([['carplay', { reset: () => events.push(['timing-reset']), mode() {} }]]);
    const timingFor = mode => mediaTimings.get(mode);
    const render = () => {}, resetReceiverPresentation = () => { tracker.reset(); receiverTracker.reset(); audioNotice.reset(); receiverNotice.reset(); }, reportAppearance = () => events.push(['appearance']), scheduleViewport = () => events.push(['viewport']);
    const setInterval = () => 0, clearInterval = () => {};
    const stop = reason => { throw new Error(reason); }, scheduleRetry = () => { throw new Error('Unexpected retry'); };
    const createClockEstimator = () => ({ observe: (...sample) => { events.push(['clock-sample', ...sample]); return clock; } });
    const postControl = () => {}, applyStatus = () => {}, controlFailed = () => {}, slots = { contacts: () => [] };
    const createControlOutbox = options => {
      if (!authenticated || options.maxInFlight !== 8) throw new Error('control started before authenticated RTC');
    events.push(['outbox']); return { heartbeat: () => events.push(['control-heartbeat']), setPresentationSource() {} };
    };
    ${connect}
    const pending = connectVideo();
    return { pending, setup() { sink = {
      clock: value => events.push(['video-clock', value]), open: () => events.push(['open']), stop() {},
    }; }, reportFailure, dismiss: () => nodes.close.click(), visible: () => !root.hidden, reportReceiverFailure, dismissReceiver: () => receiverNodes.close.click(), receiverVisible: () => !receiverRoot.hidden, reconnect: connectVideo };
  `)(codecsReady, events, abortable, createReceiverNoticeTracker, createBrowserNotice);
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(events, [], 'decoder setup must finish before pairing or control begins');
  run.setup(); finishSetup('avc1'); await run.pending;
  const index = name => events.findIndex(([type]) => type === name);
  assert.ok(index('pairing') >= 0 && index('authenticated') > index('pairing'));
  assert.deepEqual(events.find(([type]) => type === 'clock-sample'), ['clock-sample', 100, 90, 110]);
  for (const name of ['video-clock', 'audio-clock']) {
    const value = events.find(([type, sample]) => type === name && sample !== null);
    assert.deepEqual(value, [name, { offset: 10, rtt: 2, at: 100 }]);
    assert.ok(events.indexOf(value) > index('authenticated') && events.indexOf(value) < index('open'));
  }
  assert.ok(index('outbox') > index('authenticated') && index('outbox') < index('open') && index('control-heartbeat') > index('outbox'));
  assert.deepEqual(events.find(([type]) => type === 'audio-attach')[1], { app: 'TiPlay', protocol: 1, audio: true, transport: 'webrtc-datachannel-v1' });
  run.reportFailure(); assert.equal(run.visible(), true);
  run.dismiss(); assert.equal(run.visible(), false);
  run.reportReceiverFailure(); assert.equal(run.receiverVisible(), true);
  run.dismissReceiver(); assert.equal(run.receiverVisible(), false);
  await run.reconnect();
  for (let i = 0; i < 5; i++) run.reportFailure();
  assert.equal(run.visible(), false, 'successful RTC reconnect and same receiver revision do not reopen the dismissed warning');
  for (let i = 0; i < 5; i++) run.reportReceiverFailure();
  assert.equal(run.receiverVisible(), false, 'RTC reconnect preserves dismissed receiver-failure notice');
});

test('a failed phone capability request retries before pairing and the next attempt includes video', async () => {
  const connect = /async function connectVideo\(\) \{([\s\S]*?)\n\}/.exec(read('app.js'))[0];
  class Channel {
    constructor() { this.readyState = 'connecting'; this.bufferedAmount = 0; }
    send(text) {
      const message = JSON.parse(text);
      if (message.k === 'auth') queueMicrotask(() => this.onmessage({ data: JSON.stringify({
        q: message.q, app: 'TiPlay', protocol: 1, transport: RTC_TRANSPORT,
        audio: true, clockMs: 100, resourceToken: 'r'.repeat(43),
      }) }));
    }
    close() { this.readyState = 'closed'; }
  }
  class Peer extends EventTarget {
    constructor() { super(); this.channels = []; this.video = false; this.iceGatheringState = 'complete'; }
    createDataChannel() { const channel = new Channel(); this.channels.push(channel); return channel; }
    addTransceiver() { this.video = true; return { setCodecPreferences() {} }; }
    async createOffer() { return { type: 'offer', sdp: 'v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n' +
      (this.video ? 'm=video 9 UDP/TLS/RTP/SAVPF 102\r\na=recvonly\r\n' : '') +
      'a=candidate:1 1 udp 1 192.0.2.1 5000 typ host\r\n' }; }
    async setLocalDescription(value) { this.localDescription = value; }
    async setRemoteDescription(value) {
      this.remoteDescription = value;
      for (const channel of this.channels) { channel.readyState = 'open'; channel.onopen(); }
    }
    close() {}
  }
  const offers = [];
  const run = new Function('phoneSupportsRtcVideo', 'abortable', 'transportFactory', 'offers', `
    let streamId = 0, retryTimer, retryCountdownTimer, videoAbort, live, phase, lastViewport, rtcMedia;
    let lastError, videoError, videoRestart, currentVideoGeneration = 1, rtcProgress, resourceToken, controlClock;
    let outbox = null, heartbeatTimer, mediaTiming, attempt = 0, requests = 0, retries = 0;
    const noop = () => {}, faultDiagnostics = { reset: noop }, controlWaiters = new Set();
    const link = { code: '1234' }, session = 'fixture', videoPath = { rtcTrack: true }, codecsReady = Promise.resolve('avc1');
    const phoneFetch = async () => {
      if (++requests === 1) throw new TypeError('Temporary phone startup failure');
      return { ok: true, json: async () => ({ app: 'TiPlay', protocol: 1, videoTransport: 'webrtc-track-v1' }) };
    };
    const authenticateRtcOffer = async ({ offer }) => {
      offers.push(offer);
      return { type: 'answer', sdp: 'v=0\\r\\na=candidate:1 1 udp 1 192.0.2.2 5001 typ host\\r\\n',
        epoch: 7, fragmentBytes: ${RTC_FRAGMENT_BYTES}, transport: '${RTC_TRANSPORT}' };
    };
    const createRtcMediaTransport = transportFactory;
    const sink = { clock: noop, stop: noop, open: noop }, browserAudio = { attach: noop, clock: noop };
    const mediaTimings = new Map([['carplay', { reset: noop, mode: noop }]]), timingFor = () => null;
    const render = noop, resetReceiverPresentation = noop, reportAppearance = noop, scheduleViewport = noop, reportDiagnostics = noop;
    const setInterval = () => 0, clearInterval = noop, setTimeout = () => 0, clearTimeout = noop;
    const stop = reason => { throw Error('Unexpected stop: ' + reason); }, scheduleRetry = () => retries++;
    const createClockEstimator = () => ({ observe: () => null });
    const postControl = noop, applyStatus = noop, controlFailed = noop, slots = { contacts: () => [] };
    const createControlOutbox = () => ({ heartbeat: noop, setPresentationSource: noop }), backoffDelay = () => 1000;
    ${connect}
    return { connectVideo, retries: () => retries, error: () => lastError, close: () => rtcMedia?.close() };
  `)(phoneSupportsRtcVideo, abortable, options => createRtcMediaTransport({ ...options, PeerConnection: Peer,
    videoCodecs: [{ mimeType: 'video/H264', clockRate: 90000 }], probeVideoReceiveLevels: async () => null }), offers);
  try {
    await run.connectVideo();
    assert.equal(run.retries(), 1);
    assert.equal(run.error().rtcReason, 'fetch');
    assert.deepEqual(offers, [], 'failed discovery must not authenticate a data-only offer');
    await run.connectVideo();
    assert.equal(run.retries(), 1);
    assert.equal(offers.length, 1);
    assert.match(offers[0], /\r\nm=video /);
  } finally { run.close(); }
});

function retryPage(lastError) {
  const app = read('app.js');
  const extract = name => new RegExp(`(?:async )?function ${name}\\([^\\n]*\\) \\{([\\s\\S]*?)\\n\\}`).exec(app)[0];
  let now = 0, nextId = 0, statusWrites = 0;
  const timers = new Map(), elements = new Map(), overlays = [], overlayStates = [];
  const $ = id => {
    if (!elements.has(id)) {
      const element = { attributes: {}, setAttribute(name, value) { this.attributes[name] = value; }, removeAttribute(name) { delete this.attributes[name]; } };
      if (id === 'status') {
        let text = '';
        Object.defineProperty(element, 'textContent', { get: () => text, set: value => { text = value; statusWrites++; } });
      }
      elements.set(id, element);
    }
    return elements.get(id);
  };
  const setTimer = (callback, delay, repeat) => {
    const id = ++nextId; timers.set(id, { callback, at: now + delay, repeat }); return id;
  };
  const page = new Function('$', 'Date', 'setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'renderReconnect', 'lastError', 'rtcFailureSummary', 'PAGE_VERSION', 'airPlayContext', 'airPlayFailed', 'createReceiverNoticeTracker', 'videoProblemFor', 'videoReadyFor', 'videoSourceFor', 'createBrowserDiagnosticLog', 'createBrowserNotice', `
    let phase, retryAt, retryTimer, retryCountdownTimer, reconnects = 0, streamId = 0, videoAbort, rtcMedia, rtcProgress, resourceToken, controlClock;
    const controlWaiters = new Set(), codecsReady = new Promise(() => {}), abortable = value => value;
    let active = true, live = false, notice = null, status = null, unsupported = null, outbox = null, config = null;
    let videoError = null, videoRestart = null, currentVideoGeneration = 1;
    let receiverFailure = false, videoNoticeId = null, attempt = 0, portalRevision = null;
    const videoPath = { path: 'rtc' }, newSessionId = () => 'new-session';
    const resizeCanvas = () => {}, scheduleViewport = () => {}, keepScreenOn = () => {}, reportDiagnostics = () => {};
    const receiverNotices = createReceiverNoticeTracker();
    const diagnosticLog = createBrowserDiagnosticLog();
    let heartbeatTimer, statsTimer, lastViewport, fitRequestedAt = 0;
    const browserLocation = { stop() {}, update() {} };
    const noticeFixture = () => {
      const nodes = Object.fromEntries(['heading', 'message', 'close'].map(key => [key, { textContent: '', addEventListener(_, fn) { this.click = fn; } }]));
      const root = { hidden: true, querySelector(selector) { return nodes[selector.match(/data-browser-(\\w+)/)[1]]; } };
      return { root, nodes, notice: createBrowserNotice(root, 'en'), problem: () => root.hidden ? null : { text: nodes.message.textContent } };
    };
    const mainNotice = noticeFixture(), soundNotice = noticeFixture(), playNotice = noticeFixture(), browserNotice = mainNotice.notice, audioNotice = soundNotice.notice, receiverNotice = playNotice.notice;
    const codecName = value => value;
    const videoStats = {};
    const statsVisible = false, link = { code: '1234' }, stage = {}; let session = 'session';
    const airplayControls = { update() {}, videoActive: () => false };
    let trustVisible = true, trustClears = 0;
    const airplayTrust = { clear() { trustVisible = false; trustClears++; }, update() {} };
    const browserAudio = { stop() {}, status() {}, debug() {} }, sink = { stop() {} }, slots = { releaseAll() {} };
    const faultDiagnostics = { reset() {} };
    const cancelViewport = () => {}, cancelMove = () => {}, renderStats = () => {};
    const t = (key, ...args) => args.length ? key + ':' + args.join(',') : key;
    const phoneFetch = () => new Promise(() => {});
    const createClockEstimator = () => ({ observe: () => null, snapshot: () => null });
    ${['applyStatus', 'updateReceiverNotice', 'resetReceiverPresentation', 'statusText', 'retryStatusText', 'pendingCastForCurrentSource', 'observeDiagnosticSummary', 'render', 'scheduleRetry', 'start', 'stop', 'connectVideo'].map(extract).join('\n')}
    return { scheduleRetry, start, stop, connectVideo, reconnects: () => reconnects,
      present(value) {
        phase = 'waiting'; status = value.status ?? null; config = value.config ?? null;
        live = value.live ?? false; unsupported = value.unsupported ?? null;
        updateReceiverNotice();
        render(); return $('status').textContent;
      },
      heartbeat(value) {
        phase = 'waiting'; config = value.config ?? null; live = value.live ?? false; unsupported = value.unsupported ?? null;
        applyStatus(value.status); return $('status').textContent;
      },
      connecting(progress) { phase = 'connecting'; rtcProgress = progress; render(); return $('status').textContent; },
      details() { $('diagnostics').open = true; render(); return $('connection-details').textContent; },
      problem: mainNotice.problem, audioProblem: soundNotice.problem, receiverProblem: playNotice.problem,
      closeMainNotice: () => mainNotice.nodes.close.click(), closeAudioNotice: () => soundNotice.nodes.close.click(), closeReceiverNotice: () => playNotice.nodes.close.click(), inlineMessage: () => $('message').textContent, statusHidden: () => $('status').hidden,
      fieldAttributes: name => $('code' === name ? 'code' : 'host').attributes,
      errorLinkHidden: name => $(name + '-error-link').hidden,
      videoFailed(reason) { videoError = reason; render(); },
      summary(value) { observeDiagnosticSummary(value); render(); },
      trustState: () => ({ visible: trustVisible, clears: trustClears }) };
  `)($, { now: () => now }, (callback, delay) => setTimer(callback, delay, 0), id => timers.delete(id),
    (callback, delay) => setTimer(callback, delay, delay), id => timers.delete(id), value => { overlays.push(value.text); overlayStates.push(value); }, lastError, rtcFailureSummary, PAGE_VERSION,
    airPlayContext, airPlayFailed, createReceiverNoticeTracker, videoProblemFor, videoReadyFor, videoSourceFor, createBrowserDiagnosticLog, createBrowserNotice);
  return {
    ...page, overlays, overlay: () => overlayStates.at(-1), text: () => $('status').textContent,
    statusWrites: () => statusWrites,
    intervals: () => [...timers.values()].filter(timer => timer.repeat).length,
    advance(milliseconds) {
      const target = now + milliseconds;
      for (;;) {
        const next = [...timers.entries()].filter(([, timer]) => timer.at <= target).sort((a, b) => a[1].at - b[1].at)[0];
        if (!next) break;
        const [id, timer] = next; now = timer.at;
        if (timer.repeat) timer.at += timer.repeat; else timers.delete(id);
        timer.callback();
      }
      now = target;
    },
  };
}

test('video negotiation failures expose the safe video reason without changing connection-stage details', () => {
  const strings = new Function('return ' + /const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1])();
  assert.equal(strings.en.rtcVideoCodecFailed, 'This connection can’t show this video format. Reconnect or check Diagnostics.');
  assert.equal(strings.zh.rtcVideoCodecFailed, '此连接无法显示当前视频格式。请重新连接，或在“诊断”中查看详情。');
  assert.equal(strings.en.unsupportedHevc, 'This browser can’t show this HEVC picture. Reconnect to try again.');
  assert.equal(strings.zh.unsupportedHevc, '此浏览器无法显示 HEVC 画面。请重新连接后再试。');
  const page = retryPage();
  page.present({ status: { videoSource: 'carplay' }, config: { mode: 'carplay' } });
  page.videoFailed('codec-profile-not-negotiated');
  assert.equal(page.problem().text, 'rtcVideoCodecFailed');
  assert.match(page.details(), /Video failure：codec-profile-not-negotiated/);
  page.videoFailed('credential\nsecret=do-not-export');
  assert.equal(page.problem(), null, 'generic video faults do not produce a browser notice');
  assert.equal(page.text(), 'pictureUnavailable', 'failed video does not look like an ongoing connection');
  assert.match(page.details(), /Video failure：rtc-video-failed/);
  assert.doesNotMatch(page.details(), /credential|secret|do-not-export/);
  assert.equal(page.present({ status: { videoSource: null, airplay: { kind: 'video', resource: 'movie', ready: false } },
    config: { mode: 'carplay' } }), '', 'retired CarPlay fault does not mask a new cast');
});

test('a foreground video cast preparing without a resource masks retired CarPlay failures', () => {
  const page = retryPage();
  const config = { mode: 'carplay' };
  page.present({ status: { videoSource: 'carplay' }, config });
  page.videoFailed('codec-profile-not-negotiated');
  assert.equal(page.problem().text, 'rtcVideoCodecFailed');
  const carplay = { state: 'failed' };
  assert.equal(page.present({ config, status: { videoSource: 'carplay', airplay: { kind: 'video' },
    receivers: { carplay, airplay: { state: 'loading' } } } }), '');
  assert.equal(page.overlay().live, true, 'pending cast does not show the global waiting surface');
  assert.equal(page.problem(), null, 'retired codec notice closes for the new cast');
  assert.equal(page.present({ status: { videoSource: null, receivers: { carplay, airplay: { state: 'video' } } } }), '');
  assert.equal(page.present({ status: { videoSource: 'carplay', receivers: { carplay } }, config }), 'pictureUnavailable');
  const fresh = retryPage();
  assert.equal(fresh.present({ status: { videoSource: null, receivers: { carplay } } }), 'carPlayFailed', 'a genuine CarPlay failure remains visible');
});

test('repeated summaries do not resurrect a retired CarPlay error during cast takeover', () => {
  const page = retryPage();
  const config = { mode: 'carplay' };
  page.present({ config, status: { videoSource: 'carplay' } });
  page.videoFailed('codec-profile-not-negotiated');
  page.present({ config, status: { videoSource: 'carplay', airplay: { kind: 'video' },
    receivers: { airplay: { state: 'loading' } } } });
  const summary = { 'video.errorReason': 'codec-profile-not-negotiated' };
  const before = page.details();
  for (let i = 0; i < 4; i++) page.summary(summary);
  assert.equal(page.details(), before, 'report and render do not alternate failure and recovery');
  assert.equal(summary['video.errorReason'], 'codec-profile-not-negotiated', 'telemetry remains unchanged');
  page.present({ config, status: { videoSource: 'carplay' } });
  assert.equal((page.details().match(/Video failure：codec-profile-not-negotiated/g) || []).length, 2,
    'the error can be reported again when CarPlay is current');
});

test('waiting messages follow receiver phase and actual video source rather than session availability', () => {
  const page = retryPage(null);
  assert.match(read('app.js'), /waitingPhone: '已连接安卓端，正在等待 iPhone…'/);
  assert.match(read('app.js'), /waitingPhone: 'Connected to Android\. Waiting for iPhone…'/);
  assert.equal(page.present({ status: { state: 'idle' } }), 'waitingSource');
  assert.equal(page.present({ status: { state: 'connecting' } }), 'waitingSource');
  for (const [state, key] of Object.entries({
    preparing: 'carPlayPreparing', blocked: 'carPlayBlocked', disabled: 'carPlayDisabled',
    failed: 'carPlayFailed', recovering: 'carPlayRecovering', stopping: 'carPlayStopping',
    connecting: 'phoneConnecting', ready: 'waitingPhone', waiting: 'waitingPhone',
  })) {
    assert.equal(page.present({ status: { state: 'idle', receivers: { carplay: { state } } } }), key);
  }
  assert.equal(page.present({ status: { videoSource: 'carplay' } }), 'waitingFrame');
  assert.equal(page.present({ status: { videoSource: 'airplay' } }), 'waitingVideo');
  assert.equal(page.present({ config: { mode: 'carplay' } }), 'waitingFrame');
  assert.equal(page.present({ config: { mode: 'airplay-mirror' } }), 'waitingVideo');
  assert.equal(page.present({ status: { airplay: { kind: 'audio' } } }), '');
  assert.equal(page.statusHidden(), true);
  assert.equal(page.present({ status: { airplay: { kind: 'photo', resource: 'photo' } } }), '');
  assert.equal(page.present({ status: { airplay: { kind: 'video', resource: 'movie', ready: false } } }), '');
  assert.equal(page.present({ status: { airplay: { kind: 'video', resource: 'movie', ready: false, buffering: true } } }), '');
  assert.equal(page.present({ status: { airplay: { kind: 'video', resource: 'movie', ready: true, playing: false } } }), '');
  assert.equal(page.present({ status: { airplay: { kind: 'video', resource: 'movie', ready: true, playing: true } } }), '');
  assert.equal(page.present({ config: { mode: 'carplay' }, status: { videoSource: 'carplay',
    airplay: { kind: 'video', resource: 'movie', ready: false, videoShown: false },
    receivers: { airplay: { state: 'video' } } } }), 'waitingFrame', 'returned CarPlay does not inherit hidden video preparation');
  assert.equal(page.present({ config: { mode: 'carplay' }, status: { videoSource: 'carplay',
    airplay: { kind: 'audio' } } }), 'waitingFrame', 'AirPlay audio does not hide a recovering CarPlay picture');
  assert.equal(page.present({ live: true, config: { codec: 'avc1', mode: 'carplay' }, status: { state: 'idle' } }), '');
  assert.equal(page.statusHidden(), true);
  assert.equal(page.present({ live: true, config: { codec: 'avc1', mode: 'airplay-mirror' } }), '');
});

test('idle CarPlay keeps its primary status while showing the explicit AirPlay state', () => {
  const states = {
    listening: 'airPlayReadyCompact', starting: 'airPlayStarting',
    'no-network': 'airPlayDiscoveryUnavailable', permission: 'airPlayPermission',
    stopped: 'airPlayStopped', failed: 'airPlayUnavailable',
    'discovery-failed': 'airPlayUnavailable',
  };
  for (const carplay of ['ready', 'waiting', 'searching']) {
    for (const [airplay, key] of Object.entries(states)) {
      const page = retryPage(null);
      const status = { videoSource: null, receivers: { carplay: { state: carplay }, airplay: { state: airplay } } };
      const expected = 'waitingPhone\n' + key;
      assert.equal(page.present({ status }), expected, carplay + ' / ' + airplay);
      assert.equal(page.overlay().text, expected, 'the waiting surface exposes the same two states');
    }
  }
  const strings = new Function('return ' + /const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1])();
  assert.equal(strings.en.airPlayReadyCompact, 'AirPlay is ready.');
  assert.equal(strings.zh.airPlayReadyCompact, 'AirPlay 已就绪。');
});

test('secondary AirPlay status does not infer old snapshots or displace active content and connection errors', () => {
  const page = retryPage(null);
  const receivers = { carplay: { state: 'ready' }, airplay: { state: 'listening' } };
  assert.equal(page.present({ status: { receivers } }), 'waitingPhone', 'an older snapshot does not establish an empty source');
  assert.equal(page.present({ status: { videoSource: null, receivers: { carplay: receivers.carplay } } }), 'waitingPhone');
  for (const state of ['disabled', 'unknown']) {
    assert.equal(page.present({ status: { videoSource: null, receivers: { ...receivers, airplay: { state } } } }), 'waitingPhone', state);
  }
  for (const [state, key] of [['blocked', 'carPlayBlocked'], ['failed', 'carPlayFailed'], ['connecting', 'phoneConnecting']]) {
    assert.equal(page.present({ status: { videoSource: null, receivers: { ...receivers, carplay: { state } } } }), key, state);
  }
  const idle = { videoSource: null, receivers };
  page.present({ status: idle });
  assert.equal(page.connecting(), 'connecting', 'transport connection takes precedence');
  page.scheduleRetry(2000);
  assert.equal(page.text(), 'lost:2', 'transport retry takes precedence');

  assert.equal(page.present({ live: true, config: { mode: 'carplay' },
    status: { videoSource: 'carplay', receivers } }), '', 'a live CarPlay picture stays unobstructed');
  assert.equal(page.overlay().live, true);
  assert.equal(page.present({ config: { mode: 'carplay' },
    status: { videoSource: 'carplay', receivers } }), 'waitingFrame', 'an explicit CarPlay source retains picture status');
  for (const kind of ['audio', 'photo', 'video']) {
    assert.equal(page.present({ status: { videoSource: null, receivers,
      airplay: { kind, resource: 'active', outputAllowed: true } } }), '', kind);
    assert.equal(page.statusHidden(), true, kind);
  }
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: receivers.carplay, airplay: { state: 'loading' } } } }), '',
    'a pending cast does not inherit idle receiver text');
  assert.equal(page.overlay().live, true, 'the reconnect surface does not cover a pending cast');
  assert.equal(page.present({ status: { videoSource: 'airplay', receivers } }), 'waitingVideo');
});

test('unchanged receiver status does not repeatedly update the live region', () => {
  const page = retryPage(null);
  const status = { videoSource: null, receivers: { carplay: { state: 'ready' }, airplay: { state: 'listening' } } };
  assert.equal(page.present({ status }), 'waitingPhone\nairPlayReadyCompact');
  const written = page.statusWrites();
  assert.ok(written > 0);
  assert.equal(page.heartbeat({ status }), 'waitingPhone\nairPlayReadyCompact');
  assert.equal(page.present({ status }), 'waitingPhone\nairPlayReadyCompact');
  assert.equal(page.statusWrites(), written, 'polling an unchanged status does not reannounce it');
  const changed = { ...status, receivers: { ...status.receivers, airplay: { state: 'no-network' } } };
  assert.equal(page.heartbeat({ status: changed }), 'waitingPhone\nairPlayDiscoveryUnavailable');
  assert.equal(page.statusWrites(), written + 1, 'a real status change is announced');
});

test('malformed receiver states fall back without using object prototype keys', () => {
  const invalidStates = ['constructor', 'toString', '__proto__', ['listening'], ['ready'],
    { toString: null, valueOf: null }, 3, null];
  for (const state of invalidStates) {
    const onlyAirPlay = retryPage(null);
    assert.equal(onlyAirPlay.present({ status: { videoSource: null,
      receivers: { carplay: { state: 'disabled' }, airplay: { state } } } }), 'carPlayDisabled',
      'an unknown AirPlay state must not imply AirPlay is disabled or ready');
    const both = retryPage(null);
    assert.equal(both.present({ status: { videoSource: null,
      receivers: { carplay: { state: 'ready' }, airplay: { state } } } }), 'waitingPhone',
      'an unknown AirPlay state must not be added to the CarPlay status');
    const unknownCarPlay = retryPage(null);
    assert.equal(unknownCarPlay.present({ status: { videoSource: null,
      receivers: { carplay: { state }, airplay: { state: 'disabled' } } } }), 'waitingSource',
      'an unknown CarPlay state must keep the generic waiting status');
  }
});

test('AirPlay-only and disabled receivers show their actual state without hiding active media', () => {
  const page = retryPage(null);
  const status = state => ({ videoSource: null, receivers: { carplay: { state: 'disabled' }, airplay: { state } } });
  for (const [state, expected] of Object.entries({
    listening: 'airPlayReady', starting: 'airPlayStarting', 'no-network': 'airPlayDiscoveryUnavailable',
    stopped: 'airPlayStopped', failed: 'airPlayUnavailable', 'discovery-failed': 'airPlayUnavailable',
    'audio-failed': 'airPlayAudioUnavailable', 'playback-failed': 'airPlayUnavailable',
    permission: 'airPlayPermission', disabled: 'receiversDisabled',
  })) {
    assert.equal(page.present({ status: status(state) }), expected, state);
  }
  assert.equal(page.present({ status: { ...status('listening'), videoSource: 'airplay' } }), 'waitingVideo');
  assert.equal(page.present({ status: { ...status('listening'), airplay: { kind: 'audio' } } }), '');
  assert.equal(page.present({ status: { ...status('listening'), airplay: { kind: 'photo', resource: 'photo' } } }), '');
  assert.equal(page.present({ status: { videoSource: null, receivers: { carplay: { state: 'disabled' } } } }), 'carPlayDisabled',
    'a missing receiver state does not imply AirPlay is disabled');
});

test('AirPlay-only page presents discovery failure, network loss and recovery', () => {
  const page = retryPage(null);
  for (const [state, expected] of [
    ['discovery-failed', 'airPlayUnavailable'], ['no-network', 'airPlayDiscoveryUnavailable'], ['listening', 'airPlayReady'],
  ]) {
    assert.equal(page.present({ status: { videoSource: null,
      receivers: { carplay: { state: 'disabled' }, airplay: { state } } } }), expected);
  }
  const strings = new Function(`return ${/const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1]}`)();
  assert.equal(strings.en.airPlayUnavailable, 'AirPlay is unavailable. Check TiPlay on the Android device.');
  assert.equal(strings.en.airPlayDiscoveryUnavailable, 'AirPlay isn’t discoverable on the network. Check the Android device’s network.');
  assert.equal(strings.en.airPlayReady, 'Ready for AirPlay. Start AirPlay on your iPhone.');
  assert.equal(strings.zh.airPlayUnavailable, 'AirPlay 不可用。请检查安卓端 TiPlay。');
  assert.equal(strings.zh.airPlayDiscoveryUnavailable, 'AirPlay 暂时无法通过网络被发现。请检查安卓设备的网络。');
  assert.equal(strings.zh.airPlayReady, 'AirPlay 已就绪。请在 iPhone 上开始投屏。');
});

test('blocked CarPlay directs both languages to Android settings and permissions', () => {
  const strings = new Function(`return ${/const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1]}`)();
  assert.equal(strings.en.carPlayBlocked, 'Check CarPlay connection settings and permissions in TiPlay on Android.');
  assert.equal(strings.zh.carPlayBlocked, '请在安卓端 TiPlay 检查 CarPlay 连接设置和权限。');
  const page = retryPage(null);
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: { state: 'blocked' }, airplay: { state: 'disabled' } } } }), 'carPlayBlocked');
});

test('network discovery failure gives an accurate localized status for AirPlay-only mode', () => {
  const strings = new Function(`return ${/const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1]}`)();
  assert.equal(strings.en.airPlayDiscoveryUnavailable, 'AirPlay isn’t discoverable on the network. Check the Android device’s network.');
  assert.equal(strings.zh.airPlayDiscoveryUnavailable, 'AirPlay 暂时无法通过网络被发现。请检查安卓设备的网络。');
  const page = retryPage(null);
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: { state: 'disabled' }, airplay: { state: 'no-network' } } } }), 'airPlayDiscoveryUnavailable');
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: { state: 'disabled' }, airplay: { state: 'listening' } } } }), 'airPlayReady');
});

test('AirPlay-only audio startup does not report disabled CarPlay while playback state arrives', () => {
  const page = retryPage(null);
  const receivers = { carplay: { state: 'disabled' }, airplay: { state: 'audio' } };
  assert.equal(page.present({ status: { videoSource: null, receivers } }), 'airPlayStarting');
  assert.equal(page.present({ status: { videoSource: null, receivers, airplay: { kind: 'audio' } } }), '');
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { ...receivers, airplay: { state: 'listening' } } } }), 'airPlayReady');
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { ...receivers, airplay: { state: 'disabled' } } } }), 'receiversDisabled');
  assert.equal(page.present({ config: { mode: 'carplay' }, status: { videoSource: 'carplay',
    receivers: { carplay: { state: 'connected' }, airplay: { state: 'audio' } } } }), 'waitingFrame');
});

test('AirPlay-only cast ending between snapshots does not report disabled CarPlay', () => {
  const page = retryPage(null);
  for (const state of ['playing', 'paused']) {
    const receivers = { carplay: { state: 'disabled' }, airplay: { state } };
    assert.equal(page.present({ status: { videoSource: null, receivers, airplay: null } }), 'waitingSource', state);
    assert.equal(page.present({ status: { videoSource: null, receivers, airplay: { kind: 'video', resource: 'movie' } } }), '', state);
  }
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: { state: 'disabled' }, airplay: { state: 'listening' } } } }), 'airPlayReady');
  assert.equal(page.present({ status: { videoSource: null,
    receivers: { carplay: { state: 'disabled' }, airplay: { state: 'disabled' } } } }), 'receiversDisabled');
});

test('an explicitly restored CarPlay source wins over a stale photo receiver state', () => {
  const page = retryPage(null);
  const receivers = { carplay: { state: 'connected' }, airplay: { state: 'photo' } };
  assert.equal(page.present({ status: { videoSource: 'carplay', receivers } }), 'waitingFrame');
  assert.equal(page.present({ status: { videoSource: null, receivers } }), 'preparingPhoto');
  assert.equal(page.present({ status: { videoSource: 'carplay', receivers,
    airplay: { kind: 'photo', resource: 'photo' } } }), '');
  assert.equal(page.present({ status: { videoSource: 'carplay',
    receivers: { ...receivers, carplay: { state: 'suspended' } } } }), 'preparingPhoto');
});

test('an explicitly restored CarPlay source wins over a stale mirror receiver state', () => {
  const page = retryPage(null);
  const receivers = { carplay: { state: 'connected' }, airplay: { state: 'mirror' } };
  assert.equal(page.present({ status: { videoSource: 'carplay', receivers } }), 'waitingFrame');
  assert.equal(page.present({ status: { videoSource: null, receivers } }), 'waitingVideo');
  assert.equal(page.present({ status: { videoSource: 'carplay',
    receivers: { ...receivers, carplay: { state: 'suspended' } } } }), 'waitingVideo', 'a new mirror keeps the foreground during the screen loan');
  assert.equal(page.present({ status: { videoSource: 'airplay', receivers } }), 'waitingVideo');
  assert.equal(page.present({ config: { mode: 'airplay-mirror' }, live: true,
    status: { videoSource: 'airplay', receivers } }), '', 'active mirror video is not hidden');
});

test('AirPlay handoff and its local-network permission take precedence over a retired CarPlay picture and failure', () => {
  const strings = new Function('return ' + /const STRINGS = (\{[\s\S]*?\n\});/.exec(read('app.js'))[1])();
  assert.equal(strings.en.carPlaySuspended, 'CarPlay is waiting for AirPlay to finish.');
  assert.equal(strings.zh.carPlaySuspended, 'CarPlay 正在等待 AirPlay 结束。');
  const page = retryPage(null);
  const receivers = { carplay: { state: 'suspended' }, airplay: { state: 'listening' } };
  assert.equal(page.present({ config: { mode: 'carplay' }, status: { receivers } }), 'carPlaySuspended');
  assert.equal(page.present({ status: { receivers: { ...receivers, airplay: { state: 'permission' } } } }), 'airPlayPermission');
  for (const [state, message] of [['mirror', 'waitingVideo'], ['video', ''], ['loading', ''], ['photo', 'preparingPhoto']]) {
    assert.equal(page.present({ config: { mode: 'carplay' },
      status: { receivers: { ...receivers, airplay: { state } } } }), message);
  }
  assert.equal(page.present({ status: { receivers, videoSource: 'airplay' } }), 'waitingVideo');
  for (const state of ['failed', 'suspended']) {
    assert.equal(page.present({ status: { receivers: { carplay: { state } },
      airplay: { kind: 'video', resource: 'movie', ready: true, playing: true } } }), '');
    assert.equal(page.present({ status: { receivers: { carplay: { state } },
      airplay: { kind: 'photo', resource: 'photo', outputAllowed: true } } }), '');
  }
  assert.equal(page.present({ status: { receivers: { carplay: { state: 'failed' } } } }), 'carPlayFailed');
});

test('an inactive AirPlay receiver permission failure cannot replace the current CarPlay phase', () => {
  const page = retryPage(null);
  const airplay = { state: 'permission' };
  for (const [state, expected] of [['failed', 'carPlayFailed'], ['connecting', 'phoneConnecting'], ['ready', 'waitingPhone']]) {
    assert.equal(page.present({ status: { receivers: { carplay: { state }, airplay } } }), expected);
  }
  assert.equal(page.present({ status: { receivers: { carplay: { state: 'suspended' }, airplay } } }), 'airPlayPermission');
  assert.equal(page.present({ status: { videoSource: 'airplay', receivers: { carplay: { state: 'failed' }, airplay } } }), 'airPlayPermission');
  assert.equal(page.present({ config: { mode: 'airplay-mirror' },
    status: { receivers: { carplay: { state: 'failed' }, airplay } } }), 'airPlayPermission');
});

test('producer changes and explicit return snapshots supersede old decoded frames and configs', () => {
  const page = retryPage(null);
  assert.equal(page.present({ live: true, config: { mode: 'carplay' }, status: { videoSource: 'carplay' } }), '');
  assert.equal(page.present({ live: true, config: { mode: 'carplay' }, status: { videoSource: 'carplay',
    receivers: { carplay: { state: 'suspended' }, airplay: { state: 'loading' } } } }), '');
  assert.equal(page.present({ live: true, config: { mode: 'carplay' }, status: { videoSource: null,
    receivers: { carplay: { state: 'suspended' }, airplay: { state: 'loading' } } } }), '');
  assert.equal(page.present({ live: true, config: { mode: 'airplay-mirror' }, status: { videoSource: 'carplay',
    receivers: { carplay: { state: 'connected' }, airplay: { state: 'listening' } } } }), 'waitingFrame');
  assert.equal(page.present({ live: true, config: { mode: 'airplay-mirror' }, status: { videoSource: null,
    receivers: { carplay: { state: 'failed' }, airplay: { state: 'listening' } } } }), 'carPlayFailed');
  for (const kind of ['video', 'photo', 'audio']) {
    assert.equal(page.present({ unsupported: 'hvc1', config: { mode: 'carplay' }, status: { videoSource: null,
      airplay: { id: 7, kind, resource: 'new', ready: true, playing: true, outputAllowed: true } } }), '');
    assert.equal(page.statusHidden(), true);
  }
});

test('only foreground AirPlay faults replace the current phase and active output has no success row', () => {
  for (const state of ['failed', 'discovery-failed', 'playback-failed']) {
    const page = retryPage(null);
    assert.equal(page.present({ live: true, config: { mode: 'carplay' }, status: { videoSource: 'carplay',
      receivers: { carplay: { state: 'connected' }, airplay: { state } } } }), '');
    page.present({ status: { videoSource: null, receivers: { carplay: { state: 'suspended' }, airplay: { state: 'loading' } } } });
    assert.equal(page.present({ config: { mode: 'carplay' }, status: { videoSource: null,
      receivers: { carplay: { state: 'suspended' }, airplay: { state } } } }), 'airPlayFailed');
  }
  const page = retryPage(null);
  assert.equal(page.present({ status: { airplay: { id: 8, kind: 'video', resource: 'movie', ready: true, playing: false } } }), '');
  assert.equal(page.statusHidden(), true);
  assert.equal(page.present({ status: { airplay: { id: 8, kind: 'video', resource: 'movie', ready: true, playing: true } } }), '');
  assert.equal(page.statusHidden(), true);
});

test('audio failures identify the affected output without hiding a working picture', () => {
  const page = retryPage(null);
  const mirror = { videoSource: 'airplay', receivers: { carplay: { state: 'suspended' }, airplay: { state: 'mirror', revision: 2 } } };
  const failure = { ...mirror, receivers: { ...mirror.receivers, airplay: { state: 'audio-failed', revision: 3 } } };
  const config = { mode: 'airplay-mirror', epoch: 1 };
  assert.equal(page.present({ live: true, config, status: mirror }), '');
  assert.equal(page.present({ live: true, config, status: failure }), '', 'live video stays visible');
  assert.equal(page.overlay().live, true, 'the reconnect surface does not cover live video');
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable');
  assert.equal(page.present({ config, status: failure }), 'waitingVideo', 'the picture keeps its own waiting status');
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable', 'repeated failure cannot claim recovery');
  assert.equal(page.present({ config, status: { ...failure, receivers: { ...failure.receivers, airplay: { state: 'playback-failed', revision: 4 } } } }), 'airPlayFailed');
  assert.equal(page.receiverProblem().text, 'airPlayFailureHelp', 'full playback failure gets its own notice');
  assert.equal(page.audioProblem(), null, 'the superseded audio notice closes when playback fails');
  page.closeReceiverNotice();
  for (let i = 0; i < 5; i++) page.present({ config, status: { ...failure, receivers: { ...failure.receivers, airplay: { state: 'playback-failed', revision: 4 } } } });
  assert.equal(page.audioProblem(), null);
  assert.equal(page.receiverProblem(), null, 'repeated playback failure does not reopen its dismissed notice');
});

test('receiver playback and codec faults survive independent dismissal and heartbeat ordering', () => {
  const page = retryPage(null), config = { mode: 'airplay-mirror', epoch: 1 };
  const receivers = { carplay: { state: 'suspended' }, airplay: { state: 'mirror', revision: 1 } };
  const mirror = { videoSource: 'airplay', receivers };
  const audio = { ...mirror, receivers: { ...receivers, airplay: { state: 'audio-failed', revision: 2 } } };
  const failed = { ...mirror, receivers: { ...receivers, airplay: { state: 'playback-failed', revision: 3 } } };
  page.heartbeat({ config, status: mirror });
  page.heartbeat({ config, status: audio });
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable');
  page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.audioProblem(), null, 'full failure retires the superseded audio notice');
  assert.equal(page.receiverProblem().text, 'airPlayFailureHelp');
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  page.closeMainNotice();
  for (let i = 0; i < 3; i++) page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.problem(), null, 'codec does not reopen on heartbeat');
  assert.equal(page.receiverProblem().text, 'airPlayFailureHelp');
  page.closeReceiverNotice();
  for (let i = 0; i < 3; i++) page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.problem(), null);
  assert.equal(page.receiverProblem(), null, 'receiver failure does not reopen on heartbeat');
  page.heartbeat({ config: { ...config, epoch: 2 }, status: mirror, unsupported: 'hvc1' });
  page.heartbeat({ config: { ...config, epoch: 2 }, status: failed, unsupported: 'hvc1' });
  assert.equal(page.receiverProblem().text, 'airPlayFailureHelp', 'new casting attempt reports a new failure');
  assert.equal(page.problem(), null, 'retiring receiver notices never clears the separate dismissed codec');
  page.stop('badCode');
  assert.equal(page.receiverProblem(), null, 'session end removes receiver notice');
});

test('dismissing receiver fault first leaves the codec notice and both stay dismissed', () => {
  const page = retryPage(null), config = { mode: 'airplay-mirror', epoch: 1 };
  const failed = { videoSource: 'airplay', receivers: { carplay: { state: 'suspended' }, airplay: { state: 'playback-failed', revision: 4 } } };
  page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.receiverProblem().text, 'airPlayFailureHelp');
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  page.closeReceiverNotice();
  page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.receiverProblem(), null);
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  page.closeMainNotice();
  page.heartbeat({ config, status: failed, unsupported: 'hvc1' });
  assert.equal(page.receiverProblem(), null);
  assert.equal(page.problem(), null);
});

test('receiver and video notices appear in the page notification stack after time-sensitive consent', () => {
  const html = read('index.html');
  const stack = html.slice(html.indexOf('<div class="notification-stack">'));
  assert.match(stack, /id="receiver-notice" role="status" aria-live="polite"/);
  assert.ok(stack.indexOf('id="airplay-trust"') < stack.indexOf('id="receiver-notice"'));
  assert.ok(stack.indexOf('id="receiver-notice"') < stack.indexOf('</noscript>'));
});

test('audio and video faults remain independently visible at the top of the page', () => {
  const page = retryPage(null);
  const config = { mode: 'airplay-mirror', epoch: 1 };
  const receivers = { carplay: { state: 'suspended' }, airplay: { state: 'mirror', revision: 1 } };
  page.present({ config, status: { videoSource: 'airplay', receivers } });
  const failed = { videoSource: 'airplay', receivers: { ...receivers, airplay: { state: 'audio-failed', revision: 2 } } };
  assert.equal(page.present({ config, unsupported: 'hvc1', status: failed }), 'pictureUnavailable');
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable', 'codec notice cannot overwrite audio notice');
  assert.equal(page.overlay().text, 'pictureUnavailable', 'the waiting surface shows the picture failure');
  assert.equal(page.present({ config, unsupported: 'hvc1', status: failed }), 'pictureUnavailable');
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable', 'polling does not overwrite either error');
  page.closeMainNotice();
  page.present({ config, unsupported: 'hvc1', status: failed });
  assert.equal(page.problem(), null, 'heartbeats do not reopen the dismissed video notice');
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable');
  page.closeAudioNotice();
  for (let i = 0; i < 5; i++) page.present({ config, unsupported: 'hvc1', status: failed });
  assert.equal(page.problem(), null);
  assert.equal(page.audioProblem(), null, 'heartbeats do not reopen the dismissed audio notice');
  const carplay = retryPage(null);
  const cp = { mode: 'carplay', epoch: 2 };
  const audio = { id: 4, kind: 'audio' };
  const both = { videoSource: 'carplay', airplay: audio,
    receivers: { carplay: { state: 'connected' }, airplay: { state: 'audio-failed' } } };
  assert.equal(carplay.present({ config: cp, status: both }), 'waitingFrame', 'audio failure does not hide CarPlay waiting status');
  assert.equal(carplay.audioProblem().text, 'airPlayAudioUnavailable');
});

test('disconnect and authentication failure retire audio notices without clearing independent errors', () => {
  for (const reason of [null, 'badCode']) {
    const page = retryPage(null);
    const config = { mode: 'airplay-mirror', epoch: 1 };
    const state = { videoSource: 'airplay', receivers: { carplay: { state: 'suspended' }, airplay: { state: 'audio-failed', revision: 3 } } };
    page.present({ config, unsupported: 'hvc1', status: state });
    assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable');
    assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
    page.stop(reason);
    assert.equal(page.audioProblem(), null, 'ending the browser session removes the audio notice');
    assert.equal(page.problem().text, 'unsupportedHevc:hvc1', 'unrelated codec explanation is not erased');
    page.start();
    page.present({ config, status: state });
    assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable', 'an explicit new session may report the current fault again');
  }
});

test('independent AirPlay audio failure is specific and background CarPlay stays visible', () => {
  const page = retryPage(null);
  const config = { mode: 'carplay', epoch: 4 };
  const audio = { id: 9, kind: 'audio' };
  const receivers = { carplay: { state: 'connected' }, airplay: { state: 'audio' } };
  const status = { videoSource: 'carplay', receivers, airplay: audio };
  assert.equal(page.present({ live: true, config, status }), '');
  const failure = { ...status, receivers: { ...receivers, airplay: { state: 'audio-failed' } } };
  assert.equal(page.present({ live: true, config, status: failure }), '');
  assert.equal(page.overlay().live, true);
  assert.equal(page.audioProblem().text, 'airPlayAudioUnavailable');
  const only = retryPage(null);
  assert.equal(only.present({ status: { videoSource: null, receivers: {
    carplay: { state: 'disabled' }, airplay: { state: 'audio-failed' } } } }), 'airPlayAudioUnavailable');
  const unrelated = retryPage(null);
  assert.equal(unrelated.present({ live: true, config, status: { videoSource: 'carplay', receivers: {
    carplay: { state: 'connected' }, airplay: { state: 'audio-failed' } } } }), '');
  assert.equal(unrelated.audioProblem(), null, 'a stale audio failure alone cannot interrupt CarPlay');
});

test('a new producer epoch waits for its own decoded event while an identical config preserves readiness', () => {
  const source = /function onVideoMessage\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  const fixture = new Function(`
    const active = true, streamId = 1, currentVideoGeneration = 1; let config = { epoch: 7, mode: 'carplay' }, live = true;
    let videoStats = { decodedFps: 30 }, unsupported = null, mediaTiming;
    const sink = { delay() {} }, timingFor = () => ({ plans() {}, started() {} });
    const outbox = { push() {}, setPresentationSource() {}, presented() {} }, render = () => {}, updateReceiverNotice = () => {};
    ${source}
    return { receive(value) { onVideoMessage({ id: 1, ...value }); return { live, config, videoStats }; } };
  `)();
  assert.equal(fixture.receive({ type: 'config', config: { epoch: 7, mode: 'carplay' } }).live, true);
  assert.equal(fixture.receive({ type: 'config', config: { epoch: 8, mode: 'airplay-mirror' } }).live, false);
  assert.equal(fixture.receive({ type: 'decoded', epoch: 7 }).live, false);
  assert.equal(fixture.receive({ type: 'decoded', epoch: 8 }).live, true);
  assert.equal(fixture.receive({ type: 'config', config: { epoch: 9, mode: 'carplay' } }).live, false);
});

test('default connection and retry messages keep technical state in the optional diagnostics', () => {
  const diagnostic = { stage: 'remote-ice', localCandidates: 2, remoteCandidates: 0, iceState: 'checking', connectionState: 'connecting' };
  const page = retryPage({ rtcReason: 'timeout', rtcDiagnostic: diagnostic, message: 'secret pairing-code' });
  assert.equal(page.connecting(diagnostic), 'connecting');
  assert.match(page.details(), /Checking Android connection/);
  page.scheduleRetry(3000);
  assert.equal(page.text(), 'retryConnection:3');
  assert.equal(page.overlays.at(-1), 'retryConnection:3');
  assert.match(page.details(), /Connection interrupted; retrying（connection timed out）/);
  assert.doesNotMatch(page.details(), /secret|pairing-code/);
  page.advance(1000);
  assert.equal(page.text(), 'retryConnection:2');
  assert.doesNotMatch(page.text(), /ICE|Peer|DC|Candidates|v\d+/);
});

test('codec and protocol errors use persistent notices while pairing errors stay beside Connect', () => {
  const page = retryPage(null);
  assert.equal(page.present({ unsupported: 'hvc1', config: { mode: 'carplay' } }), 'pictureUnavailable');
  assert.equal(page.problem().text, 'unsupportedHevc:hvc1');
  assert.equal(page.inlineMessage(), '');
  page.stop('protocol');
  assert.equal(page.problem().text, 'protocol');
  assert.equal(page.text(), 'stopped');
  page.stop('badCode');
  assert.equal(page.inlineMessage(), 'badCode');
  assert.equal(page.problem().text, 'protocol', 'pairing feedback must not replace the notification');
  for (const key of ['invalidCode', 'invalidHost']) {
    page.stop(key);
    assert.equal(page.inlineMessage(), key);
  }
});

test('retry messages count down every second without receiving a phone heartbeat', () => {
  for (const [error, key] of [[null, 'lost'], [{ status: 500 }, 'unreachable'], [{ status: 503 }, 'retryAndroid'], [{ status: 429 }, 'throttled']]) {
    const page = retryPage(error);
    page.scheduleRetry(3000);
    assert.equal(page.text(), `${key}:3`);
    page.advance(1000); assert.equal(page.text(), `${key}:2`);
    page.advance(1000); assert.equal(page.text(), `${key}:1`);
    assert.deepEqual(page.overlays, [`${key}:3`, `${key}:2`, `${key}:1`], 'both waiting overlay and settings status receive the actual countdown');
    page.advance(1000);
    assert.equal(page.text(), 'connecting'); assert.equal(page.reconnects(), 1);
    assert.equal(page.intervals(), 0, 'the connection attempt clears the countdown timer');
  }
});

test('replacing a retry schedule cancels the previous countdown and reconnect attempt', () => {
  const page = retryPage(null);
  page.scheduleRetry(3000); page.advance(500);
  page.scheduleRetry(4000);
  assert.equal(page.intervals(), 1);
  const notifications = page.overlays.length;
  page.advance(500);
  assert.equal(page.overlays.length, notifications, 'the old one-second timer must be cancelled');
  page.advance(500); assert.equal(page.text(), 'lost:3');
  page.advance(1500); assert.equal(page.reconnects(), 0, 'the original reconnect deadline must be cancelled');
  page.advance(1500); assert.equal(page.reconnects(), 1); assert.equal(page.intervals(), 0);
});

test('stopping or manually connecting clears the retry countdown immediately', () => {
  for (const action of ['stop', 'connectVideo']) {
    const page = retryPage(null);
    page.scheduleRetry(3000); page.advance(1000);
    page[action]();
    assert.equal(page.intervals(), 0);
    const notifications = page.overlays.length;
    page.advance(3000);
    assert.equal(page.overlays.length, notifications, action);
    assert.equal(page.reconnects(), 0, 'cancelled retry cannot start another connection');
  }
});

test('disconnect immediately clears an AirPlay approval before a delayed status poll arrives', () => {
  const page = retryPage(null);
  assert.deepEqual(page.trustState(), { visible: true, clears: 0 });
  page.scheduleRetry(3000);
  page.stop();
  assert.deepEqual(page.trustState(), { visible: false, clears: 1 });
  page.advance(5000);
  assert.deepEqual(page.trustState(), { visible: false, clears: 1 });
});

test('blank and whitespace address fields connect to the default phone', () => {
  const submit = /\$\('link-form'\)\.addEventListener\('submit', event => \{([\s\S]*?)\n\}\);/.exec(read('app.js'))[1];
  for (const value of ['', '   ', '169.254.111.112:9000', 'invalid']) {
    const fields = { code: { value: '1234', focus() {}, scrollIntoView() {} }, host: { value, focus() {}, scrollIntoView() {} } };
    const run = new Function('$', 'DEFAULT_HOST', 'normalizeHost', 'isCode', `
      let link, stopped, started = false;
      const active = false, event = { preventDefault() {} };
      const stop = value => { stopped = value; }, saveLink = () => {}, showLink = () => {};
      const start = () => { started = true; };
      const focusProblemField = id => $(id).focus();
      function submit() { ${submit} }
      submit();
      return { link, stopped, started };
    `);
    const result = run(id => fields[id], DEFAULT_HOST, normalizeHost, isCode);
    if (value === 'invalid') {
      assert.equal(result.stopped, 'invalidHost');
      assert.equal(result.started, false);
    } else {
      assert.equal(result.link.host, value.trim() || DEFAULT_HOST);
      assert.equal(result.started, true);
    }
  }
});

test('disconnect is a separate full-width row immediately below connect', () => {
  const html = read('index.html');
  assert.match(html, /<button id="connect"[^>]*>[\s\S]*?<\/button>\s*<button id="disconnect" type="button"[^>]* hidden><\/button>/);
  assert.equal([...html.matchAll(/id="disconnect"/g)].length, 1);
  assert.match(read('style.css'), /#connect,#disconnect\{display:block;width:100%;/);
  assert.match(read('style.css'), /#disconnect\{margin-top:8px\}/);
});

test('pairing errors are linked to their field without losing host help', () => {
  const page = retryPage(null);
  page.stop('invalidCode');
  assert.deepEqual(page.fieldAttributes('code'), { 'aria-invalid': 'true', 'aria-describedby': 'message' });
  assert.deepEqual(page.fieldAttributes('host'), { 'aria-invalid': 'false', 'aria-describedby': 'host-help' });
  assert.equal(page.errorLinkHidden('code'), false); assert.equal(page.errorLinkHidden('host'), true);
  page.stop('invalidHost');
  assert.deepEqual(page.fieldAttributes('code'), { 'aria-invalid': 'false' });
  assert.deepEqual(page.fieldAttributes('host'), { 'aria-invalid': 'true', 'aria-describedby': 'host-help message' });
  assert.equal(page.errorLinkHidden('code'), true); assert.equal(page.errorLinkHidden('host'), false);
  page.stop('badCode');
  assert.deepEqual(page.fieldAttributes('code'), { 'aria-invalid': 'true', 'aria-describedby': 'message' });
  assert.deepEqual(page.fieldAttributes('host'), { 'aria-invalid': 'false', 'aria-describedby': 'host-help' });
});

test('error navigation exists only for the invalid field and focuses the Connect result', () => {
  const html = read('index.html');
  for (const name of ['code', 'host']) assert.match(html, new RegExp(`id="${name}-error-link"[^>]*aria-controls="message"[^>]*hidden`));
  assert.match(html, /<button id="connect"[\s\S]*?<\/button>[\s\S]*?<p id="message" role="alert" tabindex="-1">/);
  const listener = /for \(const field of \['code', 'host'\]\) \{\n  const jump = \$\(`\$\{field\}-error-link`\);[\s\S]*?\n\}/.exec(read('app.js'))[0];
  for (const [active, hidden, expected] of [[false, false, true], [false, true, false], [true, false, false]]) {
    const run = new Function('active', 'hidden', `
      let focused = false; const handlers = {};
      const $ = id => id === 'message' ? { focus() { focused = true; }, scrollIntoView() {} }
        : { hidden, addEventListener(type, handler) { handlers[id + ':' + type] = handler; } };
      const keepInSafeView = () => {};
      ${listener}
      handlers['code-error-link:click'](); return focused;
    `)(active, hidden);
    assert.equal(run, expected);
  }
});

test('invalid input and error navigation stay together when they fit in the visual viewport', () => {
  const focusFunction = /function focusProblemField\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  for (const [groupHeight, panelHeight, visualHeight, expected] of [
    [165, 180, 180, 'group'], [181, 180, 180, 'field'],
    [110, 240, 100, 'field'], [100, 240, 180, 'group'],
  ]) {
    const calls = [];
    const group = { getBoundingClientRect: () => ({ height: groupHeight }), scrollIntoView: () => calls.push('group') };
    const input = { parentElement: group, focus: options => calls.push(options.preventScroll ? 'focus' : 'incorrect-focus'),
      scrollIntoView: () => calls.push('field') };
    const metrics = { top: 0, bottom: Math.min(panelHeight, visualHeight) };
    const focus = new Function('$', 'panelViewMetrics', 'keepInSafeView', `${focusFunction}; return focusProblemField`)(
      () => input, () => metrics, () => {});
    focus('code');
    assert.deepEqual(calls, ['focus', expected]);
  }
});

test('focused controls stay inside the safe viewport and zoomed scroll coordinates', () => {
  const keep = /function keepInSafeView\([^\n]*\) \{[\s\S]*?\n\}/.exec(read('app.js'))[0];
  for (const [top, bottom, scale, bounds, expected] of [
    [44, 180, 1, { top: 10, bottom: 70, height: 60 }, -34],
    [15, 135, 1.5, { top: 113, bottom: 179, height: 66 }, 44 / 1.5],
    [44, 180, 1, { top: 0, bottom: 220, height: 220 }, -44],
    [44, 180, 1, { top: 50, bottom: 110, height: 60 }, null],
    [44, 44, 1, { top: 0, bottom: 60, height: 60 }, null],
    [44, 180, 0, { top: 0, bottom: 60, height: 60 }, null],
  ]) {
    const scrolls = [], panel = { scrollBy: options => scrolls.push(options.top) };
    const fn = new Function(`${keep}; return keepInSafeView`)();
    fn({ getBoundingClientRect: () => bounds }, { panel, scale, top, bottom });
    assert.deepEqual(scrolls, expected === null ? [] : [expected]);
  }
});

test('editing only retires the error tied to that field or the prior phone/code pairing', () => {
  const source = read('app.js');
  const listener = /for \(const field of \['code', 'host'\]\) \$\(field\)\.addEventListener\('input', \(\) => \{[\s\S]*?\n\}\);/.exec(source)[0];
  for (const [error, field, active, cleared] of [
    ['invalidCode', 'code', false, true], ['invalidCode', 'host', false, false],
    ['invalidHost', 'host', false, true], ['invalidHost', 'code', false, false],
    ['badCode', 'code', false, true], ['badCode', 'host', false, true],
    ['badCode', 'code', true, false], ['noVideo', 'code', false, false],
  ]) {
    const run = new Function('active', 'initial', `
      let notice = { key: initial }, renders = 0; const handlers = {};
      const $ = name => ({ addEventListener(_, handler) { handlers[name] = handler; } });
      const render = () => renders++;
      ${listener}
      return { fire: field => handlers[field](), result: () => ({ key: notice?.key, renders }) };
    `)(active, error);
    run.fire(field);
    assert.deepEqual(run.result(), { key: cleared ? undefined : error, renders: cleared ? 1 : 0 });
  }
});

test('the service worker precaches every runtime file and leaves sources and the independent clock lab on the network', () => {
  const assets = JSON.parse(/const ASSETS = (\[[^\]]*\]);/.exec(read('sw.js'))[1].replaceAll("'", '"'));
  const files = readdirSync(play, { recursive: true, withFileTypes: true }).filter(entry => entry.isFile() && entry.name !== 'sw.js').map(entry => (entry.parentPath.slice(new URL(play).pathname.replace(/\/$/, '').length) + '/' + entry.name).replaceAll('\\', '/').replace(/^\/+/, ''));
  assert.deepEqual([...assets].filter(name => name !== './').sort(), files.filter(name => !name.startsWith('chatgpt/')
    && !name.split('/').includes('source') && /\.(js|mjs|wasm|css|html|svg|png)$/.test(name)).sort());
  assert.equal(assets.some(name => name.startsWith('chatgpt/')), false);
  assert.equal(assets.some(name => /\.(zip|gz)$/.test(name)), false);
});

test('the service worker answers only its own files, so the download pages in its scope reach the network', () => {
  const handlers = {};
  const worker = { location: new URL('https://example.test/DiPlay/sw.js'), addEventListener: (type, handler) => { handlers[type] = handler; } };
  const cache = { match: async () => new Response('cached') };
  new Function('self', 'caches', 'fetch', read('sw.js'))(worker, { open: async () => cache }, async () => new Response('network'));
  const answers = (url, method = 'GET') => {
    let answered = false;
    // This case verifies synchronous routing. Storage/ownership behavior has its
    // own fixture; consume asynchronous work without fabricating those services.
    handlers.fetch({ request: { method, url }, respondWith: promise => { answered = true; promise.catch(() => {}); },
      waitUntil: promise => { promise.catch(() => {}); } });
    return answered;
  };
  for (const url of ['https://example.test/DiPlay/', 'https://example.test/DiPlay/?t=100.64.0.1', 'https://example.test/DiPlay/index.html',
    'https://example.test/DiPlay/app.js?v=2', 'https://example.test/DiPlay/decoder-worker.js', 'https://example.test/DiPlay/icon.svg',
    // The pairing link: a navigation's request URL keeps its fragment.
    'https://example.test/DiPlay/#c=1234', 'https://example.test/DiPlay/?t=100.64.0.1#c=1234']) {
    assert.ok(answers(url), url);
  }
  for (const url of ['https://example.test/DiPlay/chatgpt/', 'https://example.test/DiPlay/chatgpt/app.js',
    'https://example.test/DiPlay/download/', 'https://example.test/DiPlay/download/zh-Hans/',
    'https://example.test/DiPlay/download/assets/site.css', 'https://example.test/DiPlay/download/index.html',
    'https://example.test/DiPlay/download/#install', 'https://example.test/DiPlay/play/', 'https://example.test/DiPlay/play/#c=1234',
    'https://example.test/DiPlay/play/sw.js', 'https://example.test/DiPlay/sw.js',
    'https://example.test/DiPlay/vendor/libav/source/build.sh', 'https://example.test/DiPlay/sources.zip',
    'https://example.test/DiPlay/app.js/', 'https://example.test/app.js', 'https://other.test/DiPlay/app.js',
    'http://100.109.220.253:8080/hello', 'http://100.109.220.253:8080/play/app.js']) {
    assert.ok(!answers(url), url);
  }
  assert.ok(!answers('https://example.test/DiPlay/', 'POST'));
});

test('the page loads only relative, same-origin resources', () => {
  const html = read('index.html');
  for (const [, url] of html.matchAll(/(?:src|href)="([^"]+)"/g)) {
    if (url === 'https://github.com/uJZk/TiPlay/releases') continue; // product version link
    assert.match(url, /^[a-z][\w./-]*$/, url);
  }
  for (const name of ['app.js', 'decoder-worker.js', 'style.css']) {
    assert.doesNotMatch(read(name), /(?:import|from|url\()\s*['"(]?(?:https?:)?\/\//, name);
  }
});


test('browser settings uses the Android product version without a playback overlay', () => {
  const properties = readFileSync(new URL('../../gradle.properties', import.meta.url), 'utf8');
  assert.equal(APP_VERSION, /^tiplayVersionName=(.+)$/m.exec(properties)[1]);
  const html = read('index.html');
  assert.match(html, /<footer><a id="page-version" href="https:\/\/github.com\/uJZk\/TiPlay\/releases"><\/a><\/footer>/);
  assert.doesNotMatch(html, /<small id="page-version"/);
  assert.doesNotMatch(read('style.css'), /#page-version\s*\{[^}]*position:fixed/);
});


test('retired outbox senders cannot use the current session or its peer', async () => {
  const source = read('app.js');
  const control = /async function postControl\([^\n]*\) \{([\s\S]*?)\n\}/.exec(source)[0];
  const calls = [];
  const post = new Function('calls', `
    const active = true, session = 'new-owner';
    const rtcMedia = { isConnected: () => true, control: (...args) => { calls.push(args); return { q: args[0] }; } };
    const locationEvents = events => events, controlWaiters = new Set(), controlClock = null;
    ${control}
    return postControl;
  `)(calls);
  await assert.rejects(post(1, [{ k: 't', p: [[0, 0.5, 0.5, 1]] }], 'retired-owner'), /owner retired/);
  assert.deepEqual(calls, []);
  assert.deepEqual(await post(2, [], 'new-owner'), { q: 2 });
});


test('a failed connection attempt cancels its unresolved SRP exchange before scheduling retry', async () => {
  const connect = /async function connectVideo\(\) \{([\s\S]*?)\n\}/.exec(read('app.js'))[0];
  const run = new Function('abortable', `
    let streamId = 0, rtcMedia = null, retryTimer, retryCountdownTimer, videoAbort, live, phase, lastError, lastViewport;
    let videoError = null, videoRestart = null, currentVideoGeneration = 1;
    let rtcProgress, resourceToken, controlClock, outbox = null;
    const faultDiagnostics = { reset() {} };
    const session = 'owner', link = { code: '1234' }, controlWaiters = new Set();
    let aborted = false, retries = 0, exchangeCalled = false;
    const sink = { stop() {}, clock() {} }, browserAudio = { clock() {} }, codecsReady = Promise.resolve('avc1');
    const videoPath = {}, render = () => {}, reportDiagnostics = () => {}, backoffDelay = () => 500;
    const scheduleRetry = () => retries++;
    let attempt = 0, mediaTiming;
    const timing = { reset() {}, mode() {} }, mediaTimings = new Map([['carplay', timing]]), timingFor = () => timing;
    const createClockEstimator = () => ({ observe: () => null });
    const phoneFetch = () => { throw new Error('Unexpected plaintext bootstrap.'); };
    const authenticateRtcOffer = ({ signal }) => {
      exchangeCalled = true;
      return new Promise((_, reject) => signal.addEventListener('abort', () => { aborted = true; reject(new Error('aborted')); }));
    };
    const createRtcMediaTransport = options => ({ connect: async () => {
      options.exchange('offer').catch(() => {});
      throw Object.assign(new Error('connect-timeout'), { reason: 'connect-timeout' });
    } });
    ${connect}
    return connectVideo().then(() => ({ exchangeCalled, aborted, retries }));
  `);
  assert.deepEqual(await run(abortable), { exchangeCalled: true, aborted: true, retries: 1 });
});

test('controls wait for authenticated RTC and cannot cross ownership changes during that wait', async () => {
  const control = /async function postControl\([^\n]*\) \{([\s\S]*?)\n\}/.exec(read('app.js'))[0];
  const calls = [];
  const fixture = new Function('calls', `
    let active = true, session = 'old-owner', rtcMedia = null, controlClock = null;
    const controlWaiters = new Set(), locationEvents = events => events;
    ${control}
    return { postControl, pending: () => controlWaiters.size,
      ready(owner) { session = owner; rtcMedia = { isConnected: () => true, control: (...args) => { calls.push(args); return { q: args[0] }; } };
        for (const waiter of controlWaiters) waiter.resolve(); controlWaiters.clear(); } };
  `)(calls);
  const pending = fixture.postControl(1, [{ k: 't', p: [[0, .5, .5, 1]] }], 'old-owner');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.pending(), 1); assert.deepEqual(calls, []);
  fixture.ready('new-owner');
  await assert.rejects(pending, /owner retired/); assert.deepEqual(calls, []);
  assert.deepEqual(await fixture.postControl(2, [], 'new-owner'), { q: 2 });
});

test('a real SCTP message size limit stops with accurate guidance in both languages', async () => {
  const source = read('app.js');
  const connect = /async function connectVideo\(\) \{([\s\S]*?)\n\}/.exec(source)[0];
  const strings = new Function(`return ${/const STRINGS = (\{[\s\S]*?\n\});/.exec(source)[1]}`)();
  class Channel {
    constructor() { this.readyState = 'connecting'; this.bufferedAmount = 0; }
    close() { this.readyState = 'closed'; }
  }
  class SmallMessagePeer extends EventTarget {
    constructor() {
      super(); this.channels = []; this.iceGatheringState = 'complete';
      this.sctp = { maxMessageSize: RTC_FRAGMENT_BYTES - 1 };
    }
    createDataChannel() { const channel = new Channel(); this.channels.push(channel); return channel; }
    async createOffer() { return { type: 'offer', sdp: 'v=0\r\na=candidate:1 1 udp 1 192.0.2.1 5000 typ host\r\n' }; }
    async setLocalDescription(value) { this.localDescription = value; }
    async setRemoteDescription(value) {
      this.remoteDescription = value;
      for (const channel of this.channels) { channel.readyState = 'open'; channel.onopen?.(); }
    }
    close() {}
  }
  for (const language of ['en', 'zh']) {
    const errors = [];
    const factory = options => {
      const media = createRtcMediaTransport({ ...options, PeerConnection: SmallMessagePeer });
      return { ...media, async connect() {
        try { return await media.connect(); } catch (error) { errors.push(error.reason); throw error; }
      } };
    };
    const run = new Function('abortable', 'transportFactory', `
      let streamId = 0, retryTimer, retryCountdownTimer, videoAbort, live, phase, lastViewport, rtcMedia;
      let lastError, videoError, videoRestart, currentVideoGeneration = 1, rtcProgress, resourceToken, controlClock;
      let outbox = null, heartbeatTimer, mediaTiming, attempt = 0, stopped, retries = 0;
      const noop = () => {}, faultDiagnostics = { reset: noop }, controlWaiters = new Set();
      const link = { code: '1234' }, session = 'fixture', videoPath = { rtcTrack: false }, codecsReady = Promise.resolve('avc1');
      const phoneFetch = noop;
      const authenticateRtcOffer = async () => ({ type: 'answer',
        sdp: 'v=0\\r\\na=candidate:1 1 udp 1 192.0.2.2 5001 typ host\\r\\n',
        epoch: 7, fragmentBytes: ${RTC_FRAGMENT_BYTES}, transport: '${RTC_TRANSPORT}' });
      const createRtcMediaTransport = transportFactory;
      const sink = { clock: noop, stop: noop }, browserAudio = { clock: noop };
      const mediaTimings = new Map(), timingFor = () => null;
      const render = noop, reportDiagnostics = noop;
      const clearTimeout = noop, clearInterval = noop, setTimeout = () => 0;
      const stop = reason => { stopped = reason; }, scheduleRetry = () => retries++;
      const createClockEstimator = () => ({ observe: () => null });
      ${connect}
      return { connectVideo, stopped: () => stopped, retries: () => retries, close: () => rtcMedia?.close() };
    `)(abortable, factory);
    try {
      await run.connectVideo();
      assert.deepEqual(errors, ['unsupported-message-size']);
      assert.equal(run.stopped(), 'unsupportedMessageSize');
      assert.equal(run.retries(), 0);
      const text = strings[language][run.stopped()];
      assert.match(text, language === 'zh' ? /数据大小.*其他浏览器/ : /data size.*another browser/);
      assert.notEqual(text, strings[language].protocol);
    } finally { run.close(); }
  }
});
