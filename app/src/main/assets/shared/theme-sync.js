/* Shared Theme Sync v4.0 — propagates dark mode, high contrast, and 5-level font scale across shells */
(function () {
  "use strict";
  const TSUI = (window.TSUI = window.TSUI || {});

  TSUI.applyTheme = function (opts) {
    const o = opts || {};
    const theme = o.theme === "dark" ? "dark" : "light";
    const contrast = o.highContrast ? "high" : "normal";
    const font = ["compact", "normal", "medium", "large", "xlarge"].includes(o.fontScale)
      ? o.fontScale
      : "normal";
    const root = document.documentElement;
    root.setAttribute("data-theme", theme);
    root.setAttribute("data-contrast", contrast);
    root.setAttribute("data-font", font);
    document.body.setAttribute("data-theme", theme);
    document.body.setAttribute("data-contrast", contrast);
    document.body.setAttribute("data-font", font);
    const app = document.getElementById("app");
    if (app) {
      app.setAttribute("data-theme", theme);
      app.setAttribute("data-contrast", contrast);
      app.setAttribute("data-font", font);
    }
  };

  // Auto-apply query params if passed by native host (e.g. MeterCheckActivity)
  try {
    const sp = new URLSearchParams(window.location.search || "");
    if (sp.has("theme") || sp.has("font") || sp.has("contrast")) {
      TSUI.applyTheme({
        theme: sp.get("theme") || "light",
        highContrast: sp.get("contrast") === "high",
        fontScale: sp.get("font") || "normal"
      });
    }
  } catch (ignored) {}
})();
