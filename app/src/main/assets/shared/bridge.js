/* Shared Promise RPC Client v4.0 wrapping native BridgeRouter (`window.TSCoreBridge`) */
(function () {
  "use strict";
  let seq = 1;
  const pending = new Map();

  window.TSBridgeResolve = function (env) {
    if (!env || !env.id) return;
    const entry = pending.get(String(env.id));
    if (!entry) return;
    pending.delete(String(env.id));
    if (env.ok) entry.resolve(env.data);
    else entry.reject(new Error(env.error || "Bridge call failed"));
  };

  window.TSBridge = {
    available() {
      return typeof window.TSCoreBridge !== "undefined" && typeof window.TSCoreBridge.call === "function";
    },
    call(route, params) {
      if (!this.available()) {
        return Promise.reject(new Error("TSCoreBridge unavailable"));
      }
      const id = "tsr_" + (seq++);
      return new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject });
        try {
          window.TSCoreBridge.call(id, String(route), JSON.stringify(params || {}));
        } catch (err) {
          pending.delete(id);
          reject(err);
        }
      });
    }
  };
})();
