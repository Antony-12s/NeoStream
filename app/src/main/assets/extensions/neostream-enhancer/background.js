/*
 * NeoStream Enhancer Background Script v2.1.0 (100% Zero-TCP)
 * - Enforces clean Desktop Linux Firefox headers matching native linux_arm64 Widevine CDM
 * - Applies initial UI Scale via browser.tabs.setZoom from bundled config.json and keeps the
 *   level chosen with the Quick Settings Scale buttons (tabs.onZoomChange) across page loads
 * - Blocks deep-link redirects to Android Play Store / intent:// URLs
 * - Strictly Zero TCP connections (all UI state flows via stdout [NS_UI_STATE]).
 */
(function () {
  "use strict";

  const DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0";
  let targetZoom = 1.0;

  function clampZoom(scalePercent) {
    const z = Number(scalePercent) / 100.0;
    if (!Number.isFinite(z)) return 1.0;
    return Math.max(0.75, Math.min(2.0, Math.round(z * 100) / 100));
  }

  async function applyZoomToAllTabs(scalePercent) {
    targetZoom = clampZoom(scalePercent);
    try {
      if (!browser.tabs || typeof browser.tabs.query !== "function") return;
      const tabs = await browser.tabs.query({});
      for (const tab of tabs) {
        if (tab && typeof tab.id === "number") {
          await browser.tabs.setZoomSettings(tab.id, { mode: "automatic", scope: "per-tab" }).catch(function () {});
          await browser.tabs.setZoom(tab.id, targetZoom).catch(function () {});
        }
      }
    } catch (_) {}
  }

  async function loadConfigAndStart() {
    try {
      const resp = await fetch(browser.runtime.getURL("config.json"));
      if (resp && resp.ok) {
        const cfg = await resp.json();
        if (cfg && Number.isFinite(Number(cfg.initialUiScalePercent))) {
          targetZoom = clampZoom(cfg.initialUiScalePercent);
        }
        // Mobile UI default from NeoStreamSettingsStore (re-synced on every launch)
        if (cfg && typeof cfg.mobileUiEnabled === "boolean" && browser.storage && browser.storage.local) {
          await browser.storage.local.set({ mobileUi: cfg.mobileUiEnabled }).catch(function () {});
        }
      }
    } catch (_) {}

    await applyZoomToAllTabs(Math.round(targetZoom * 100));
  }

  if (browser.tabs) {
    const reapply = function (tabId) {
      if (typeof tabId === "number" && tabId >= 0) {
        browser.tabs.setZoom(tabId, targetZoom).catch(function () {});
      }
    };
    if (browser.tabs.onCreated) {
      browser.tabs.onCreated.addListener(function (tab) { if (tab) reapply(tab.id); });
    }
    if (browser.tabs.onUpdated) {
      browser.tabs.onUpdated.addListener(function (tabId, changeInfo) {
        if (changeInfo && (changeInfo.status === "loading" || changeInfo.status === "complete")) {
          reapply(tabId);
        }
      });
    }
    // P1-9: the Quick Settings Scale buttons zoom with Ctrl+0 / Ctrl+= (x11bridge `ui_scale`).
    // Adopt that level as the new target so the next page load keeps 125% / 150% instead of
    // snapping back to the launch value.
    if (browser.tabs.onZoomChange) {
      browser.tabs.onZoomChange.addListener(function (info) {
        if (info && Number.isFinite(info.newZoomFactor)) {
          targetZoom = clampZoom(Math.round(info.newZoomFactor * 100));
        }
      });
    }
  }

  // Enforce clean Desktop Linux HTTP headers (strip Android/Mobile hints)
  browser.webRequest.onBeforeSendHeaders.addListener(
    function (details) {
      const headers = [];
      for (const h of details.requestHeaders || []) {
        const lower = h.name.toLowerCase();
        if (lower === "user-agent") {
          headers.push({ name: h.name, value: DESKTOP_UA });
        } else if (lower === "sec-ch-ua-mobile") {
          headers.push({ name: h.name, value: "?0" });
        } else if (lower === "sec-ch-ua-platform") {
          headers.push({ name: h.name, value: "\"Linux\"" });
        } else if (lower === "x-requested-with") {
          continue;
        } else {
          headers.push(h);
        }
      }
      return { requestHeaders: headers };
    },
    { urls: ["<all_urls>"] },
    ["blocking", "requestHeaders"]
  );

  // Block redirects to Android app store / deep links
  browser.webRequest.onBeforeRequest.addListener(
    function (details) {
      const u = (details.url || "").toLowerCase();
      if (u.startsWith("intent:") || u.startsWith("market:") || u.includes("play.google.com/store/apps")) {
        return { cancel: true };
      }
      return {};
    },
    { urls: ["<all_urls>"] },
    ["blocking"]
  );

  const settings = fetch(browser.runtime.getURL("config.json")).then(r => r.json());
  let consumed = false;
  browser.runtime.onMessage.addListener((m, sender) => {
    if (!sender.tab || sender.frameId !== 0) return;
    if (m.kind === "subtitle") return settings.then(({size,color,background,offset}) =>
      ({size,color,background,offset}));
    if (m.kind === "resume") return settings.then(({resume}) => {
      if (consumed || !resume || m.url !== resume.url ||
          Math.abs(m.duration - resume.duration) > 3) return null;
      consumed = true;
      return resume.position;
    });
  });
  loadConfigAndStart();
})();
