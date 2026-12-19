/*
 * NeoStream Fullscreen Guard (document_start, all frames)
 * Layer 2 of the "half-screen after double-tap" fix: web pages must never be able to put the
 * Firefox top-level window into HTML5 Fullscreen (which resizes it to the whole Xvfb canvas,
 * e.g. 1200x1200, instead of the Android viewport vp_w x vp_h).
 * The Desktop Linux User-Agent / headers are untouched (see background.js).
 */
(function () {
  "use strict";

  function emit(tag) {
    try { console.log("[NS_UI_STATE] " + tag); } catch (_) {}
  }

  const names = ["requestFullscreen", "mozRequestFullScreen", "mozRequestFullscreen", "webkitRequestFullscreen", "webkitRequestFullScreen"];
  const exitNames = ["exitFullscreen", "mozCancelFullScreen", "webkitExitFullscreen"];

  function blockedRequest() {
    emit("FS_GUARD blocked requestFullscreen");
    // Resolve (instead of rejecting) so Netflix/Shaka UI code never throws or retries in a loop.
    return Promise.resolve();
  }

  function patchProto(proto, exportFn) {
    if (!proto) return;
    names.forEach(function (n) {
      try {
        if (n in proto) {
          Object.defineProperty(proto, n, {
            value: exportFn(blockedRequest),
            writable: true,
            configurable: true
          });
        }
      } catch (_) {}
    });
  }

  // 1) Page world (Xray wrappers): export functions into the page's Element.prototype
  try {
    const pageWin = window.wrappedJSObject;
    if (pageWin && pageWin.Element && typeof exportFunction === "function") {
      patchProto(pageWin.Element.prototype, function (fn) {
        return exportFunction(fn, pageWin);
      });
    }
  } catch (_) {}

  // 2) Content-script world as a second line of defence
  patchProto(window.Element && window.Element.prototype, function (fn) { return fn; });

  // 3) Fullscreen element is never reported, so player-state heuristics stay stable
  try {
    const pageDoc = window.wrappedJSObject && window.wrappedJSObject.document;
    if (pageDoc && typeof exportFunction === "function") {
      ["fullscreenEnabled", "mozFullScreenEnabled", "webkitFullscreenEnabled"].forEach(function (p) {
        try {
          Object.defineProperty(pageDoc, p, { get: exportFunction(function () { return false; }, window.wrappedJSObject), configurable: true });
        } catch (_) {}
      });
    }
  } catch (_) {}

  void exitNames;
})();
