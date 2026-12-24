/* Shared Sonner-style stacked toast manager (v4.0) with optional undo action button */
(function () {
  "use strict";
  const TSUI = (window.TSUI = window.TSUI || {});
  let stackEl = null;

  function ensureStack() {
    if (stackEl && document.body.contains(stackEl)) return stackEl;
    stackEl = document.createElement("div");
    stackEl.className = "ts-toast-stack";
    stackEl.setAttribute("aria-live", "polite");
    document.body.appendChild(stackEl);
    return stackEl;
  }

  TSUI.toast = function (message, opts) {
    if (!message) return null;
    const o = typeof opts === "object" && opts ? opts : {};
    const duration = Number.isFinite(o.duration) ? o.duration : (o.action ? 4200 : 2500);
    const stack = ensureStack();

    // Keep max 3 stacked toasts so screen never clutters
    while (stack.children.length >= 3) {
      stack.firstElementChild.remove();
    }

    const item = document.createElement("div");
    item.className = "ts-toast-item" + (o.type === "error" ? " is-error" : o.type === "success" ? " is-success" : "");

    const msgSpan = document.createElement("span");
    msgSpan.className = "ts-toast-msg";
    msgSpan.textContent = String(message);
    item.appendChild(msgSpan);

    let timer = null;
    function dismiss() {
      clearTimeout(timer);
      if (!item.parentNode) return;
      item.classList.add("is-leaving");
      setTimeout(() => { if (item.parentNode) item.remove(); }, 180);
    }

    if (o.action && o.action.label && typeof o.action.onClick === "function") {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "ts-toast-action";
      btn.textContent = String(o.action.label);
      btn.onclick = (e) => {
        e.stopPropagation();
        try { o.action.onClick(); } finally { dismiss(); }
      };
      item.appendChild(btn);
    }

    item.onclick = dismiss;
    stack.appendChild(item);
    timer = setTimeout(dismiss, duration);
    return { dismiss };
  };
})();
