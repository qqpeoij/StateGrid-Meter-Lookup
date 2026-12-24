package cn.tongshi.lookup.core.bridge;

import android.app.Activity;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Typed Promise-based RPC router introduced in v4.0.0 (`window.TSCoreBridge`).
 * Routes `namespace.action` calls to registered domain handlers on an isolated background
 * executor and returns structured `{ id, ok, data, error }` envelopes to `window.TSBridgeResolve`.
 * Designed to progressively replace monolithic `@JavascriptInterface` sprawl.
 */
public final class BridgeRouter {
    public interface Handler {
        Object handle(JSONObject params) throws Exception;
    }

    private final Activity activity;
    private final WebView webView;
    private final Map<String, Handler> routes = new ConcurrentHashMap<>();
    private final ExecutorService ioPool = Executors.newFixedThreadPool(2);

    public BridgeRouter(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    public BridgeRouter register(String route, Handler handler) {
        if (route != null && handler != null) {
            routes.put(route.trim(), handler);
        }
        return this;
    }

    @JavascriptInterface
    public void call(final String reqId, final String route, final String paramsJson) {
        final Handler h = route == null ? null : routes.get(route.trim());
        if (h == null) {
            reply(reqId, false, null, "Unknown route: " + route);
            return;
        }
        ioPool.execute(() -> {
            try {
                JSONObject params = (paramsJson == null || paramsJson.trim().isEmpty())
                        ? new JSONObject()
                        : new JSONObject(paramsJson);
                Object result = h.handle(params);
                reply(reqId, true, result, null);
            } catch (Throwable e) {
                String msg = e.getMessage();
                reply(reqId, false, null, (msg == null || msg.isEmpty()) ? e.getClass().getSimpleName() : msg);
            }
        });
    }

    private void reply(final String reqId, final boolean ok, final Object data, final String error) {
        final JSONObject env = new JSONObject();
        try {
            env.put("id", reqId == null ? "" : reqId);
            env.put("ok", ok);
            if (ok) env.put("data", data == null ? JSONObject.NULL : data);
            else env.put("error", error == null ? "error" : error);
        } catch (Exception ignored) {}
        final String js = "window.TSBridgeResolve && window.TSBridgeResolve(" + env.toString() + ");";
        activity.runOnUiThread(() -> {
            try {
                webView.evaluateJavascript(js, null);
            } catch (Throwable ignored) {}
        });
    }

    public void shutdown() {
        ioPool.shutdownNow();
    }
}
