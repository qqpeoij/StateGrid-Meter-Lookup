/* Shared Theme Sync v5.1 — propagates skin, dark mode, high contrast, and 5-level font scale across shells */
(function () {
  "use strict";
  const TSUI = (window.TSUI = window.TSUI || {});
  const VALID_SKINS = ["cobalt", "green", "iron"];

  TSUI.applyTheme = function (opts) {
    const o = opts || {};
    const theme = o.theme === "dark" ? "dark" : "light";
    const contrast = o.highContrast ? "high" : "normal";
    const font = ["compact", "normal", "medium", "large", "xlarge"].includes(o.fontScale)
      ? o.fontScale
      : "normal";
    const skin = VALID_SKINS.includes(o.skin) ? o.skin : "cobalt";
    const targets = [document.documentElement, document.body, document.getElementById("app")];
    targets.forEach((el) => {
      if (!el) return;
      el.setAttribute("data-theme", theme);
      el.setAttribute("data-contrast", contrast);
      el.setAttribute("data-font", font);
      el.setAttribute("data-skin", skin);
    });
  };

  // Auto-apply query params if passed by native host (e.g. MeterCheckActivity)
  try {
    const sp = new URLSearchParams(window.location.search || "");
    if (sp.has("theme") || sp.has("font") || sp.has("contrast") || sp.has("skin")) {
      TSUI.applyTheme({
        theme: sp.get("theme") || "light",
        highContrast: sp.get("contrast") === "high",
        fontScale: sp.get("font") || "normal",
        skin: sp.get("skin") || "cobalt"
      });
    }
  } catch (ignored) {}
})();
