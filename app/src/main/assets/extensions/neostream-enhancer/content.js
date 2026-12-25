/*
 * NeoStream Enhancer Content Script v2.2.0 (100% Zero-TCP)
 * - Responsive Mobile-Touch UI CSS (toggle Ctrl+Alt+M, [NS_UI_STATE] MOBILE_UI=on/off)
 * - Reports Auto-IME state ([NS_UI_STATE] IME_SHOW / IME_HIDE) on focusin, focusout,
 *   and click/pointerup on already-focused editable elements
 * - Reports Context-Aware Video Player state ([NS_UI_STATE] PLAYER_ACTIVE=true/false)
 *   for Smart Orientation and Double-Tap -10s/+10s gating
 * - Reports real HTMLMediaElement telemetry ([NS_UI_STATE] TELEMETRY={...})
 * - Reports page readiness for the native splash ([NS_UI_STATE] PAGE_READY, 8 s fallback)
 * - Never collects or logs credentials, cookies, tokens, or personal data.
 */
(function () {
  "use strict";

  const BRIDGE_CHANNEL = "NEOSTREAM_TELEMETRY";
  const UI_STATE_PREFIX = "[NS_UI_STATE]";
  const IS_TOP_FRAME = (window === window.top);

  function emitUiState(tag) {
    try {
      console.log(UI_STATE_PREFIX + " " + tag);
    } catch (_) {}
  }

  function findPrimaryVideo() {
    const nodes = document.getElementsByTagName("video");
    if (nodes.length < 2) return nodes[0] || null;
    const videos = Array.from(nodes);
    videos.sort(function (a, b) {
      const ra = a.getBoundingClientRect();
      const rb = b.getBoundingClientRect();
      const dispDiff = (rb.width * rb.height) - (ra.width * ra.height);
      if (Math.abs(dispDiff) > 100) return dispDiff;
      const areaDiff = (b.videoWidth * b.videoHeight) - (a.videoWidth * a.videoHeight);
      if (areaDiff !== 0) return areaDiff;
      return (b.readyState || 0) - (a.readyState || 0);
    });
    return videos[0];
  }

  function isCatalogPreviewPage() {
    const host = (location.hostname || "").toLowerCase();
    const path = (location.pathname || "").toLowerCase();
    if (host.includes("netflix.com")) {
      return path.startsWith("/browse") || path.startsWith("/title") || path === "/" || path.startsWith("/search");
    }
    return false;
  }

  function computePlayerActive(video = findPrimaryVideo()) {
    if (document.fullscreenElement != null) return true;

    const path = (location.pathname || "").toLowerCase();
    const catalogPreview = isCatalogPreviewPage();

    // Explicit playback routes (/watch, /playback, /play)
    if (!catalogPreview && /(^|\/)(watch|playback|play)(\/|$)/i.test(path)) {
      return true;
    }

    if (!video) return false;

    const hasMedia = (video.readyState >= 2) && (video.videoWidth > 0 && video.videoHeight > 0);
    if (!hasMedia) return false;

    // Known dedicated player containers (Shaka Player, Bitmovin, Netflix watch-video)
    const inDedicatedPlayer = Boolean(
      video.closest(
        ".shaka-video-container, .bitmovinplayer-container, .bmpui-ui-uicontainer, " +
        ".watch-video, [data-uia='player'], #video-container"
      )
    );
    if (inDedicatedPlayer && (!video.paused || video.currentTime > 0 || !video.muted)) {
      return true;
    }

    // Large non-muted video covering >= 60% of viewport (excluding Netflix /browse & /title previews)
    if (!catalogPreview) {
      const rect = video.getBoundingClientRect();
      const vpArea = Math.max(1, (window.innerWidth || 1) * (window.innerHeight || 1));
      const vidArea = Math.max(0, rect.width) * Math.max(0, rect.height);
      const coverage = vidArea / vpArea;
      if (coverage >= 0.60 && (!video.muted || video.controls)) {
        return true;
      }
    }

    return false;
  }

  function isNetflixHost() {
    return /(^|\.)netflix\.com$/i.test(location.hostname || "");
  }

  function isElementVisible(el) {
    if (!el || el.nodeType !== 1) return false;
    try {
      const style = window.getComputedStyle ? window.getComputedStyle(el) : null;
      if (style && (style.display === "none" || style.visibility === "hidden" || parseFloat(style.opacity || "1") <= 0.02)) {
        return false;
      }
      const rect = el.getBoundingClientRect();
      return rect.width > 4 && rect.height > 4;
    } catch (_) {
      return false;
    }
  }

  const OVERLAY_SELECTORS = [
    "[role='dialog']",
    "[role='alertdialog']",
    "[data-uia*='error']",
    "[data-uia='watch-video-error']",
    ".error-page",
    ".nf-modal-container",
    "[data-uia*='modal']",
    "[data-uia='selector-audio-subtitle']",
    "[data-uia='episodes-modal']",
    ".watch-video--selector-audio-subtitle"
  ].join(", ");

  function hasBlockingOverlay() {
    try {
      const nodes = document.querySelectorAll(OVERLAY_SELECTORS);
      for (let i = 0; i < nodes.length; i++) {
        if (isElementVisible(nodes[i])) {
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  function computePlayerIntercept(video = findPrimaryVideo(), active = computePlayerActive(video)) {
    if (!active) return false;
    if (!video) return false;
    if ((video.readyState || 0) < 1 || video.error != null) return false;
    const rect = video.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return false;
    if (hasBlockingOverlay()) return false;
    return true;
  }

  let lastPlayerActive = null;
  function reportPlayerActiveIfChanged(force, active = computePlayerActive()) {
    if (!IS_TOP_FRAME) return;
    if (force || active !== lastPlayerActive) {
      lastPlayerActive = active;
      emitUiState("PLAYER_ACTIVE=" + (active ? "true" : "false"));
    }
  }

  let lastPlayerIntercept = null;
  function reportPlayerInterceptIfChanged(force, intercept = computePlayerIntercept()) {
    if (!IS_TOP_FRAME) return;
    if (force || intercept !== lastPlayerIntercept) {
      lastPlayerIntercept = intercept;
      emitUiState("PLAYER_INTERCEPT=" + (intercept ? "true" : "false"));
    }
  }

  function extractTitle() {
    const ogTitle = document.querySelector('meta[property="og:title"]');
    if (ogTitle && ogTitle.content && ogTitle.content.trim().length > 0) {
      return ogTitle.content.trim();
    }
    const h1 = document.querySelector("h1");
    if (h1 && h1.textContent && h1.textContent.trim().length > 1 && h1.textContent.trim().length < 120) {
      return h1.textContent.trim();
    }
    return (document.title || "").replace(/\s*[-|•].*$/, "").trim();
  }

  // Only the contiguous range containing the playhead is playable without another fetch.
  function bufferedSeconds(video) {
    if (!video || !Number.isFinite(video.currentTime)) return -1;
    try {
      const ranges = video.buffered;
      const t = video.currentTime;
      for (let i = 0; i < ranges.length; ++i) {
        if (ranges.start(i) <= t && ranges.end(i) >= t)
          return Math.floor(ranges.end(i) - t);
      }
      return 0;
    } catch (_) { return -1; }
  }

  function collectStats(video = findPrimaryVideo(), active = computePlayerActive(video)) {
    const quality = video && typeof video.getVideoPlaybackQuality === "function"
      ? video.getVideoPlaybackQuality()
      : null;

    const cur = video && Number.isFinite(video.currentTime) ? Math.floor(video.currentTime) : 0;
    const dur = video && Number.isFinite(video.duration) && video.duration > 0 ? Math.floor(video.duration) : 0;

    return {
      channel: BRIDGE_CHANNEL,
      url: location.origin + location.pathname,
      isHome: location.pathname === "/" || /^\/(browse|home|en|th)\/?$/i.test(location.pathname),
      isPlayerActive: active,
      title: extractTitle(),
      videoWidth: video ? (video.videoWidth || 0) : 0,
      videoHeight: video ? (video.videoHeight || 0) : 0,
      bufferedSec: bufferedSeconds(video),
      readyState: video ? video.readyState : 0,
      currentTimeSec: cur,
      durationSec: dur,
      paused: video ? Boolean(video.paused) : true,
      droppedFrames: quality ? (quality.droppedVideoFrames || 0) : 0,
      totalFrames: quality ? (quality.totalVideoFrames || 0) : 0
    };
  }

  // ---------------------------------------------------------------------------
  // P1-4 PAGE_READY: tell the native splash when the page is actually rendered (document loaded
  // and no raw full-page loading spinner visible), with an 8 s fallback so the splash never sticks.
  // Read-only DOM checks; never touches <video>, MSE, currentTime, play() or pause().
  // ---------------------------------------------------------------------------
  const PAGE_READY_FALLBACK_MS = 8000;
  const PAGE_READY_POLL_MS = 250;
  const SPINNER_SELECTORS = [
    ".nf-loading-spinner",
    ".loading-spinner",
    "[data-uia='loading-spinner']",
    "[data-uia*='loading-indicator']",
    ".nfLoader",
    "[class*='LoadingSpinner']",
    "[aria-busy='true'][role='progressbar']"
  ].join(", ");
  let pageReadySent = false;
  const pageReadyStartMs = Date.now();

  function hasVisibleSpinner() {
    try {
      const nodes = document.querySelectorAll(SPINNER_SELECTORS);
      for (let i = 0; i < nodes.length; i++) {
        if (isElementVisible(nodes[i])) return true;
      }
    } catch (_) {}
    return false;
  }

  function hasRenderedContent() {
    const body = document.body;
    if (!body) return false;
    try {
      // Something real on screen: an image / poster / video / form, or a few lines of text.
      if (body.querySelector("img, picture, video, input, button, [style*='background-image']")) return true;
      return (body.innerText || "").trim().length > 40;
    } catch (_) {
      return true;
    }
  }

  function sendPageReady(reason) {
    if (pageReadySent || !IS_TOP_FRAME) return;
    pageReadySent = true;
    emitUiState("PAGE_READY reason=" + reason + " t=" + (Date.now() - pageReadyStartMs) + "ms");
  }

  function pollPageReady() {
    if (pageReadySent) return;
    if (Date.now() - pageReadyStartMs >= PAGE_READY_FALLBACK_MS) {
      sendPageReady("timeout");
      return;
    }
    if (document.readyState === "complete" && hasRenderedContent() && !hasVisibleSpinner()) {
      sendPageReady("rendered");
      return;
    }
    setTimeout(pollPageReady, PAGE_READY_POLL_MS);
  }

  function seekBy(deltaSeconds) {
    if (isNetflixHost()) return false;
    const video = findPrimaryVideo();
    if (!video || !Number.isFinite(video.duration)) return false;
    const next = Math.max(0, Math.min(video.duration, video.currentTime + deltaSeconds));
    video.currentTime = next;
    return true;
  }

  function setPlayState(shouldPlay) {
    if (isNetflixHost()) return false;
    const video = findPrimaryVideo();
    if (!video) return false;
    if (shouldPlay) {
      video.play().catch(function () {});
    } else {
      video.pause();
    }
    return true;
  }

  // Auto-IME focus/blur/re-tap detection for editable fields (search bars, forms)
  const NON_TEXT_TYPES = {
    button: true, submit: true, reset: true, checkbox: true,
    radio: true, range: true, color: true, file: true, image: true, hidden: true
  };

  function resolveEditable(node) {
    let el = node;
    while (el && el.nodeType === 1) {
      const tag = (el.tagName || "").toUpperCase();
      if (tag === "TEXTAREA") {
        return (!el.disabled && !el.readOnly) ? "text" : null;
      }
      if (tag === "INPUT") {
        const t = String(el.type || "text").toLowerCase();
        return (!NON_TEXT_TYPES[t] && !el.disabled && !el.readOnly) ? t : null;
      }
      if (el.isContentEditable || el.getAttribute("contenteditable") === "true") {
        return "text";
      }
      el = el.parentElement;
    }
    return null;
  }

  let imeBlurTimer = null;
  let lastImeShown = false;

  function sendIme(visible, inputType, force) {
    const next = Boolean(visible);
    if (!force && next === lastImeShown) return;
    lastImeShown = next;
    if (next) {
      emitUiState("IME_SHOW type=" + (inputType || "text"));
    } else {
      emitUiState("IME_HIDE");
    }
  }

  document.addEventListener("focusin", function (e) {
    const kind = resolveEditable(e.target);
    if (kind) {
      if (imeBlurTimer) { clearTimeout(imeBlurTimer); imeBlurTimer = null; }
      sendIme(true, kind, true);
    }
  }, true);

  document.addEventListener("focusout", function () {
    if (imeBlurTimer) clearTimeout(imeBlurTimer);
    imeBlurTimer = setTimeout(function () {
      const activeKind = resolveEditable(document.activeElement);
      if (!activeKind) {
        sendIme(false, "text", false);
      }
    }, 180);
  }, true);

  function handleEditableTap(e) {
    const kind = resolveEditable(e.target);
    if (kind) {
      if (imeBlurTimer) { clearTimeout(imeBlurTimer); imeBlurTimer = null; }
      // Always re-emit IME_SHOW when tapping an already-focused input
      sendIme(true, kind, true);
    }
  }

  document.addEventListener("click", handleEditableTap, true);
  document.addEventListener("pointerup", handleEditableTap, true);

  // Video & navigation events for instant PLAYER_ACTIVE / PLAYER_INTERCEPT updates
  // Capture transitions at event time, independently of the periodic stats sampler.
  if (IS_TOP_FRAME && /(^|\.)netflix\.com$/i.test(location.hostname)) {
    const events = ["resize","waiting","stalled","seeking","seeked","emptied","playing","pause","ended","error"];
    events.forEach(type => document.addEventListener(type, e => {
      const v = e.target;
      if (!v || v.tagName !== "VIDEO" || v !== findPrimaryVideo()) return;
      const q = typeof v.getVideoPlaybackQuality === "function" ? v.getVideoPlaybackQuality() : null;
      emitUiState("MEDIA_EVENT=" + [type, Math.floor(performance.now()),
        Math.round(v.currentTime * 1000), v.videoWidth, v.videoHeight, bufferedSeconds(v),
        v.readyState, v.networkState, +v.seeking, +v.paused, q ? q.droppedVideoFrames : 0,
        q ? q.totalVideoFrames : 0].join(","));
    }, true));
  }

  if (IS_TOP_FRAME) {
    ["fullscreenchange", "webkitfullscreenchange", "popstate", "hashchange"].forEach(function (ev) {
      window.addEventListener(ev, function () {
        reportPlayerActiveIfChanged(false);
        reportPlayerInterceptIfChanged(false);
      }, true);
    });
    ["play", "playing", "pause", "loadedmetadata", "emptied", "ended", "error"].forEach(function (ev) {
      document.addEventListener(ev, function (e) {
        if (e.target && e.target.tagName === "VIDEO") {
          reportPlayerActiveIfChanged(false);
          reportPlayerInterceptIfChanged(false);
          refreshMobileClasses();
          if (ev === "play" || ev === "pause") {
            // Instant pause-state sync for the native center Play/Pause button
            emitUiState("TELEMETRY=" + JSON.stringify(collectStats()));
          }
        }
      }, true);
    });
    if (typeof MutationObserver !== "undefined") {
      let overlayCheckTimer = null;
      const obs = new MutationObserver(function () {
        if (overlayCheckTimer || !lastPlayerActive || document.hidden) return;
        overlayCheckTimer = setTimeout(function () {
          overlayCheckTimer = null;
          reportPlayerInterceptIfChanged(false);
        }, isCatalogPreviewPage() ? 120 : 300);
      });
      obs.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ["class", "style", "aria-hidden", "hidden"] });
    }
  }

  // ---------------------------------------------------------------------------
  // Responsive Mobile-Touch UI (Desktop Linux UA is untouched; CSS only)
  // Toggle: Ctrl+Alt+M (sent by X11Bridge `mobile_ui`), default from config.json via storage.local
  // ---------------------------------------------------------------------------
  const MOBILE_STYLE_ID = "neostream-mobile-css";
  let mobileUiOn = true;

  const MOBILE_CSS = [
    "/* === Common (portrait + landscape catalog): kill desktop hover-expand cards, bigger touch targets === */",
    "html.ns-mobile .mini-modal, html.ns-mobile .previewModal--mini-modal, html.ns-mobile .previewModal--wrapper.mini-modal,",
    "html.ns-mobile .previewModal--container.mini-modal, html.ns-mobile [data-uia='mini-modal'], html.ns-mobile .bob-container,",
    "html.ns-mobile .bob-card { display: none !important; visibility: hidden !important; pointer-events: none !important; }",
    "html.ns-mobile:not(.ns-player) input[type='search'], html.ns-mobile:not(.ns-player) .searchInput input,",
    "html.ns-mobile:not(.ns-player) input[data-uia='search-box-input'], html.ns-mobile:not(.ns-player) .search-input input",
    "{ min-height: 52px !important; font-size: 20px !important; }",
    "html.ns-mobile:not(.ns-player) .searchTab, html.ns-mobile:not(.ns-player) .search-tab, html.ns-mobile:not(.ns-player) .icon-search",
    "{ min-width: 48px !important; min-height: 48px !important; }",
    "html.ns-mobile:not(.ns-player) .pinning-header-container a, html.ns-mobile:not(.ns-player) .navigation-tab,",
    "html.ns-mobile:not(.ns-player) .secondary-navigation a, html.ns-mobile:not(.ns-player) [data-uia^='nav-'] a",
    "{ min-height: 48px !important; padding-top: 10px !important; padding-bottom: 10px !important; display: inline-flex; align-items: center; }",
    "html.ns-mobile:not(.ns-player) a[data-uia='play-button'], html.ns-mobile:not(.ns-player) button[data-uia='play-button'],",
    "html.ns-mobile:not(.ns-player) .playLink, html.ns-mobile:not(.ns-player) a.playLink, html.ns-mobile:not(.ns-player) button[data-uia^='play']",
    "{ min-height: 56px !important; min-width: 132px !important; font-size: 18px !important; }",
    "html.ns-mobile:not(.ns-player) .back-button, html.ns-mobile:not(.ns-player) button[aria-label*='ack'], html.ns-mobile:not(.ns-player) [data-uia='back-button']",
    "{ min-width: 52px !important; min-height: 52px !important; }",
    "html.ns-mobile:not(.ns-player) .episodeWrapper, html.ns-mobile:not(.ns-player) .episode-item, html.ns-mobile:not(.ns-player) [data-uia^='episode']",
    "{ min-height: 76px !important; padding-top: 8px !important; padding-bottom: 8px !important; }",
    "html.ns-mobile:not(.ns-player) { -webkit-tap-highlight-color: transparent; }",

    "/* === Portrait catalog: ~2-3 big posters per row, hide long desktop footer === */",
    "html.ns-mobile.ns-portrait:not(.ns-player) .lolomoRow .slider-item, html.ns-mobile.ns-portrait:not(.ns-player) .rowContainer .slider-item,",
    "html.ns-mobile.ns-portrait:not(.ns-player) .sliderContent .slider-item",
    "{ width: 40% !important; flex: 0 0 40% !important; min-width: 40% !important; }",
    "html.ns-mobile.ns-portrait:not(.ns-player) .title-card-container, html.ns-mobile.ns-portrait:not(.ns-player) .title-card",
    "{ padding-left: 5px !important; padding-right: 5px !important; }",
    "html.ns-mobile.ns-portrait:not(.ns-player) .rowTitle, html.ns-mobile.ns-portrait:not(.ns-player) .row-header-title",
    "{ font-size: 20px !important; }",
    "html.ns-mobile.ns-portrait:not(.ns-player) footer, html.ns-mobile.ns-portrait:not(.ns-player) .site-footer-wrapper,",
    "html.ns-mobile.ns-portrait:not(.ns-player) .member-footer, html.ns-mobile.ns-portrait:not(.ns-player) .lolomo-footer,",
    "html.ns-mobile.ns-portrait:not(.ns-player) [data-uia='footer'] { display: none !important; }",

    "/* === Player (landscape): thicker timeline + bigger hit area; hide desktop fullscreen/volume === */",
    "html.ns-mobile.ns-player [data-uia='control-fullscreen-enter'], html.ns-mobile.ns-player [data-uia='control-fullscreen-exit'],",
    "html.ns-mobile.ns-player .shaka-fullscreen-button, html.ns-mobile.ns-player .bmpui-ui-fullscreentogglebutton,",
    "html.ns-mobile.ns-player button[aria-label*='ullscreen'], html.ns-mobile.ns-player button[title*='ullscreen'],",
    "html.ns-mobile.ns-player [data-testid*='fullscreen'], html.ns-mobile.ns-player .fullscreen-button,",
    "html.ns-mobile.ns-player [data-uia^='control-volume'], html.ns-mobile.ns-player [data-uia='volume-slider'],",
    "html.ns-mobile.ns-player .volume-controls, html.ns-mobile.ns-player .shaka-volume-bar-container,",
    "html.ns-mobile.ns-player .shaka-mute-button, html.ns-mobile.ns-player .shaka-volume-bar,",
    "html.ns-mobile.ns-player .bmpui-ui-volumeslider, html.ns-mobile.ns-player .bmpui-ui-volumetogglebutton,",
    "html.ns-mobile.ns-player button[aria-label*='olume']",
    "{ display: none !important; }",
    "html.ns-mobile.ns-player .shaka-seek-bar-container, html.ns-mobile.ns-player .shaka-range-container,",
    "html.ns-mobile.ns-player .bmpui-ui-seekbar, html.ns-mobile.ns-player [data-uia='timeline'],",
    "html.ns-mobile.ns-player [data-uia='timeline-bar'], html.ns-mobile.ns-player .scrubber-bar",
    "{ min-height: 14px !important; touch-action: pan-x !important; pointer-events: auto !important; }",
    "html.ns-mobile.ns-player .shaka-seek-bar-container, html.ns-mobile.ns-player .shaka-range-container,",
    "html.ns-mobile.ns-player .bmpui-ui-seekbar { position: relative; }",
    "html.ns-mobile.ns-player .shaka-seek-bar-container::before, html.ns-mobile.ns-player .shaka-range-container::before,",
    "html.ns-mobile.ns-player .bmpui-ui-seekbar::before",
    "{ content: ''; position: absolute; left: 0; right: 0; top: -20px; bottom: -20px; }",
    "html.ns-mobile.ns-player .shaka-controls-container button, html.ns-mobile.ns-player [data-uia^='control-'] button",
    "{ min-width: 48px; min-height: 48px; }"
  ].join("\n");

  function ensureMobileStyle() {
    if (document.getElementById(MOBILE_STYLE_ID)) return;
    const host = document.head || document.documentElement;
    if (!host) return;
    const style = document.createElement("style");
    style.id = MOBILE_STYLE_ID;
    style.textContent = MOBILE_CSS;
    host.appendChild(style);
  }

  function refreshMobileClasses(knownActive) {
    const root = document.documentElement;
    if (!root) return;
    ensureMobileStyle();
    const portrait = (window.innerHeight || 0) > (window.innerWidth || 0);
    root.classList.toggle("ns-mobile", mobileUiOn);
    root.classList.toggle("ns-portrait", portrait);
    root.classList.toggle("ns-landscape", !portrait);
    let playing = false;
    try { playing = typeof knownActive === "boolean" ? knownActive : computePlayerActive(); } catch (_) {}
    root.classList.toggle("ns-player", playing);
  }

  function setMobileUi(on, report) {
    mobileUiOn = Boolean(on);
    refreshMobileClasses();
    if (report && IS_TOP_FRAME) emitUiState("MOBILE_UI=" + (mobileUiOn ? "on" : "off"));
  }

  function initMobileUi() {
    setMobileUi(true, false);
    try {
      if (typeof browser !== "undefined" && browser.storage && browser.storage.local) {
        browser.storage.local.get("mobileUi").then(function (r) {
          setMobileUi(r && typeof r.mobileUi === "boolean" ? r.mobileUi : true, true);
        }).catch(function () {});
        browser.storage.onChanged.addListener(function (changes, area) {
          if (area === "local" && changes.mobileUi) {
            setMobileUi(Boolean(changes.mobileUi.newValue), true);
          }
        });
      }
    } catch (_) {}

    let swallowArrowLeftUntil = 0;

    function handleNavBackShortcut() {
      const path = (location.pathname || "").toLowerCase();
      const onPlayerPage = computePlayerActive() || /(^|\/)(watch|playback|play)(\/|$)/i.test(path);
      if (onPlayerPage) {
        const backSelectors = [
          "[data-uia='control-nav-back']",
          ".button-nfplayerBack",
          "button[aria-label*='Back']",
          "button[aria-label*='back']",
          "button[aria-label*='ย้อนกลับ']"
        ];
        for (let i = 0; i < backSelectors.length; i++) {
          const btn = document.querySelector(backSelectors[i]);
          if (btn && typeof btn.click === "function") {
            btn.click();
            return;
          }
        }
      }
      window.history.back();
    }

    function isArrowLeftKey(e) {
      return e.code === "ArrowLeft" || e.key === "ArrowLeft";
    }

    window.addEventListener("keyup", function (e) {
      if (isArrowLeftKey(e) && Date.now() < swallowArrowLeftUntil) {
        e.preventDefault();
        e.stopImmediatePropagation();
      }
    }, true);

    window.addEventListener("keydown", function (e) {
      const isCtrlAltB = e.ctrlKey && e.altKey && !e.shiftKey && !e.metaKey &&
        (e.code === "KeyB" || String(e.key).toLowerCase() === "b");
      const isAltLeft = e.altKey && !e.ctrlKey && !e.shiftKey && !e.metaKey && isArrowLeftKey(e);
      if (isCtrlAltB || isAltLeft) {
        e.preventDefault();
        e.stopImmediatePropagation();
        if (isAltLeft) {
          swallowArrowLeftUntil = Date.now() + 500;
        }
        if (IS_TOP_FRAME) {
          handleNavBackShortcut();
        }
        return;
      }

      if (e.ctrlKey && e.altKey && !e.shiftKey && (e.code === "KeyM" || String(e.key).toLowerCase() === "m")) {
        e.preventDefault();
        e.stopPropagation();
        const next = !mobileUiOn;
        try {
          browser.storage.local.set({ mobileUi: next });
        } catch (_) {
          setMobileUi(next, true);
        }
        return;
      }

      // Fallback for Space (play/pause) and ArrowLeft/Right (-10s/+10s) when player is active
      // and the site's player doesn't handle unfocused keys (e.g. Shaka demo). Never double-toggles
      // or mutates video.currentTime/play/pause on Netflix (prevents F7375).
      if (!isNetflixHost() && !e.ctrlKey && !e.altKey && !e.metaKey && !resolveEditable(e.target) && computePlayerActive()) {
        const video = findPrimaryVideo();
        if (!video) return;
        if (e.code === "Space" || e.key === " ") {
          // Prevent Space from scrolling the page when body has focus
          if (e.target === document.body || e.target === document.documentElement) {
            e.preventDefault();
          }
          const wasPaused = Boolean(video.paused);
          setTimeout(function () {
            if (Boolean(video.paused) === wasPaused) {
              setPlayState(wasPaused);
            }
          }, 70);
        } else if (e.code === "ArrowLeft" || e.code === "ArrowRight") {
          const delta = e.code === "ArrowLeft" ? -10 : 10;
          const before = Number(video.currentTime) || 0;
          setTimeout(function () {
            const after = Number(video.currentTime) || 0;
            if (Math.abs(after - before) < 1.5) {
              seekBy(delta);
            }
          }, 70);
        }
      }
    }, true);
    window.addEventListener("resize", refreshMobileClasses, true);
  }
  initMobileUi();

  // Receive live commands from background.js if any
  try {
    if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
      browser.runtime.onMessage.addListener(function (msg) {
        if (!msg || typeof msg !== "object") return;
        if (msg.cmd === "seek_by") {
          seekBy(Number(msg.delta) || 0);
        } else if (msg.cmd === "set_paused") {
          setPlayState(!Boolean(msg.paused));
        } else if (msg.cmd === "history_back") {
          history.back();
        } else if (msg.cmd === "reload") {
          location.reload();
        }
      });
    }
  } catch (_) {}

  window.__neostreamEnhancer = {
    collectStats: collectStats,
    computePlayerActive: computePlayerActive,
    seekBy: seekBy,
    setPlayState: setPlayState
  };

  if (IS_TOP_FRAME) {
    browser.runtime.sendMessage({kind:"subtitle"}).then(cfg => {
      const size = ["","100%","130%","160%"][cfg.size];
      const color = ["","white","#ffe458","#8df7ff"][cfg.color];
      const bg = ["","transparent","rgba(0,0,0,.75)","black"][cfg.background];
      const offset = ["","-4vh","-8vh"][cfg.offset];
      const css = (size ? "font-size:"+size+" !important;" : "") +
        (color ? "color:"+color+" !important;" : "") +
        (bg ? "background-color:"+bg+" !important;" : "");
      const style = document.createElement("style");
      style.textContent = "video::cue{" + css + "}" +
        ".player-timedtext-text-container span,.atvwebplayersdk-captions-text,.shaka-text-container span,.vjs-text-track-cue div{" + css + "}" +
        (offset ? ".player-timedtext,.atvwebplayersdk-captions-overlay,.shaka-text-container,.vjs-text-track-display{translate:0 "+offset+" !important}" : "");
      document.documentElement.appendChild(style);
    }).catch(() => {});
    const tried = new Set();
    function restore(t, v = findPrimaryVideo()) {
      if (!t.isPlayerActive || !v || v.seeking || v.readyState < 2 || !v.seekable.length ||
          t.durationSec < 60 || t.currentTimeSec > 12) return;
      const key = t.url + "|" + t.durationSec;
      if (tried.has(key)) return;
      tried.add(key);
      browser.runtime.sendMessage({kind:"resume",url:t.url,duration:t.durationSec}).then(pos => {
        if (pos >= 15 && pos < v.duration * .9 && v.currentTime <= 12 &&
            location.origin + location.pathname === t.url && v === findPrimaryVideo() &&
            Math.abs(t.durationSec - v.duration) < 3) v.currentTime = pos;
      }).catch(() => tried.delete(key));
    }
    pollPageReady();
    reportPlayerActiveIfChanged(true);
    reportPlayerInterceptIfChanged(true);
    // Share one DOM snapshot across state, overlay and telemetry checks.
    let sendStats = false;
    setInterval(function () {
      if (document.hidden) return;
      const video = findPrimaryVideo();
      const active = computePlayerActive(video);
      reportPlayerActiveIfChanged(false, active);
      reportPlayerInterceptIfChanged(false, computePlayerIntercept(video, active));
      document.documentElement.classList.toggle("ns-browse-lite", !active);
      refreshMobileClasses(active);
      sendStats = !sendStats;
      if (!sendStats) return;
      const payload = collectStats(video, active);
      restore(payload, video);
      emitUiState("TELEMETRY=" + JSON.stringify(payload));
    }, 750);
  }
})();
