/* Shared NumberFlow helper v4.0 — lightweight pop transition for live counters */
(function () {
  "use strict";
  const TSUI = (window.TSUI = window.TSUI || {});

  TSUI.setCounter = function (el, nextText) {
    if (!el) return;
    const str = String(nextText);
    if (el.textContent === str) return;
    el.textContent = str;
    el.classList.remove("ts-num-pop");
    void el.offsetWidth; // trigger reflow to restart animation
    el.classList.add("ts-num-pop");
  };
})();
