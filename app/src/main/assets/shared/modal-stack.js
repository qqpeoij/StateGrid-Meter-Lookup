/* Shared ModalStack v4.0 — unified back-button / Escape stack for overlays & bottom sheets */
(function () {
  "use strict";
  const TSUI = (window.TSUI = window.TSUI || {});
  const stack = [];

  TSUI.modal = {
    push(id, onClose) {
      const idx = stack.findIndex((x) => x.id === id);
      if (idx >= 0) stack.splice(idx, 1);
      stack.push({ id, onClose });
    },
    remove(id) {
      const idx = stack.findIndex((x) => x.id === id);
      if (idx >= 0) stack.splice(idx, 1);
    },
    pop() {
      while (stack.length > 0) {
        const top = stack.pop();
        try {
          if (typeof top.onClose === "function") {
            top.onClose();
            return true;
          }
        } catch (ignored) {}
      }
      return false;
    },
    hasOpen() {
      return stack.length > 0;
    },
    depth() {
      return stack.length;
    }
  };
})();
