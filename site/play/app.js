/*! SPDX-License-Identifier: GPL-3.0-only
 * Adapted from WheelPlay (https://github.com/fython/wheelplay), GPL-3.0-only,
 * common/src/main/assets/web/app.js at commit c1bd077 (pointer handling, viewport report, reconnect loop, stats getter).
 * Modified for TiPlay, 2026-10. Source code: https://github.com/uJZk/TiPlay
 *
 * TiPlay browser link: native WebRTC video frames are rendered directly to Canvas;
 * independent audio and control retain their own transport and timing. */
import {
  DEFAULT_HOST, abortable, addressSpaceFor, backoffDelay, createControlOutbox, createTouchSlots,
  isCode, linkFromAddress, linkLocation, mapPoint, newSessionId, normalizeHost,
  viewportFor,
} from './link.js';
import { APP_VERSION } from './app-version.js';
import { createLocationNotice } from './location-notice.js';
import { createBrowserLocation, locationEvents } from './geolocation.js';
import { followAppearance } from './appearance.js';
import { probeMirrorAudioFormats } from './airplay-capabilities.js';
import { createReconnectOverlay } from './reconnect.js';
import { pumpChunkStream, createFrameDelivery } from './transport.js';
import { createRtcMediaTransport } from './webrtc-transport.js';
import { createRtcTrackReader, createRtcVideoPipeline, rtcVideoCodecs, inspectRtcVideoCodecs, phoneSupportsRtcVideo,
  probeRtcMirrorCapabilities as probeMirrorCapabilities } from './rtc-video.js';
import { authenticateRtcOffer } from './rtc-pairing.js';
import { rtcFailureSummary } from './rtc-diagnostics.js';
import { createVideoDiagnosticTracker, safeSenderDiagnostics, decoderStatsMatch, decoderStatsSnapshot } from './video-diagnostics.js';
import { formatPerformanceMonitor, performanceStats } from './fps-window.js';
import { createClockEstimator } from './clock-sync.js';
import { createMediaTiming } from './media-timing.js';
import { createBrowserAudio } from './audio.js';
import { createAirPlayControls } from './airplay-controls.js';
import { createAirPlayTrustNotification } from './airplay-trust.js';
import { createBrowserNotice } from './browser-notice.js';
import { carPlayRunning, createReceiverNoticeTracker, videoProblemFor, videoReadyFor, videoSourceFor } from './receiver-presentation.js';
import { browserDiagnosticEvents, createFaultDiagnosticReporter, PAGE_VERSION } from './browser-diagnostics.js';
import { createBrowserDiagnosticLog } from './browser-diagnostic-log.js';

const STRINGS = {
  en: {
    heading: 'Connect to TiPlay',
    intro: 'Connect this screen and your Android device to the same network. Enter the code shown in TiPlay to connect.',
    codeLabel: 'Pairing code',
    viewError: 'View error',
    hostLabel: 'Android device address',
    hostHelp: 'Use the address shown in TiPlay, including the port. Leave blank to use 169.254.111.111:8080.',
    resume: 'Return to screen',
    resizeHelp: 'The picture follows this window and reconnects automatically when needed.',
    connect: 'Connect',
    disconnect: 'Disconnect',
    settings: 'Settings',
    diagnostics: 'Diagnostics',
    diagnosticsHelp: 'Connection details for troubleshooting. These do not change playback or enable Android Debug mode.',
    retryNetwork: 'Cannot reach Android. Check its address and allow local-network access. Retrying in {0} s…',
    retryUpdate: 'Cannot communicate with TiPlay. Check the address, update TiPlay on Android and reload this page. Retrying in {0} s…',
    retryAndroid: 'Android is not ready. Open TiPlay on the phone. Retrying in {0} s…',
    retryPairing: 'Pairing could not be verified. Check the current code in TiPlay. Retrying in {0} s…',
    retryConnection: 'Cannot connect. Keep both devices on the same network. Retrying in {0} s…',
    stats: 'Performance monitor',
    statsLabel: 'Performance monitor: codec, current FPS, receive processing time, confirmed dropped frames',
    fit: 'Apply and reconnect',
    fitPending: 'Reconnecting…',
    source: 'TiPlay',
    enterCode: 'Enter the pairing code to connect.',
    ready: 'Ready to connect.',
    stopped: 'Disconnected.',
    connecting: 'Connecting to the Android device…',
    unreachable: 'The Android device does not answer. Retrying in {0} s…',
    lost: 'Connection lost. Retrying in {0} s…',
    throttled: 'Too many wrong pairing codes. Retrying in {0} s…',
    waitingPhone: 'Connected to Android. Waiting for iPhone…',
    phoneConnecting: 'CarPlay is connecting…',
    waitingVideo: 'Waiting for the AirPlay picture…',
    preparingPhoto: 'Preparing photo…',
    waitingFrame: 'Waiting for the CarPlay picture…',
    waitingSource: 'Connected to the Android device. Waiting for a projection…',
    carPlayPreparing: 'CarPlay is preparing…',
    carPlayDisabled: 'CarPlay is disabled.',
    carPlayFailed: 'CarPlay connection failed.',
    carPlayRecovering: 'CarPlay is reconnecting…',
    carPlayStopping: 'CarPlay is disconnecting…',
    carPlayBlocked: 'Check CarPlay connection settings and permissions in TiPlay on Android.',
    carPlaySuspended: 'CarPlay is waiting for AirPlay to finish.',
    airPlayReady: 'Ready for AirPlay. Start AirPlay on your iPhone.',
    airPlayReadyCompact: 'AirPlay is ready.',
    airPlayStarting: 'Starting AirPlay…',
    airPlayDiscoveryUnavailable: 'AirPlay isn’t discoverable on the network. Check the Android device’s network.',
    airPlayStopped: 'AirPlay is not running. Check TiPlay on the Android device.',
    airPlayUnavailable: 'AirPlay is unavailable. Check TiPlay on the Android device.',
    receiversDisabled: 'Turn on CarPlay or AirPlay in TiPlay on the Android device.',
    airPlayPermission: 'Allow local-network access for TiPlay on the Android device.',
    airPlayAudioUnavailable: 'AirPlay audio is unavailable.',
    airPlayFailed: 'AirPlay could not continue.',
    airPlayFailureHelp: 'AirPlay stopped unexpectedly. Check that AirPlay is enabled in TiPlay on Android, then try casting again from your iPhone.',
    pictureUnavailable: 'Picture unavailable.',
    badCode: 'The pairing code is wrong. Check it in TiPlay on the Android device.',
    replaced: 'Another browser took over the display. Connect again to take it back.',
    protocol: 'TiPlay on the Android device does not match this page. Update the app.',
    unsupportedMessageSize: 'This connection cannot support the required data size. Update TiPlay or try another browser.',
    unsupportedTransport: 'This browser cannot connect to TiPlay. Use a current browser with WebRTC support.',
    directConnectionUnavailable: 'The browser could not open a local connection. Allow local-network access and check that both devices use the same network.',
    unsupported: 'This browser cannot decode {0}.',
    unsupportedHevc: 'This browser can’t show this HEVC picture. Reconnect to try again.',
    unsupportedHdr: 'AirPlay mirroring requires SDR video; this source sends HDR.',
    rtcVideoCodecFailed: 'This connection can’t show this video format. Reconnect or check Diagnostics.',
    noVideo: 'This browser cannot show the live picture ({0}). Open this page over HTTPS in a browser that supports live video.',
    invalidCode: 'Enter the 4-digit pairing code.',
    invalidHost: 'Enter an IPv4 address with port, for example 169.254.111.111:8080.',
  },
  zh: {
    heading: '连接 TiPlay',
    intro: '让这块屏幕与安卓端连接同一网络，输入 TiPlay 显示的配对码即可连接。',
    codeLabel: '配对码',
    viewError: '查看提示',
    hostLabel: '安卓端地址',
    hostHelp: '填写 TiPlay 显示的地址，包含端口；留空使用 169.254.111.111:8080。',
    resume: '返回画面',
    resizeHelp: '画面随窗口调整，必要时自动重新连接。',
    connect: '连接',
    disconnect: '断开',
    settings: '设置',
    diagnostics: '诊断',
    diagnosticsHelp: '排查问题时查看连接详情。此处不会改变播放或开启安卓端 Debug 模式。',
    retryNetwork: '无法访问安卓端，请检查地址并允许本地网络访问。{0} 秒后重试…',
    retryUpdate: '无法与安卓端 TiPlay 通信。请检查地址、更新应用并重新加载本页。{0} 秒后重试…',
    retryAndroid: '安卓端尚未就绪，请在手机上打开 TiPlay。{0} 秒后重试…',
    retryPairing: '配对验证未通过，请检查 TiPlay 当前显示的配对码。{0} 秒后重试…',
    retryConnection: '暂时无法连接，请确认两台设备连接同一网络。{0} 秒后重试…',
    stats: '性能监视器',
    statsLabel: '性能监视器：编码、当前 FPS、接收处理时间、已确认丢帧数',
    fit: '应用并重新连接',
    fitPending: '正在重新连接…',
    source: 'TiPlay',
    enterCode: '输入配对码后连接。',
    ready: '可以连接。',
    stopped: '已断开。',
    connecting: '正在连接安卓端…',
    unreachable: '安卓端没有响应，{0} 秒后重试…',
    lost: '连接中断，{0} 秒后重试…',
    throttled: '配对码错误次数过多，{0} 秒后重试…',
    waitingPhone: '已连接安卓端，正在等待 iPhone…',
    phoneConnecting: 'CarPlay 正在连接…',
    waitingVideo: '正在等待 AirPlay 画面…',
    preparingPhoto: '正在准备照片…',
    waitingFrame: '正在等待 CarPlay 画面…',
    waitingSource: '已连接安卓端，等待投屏…',
    carPlayPreparing: 'CarPlay 正在准备…',
    carPlayDisabled: 'CarPlay 已禁用。',
    carPlayFailed: 'CarPlay 连接失败。',
    carPlayRecovering: 'CarPlay 正在重新连接…',
    carPlayStopping: 'CarPlay 正在断开连接…',
    carPlayBlocked: '请在安卓端 TiPlay 检查 CarPlay 连接设置和权限。',
    carPlaySuspended: 'CarPlay 正在等待 AirPlay 结束。',
    airPlayReady: 'AirPlay 已就绪。请在 iPhone 上开始投屏。',
    airPlayReadyCompact: 'AirPlay 已就绪。',
    airPlayStarting: '正在启动 AirPlay…',
    airPlayDiscoveryUnavailable: 'AirPlay 暂时无法通过网络被发现。请检查安卓设备的网络。',
    airPlayStopped: 'AirPlay 未运行。请检查安卓端 TiPlay。',
    airPlayUnavailable: 'AirPlay 不可用。请检查安卓端 TiPlay。',
    receiversDisabled: '请在安卓端 TiPlay 中开启 CarPlay 或 AirPlay。',
    airPlayPermission: '请在安卓端授予 TiPlay 本地网络访问权限。',
    airPlayAudioUnavailable: 'AirPlay 音频不可用。',
    airPlayFailed: 'AirPlay 暂时无法继续。',
    airPlayFailureHelp: 'AirPlay 意外中断。请确认安卓端 TiPlay 已开启 AirPlay，然后从 iPhone 重新投屏。',
    pictureUnavailable: '画面暂不可用。',
    badCode: '配对码不正确，请在安卓端上的 TiPlay 中核对。',
    replaced: '另一个浏览器接管了画面。再次连接即可收回。',
    protocol: '安卓端上的 TiPlay 与本页不匹配，请更新应用。',
    unsupportedMessageSize: '此连接不支持所需的数据大小。请更新 TiPlay 或尝试其他浏览器。',
    unsupportedTransport: '此浏览器无法连接 TiPlay，请使用支持 WebRTC 的新版浏览器。',
    directConnectionUnavailable: '浏览器无法建立本地连接。请允许访问本地网络，并检查两台设备是否连接同一网络。',
    unsupported: '此浏览器无法解码 {0}。',
    unsupportedHevc: '此浏览器无法显示 HEVC 画面。请重新连接后再试。',
    unsupportedHdr: 'AirPlay 镜像需要 SDR 视频，当前来源发送的是 HDR。',
    rtcVideoCodecFailed: '此连接无法显示当前视频格式。请重新连接，或在“诊断”中查看详情。',
    noVideo: '此浏览器无法显示实时画面（{0}）。请使用支持实时视频的新版浏览器通过 HTTPS 打开本页。',
    invalidCode: '请输入 4 位配对码。',
    invalidHost: '请输入带端口的 IPv4 地址，例如 169.254.111.111:8080。',
  },
};
const lang = /^zh\b/i.test(navigator.language || '') ? 'zh' : 'en';
const t = (key, ...args) => (STRINGS[lang][key] ?? STRINGS.en[key]).replace(/\{(\d)\}/g, (_, index) => args[index]);
const CODEC_NAMES = { avc1: 'H.264', avc3: 'H.264', hvc1: 'HEVC', hev1: 'HEVC', vp8: 'VP8', vp09: 'VP9', av01: 'AV1' };
const LINK_KEY = 'tiplay.link', STATS_KEY = 'tiplay.stats';
const $ = id => document.getElementById(id);
const browserNotice = createBrowserNotice($('browser-notice'), lang);
const audioNotice = createBrowserNotice($('audio-notice'), lang);
const receiverNotice = createBrowserNotice($('receiver-notice'), lang);
const playerNotice = createBrowserNotice($('player-notice'), lang);
const playerControlsNotice = createBrowserNotice($('player-controls-notice'), lang);
const diagnosticLog = createBrowserDiagnosticLog({ language: lang });
const receiverNotices = createReceiverNoticeTracker();
const stage = $('stage'), touch = $('touch');
const codecName = codec => CODEC_NAMES[String(codec).split('.')[0]] ?? codec;
const renderReconnect = createReconnectOverlay({
  overlay: $('reconnect'), message: $('reconnect-message'), settings: $('reconnect-settings'),
  panel: $('panel'), stage, onSettings: showPortal,
});

document.documentElement.lang = lang === 'zh' ? 'zh-CN' : 'en';
for (const element of document.querySelectorAll('[data-i18n]')) element.textContent = t(element.dataset.i18n);
$('stats').setAttribute('aria-label', t('statsLabel'));
$('page-version').textContent = `TiPlay ${APP_VERSION}`;

function loadLink() {
  try {
    const saved = JSON.parse(localStorage.getItem(LINK_KEY) || 'null');
    return { host: normalizeHost(saved?.host) ?? DEFAULT_HOST, code: isCode(saved?.code) ? saved.code : null };
  } catch (_) {
    return { host: DEFAULT_HOST, code: null };
  }
}

function saveLink() {
  try { localStorage.setItem(LINK_KEY, JSON.stringify(link)); } catch (_) {}
}

let link = loadLink();
const addressed = linkFromAddress(location.search, location.hash, link);
if (addressed) {
  link = addressed;
  saveLink();
}
// `?t=` keeps a phone other than the default in bookmarks; the pairing code stays out of history entries and copied URLs.
const showLink = () => history.replaceState(null, '', linkLocation(location.pathname, location.search, link.host));
showLink();

const slots = createTouchSlots();
let session = null, active = false, phase = 'ready', notice = null;
let attempt = 0, reconnects = 0, retryTimer = null, retryAt = 0, streamId = 0, videoAbort = null, lastError = null;
let retryCountdownTimer = null, rtcMedia = null, rtcProgress = null, resourceToken = null;
let videoRestart = null;
let currentVideoGeneration = 1;
let controlClock = null;
const controlWaiters = new Set(), videoDiagnosticTracker = createVideoDiagnosticTracker();
let config = null, live = false, status = null, unsupported = null, videoStats = {}, videoError = null;
let receiverFailure = false, videoNoticeId = null;
let outbox = null, heartbeatTimer = null, statsTimer = null, viewportFrame = null, lastViewport = '';
let terminalDiagnosticId = null;
const faultDiagnostics = createFaultDiagnosticReporter({ emit: event => outbox?.push(event, 'fault') });
const locationNotice = createLocationNotice($('location-notice'), lang);
const browserLocation = createBrowserLocation({
  onIssue: reason => locationNotice.show(reason),
  push: event => outbox?.push(event, 'latest'), navigator,
  storage: { getItem: key => localStorage.getItem(key), setItem: (key, value) => localStorage.setItem(key, value) },
  secure: window.isSecureContext,
});
const appearance = window.matchMedia('(prefers-color-scheme: dark)');
const reportAppearance = followAppearance(appearance, () => outbox);
const mediaTimings = new Map();
let mediaTiming;
function timingFor(mode) {
  let timing = mediaTimings.get(mode);
  if (!timing) {
    timing = createMediaTiming(delay => {
      browserAudio.delay(delay, mode);
      if (mediaTiming === timing) sink?.delay?.(delay);
    });
    mediaTimings.set(mode, timing);
    timing.mode(mode);
  }
  return timing;
}
const browserAudio = createBrowserAudio({
  onNativeAudioFailure: snapshot => reportDiagnostics('audio-fault', snapshot),
  onEvidence: evidence => {
    if (!status?.debug || !status.debugSession || !outbox || outbox.stats().pending > 0) return false;
    const event = { k: 'audio-evidence', d: status.debugSession, v: { ...evidence, pageVersion: PAGE_VERSION } };
    const limit = Math.min(64 * 1024, pageStats().transport?.controlMessageLimitBytes || 64 * 1024);
    if (new TextEncoder().encode(JSON.stringify(event)).byteLength > limit / 4) return false;
    return outbox.push(event, 'latest');
  },
  onMode: mode => {
    const timing = timingFor(mode);
    if (!config) { mediaTiming = timing; sink?.delay?.(timing.plans()); }
  },
  onTiming: (source, mode) => timingFor(mode).observe('audio', source),
  onQueued: mode => timingFor(mode).started(),
  onAudioReference: reference => sink?.audio(reference),
  onSourceDeadline: ({ first }) => {
    // Cumulative rejected blocks remain visible in the regular five-second report.
    // Only a new source identity/reason requests an immediate, compact fault event.
    if (first) {
      const event = browserDiagnosticEvents(pageStats(), appearance.matches)[0];
      observeDiagnosticSummary(event.v);
      faultDiagnostics.report(event);
    }
  },
  fetchPhone: phoneFetch, credentials: () => ({ code: resourceToken, session }),
});
mediaTiming = timingFor('carplay');
// Pairing, touching CarPlay and using page controls already provide activation.
// Resume playback on ordinary page gestures when autoplay is restricted.
document.addEventListener('pointerdown', () => browserAudio.gesture(), { capture: true, passive: true });
document.addEventListener('keydown', () => browserAudio.gesture(), { capture: true });
const airplayControls = createAirPlayControls($('stage'), event => outbox?.push(event), lang, { fetchPhone: phoneFetch, credentials: () => ({ code: resourceToken, session }), host: () => link.host, onFailure: (slot, result) => { const notice = slot === 'visual' ? playerNotice : playerControlsNotice; if (!result) notice.reset(); else { notice.update(result); notice.setVisible(result.visible); } } });
const airplayTrust = createAirPlayTrustNotification($('airplay-trust'), event => outbox?.push(event), lang);
browserAudio.start();
let movePending = false, moveGeneration = 0, fitRequestedAt = 0, resumeOnShow = false;
let statsVisible = false;
try { statsVisible = localStorage.getItem(STATS_KEY) === '1'; } catch (_) {}

// The video path: feature detection only, never the user agent. `sink` opens response bodies on the chosen path.
let videoPath = { path: 'pending', reason: null }, sink = null, probedCodecs = '';
const pathReady = setUpVideo().catch(error => {
  videoPath = { path: 'none', reason: String(error?.message ?? error) };
});
const codecsReady = pathReady.then(() => {
  const probe = inspectRtcVideoCodecs(), codecs = videoPath.rtcTrack ? probe.codecs : [];
  diagnosticLog.observe({ capability: { status: probe.status,
    h264: probe.codecs.some(codec => /\/H264$/i.test(codec.mimeType)),
    hevc: probe.codecs.some(codec => /\/(H265|HEVC)$/i.test(codec.mimeType)) } });
  diagnosticLog.render($('connection-details'));
  probedCodecs = [codecs.some(codec => /\/H264$/i.test(codec.mimeType)) ? 'avc1' : null,
    codecs.some(codec => /\/(H265|HEVC)$/i.test(codec.mimeType)) ? 'hvc1' : null].filter(Boolean).join(',');
  return probedCodecs;
});

function streamsTransferable() {
  try {
    const stream = new ReadableStream(), channel = new MessageChannel();
    channel.port1.postMessage(stream, [stream]);
    channel.port1.close();
    channel.port2.close();
    return true;
  } catch (_) {
    return false;
  }
}

/** Starts the Canvas worker and probes its track processor, or returns null if workers fail. */
function startWorker() {
  return new Promise(resolve => {
    let worker;
    try {
      worker = new Worker(new URL('decoder-worker.js', import.meta.url), { type: 'module' });
    } catch (_) {
      resolve(null);
      return;
    }
    const fail = () => {
      clearTimeout(timer);
      worker.terminate();
      resolve(null);
    };
    // Generous: on a first visit over a slow link the worker's modules still have to download.
    const timer = setTimeout(fail, 15000);
    worker.onerror = fail;
    worker.onmessage = ({ data }) => {
      if (data.type !== 'ready') return;
      clearTimeout(timer);
      worker.onerror = null;
      worker.onmessage = null;
      resolve({ worker, trackProcessor: data.trackProcessor === true });
    };
  });
}

async function setUpVideo() {
  const mainProcessor = typeof globalThis.MediaStreamTrackProcessor === 'function';
  const started = window.isSecureContext === true ? await startWorker() : null;
  const rtcTrack = window.isSecureContext === true && (mainProcessor || started?.trackProcessor) && rtcVideoCodecs().length > 0
    && typeof globalThis.RTCPeerConnection?.prototype?.addTransceiver === 'function'
    && typeof globalThis.RTCRtpTransceiver?.prototype?.setCodecPreferences === 'function';
  const workerPath = Boolean(started && rtcTrack);
  videoPath = { path: rtcTrack ? workerPath ? 'rtc-worker' : 'rtc-main' : 'rtc-unavailable',
    decode: 'native-webrtc', draw: workerPath && typeof HTMLCanvasElement.prototype.transferControlToOffscreen === 'function' ? 'worker' : 'main',
    rtcTrack: Boolean(rtcTrack), reason: rtcTrack ? null : 'Native WebRTC video track processing is unavailable.' };
  if (started && !workerPath) started.worker.terminate();
  const canvas = $('screen');
  if (workerPath) {
    const { worker } = started;
    let presenter = null, activeTrack = null, trackId = null, generation = 1, generationReady = null;
    const trackDelivery = createFrameDelivery(message => {
      try { worker.postMessage({ type: 'rtc-frame', ...message, generation: message.config.videoGeneration }, [message.frame]); }
      catch (error) { sink.failVideo('rtc-video-frame-transfer-failed'); throw error; }
    });
    const trackReader = createRtcTrackReader({
      present: frame => trackDelivery.present(frame, { videoGeneration: generation }, trackId, null),
      onError: () => sink.failVideo('rtc-video-track-ended'),
    });
    if (videoPath.draw === 'worker') {
      const offscreen = canvas.transferControlToOffscreen();
      worker.postMessage({ type: 'canvas', canvas: offscreen }, [offscreen]);
    } else presenter = (await import('./video.js')).createFramePresenter(canvas, {
      onFirstPresent: config => {
        worker.postMessage({ type: 'video-presented', id: config.streamId, epoch: config.epoch, generation: config.videoGeneration });
        onVideoMessage({ type: 'decoded', id: config.streamId, epoch: config.epoch, videoGeneration: config.videoGeneration });
      },
    });
    worker.onmessage = ({ data }) => {
      if (data.type === 'frame') {
        try {
          if (active && data.id === streamId && data.config.videoGeneration === generation) presenter.present(data.frame, data.config, null);
          else data.frame.close();
        } finally { worker.postMessage({ type: 'frame-ack', frameId: data.frameId }); }
      } else if (data.type === 'rtc-frame-ack') trackDelivery.acknowledge(data.frameId);
      else if (data.type === 'video-generation-ready') {
        if (generationReady?.id === data.id && generationReady.generation === data.generation) { clearTimeout(generationReady.timer); generationReady.resolve(); generationReady = null; }
      }
      else if (data.type === 'stats') onVideoMessage({ type: 'stats', id: data.id, stats: { ...data.stats, ...presenter?.stats(),
        ...(mainProcessor ? { mainTransferDroppedFrames: trackDelivery.stats().transferDroppedFrames } : {}) } });
      else {
        if (data.id === streamId && ['config', 'idle', 'video-error'].includes(data.type)) presenter?.close();
        if (data.id === streamId && data.type === 'video-error') { trackReader.stop(); trackDelivery.stop(); }
        onVideoMessage(data);
      }
    };
    worker.onerror = () => onVideoMessage({ type: 'video-error', id: trackId, reason: 'rtc-video-worker-failed' });
    sink = {
      clock() {}, audio() {},
      open(id, body, signal) {
        trackReader.stop(); trackDelivery.stop(); activeTrack = null; trackId = id; generation = 1;
        if (streamsTransferable()) worker.postMessage({ type: 'stream', id, stream: body }, [body]);
        else { const channel = new MessageChannel(); worker.postMessage({ type: 'feed', id, port: channel.port2 }, [channel.port2]); pumpChunkStream(body, channel.port1, signal); }
      },
      resetGeneration(id, next) {
        trackReader.stop(); trackDelivery.stop(); presenter?.close(); activeTrack = null; generation = next;
        return new Promise((resolve, reject) => {
          if (generationReady) { clearTimeout(generationReady.timer); generationReady.reject(Error('Video generation replaced.')); }
          const timer = setTimeout(() => { generationReady = null; reject(Error('Video generation preparation timed out.')); }, 3000);
          generationReady = { id, generation: next, resolve, reject, timer };
          worker.postMessage({ type: 'video-generation', id, generation: next });
        });
      },
      track(id, track, next = generation) {
        if (!track || trackId !== id || generation !== next || activeTrack === track) return;
        activeTrack = track;
        if (mainProcessor) trackReader.read(track).catch(() => sink.failVideo('rtc-video-processor-unavailable'));
        else { try { worker.postMessage({ type: 'rtc-track', id, track, generation }, [track]); } catch (_) { sink.failVideo('rtc-video-track-transfer-failed'); } }
      },
      failVideo(reason) { trackReader.stop(); trackDelivery.stop(); worker.postMessage({ type: 'video-error', id: trackId, reason }); },
      stop() {
        if (generationReady) { clearTimeout(generationReady.timer); generationReady.reject(Error('Video stopped.')); generationReady = null; }
        trackId = null; activeTrack = null; trackReader.stop(); trackDelivery.stop(); worker.postMessage({ type: 'stop' }); presenter?.close();
      },
      dispose() { this.stop(); trackReader.close(); trackDelivery.stop(); worker.postMessage({ type: 'dispose' }); presenter?.dispose(); },
      resize: (width, height) => presenter ? presenter.resize(width, height) : worker.postMessage({ type: 'resize', width, height }),
    };
  } else {
    const presenter = (await import('./video.js')).createFramePresenter(canvas, {
      onFirstPresent: config => {
        pipeline.presented(config);
        onVideoMessage({ type: 'decoded', id: config.streamId, epoch: config.epoch, videoGeneration: config.videoGeneration });
      },
    });
    let activeTrack = null, trackId = null, generation = 1, timer = null;
    const pipeline = createRtcVideoPipeline({ post: message => {
      if (['config', 'idle', 'video-error'].includes(message.type)) presenter.close();
      if (message.type === 'video-error') trackReader.stop();
      onVideoMessage(message);
    }, present: (frame, config) => presenter.present(frame, config, null) });
    const trackReader = createRtcTrackReader({ present: frame => pipeline.trackFrame(frame, generation), onError: () => pipeline.fail('rtc-video-track-ended') });
    const stop = () => { clearInterval(timer); activeTrack = null; trackId = null; trackReader.stop(); pipeline.stop(); presenter.close(); };
    sink = {
      clock() {}, audio() {},
      open(id, body) { stop(); trackId = id; generation = 1; pipeline.read(id, body); timer = setInterval(() => onVideoMessage({ type: 'stats', id, stats: { ...pipeline.stats(), ...presenter.stats() } }), 1000); },
      resetGeneration(id, next) { trackReader.stop(); presenter.close(); activeTrack = null; pipeline.resetGeneration(next); generation = next; },
      track(id, track, next = generation) {
        if (!track || trackId !== id || generation !== next || activeTrack === track) return;
        activeTrack = track; trackReader.read(track).catch(() => pipeline.fail('rtc-video-processor-unavailable'));
      },
      failVideo: pipeline.fail, stop,
      dispose() { stop(); trackReader.close(); presenter.dispose(); }, resize: presenter.resize,
    };
  }
}

function phoneFetch(route, init = {}) {
  return fetch(`http://${link.host}${route}`, {
    cache: 'no-store', credentials: 'omit', referrerPolicy: 'no-referrer', targetAddressSpace: addressSpaceFor(link.host), ...init,
  });
}

let portalRevision = null;

function showPortal() {
  releaseTouches();
  cancelViewport();
  stage.hidden = true;
  $('panel').hidden = false;
  render();
}

function resumeCarPlay() {
  $('panel').hidden = true;
  stage.hidden = false;
  onResize();
  render();
}

function start() {
  if (active || videoPath.path === 'none') return;
  browserNotice.reset();
  resetReceiverPresentation();
  cancelViewport();
  portalRevision = null;
  // A fresh session id per start lets "Connect" take the display back after another browser replaced this one.
  session = newSessionId();
  active = true;
  notice = null;
  attempt = 0;
  reconnects = 0;
  lastError = null;
  status = null;
  config = null;
  unsupported = null;
  airplayControls.update(null, { sessionEnded: true });
  airplayTrust.clear();
  live = false;
  lastViewport = '';
  fitRequestedAt = 0;
  $('panel').hidden = true;
  stage.hidden = false;
  // Pairing and media authentication complete before any application control can be sent.
  statsTimer = setInterval(reportDiagnostics, 5000);
  resizeCanvas();
  scheduleViewport();
  connectVideo();
}

function panelViewMetrics() {
  const panel = $('panel');
  const panelHeight = panel.getBoundingClientRect().height;
  const viewHeight = Math.min(panelHeight, window.visualViewport?.height ?? window.innerHeight);
  const style = getComputedStyle(panel), scale = panel.clientHeight ? panelHeight / panel.clientHeight : 1;
  const safeTop = (parseFloat(style.scrollPaddingTop) || 0) * scale;
  const safeBottom = (parseFloat(style.scrollPaddingBottom) || 0) * scale;
  const viewTop = window.visualViewport?.offsetTop ?? 0;
  return { panel, scale, top: viewTop + safeTop, bottom: viewTop + viewHeight - safeBottom };
}

function keepInSafeView(element, metrics = panelViewMetrics()) {
  const rect = element.getBoundingClientRect(), { panel, scale, top, bottom } = metrics;
  if (!(scale > 0) || !(bottom > top)) return;
  const fits = rect.height <= bottom - top;
  const delta = rect.top < top ? rect.top - top :
    fits && rect.bottom > bottom ? rect.bottom - bottom :
      !fits && rect.top >= bottom ? rect.top - top : 0;
  if (delta) panel.scrollBy({ top: delta / scale, behavior: 'auto' });
}

function focusProblemField(id) {
  const field = $(id), group = field.parentElement;
  field.focus({ preventScroll: true });
  const metrics = panelViewMetrics();
  // On very short screens the field itself takes priority; the jump remains
  // next in keyboard order and can be reached by scrolling.
  (group.getBoundingClientRect().height <= Math.max(0, metrics.bottom - metrics.top) ? group : field)
    .scrollIntoView({ block: 'center', inline: 'nearest' });
  // A zoomed document can leave the scroll container partly outside the visual
  // viewport even after scrollIntoView. Keep the input clear of the safe area.
  keepInSafeView(field, metrics);
}

function stop(key = null, ...args) {
  // If pairing failed while the playback surface owned the page, return keyboard
  // focus to the field. Do not steal focus from someone already in settings.
  const focusCode = key === 'badCode' && $('panel').hidden && document.hasFocus();
  cancelViewport();
  faultDiagnostics.reset();
  notice = key ? { key, args } : null;
  active = false;
  browserAudio.stop();
  audioNotice.reset();
  receiverNotice.reset();
  airplayControls.update(null, { sessionEnded: true });
  airplayTrust.clear();
  phase = 'ready';
  streamId++;
  clearTimeout(retryTimer);
  clearInterval(heartbeatTimer);
  clearInterval(retryCountdownTimer);
  clearInterval(statsTimer);
  videoAbort?.abort();
  rtcMedia?.close();
  resourceToken = null; controlClock = null;
  for (const waiter of controlWaiters) waiter.reject(new Error('Browser control owner retired.')); controlWaiters.clear();
  sink?.stop();
  cancelMove();
  slots.releaseAll();
  browserLocation.stop();
  outbox?.close();
  outbox = null;
  status = null;
  live = false;
  $('panel').hidden = false;
  stage.hidden = true;
  render();
  if (focusCode) {
    focusProblemField('code');
  }
}

function sendBye() {
  rtcMedia?.bye().catch(() => {});
  if (resourceToken) phoneFetch('/bye', { method: 'POST', body: JSON.stringify({ c: resourceToken, s: session }), keepalive: true }).catch(() => {});
}

async function connectVideo() {
  const id = ++streamId;
  outbox?.setPresentationSource(null);
  videoError = null; videoRestart = null; lastError = null;
  currentVideoGeneration = 1;
  faultDiagnostics.reset();
  rtcMedia?.close();
  rtcMedia = null; resourceToken = null; controlClock = null; rtcProgress = null;
  sink?.stop();
  clearTimeout(retryTimer);
  clearInterval(retryCountdownTimer);
  videoAbort?.abort();
  live = false;
  phase = 'connecting';
  render();
  const ownerSession = session;
  const abort = videoAbort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 40000); // includes direct ICE and both peers' candidate gathering
  try {
    const clockEstimator = createClockEstimator();
    await abortable(codecsReady, abort.signal);
    if (id !== streamId) return;
    if (!sink) {
      clearTimeout(timer);
      stop('noVideo', videoPath.reason);
      return;
    }
    // Source timing remains unknown until the authenticated channel provides a clock sample.
    sink.clock(null); browserAudio.clock(null);
    for (const [mode, timing] of mediaTimings) { timing.reset(); timing.mode(mode); }
    mediaTiming = timingFor('carplay');
    const useVideoTrack = videoPath.rtcTrack && await phoneSupportsRtcVideo(phoneFetch, abort.signal);
    if (id !== streamId || abort.signal.aborted) return;
    let opened = false;
    const media = rtcMedia = createRtcMediaTransport({
      signal: abort.signal,
      videoTrack: useVideoTrack,
      onVideoGeneration: generation => {
        if (id !== streamId || abort.signal.aborted) return;
        outbox?.setPresentationSource(null);
        config = null; live = false; videoError = null; unsupported = null; videoStats = {};
        currentVideoGeneration = generation;
        return sink.resetGeneration(id, generation);
      },
      onVideoTrack: (track, generation) => { if (opened && id === streamId && !abort.signal.aborted) sink.track(id, track, generation); },
      onVideoError: reason => { if (opened && id === streamId && !abort.signal.aborted) sink.failVideo(reason); },
      credentials: () => ({ code: link.code, session: ownerSession }),
      exchange: offer => authenticateRtcOffer({ fetchPhone: phoneFetch, session: ownerSession, code: link.code, offer, signal: abort.signal }),
      onProgress: progress => { if (id === streamId && !abort.signal.aborted) { rtcProgress = progress; render(); } },
      onError: error => {
        if (!opened || abort.signal.aborted || id !== streamId) return;
        streamEnded(error.reason ?? 'transport-failed', error);
      },
    });
    await media.connect();
    clearTimeout(timer);
    if (id !== streamId || abort.signal.aborted) { media.close(); return; }
    opened = true;
    // The authenticated browser session can survive a temporary RTC reconnect.
    // Retain dismissed receiver notices and their attribution across that reconnect.
    lastError = null;
    resourceToken = media.resourceToken();
    const sample = media.clockSample();
    const clock = clockEstimator.observe(sample.serverMs, sample.started, sample.ended);
    sink.clock(clock); browserAudio.clock(clock);
    controlClock = { media, estimator: clockEstimator };
    // A buffered video configuration may arrive synchronously when the sink opens.
    // Its unique first-present callback must already have an authenticated outbox.
    if (!outbox) {
      outbox = createControlOutbox({ maxInFlight: 8,
        send: (q, events, prepareEvents) => postControl(q, events, ownerSession, prepareEvents),
        heldContacts: () => slots.contacts(), onStatus: applyStatus, onError: controlFailed });
      heartbeatTimer = setInterval(() => outbox?.heartbeat(), 400);
    }
    sink.open(id, media.video, abort.signal);
    if (media.videoTrack?.()) sink.track(id, media.videoTrack());
    if (!useVideoTrack) sink.failVideo?.('rtc-video-unavailable');
    browserAudio.attach(abort.signal, media.hello(), () => media.openAudio(), {
      exchange: value => media.audioOffer(value), subscribe: listener => media.audioEvents(listener),
      ready: value => media.audioTrackReady(value),
    });
    for (const waiter of controlWaiters) waiter.resolve(); controlWaiters.clear();
    outbox.heartbeat();
    reportAppearance();
    phase = 'waiting';
    // A phone that restarted while this page stayed open has forgotten the viewport; repeat it once per stream.
    lastViewport = '';
    scheduleViewport();
    render();
  } catch (error) {
    clearTimeout(timer);
    if (id !== streamId) return;
    outbox?.setPresentationSource(null);
    abort.abort(); // Retire signaling fetches as well as the peer before starting another attempt.

    if (error.status === 401) stop('badCode');
    else if (error.status === 409) stop('replaced');
    else if (error.reason === 'webrtc-unavailable') stop('unsupportedTransport');
    else if (error.reason === 'unsupported-message-size') stop('unsupportedMessageSize');
    else {
      lastError = error;
      reportDiagnostics();
      if (/^no-(local|remote)-(udp-)?candidates$/.test(error.reason ?? '')) browserNotice.update({ id: 'direct-connection', text: t('directConnectionUnavailable') });
      scheduleRetry(error.status === 429 ? 30000 : backoffDelay(attempt++));
    }
  }
}

function streamEnded(reason, error = null) {
  if (terminalDiagnosticId === streamId) return;
  terminalDiagnosticId = streamId;
  outbox?.setPresentationSource(null);
  faultDiagnostics.reset();
  if (reason !== 'closed' && reason !== 'end') lastError = error ?? Object.assign(new Error(reason), { reason });
  try { reportDiagnostics('terminal'); } catch (_) {} // Evidence collection must not prevent media retirement.
  videoAbort?.abort();
  rtcMedia?.close();
  sink?.stop();
  live = false;
  releaseTouches();
  if (reason === 'replaced') {
    stop('replaced');
    return;
  }
  scheduleRetry(backoffDelay(attempt++));
}

function scheduleRetry(delay) {
  phase = 'retry';
  retryAt = Date.now() + delay;
  clearTimeout(retryTimer);
  clearInterval(retryCountdownTimer);
  retryCountdownTimer = setInterval(render, 1000);
  retryTimer = setTimeout(() => {
    reconnects++;
    connectVideo();
  }, delay);
  render();
}

async function postControl(q, events, ownerSession = session, prepareEvents = () => events) {
  const assertOwner = () => { if (!active || session !== ownerSession) throw new Error('Browser control owner retired.'); };
  assertOwner();
  let media = rtcMedia;
  while (!media?.isConnected()) {
    await new Promise((resolve, reject) => controlWaiters.add({ resolve, reject }));
    assertOwner(); media = rtcMedia;
  }
  const started = performance.timeOrigin + performance.now();
  const result = await media.control(q, locationEvents(prepareEvents()));
  assertOwner();
  if (media === rtcMedia && controlClock?.media === media) {
    const clock = controlClock.estimator.observe(result.clockMs, started, performance.timeOrigin + performance.now());
    if (clock) { sink?.clock(clock); browserAudio.clock(clock); }
  }
  return result;
}

function applyStatus(next) {
  browserLocation.update(next.location);
  airplayTrust.update(next.airplayTrust);
  if (next.debugSession !== status?.debugSession) browserAudio.debug(false);
  browserAudio.status(next);
  airplayControls.update(next.airplay);
  if (Number.isSafeInteger(next.portalRevision)) {
    if (portalRevision !== null && next.portalRevision !== portalRevision) showPortal();
    portalRevision = next.portalRevision;
  }
  status = next;
  updateReceiverNotice();
  if (!next.fit || Date.now() - fitRequestedAt > 15000) fitRequestedAt = 0;
  render();
}

function updateReceiverNotice() {
  const next = receiverNotices.observe(status, config);
  receiverFailure = next.failure;
  if (next.resetId) {
    // A previous attempt may have reported both a sound-only and a full playback fault.
    audioNotice.reset();
    receiverNotice.reset(next.resetId.replace(/:audio$/, ''));
  }
  if (next.failure && status?.receivers?.airplay?.state === 'playback-failed') audioNotice.reset();
  if (next.noticeId) {
    const audio = status?.receivers?.airplay?.state === 'audio-failed';
    (audio ? audioNotice : receiverNotice).update({ id: next.noticeId,
      text: t(audio ? 'airPlayAudioUnavailable' : 'airPlayFailureHelp') });
  }
}

function resetReceiverPresentation() {
  audioNotice.reset();
  receiverNotice.reset();
  receiverNotices.reset();
  receiverFailure = false;
}

function controlFailed(error) {
  if (error.status === 401) stop('badCode');
  else if (error.status === 409) stop('replaced');
}

function onVideoMessage(message) {
  if (!active || message.id !== streamId) return;
  const generation = message.videoGeneration ?? message.config?.videoGeneration ?? message.stats?.videoGeneration;
  if (generation !== undefined && generation !== currentVideoGeneration) return;
  if (message.type === 'video-error') {
    live = false;
    if (message.stats && decoderStatsMatch(message.stats, streamId, config?.epoch)) videoStats = performanceStats(message.stats);
    if (message.reason === 'video-renegotiation-required' || message.reason === 'video-source-changed-reconnect-required') {
      const media = rtcMedia, id = streamId;
      if (!media || videoRestart?.media === media) return;
      videoError = null;
      const pending = videoRestart = { media };
      media.restartVideo().catch(error => {
        if (rtcMedia === media && id === streamId) {
          videoError = error.reason || 'rtc-video-renegotiation-failed';
          try { reportDiagnostics('fault'); } catch (_) {}
          render();
        }
      }).finally(() => { if (videoRestart === pending) videoRestart = null; });
    } else videoError = message.reason || 'rtc-video-failed';
    if (videoError) { try { reportDiagnostics('fault'); } catch (_) {} }
    render(); return;
  }

  if (message.type === 'media-ready') {
    mediaTiming.observe('video', message.source, message.ready);
    return;
  }
  if (message.type === 'alive' && message.id === streamId) attempt = 0;
  else if (message.type === 'config') {
    mediaTiming = timingFor(message.config.mode);
    sink?.delay?.(mediaTiming.plans());
    // Audio has its own ordered per-type reset/epoch. Its channel may deliver
    // the new producer's PCM before this config, so video cannot clear that audio.
    if (config?.epoch !== message.config.epoch || config?.mode !== message.config.mode) { videoStats = {}; live = false; }
    config = message.config;
    outbox?.setPresentationSource({ id: streamId, generation: currentVideoGeneration, epoch: config.epoch });
    videoError = null;
    unsupported = null;
    updateReceiverNotice();
  } else if (message.type === 'idle') {
    outbox?.setPresentationSource(null);
    config = null;
    live = false;
    unsupported = null;
    videoStats = {};
  } else if (message.type === 'unsupported') {
    unsupported = message.reason === 'hdr' ? 'hdr' : message.codec;
    live = false;
  } else if (message.type === 'decoded') {
    if (message.epoch !== config?.epoch) return;
    mediaTiming.started();
    live = true;
    outbox?.presented({ id: streamId, generation: currentVideoGeneration, epoch: message.epoch });
  } else if (message.type === 'keyframe') outbox?.push({ k: 'kf' }, 'latest');
  else if (message.type === 'end' && message.id === streamId) {
    if (decoderStatsMatch(message.stats, streamId, config?.epoch)) videoStats = performanceStats({ ...videoStats, ...message.stats });
    streamEnded(message.reason);
  }
  else if (message.type === 'stats') {
    if (!decoderStatsMatch(message.stats, streamId, config?.epoch)) return;
    videoStats = performanceStats(message.stats);
  }
  render();
}

function pendingCastForCurrentSource() {
  const source = videoSourceFor(status, config), playback = status?.airplay;
  return !videoReadyFor(status, config, live) &&
    ((playback?.kind === 'video' && playback.outputAllowed !== false && playback.videoShown !== false)
      || (['video', 'loading'].includes(status?.receivers?.airplay?.state)
        && !(source === 'carplay' && playback?.videoShown === false)));
}

function observeDiagnosticSummary(summary) {
  // The sender can still report the retired CarPlay error during cast takeover.
  // Filter only the local view; the Android telemetry retains the original event.
  diagnosticLog.observeSummary(pendingCastForCurrentSource() && 'video.errorReason' in summary
    ? { ...summary, 'video.errorReason': null } : summary);
}

function render() {
  $('disconnect').hidden = !active;
  $('stats-toggle').setAttribute('aria-checked', String(statsVisible));
  $('fit').hidden = !(active && status?.fit === true);
  $('fit').disabled = fitRequestedAt > 0;
  $('fit').textContent = t(fitRequestedAt ? 'fitPending' : 'fit');
  const text = statusText();
  const inlineNotice = !active && ['badCode', 'invalidCode', 'invalidHost'].includes(notice?.key);
  let problem = !active && notice && notice.key !== 'stopped' && !inlineNotice
    ? { id: notice.key, text: t(notice.key, ...notice.args) } : null;
  const source = videoSourceFor(status, config), playback = status?.airplay;
  const pendingCast = pendingCastForCurrentSource();
  const videoProblem = active && !pendingCast ? videoProblemFor(status, config, unsupported) : null;
  if (active && unsupported && !videoProblem) browserNotice.reset(`codec:${unsupported}`);
  if (videoProblem) {
    const key = videoProblem === 'hdr' ? 'unsupportedHdr' : /^(hvc1|hev1)\b/.test(videoProblem) ? 'unsupportedHevc' : 'unsupported';
    problem = { id: `codec:${videoProblem}`, text: t(key, codecName(videoProblem)) };
  }
  const currentVideoError = active && videoError && !pendingCast ? videoProblemFor(status, config, videoError) : null;
  const codecFailure = ['codec-profile-not-negotiated', 'video-codec-not-negotiated', 'encoder-codec-mismatch'].includes(currentVideoError);
  const nextVideoNoticeId = currentVideoError && (currentVideoError === 'hdr' || codecFailure)
    ? `rtc-video:${currentVideoError}` : null;
  if (videoNoticeId && videoNoticeId !== nextVideoNoticeId) browserNotice.reset(videoNoticeId);
  videoNoticeId = nextVideoNoticeId;
  if (videoNoticeId) problem = { id: videoNoticeId, text: t(currentVideoError === 'hdr' ? 'unsupportedHdr' : 'rtcVideoCodecFailed') };
  browserNotice.update(problem);
  $('message').textContent = inlineNotice ? t(notice.key, ...notice.args) : '';
  const codeInvalid = inlineNotice && ['badCode', 'invalidCode'].includes(notice.key);
  const hostInvalid = inlineNotice && notice.key === 'invalidHost';
  $('code').setAttribute('aria-invalid', String(codeInvalid));
  if (codeInvalid) $('code').setAttribute('aria-describedby', 'message');
  else $('code').removeAttribute('aria-describedby');
  $('host').setAttribute('aria-invalid', String(hostInvalid));
  $('host').setAttribute('aria-describedby', hostInvalid ? 'host-help message' : 'host-help');
  $('code-error-link').hidden = !codeInvalid;
  $('host-error-link').hidden = !hostInvalid;
  if ($('status').textContent !== text) $('status').textContent = text;
  $('status').hidden = !text || Boolean($('message').textContent);
  airplayControls.setCarPlayRunning?.(carPlayRunning(status, config));
  const videoReady = videoReadyFor(status, config, live);
  const castOwnsPicture = airplayControls.videoActive() || pendingCast;
  renderReconnect({ active, live: videoReady || castOwnsPicture,
    phase: castOwnsPicture && !['connecting', 'retry'].includes(phase) ? 'waiting' : phase,
    pending: !castOwnsPicture && fitRequestedAt > 0, text });
  $('connect').textContent = t(active ? 'resume' : 'connect');
  $('code').disabled = active;
  $('host').disabled = active;
  $('stats').hidden = !(active && videoReady && statsVisible && !stage.hidden);
  if (active && statsVisible) {
    renderStats();
  }
  diagnosticLog.observe({ phase: active ? phase : 'idle', stage: active ? rtcProgress?.stage : null,
    source: castOwnsPicture ? 'video' : source, playback: castOwnsPicture && playback?.kind === 'video' ? playback : null,
    videoConfig: castOwnsPicture ? null : config,
    live: videoReady, failure: lastError ? rtcFailureSummary(lastError).reason : null,
    videoError: videoError && !pendingCast ? videoError : null });
  diagnosticLog.render($('connection-details'));
}

function renderStats() {
  const rtp = rtcMedia?.stats().rtpVideo;
  $('stats').textContent = formatPerformanceMonitor(codecName(config?.codec ?? videoStats.codec ?? '—'), videoStats,
    config && rtp?.generation === currentVideoGeneration ? rtp : null);
}

function retryStatusText(error, seconds) {
  if (error?.status === 429) return t('throttled', seconds);
  if (/^no-(local|remote)-(udp-)?candidates$/.test(error?.reason ?? '')) return t('retryConnection', seconds);
  const key = { fetch: 'retryNetwork', 'missing-interface': 'retryUpdate', 'bad-response': 'retryUpdate',
    'android-signaling': 'retryAndroid', pairing: 'retryPairing', ice: 'retryConnection', timeout: 'retryConnection' }[rtcFailureSummary(error).reason];
  return t(key ?? (error ? 'unreachable' : 'lost'), seconds);
}

function statusText() {
  if (!active) {
    if (notice?.key === 'noVideo') return t('pictureUnavailable');
    if (notice && !['badCode', 'invalidCode', 'invalidHost'].includes(notice.key)) return t('stopped');
    return t(link.code ? 'ready' : 'enterCode');
  }
  if (phase === 'connecting') return t('connecting');
  if (phase === 'retry') {
    const seconds = Math.max(1, Math.ceil((retryAt - Date.now()) / 1000));
    return retryStatusText(lastError, seconds);
  }
  const playback = status?.airplay;
  const receiver = status?.receivers?.carplay;
  const source = videoSourceFor(status, config);
  // Audio has a separate top notice; keep picture and CarPlay status independent.
  if (receiverFailure && status?.receivers?.airplay?.state !== 'audio-failed') return t('airPlayFailed');
  if (status?.receivers?.airplay?.state === 'permission' && (receiver?.state === 'suspended' || receiver?.state === 'disabled' || source === 'airplay')) return t('airPlayPermission');
  if (playback?.kind === 'audio' && source !== 'carplay') return '';
  if (playback?.kind !== 'audio' && playback?.resource && playback.outputAllowed !== false && playback.videoShown !== false) {
    return '';
  }
  // A new cast can arrive before its resource or video track does. A retired
  // CarPlay fault must not replace the foreground preparation message.
  const airplayPreparing = (playback?.kind === 'video' && playback.outputAllowed !== false && playback.videoShown !== false)
    || (['video', 'loading'].includes(status?.receivers?.airplay?.state)
      && !(source === 'carplay' && playback?.videoShown === false));
  if (airplayPreparing && !videoReadyFor(status, config, live)) return '';
  if (videoProblemFor(status, config, unsupported || videoError)) return t('pictureUnavailable');
  if (videoReadyFor(status, config, live)) return '';
  if (source === 'carplay' && (playback?.videoShown === false || playback?.kind === 'audio')) return t('waitingFrame');
  // A late receiver state must not hide an explicitly restored CarPlay source.
  if (status?.videoSource === 'carplay' && receiver?.state === 'connected' && !playback &&
      ['photo', 'mirror'].includes(status?.receivers?.airplay?.state)) return t('waitingFrame');
  if (status?.receivers?.airplay?.state === 'photo') return t('preparingPhoto');
  if (['video', 'loading'].includes(status?.receivers?.airplay?.state)) return '';
  if (status?.receivers?.airplay?.state === 'mirror') return t('waitingVideo');
  if (receiver?.state === 'suspended' && source !== 'airplay') return t('carPlaySuspended');
  if (source === 'airplay') return t('waitingVideo');
  if (source === 'carplay') return t('waitingFrame');
  if (receiver?.state === 'disabled') {
    // Receiver state can arrive before the audio playback snapshot.
    if (status?.receivers?.airplay?.state === 'audio' && !playback) return t('airPlayStarting');
    // A cast can end between the receiver and playback snapshot reads.
    if (['playing', 'paused'].includes(status?.receivers?.airplay?.state) && !playback) return t('waitingSource');
    const airplayStates = {
      listening: 'airPlayReady', starting: 'airPlayStarting', 'no-network': 'airPlayDiscoveryUnavailable',
      stopped: 'airPlayStopped', failed: 'airPlayUnavailable', 'discovery-failed': 'airPlayUnavailable',
      'audio-failed': 'airPlayAudioUnavailable', 'playback-failed': 'airPlayUnavailable', disabled: 'receiversDisabled',
    };
    const airplayState = status?.receivers?.airplay?.state;
    const airplayKey = typeof airplayState === 'string' && Object.hasOwn(airplayStates, airplayState) ? airplayStates[airplayState] : null;
    if (airplayKey) return t(airplayKey);
  }
  const carplayStates = {
    ready: 'waitingPhone', waiting: 'waitingPhone', searching: 'waitingPhone',
    preparing: 'carPlayPreparing', connecting: 'phoneConnecting', connected: 'waitingFrame',
    disabled: 'carPlayDisabled', failed: 'carPlayFailed', recovering: 'carPlayRecovering', stopping: 'carPlayStopping',
    blocked: 'carPlayBlocked',
  };
  const key = typeof receiver?.state === 'string' && Object.hasOwn(carplayStates, receiver.state) ? carplayStates[receiver.state] : null;
  // Show AirPlay separately while CarPlay is idle. Only an explicit empty
  // source proves that an older snapshot is not hiding a current producer.
  const primary = t(key ?? 'waitingSource');
  if (status?.videoSource === null && !playback && ['ready', 'waiting', 'searching'].includes(receiver?.state)) {
    const airplayStates = {
      listening: 'airPlayReadyCompact', starting: 'airPlayStarting', 'no-network': 'airPlayDiscoveryUnavailable',
      permission: 'airPlayPermission', stopped: 'airPlayStopped', failed: 'airPlayUnavailable',
      'discovery-failed': 'airPlayUnavailable',
    };
    const airplayState = status?.receivers?.airplay?.state;
    const airplayKey = typeof airplayState === 'string' && Object.hasOwn(airplayStates, airplayState) ? airplayStates[airplayState] : null;
    if (airplayKey) return `${primary}\n${t(airplayKey)}`;
  }
  // Older apps report only session availability, which cannot establish a receiver phase.
  return primary;
}

function reportDiagnostics(kind = 'latest', nativeAudioFailure = null) {
  const page = pageStats();
  if (nativeAudioFailure) page.audio = { ...page.audio, nativeAudio: nativeAudioFailure };
  for (const event of browserDiagnosticEvents(page, appearance.matches, status?.debug === true, status?.debugSession, videoDiagnosticTracker)) {
    if (event.k === 'st') observeDiagnosticSummary(event.v);
    outbox?.push(event, event.k === 'st' ? kind : 'latest');
  }
  diagnosticLog.render($('connection-details'));
}

function pageStats() {
  const estimator = controlClock?.estimator.diagnostics();
  return {
    themeDark: appearance.matches,
    link: { path: videoPath.path, fallback: videoPath.reason, codecs: probedCodecs, phase, attempt, reconnects, live, unsupported, errorReason: lastError?.reason ?? lastError?.rtcReason ?? null, connection: rtcProgress, failure: lastError ? rtcFailureSummary(lastError) : null },
    transport: rtcMedia?.stats() ?? null,
    video: { ...decoderStatsSnapshot(videoStats), errorReason: typeof videoError === 'string' && /^[a-z0-9-]{1,100}$/.test(videoError) ? videoError : videoError ? 'rtc-video-failed' : null,
      clockEstimatorState: estimator?.clockEstimatorState,
      clockEstimatorObservationAgeMs: estimator?.clockEstimatorObservationAgeMs,
      clockEstimatorSelectedAgeMs: estimator?.clockEstimatorSelectedAgeMs },
    sender: safeSenderDiagnostics(status?.phone?.rtc),
    audio: browserAudio.stats(),
    control: outbox?.stats() ?? null,
  };
}

/** Full diagnostics remain available to tools; never include the pairing code or the session id. */
function snapshot() {
  const { phone = null, ...rest } = status ?? {};
  if (rest.airplay) { const { directUrl, ...airplay } = rest.airplay; rest.airplay = airplay; }
  return { page: pageStats(), status: status ? rest : null, phone };
}
Object.defineProperty(window, 'tiplayStats', { configurable: true, get: () => JSON.parse(JSON.stringify(snapshot())) });

// Touch: one overlay element over the picture, which keeps the aspect of the negotiated CarPlay canvas.
function cancelMove() {
  movePending = false; moveGeneration++;
}

function releaseTouches() {
  cancelMove();
  const lifted = slots.releaseAll();
  if (lifted.length) { outbox?.push({ k: 't', p: lifted }); setInteraction(false); }
}

// Touch is forwarded immediately without changing either media timeline.
function setInteraction(_active) {
  // Touch does not alter the independent live audio and video playback policies.
}

/** Returns true when the pointer took a slot. */
function pointerDown(pointerId, clientX, clientY) {
  if (!live || !config || !outbox) return false;
  const point = mapPoint(clientX, clientY, touch.getBoundingClientRect(), config.width, config.height);
  if (!point || !slots.down(pointerId, point)) return false;
  cancelMove();
  outbox.push({ k: 't', p: slots.contacts() });
  setInteraction(true);
  return true;
}

function pointerMove(pointerId, clientX, clientY) {
  if (!slots.has(pointerId) || !config) return;
  const point = mapPoint(clientX, clientY, touch.getBoundingClientRect(), config.width, config.height, true);
  if (!point) return;
  slots.move(pointerId, point);
  setInteraction(true);
  if (movePending) return;
  movePending = true;
  const generation = ++moveGeneration;
  queueMicrotask(() => {
    if (!movePending || generation !== moveGeneration) return;
    movePending = false;
    if (slots.size) outbox?.push({ k: 't', p: slots.contacts() }, 'move');
  });
}

function pointerUp(pointerId) {
  const contacts = slots.up(pointerId);
  if (!contacts) return;
  cancelMove();
  outbox?.push({ k: 't', p: contacts });
  setInteraction(slots.size > 0);
}

touch.addEventListener('contextmenu', event => event.preventDefault());
if (window.PointerEvent) {
  touch.addEventListener('pointerdown', event => {
    if (event.pointerType === 'mouse' && event.button !== 0) return;
    if (!pointerDown(event.pointerId, event.clientX, event.clientY)) return;
    event.preventDefault();
    touch.setPointerCapture(event.pointerId);
  });
  touch.addEventListener('pointermove', event => pointerMove(event.pointerId, event.clientX, event.clientY));
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) touch.addEventListener(type, event => pointerUp(event.pointerId));
} else {
  const each = (event, handle) => {
    event.preventDefault();
    for (const contact of event.changedTouches) handle(contact.identifier, contact.clientX, contact.clientY);
  };
  touch.addEventListener('touchstart', event => each(event, pointerDown), { passive: false });
  touch.addEventListener('touchmove', event => each(event, pointerMove), { passive: false });
  for (const type of ['touchend', 'touchcancel']) touch.addEventListener(type, event => each(event, pointerUp));
}
window.addEventListener('blur', releaseTouches);
document.addEventListener('visibilitychange', () => {
  if (document.hidden) releaseTouches();
});

// Viewport: the canvas backing store follows at once; reports share the next frame and omit duplicate sizes.
function resizeCanvas() {
  if (stage.hidden) return;
  const rect = stage.getBoundingClientRect(), dpr = window.devicePixelRatio || 1;
  sink?.resize(Math.round(rect.width * dpr), Math.round(rect.height * dpr));
}

function scheduleViewport() {
  if (stage.hidden || !outbox || viewportFrame !== null) return;
  viewportFrame = requestAnimationFrame(() => {
    viewportFrame = null;
    if (stage.hidden || !outbox) return;
    const rect = stage.getBoundingClientRect();
    const viewport = viewportFor(rect.width, rect.height, window.devicePixelRatio || 1);
    if (!viewport || `${viewport.w}x${viewport.h}` === lastViewport) return;
    lastViewport = `${viewport.w}x${viewport.h}`;
    outbox.push({ k: 'vp', ...viewport }, 'latest');
    const reporting = outbox, size = lastViewport;
    void Promise.all([probeMirrorCapabilities(viewport.w, viewport.h, capability => {
      if (outbox === reporting && lastViewport === size && !stage.hidden) {
        diagnosticLog.observe({ capability });
        diagnosticLog.render($('connection-details'));
      }
    }), probeMirrorAudioFormats()]).then(([caps, audioFormats]) => {
      if (outbox === reporting && lastViewport === size && !stage.hidden) reporting.push({ k: 'vp', ...viewport, caps: { ...caps, audioFormats } }, 'latest');
    });
  }); // Coalesce layout notifications without waiting for a quiet period during a resize.
}

function cancelViewport() {
  if (viewportFrame !== null) cancelAnimationFrame(viewportFrame);
  viewportFrame = null;
}

const onResize = () => {
  resizeCanvas();
  scheduleViewport();
};
new ResizeObserver(onResize).observe(stage);
window.addEventListener('resize', onResize);
window.visualViewport?.addEventListener('resize', onResize);

$('link-form').addEventListener('submit', event => {
  event.preventDefault();
  if (active) { resumeCarPlay(); return; }
  const code = $('code').value.trim(), host = normalizeHost($('host').value.trim() || DEFAULT_HOST);
  if (!isCode(code)) {
    stop('invalidCode');
    focusProblemField('code');
    return;
  }
  if (!host) {
    stop('invalidHost');
    focusProblemField('host');
    return;
  }
  link = { host, code };
  $('host').value = host;
  saveLink();
  showLink();
  start();
});
for (const field of ['code', 'host']) $(field).addEventListener('input', () => {
  if (!active && (notice?.key === 'badCode' ||
    notice?.key === (field === 'code' ? 'invalidCode' : 'invalidHost'))) {
    notice = null;
    render();
  }
});
for (const field of ['code', 'host']) {
  const jump = $(`${field}-error-link`);
  jump.addEventListener('focus', () => keepInSafeView(jump));
  jump.addEventListener('click', () => {
    if (!active && !jump.hidden) {
      $('message').focus({ preventScroll: true });
      $('message').scrollIntoView({ block: 'start', inline: 'nearest' });
      // The panel can be partly outside a zoomed visual viewport. Keep the first
      // line clear of the physical top inset after scrolling to the message.
      keepInSafeView($('message'));
    }
  });
}
$('disconnect').addEventListener('click', () => {
  sendBye();
  stop('stopped');
});
$('fit').addEventListener('click', () => {
  if (!outbox) return;
  fitRequestedAt = Date.now();
  outbox.push({ k: 'fit' });
  render();
});
$('stats-toggle').addEventListener('click', () => {
  statsVisible = !statsVisible;
  try { localStorage.setItem(STATS_KEY, statsVisible ? '1' : '0'); } catch (_) {}
  render();
});
$('diagnostics').addEventListener('toggle', render);

window.addEventListener('pagehide', event => {
  resumeOnShow = active;
  if (active) sendBye();
  stop();
  if (!event.persisted) {
    browserAudio.dispose();
    if (sink) sink.dispose();
    else pathReady.then(() => sink?.dispose());
  }
});
window.addEventListener('pageshow', event => {
  if (!event.persisted) return;
  if ('serviceWorker' in navigator) navigator.serviceWorker.getRegistration()
    .then(registration => registration?.update()).catch(() => {});
  if (resumeOnShow) start();
});

if ('serviceWorker' in navigator) navigator.serviceWorker.register(new URL('sw.js', document.baseURI), { updateViaCache: 'none' })
  .then(registration => registration.update()).catch(() => {});

$('code').value = link.code ?? '';
$('host').value = link.host;
if (link.code) start();
else render();
pathReady.then(() => {
  if (videoPath.path !== 'none') {
    resizeCanvas(); // a start before the sink existed could not size the canvas, which then stays at 300 × 150
    return;
  }
  $('connect').disabled = true;
  stop('noVideo', videoPath.reason);
});
