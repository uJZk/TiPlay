/** First-use AirPlay consent travels over the existing paired browser control channel. */
export function createAirPlayTrustNotification(root, send, language = 'en', {
  now = () => performance.now(), setTimer = setTimeout, clearTimer = clearTimeout,
} = {}) {
  const zh = language === 'zh';
  const heading = root.querySelector('[data-trust-heading]');
  const name = root.querySelector('[data-trust-name]');
  const nameHelp = root.querySelector('[data-trust-name-help]');
  const nameScroll = root.querySelector('[data-trust-name-scroll]');
  const allow = root.querySelector('[data-trust-allow]');
  const once = root.querySelector('[data-trust-once]');
  const details = root.querySelector('[data-trust-details]');
  const timing = root.querySelector('[data-trust-timing]');
  const reject = root.querySelector('[data-trust-reject]');
  allow.textContent = zh ? '总是允许' : 'Always allow';
  once.textContent = zh ? '允许一次' : 'Allow once';
  reject.textContent = zh ? '拒绝' : 'Reject';
  timing.textContent = zh ? '请在几秒内回应。' : 'Respond within a few seconds.';
  if (nameHelp) nameHelp.textContent = zh ? '设备名称可滚动查看。' : 'Scroll to read the full device name.';
  if (nameScroll) nameScroll.textContent = zh ? '↕ 滚动' : '↕ Scroll';
  const syncNameScroll = () => { if (nameScroll) nameScroll.hidden = name.scrollHeight <= name.clientHeight; };
  if (typeof ResizeObserver !== 'undefined') new ResizeObserver(syncNameScroll).observe(name);
  const seen = new Set();
  let current = null, timer = null, previousFocus = null;
  let promptStack = null, previousScroll = 0, userScrolled = false;
  const observeScroll = () => { if (promptStack?.scrollTop !== 0) userScrolled = true; };

  // Never move focus to a control outside its visible scroll viewport.
  function visible(element) {
    if (!element?.isConnected || !element.getClientRects().length) return false;
    if (!element.getBoundingClientRect) return true; // Minimal DOM fixtures.
    const rect = element.getBoundingClientRect(), view = root.ownerDocument.defaultView;
    if (rect.top < 0 || rect.left < 0 || rect.bottom > view.innerHeight || rect.right > view.innerWidth) return false;
    if (promptStack?.contains(element)) {
      const clip = promptStack.getBoundingClientRect();
      if (rect.top < clip.top || rect.bottom > clip.bottom || rect.left < clip.left || rect.right > clip.right) return false;
    }
    return true;
  }

  function hide() {
    clearTimer(timer); timer = null; current = null;
    const restoreFocus = root.contains(root.ownerDocument.activeElement);
    root.hidden = true;
    promptStack?.removeEventListener('scroll', observeScroll);
    if (restoreFocus && promptStack && !userScrolled && promptStack.contains(previousFocus))
      promptStack.scrollTop = previousScroll;
    if (restoreFocus) {
      const target = visible(previousFocus) ? previousFocus :
        [...(promptStack?.querySelectorAll('button:not([disabled])') ?? [])].find(visible);
      if (target) target.focus({ preventScroll: true });
      else if (promptStack) { promptStack.tabIndex = -1; promptStack.focus({ preventScroll: true }); }
    }
    previousFocus = null;
    promptStack = null; userScrolled = false;
  }
  function answer(value, remember = false) {
    const prompt = current;
    if (!prompt) return;
    if (remember && !prompt.rememberAllowed) return;
    const valid = now() < prompt.deadline;
    hide();
    if (valid) send({ k: 'ap-trust', id: prompt.id, allow: value, remember: value && remember });
  }
  allow.addEventListener('click', () => answer(true, true));
  once.addEventListener('click', () => answer(true));
  reject.addEventListener('click', () => answer(false));
  // Keyboard focus can move into an action clipped by a very narrow viewport.
  for (const button of [allow, once, reject]) button.addEventListener('focus', () =>
    button.scrollIntoView?.({ block: 'nearest', inline: 'nearest' }));

  return {
    update(prompt) {
      if (!prompt || typeof prompt.id !== 'string' || prompt.id.length > 64 ||
          !Number.isFinite(prompt.remainingMillis) || prompt.remainingMillis <= 0) { hide(); return; }
      // Consent is requested only after the receiver knows the media type.
      // Do not show a misleading generic connection prompt for an older host.
      if (!['audio', 'mirror', 'video', 'photo'].includes(prompt.mediaType)) { hide(); return; }
      const deadline = now() + Math.min(prompt.mediaType === 'mirror' ? 15000 : 5000, prompt.remainingMillis);
      if (current?.id === prompt.id) {
        // Polling cannot reset the original window, including after delayed responses.
        current.deadline = Math.min(current.deadline, deadline);
        clearTimer(timer); timer = setTimer(hide, Math.max(0, current.deadline - now()));
        return;
      }
      hide();
      if (seen.has(prompt.id)) return;
      seen.add(prompt.id);
      while (seen.size > 64) seen.delete(seen.values().next().value);
      const rememberAllowed = prompt.verified === true;
      allow.hidden = !rememberAllowed;
      allow.disabled = !rememberAllowed;
      current = { id: prompt.id, deadline, rememberAllowed };
      const type = prompt.mediaType;
      const titles = zh ? {
        audio: '允许 AirPlay 音频投放', mirror: '允许 AirPlay 镜像',
        video: '允许 AirPlay 视频投屏', photo: '允许 AirPlay 照片投放',
      } : {
        audio: 'Allow AirPlay audio', mirror: 'Allow AirPlay mirroring',
        video: 'Allow AirPlay video', photo: 'Allow AirPlay photos',
      };
      const effects = zh ? {
        audio: '将播放音频。',
        mirror: '将显示设备屏幕，替换当前画面。',
        video: '将播放视频，替换当前画面。',
        photo: '将显示照片，替换当前画面。',
      } : {
        audio: 'Plays audio.',
        mirror: 'Shows the device screen in place of the current picture.',
        video: 'Plays video in place of the current picture.',
        photo: 'Shows photos in place of the current picture.',
      };
      const device = (typeof prompt.name === 'string' ? prompt.name.replace(/[\u0000-\u001f\u007f-\u009f]/g, '').slice(0, 80).trim() : '') || 'AirPlay';
      heading.textContent = titles[type];
      name.textContent = zh ? `来自「${device}」。` : `From “${device}”.`;
      details.textContent = effects[type];
      previousFocus = root.ownerDocument.activeElement;
      // Read before insertion: browser scroll anchoring can move the stack on unhide.
      promptStack = root.closest?.('.notification-stack') ?? null;
      previousScroll = promptStack?.scrollTop ?? 0;
      root.hidden = false;
      name.scrollTop = 0;
      syncNameScroll();
      // Show the timed prompt first, preserving the fallback for a direct parent stack.
      userScrolled = false;
      if (promptStack) {
        promptStack.scrollTop = 0;
        promptStack.addEventListener('scroll', observeScroll, { passive: true });
      } else if (root.parentElement) {
        root.parentElement.scrollTop = 0;
      }
      root.focus({ preventScroll: true });
      timer = setTimer(hide, deadline - now());
    },
    clear() { hide(); seen.clear(); },
  };
}
