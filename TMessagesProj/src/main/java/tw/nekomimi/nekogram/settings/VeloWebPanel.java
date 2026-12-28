package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;


/**
 * Web settings panel for VeloGram (velo27), served by the same Ktor CIO
 * server as MCP on 0.0.0.0:9010: GET / is the panel, /mcp stays the MCP
 * JSON-RPC endpoint. Static assets live in assets/velo_web/ and work
 * fully offline on the LAN; all settings read/write the exact same
 * SharedPreferences the in-app code already uses (VeloMcpConfig) —
 * there is no second storage.
 *
 * Per the owner's explicit order the panel has NO login/password: it is
 * for his own trusted LAN only. The MCP endpoint itself keeps its
 * Bearer-token auth unchanged; the panel API is LAN-trusted by design.
 *
 * Routes handled here (anything else returns null so the MCP handler in
 * VeloMcpServer keeps its old behaviour):
 *   GET  /  /index.html          settings panel page
 *   GET  /settings.css /settings.js
 *   GET  /api/health
 *   GET  /api/settings           full current settings state
 *   POST /api/settings/mcp       {enabled}
 *   POST /api/settings/mcp/regenerate
 *   POST /api/settings/mcp/skill      {enabled?, text?}
 *   POST /api/settings/mcp/skill/delete
 *   GET  /skill.md                    sample unrestricted skill.md
 */
public class VeloWebPanel {

    private static final String ASSET_DIR = "velo_web/";

    // ------------------------------------------------------------------
    // Panel URL helpers (used by the in-app "Web panel" row)
    // ------------------------------------------------------------------

    /** Stable local mDNS panel URL (main app hub). */
    public static String localPanelUrl() {
        return "http://" + VeloMdnsResponder.HOSTNAME + ":"
                + VeloMcpConfig.MCP_PORT + "/";
    }

    /** Stable local mDNS MCP endpoint URL (main app hub). */
    public static String localMcpUrl() {
        return "http://" + VeloMdnsResponder.HOSTNAME + ":"
                + VeloMcpConfig.MCP_PORT + "/mcp";
    }

    /** First LAN panel URL, or a placeholder when no address is known. */
    public static String panelUrl() {
        if (!VeloMcpHub.isHub()) {
            return "http://127.0.0.1:" + VeloMcpConfig.MCP_PORT + "/";
        }
        return localPanelUrl();
    }

    /** All LAN panel URLs (for the settings page). */
    public static ArrayList<String> panelUrls() {
        ArrayList<String> out = new ArrayList<>();
        if (!VeloMcpHub.isHub()) {
            out.add("http://127.0.0.1:" + VeloMcpConfig.MCP_PORT + "/");
            return out;
        }
        out.add(localPanelUrl());
        for (String ip : VeloMcpServer.getLocalIpAddresses()) {
            String url = "http://" + ip + ":" + VeloMcpConfig.MCP_PORT + "/";
            if (!out.contains(url)) {
                out.add(url);
            }
        }
        return out;
    }

    /**
     * Makes sure the server is enabled and running (used by the single
     * in-app "Web panel" settings row), then returns the panel URL.
     */
    public static String ensureStarted(Context context) {
        VeloMcpConfig.setMcpEnabled(true);
        VeloMcpConfig.getMcpToken();
        Context ctx = context != null ? context
                : ApplicationLoader.applicationContext;
        try {
            VeloMcpService.start(ctx);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return panelUrl();
    }

    /** Opens the panel URL in a browser (in-app "Web panel" row). */
    public static void openInBrowser(Context context) {
        if (context == null) {
            return;
        }
        String url = ensureStarted(context);
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable e) {
            Toast.makeText(context, url, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------
    // Routing
    // ------------------------------------------------------------------

    /** Returns a response for panel/settings routes, or null. */
    public static VeloHttp.Response handle(VeloHttp.Request session,
                                             ExecutorService toolExecutor,
                                             ExecutorService webExecutor) {
        try {
            String uri = session.getUri();
            if (uri == null) {
                return null;
            }
            boolean get = VeloHttp.Method.GET.equals(session.getMethod());
            boolean post = VeloHttp.Method.POST.equals(session.getMethod());
            // velo28: Telegram web UI + its data API live here too.
            if (uri.startsWith("/api/tg/")) {
                return VeloWebApi.handle(session, toolExecutor, webExecutor);
            }
            switch (uri) {
                case "/":
                case "/index.html":
                    return get ? asset("index.html", "text/html") : null;
                case "/settings.css":
                    return get ? asset("settings.css", "text/css") : null;
                case "/settings.js":
                    return get ? asset("settings.js", "text/javascript") : null;
                case "/skill.md":
                    return get ? asset("skill.md", "text/markdown") : null;
                case "/api/health":
                    return get ? jsonResponse(healthJson()) : null;
                case "/api/settings":
                    return get ? jsonResponse(settingsJson()) : null;
                case "/api/settings/mcp":
                    return post ? handleMcpToggle(session) : null;
                case "/api/settings/mcp/regenerate":
                    return post ? handleMcpRegenerate() : null;
                case "/api/settings/mcp/skill":
                    return post ? handleSkillSave(session) : null;
                case "/api/settings/mcp/skill/delete":
                    return post ? handleSkillDelete() : null;
                default:
                    return null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", e.getMessage() == null ? "failed"
                        : e.getMessage());
                return jsonResponse(err);
            } catch (Throwable ignored) {
                return VeloHttp.Response.newFixedLengthResponse(
                        VeloHttp.Status.INTERNAL_ERROR,
                        "text/plain", "error");
            }
        }
    }

    // ------------------------------------------------------------------
    // Settings state + writes
    // ------------------------------------------------------------------

    private static JSONObject healthJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("server", "velogram");
        o.put("version", appVersion());
        o.put("running", VeloMcpServer.isRunning());
        return o;
    }

    private static JSONObject settingsJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("version", appVersion());
        o.put("port", VeloMcpConfig.MCP_PORT);
        o.put("app", VeloMcpHub.appTag());
        o.put("hub", VeloMcpHub.isHub());
        o.put("server_running", VeloMcpServer.isRunning());
        o.put("last_error", VeloMcpServer.getLastError());
        org.json.JSONArray addrs = new org.json.JSONArray();
        if (VeloMcpHub.isHub()) {
            addrs.put(localMcpUrl());
            for (String ip : VeloMcpServer.getLocalIpAddresses()) {
                String url = "http://" + ip + ":" + VeloMcpConfig.MCP_PORT + "/mcp";
                if (!addrs.toString().contains("\"" + url + "\"")) {
                    addrs.put(url);
                }
            }
        } else {
            addrs.put("http://127.0.0.1:" + VeloMcpConfig.MCP_PORT + "/mcp");
        }
        o.put("mcp_addresses", addrs);
        org.json.JSONArray panels = new org.json.JSONArray();
        for (String u : panelUrls()) {
            panels.put(u);
        }
        o.put("panel_addresses", panels);
        o.put("mcp_enabled", VeloMcpConfig.isMcpEnabled());
        o.put("token", VeloMcpConfig.getMcpToken());
        o.put("skill_enabled", VeloMcpConfig.isSkillInjectionEnabled());
        o.put("skill_text", VeloMcpConfig.getCustomSkill());
        o.put("skill_length", VeloMcpConfig.getCustomSkill().length());
        JSONObject clients = new JSONObject();
        clients.put("mcp_requests", VeloMcpServer.getMcpRequestCount());
        clients.put("last_client_ip", VeloMcpServer.getLastClientIp());
        clients.put("last_client_time", VeloMcpServer.getLastClientTime());
        o.put("clients", clients);
        o.put("apps", VeloMcpHub.appsStatus());
        o.put("updated_at", System.currentTimeMillis());
        return o;
    }

    private static VeloHttp.Response handleMcpToggle(
            VeloHttp.Request session) throws Exception {
        JSONObject body = readJsonBody(session);
        boolean enabled = body.optBoolean("enabled", false);
        Context ctx = ApplicationLoader.applicationContext;
        if (enabled) {
            VeloMcpConfig.setMcpEnabled(true);
            VeloMcpConfig.getMcpToken();
            try {
                VeloMcpService.start(ctx);
            } catch (Throwable e) {
                VeloMcpConfig.setMcpEnabled(false);
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "could not start server: "
                        + e.getMessage());
                return jsonResponse(err);
            }
        } else {
            VeloMcpConfig.setMcpEnabled(false);
            // Answer first, then stop on a side thread so this response
            // is not truncated by the server going away mid-send.
            Thread stopper = new Thread(() -> {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                }
                VeloMcpService.stop(
                        ApplicationLoader.applicationContext);
            }, "VeloWebStop");
            stopper.setDaemon(true);
            stopper.start();
        }
        return jsonResponse(settingsJson());
    }

    private static VeloHttp.Response handleMcpRegenerate() throws Exception {
        String token = VeloMcpConfig.regenerateMcpToken();
        JSONObject o = settingsJson();
        o.put("token", token);
        o.put("regenerated", true);
        return jsonResponse(o);
    }

    private static VeloHttp.Response handleSkillSave(
            VeloHttp.Request session) throws Exception {
        JSONObject body = readJsonBody(session);
        if (body.has("text")) {
            String text = body.optString("text", "");
            if (text.length() > 512 * 1024) {
                throw new IOException("skill.md too large (max 512 KB)");
            }
            VeloMcpConfig.setCustomSkill(text);
        }
        if (body.has("enabled")) {
            VeloMcpConfig.setSkillInjectionEnabled(
                    body.optBoolean("enabled", false));
        }
        return jsonResponse(settingsJson());
    }

    private static VeloHttp.Response handleSkillDelete() throws Exception {
        VeloMcpConfig.clearCustomSkill();
        VeloMcpConfig.setSkillInjectionEnabled(false);
        return jsonResponse(settingsJson());
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static String appVersion() {
        try {
            return ApplicationLoader.applicationContext.getPackageManager()
                    .getPackageInfo(ApplicationLoader.applicationContext
                            .getPackageName(), 0).versionName;
        } catch (Throwable e) {
            return "13.3.1-velo27";
        }
    }

    private static JSONObject readJsonBody(VeloHttp.Request session)
            throws Exception {
        if (session.body.length > 1024 * 1024) {
            throw new IOException("request body too large");
        }
        return session.jsonBody();
    }

    static VeloHttp.Response assetBytes(byte[] bytes, String mime) {
        return VeloHttp.Response.newFixedLengthResponse(
                VeloHttp.Status.OK, mime,
                new ByteArrayInputStream(bytes), bytes.length);
    }

    static VeloHttp.Response jsonResponse(JSONObject body) {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        return assetBytes(bytes, "application/json");
    }

    static VeloHttp.Response asset(String name, String mime)
            throws IOException {
        byte[] bytes;
        try (InputStream in = ApplicationLoader.applicationContext
                .getAssets().open(ASSET_DIR + name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            bytes = out.toByteArray();
        }
        VeloHttp.Response response = assetBytes(bytes, mime);
        response.addHeader("Cache-Control", "no-cache");
        return response;
    }
}
