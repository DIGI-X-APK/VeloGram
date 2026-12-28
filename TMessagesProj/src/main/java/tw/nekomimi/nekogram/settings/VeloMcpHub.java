package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.UserConfig;

import tw.nekomimi.nekogram.utils.CountryUtil;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * velo41 MCP hub: one endpoint (main app, 0.0.0.0:9010, Bearer token)
 * that aggregates the main app and the VeloGram 2..6 clones
 * (c2..c6 on 127.0.0.1:9012..9016, loopback only, no token).
 *
 * Accounts are addressed as "main:<slot>" or "c2:<slot>" ... "c6:<slot>"
 * (the exact value returned by list_accounts). A bare number is the main
 * app slot (backward compatible). Calls that target a clone account are
 * forwarded over loopback HTTP to that clone's own /internal/call
 * endpoint, which runs the same VeloMcpTools.callTool there and returns
 * the MCP result envelope; account fields in the result are rewritten to
 * the composite form. Calls without an account (UI tools, current chat,
 * login_*) run on the main app; take_screenshot without an account is
 * routed to whichever app (main or a clone) is in the foreground.
 *
 * A clone that is not installed / not running / has MCP off is reported
 * honestly (app_unreachable / app_timeout) and never breaks the other
 * apps; list_accounts lists reachable apps and includes an "apps" array
 * with per-app reachability and counts.
 *
 * Safety: /internal/call exists only on clone builds, whose server binds
 * 127.0.0.1 only (so it is reachable only from inside the phone). The
 * hub never exposes an unauthenticated port on the LAN.
 */
public class VeloMcpHub {

    public static final String APP_MAIN = "main";
    private static final String[] CLONE_APPS = {"c2", "c3", "c4", "c5", "c6"};
    private static final int MAIN_PORT = 9010;
    private static final int CLONE_BASE_PORT = 9012;

    private static final ExecutorService CLONE_POOL =
            Executors.newCachedThreadPool(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "VeloMcpClone");
                    t.setDaemon(true);
                    return t;
                }
            });

    private VeloMcpHub() {
    }

    /** True on the main VeloGram app (the hub), false on clones. */
    public static boolean isHub() {
        return BuildConfig.VELO_MCP_HUB;
    }

    /** This build's app tag: "main" or "c2".."c6". */
    public static String appTag() {
        int port = VeloMcpConfig.MCP_PORT;
        if (port == MAIN_PORT) {
            return APP_MAIN;
        }
        if (port >= CLONE_BASE_PORT
                && port < CLONE_BASE_PORT + CLONE_APPS.length) {
            return "c" + (port - MAIN_PORT);
        }
        return "app" + port;
    }

    /** Loopback port of an app tag, or -1 when unknown. */
    public static int portOf(String app) {
        if (app == null) {
            return -1;
        }
        if (APP_MAIN.equals(app)) {
            return MAIN_PORT;
        }
        for (int i = 0; i < CLONE_APPS.length; i++) {
            if (CLONE_APPS[i].equals(app)) {
                return CLONE_BASE_PORT + i;
            }
        }
        return -1;
    }

    /** Human label for errors: main -> VeloGram, c2 -> VeloGram 2. */
    public static String labelOf(String app) {
        if (APP_MAIN.equals(app)) {
            return "VeloGram";
        }
        int port = portOf(app);
        if (port >= CLONE_BASE_PORT
                && port < CLONE_BASE_PORT + CLONE_APPS.length) {
            return "VeloGram " + (port - MAIN_PORT);
        }
        return "app " + app;
    }

    // ------------------------------------------------------------------
    // Internal endpoint on clones (loopback only)
    // ------------------------------------------------------------------

    /**
     * POST /internal/call on a clone: body {name, args}; runs the same
     * tool execution as /mcp and returns the MCP result envelope.
     */
    public static VeloHttp.Response handleInternalCall(
            VeloHttp.Request request, java.util.concurrent.ExecutorService toolExecutor) {
        try {
            if (isHub()) {
                // The hub has no internal endpoint (it is LAN-facing and
                // authenticated); only loopback-bound clones serve it.
                return VeloHttp.Response.error(VeloHttp.Status.NOT_FOUND,
                        "not_found", "unknown endpoint: "
                                + request.getUri());
            }
            if (!VeloHttp.Method.POST.equals(request.getMethod())) {
                return VeloHttp.Response.error(
                        VeloHttp.Status.METHOD_NOT_ALLOWED,
                        "method_not_allowed",
                        "POST only on /internal/call");
            }
            JSONObject body = request.jsonBody();
            final String name = body.optString("name", "");
            JSONObject rawArgs = body.optJSONObject("args");
            final JSONObject args = rawArgs == null
                    ? new JSONObject() : rawArgs;
            // Same serialization rule as the MCP endpoint: one tool at a
            // time on the dedicated tool thread, except long-poll/media/
            // status which are read-only or wait-bound.
            if ("wait_changes".equals(name)
                    || "get_message_media".equals(name)
                    || "get_peer_avatar".equals(name)
                    || "velo_status".equals(name)
                    || toolExecutor == null) {
                return VeloHttp.Response.json(
                        VeloMcpTools.callTool(name, args));
            }
            java.util.concurrent.Future<JSONObject> future =
                    toolExecutor.submit(
                            new java.util.concurrent.Callable<JSONObject>() {
                                @Override
                                public JSONObject call() {
                                    return VeloMcpTools.callTool(name, args);
                                }
                            });
            long timeoutSeconds = VeloMcpTools.timeoutSeconds(name, args);
            JSONObject envelope;
            try {
                envelope = future.get(timeoutSeconds,
                        java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                future.cancel(true);
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "tool \"" + name
                        + "\" timed out after " + timeoutSeconds
                        + " seconds on this app.");
                err.put("code", "timeout");
                envelope = VeloMcpTools.resultToMcp(err.toString());
            }
            return VeloHttp.Response.json(envelope);
        } catch (Throwable t) {
            return VeloHttp.Response.error(
                    VeloHttp.Status.INTERNAL_ERROR, "internal_error",
                    String.valueOf(t.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Hub routing
    // ------------------------------------------------------------------

    /**
     * Cheap routing probe for the server's lane dispatch: true when the
     * call explicitly names a clone account (string account reference
     * "c2:12".."c6:12"). Phone-only calls are still resolved correctly,
     * just on the serialized tool thread.
     */
    public static boolean isRemoteAccountCall(JSONObject args) {
        if (!isHub() || args == null || !args.has("account")) {
            return false;
        }
        Object raw = args.opt("account");
        if (!(raw instanceof String)) {
            return false;
        }
        String s = ((String) raw).trim();
        int colon = s.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String app = s.substring(0, colon).trim();
        return !APP_MAIN.equals(app) && portOf(app) > 0;
    }

    /**
     * Hub-only: if the call targets a clone account, forward it there
     * and return the MCP envelope; null when it runs on this (main) app.
     */
    public static JSONObject routeIfRemote(String toolName,
                                           JSONObject args) {
        if (!isHub() || toolName == null || args == null) {
            return null;
        }
        if ("list_accounts".equals(toolName)) {
            return null; // handled by listAccounts() on the hub
        }
        String targetApp = null;
        Integer localSlot = null;
        if (args.has("account")) {
            Object raw = args.opt("account");
            if (raw instanceof String) {
                String s = ((String) raw).trim();
                int colon = s.indexOf(':');
                if (colon > 0) {
                    String app = s.substring(0, colon).trim();
                    if (!APP_MAIN.equals(app)) {
                        if (portOf(app) < 0) {
                            return unreachableEnvelope(app,
                                    "account " + s + " names unknown "
                                            + "app \"" + app
                                            + "\". Use the exact "
                                            + "account value from "
                                            + "list_accounts (main:12 "
                                            + "or c2:12 .. c6:12).",
                                    "invalid_arguments");
                        }
                        try {
                            localSlot = Integer.parseInt(
                                    s.substring(colon + 1).trim());
                        } catch (Exception e) {
                            return unreachableEnvelope(app,
                                    "account " + s + " has no valid "
                                            + "slot after the app "
                                            + "prefix.",
                                    "invalid_arguments");
                        }
                        targetApp = app;
                    }
                }
            }
        } else if (args.has("phone")) {
            String phone = digits(args.optString("phone", ""));
            if (!phone.isEmpty()) {
                if (phoneLoggedInMain(phone)) {
                    return null;
                }
                String foundBy = phoneLoggedInClones(phone);
                if (foundBy == null) {
                    return null; // let the local resolver report it
                }
                if ("AMBIGUOUS".equals(foundBy)) {
                    return unreachableEnvelope("",
                            "phone " + phone + " is logged in on more "
                                    + "than one app; pass the exact "
                                    + "account (main:.. / c2:..) from "
                                    + "list_accounts instead.",
                            "invalid_arguments");
                }
                targetApp = foundBy;
            }
        }
        if (targetApp == null && !args.has("account") && !args.has("phone")
                && "take_screenshot".equals(toolName)) {
            // Screenshot without an account: capture whichever app is
            // actually on screen, so a foreground clone is not black from
            // the background main app trying to draw its stopped window.
            targetApp = foregroundScreenshotApp();
        }
        if (targetApp == null) {
            return null;
        }

        JSONObject cloneArgs = args;
        try {
            if (localSlot != null) {
                cloneArgs.put("account", localSlot.intValue());
                cloneArgs.remove("phone");
            }
        } catch (Exception e) {
            return unreachableEnvelope(targetApp,
                    "could not prepare the forwarded call: "
                            + e.getMessage(), "invalid_arguments");
        }
        long timeout = Math.max(20,
                VeloMcpTools.timeoutSeconds(toolName, args) + 10);
        RemoteResult remote = postClone(targetApp, "/internal/call",
                internalPayload(toolName, cloneArgs),
                (int) Math.min(620, timeout));
        if (remote.body == null) {
            return unreachableEnvelope(targetApp, remote.error,
                    remote.code);
        }
        JSONObject envelope = remote.body;
        rewriteEnvelopeAccounts(envelope, targetApp);
        return envelope;
    }

    /**
     * Hub-only: if the main app UI is not resumed, find a clone whose UI
     * is on screen. Returns its app tag, or null when the main app is the
     * foreground app (or no clone reports itself in front).
     */
    private static String foregroundScreenshotApp() {
        try {
            JSONObject mainState = VeloRuntime.uiState();
            if (mainState.optBoolean("resumed", false)) {
                return null;
            }
        } catch (Throwable ignored) {
        }
        Map<String, Future<RemoteResult>> futures = new LinkedHashMap<>();
        for (final String app : CLONE_APPS) {
            futures.put(app, CLONE_POOL.submit(
                    () -> postClone(app, "/internal/call",
                            internalPayload("__velo_ui_state",
                                    new JSONObject()), 2)));
        }
        String fallback = null;
        for (Map.Entry<String, Future<RemoteResult>> entry
                : futures.entrySet()) {
            try {
                RemoteResult remote = entry.getValue().get(
                        2, TimeUnit.SECONDS);
                if (remote == null || remote.body == null) {
                    continue;
                }
                JSONObject state = envelopeStructured(remote.body);
                if (state == null || !state.optBoolean("ok", false)) {
                    continue;
                }
                if (state.optBoolean("resumed", false)) {
                    return entry.getKey();
                }
                if (fallback == null
                        && state.optBoolean("active", false)) {
                    fallback = entry.getKey();
                }
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    private static JSONObject internalPayload(String tool, JSONObject args) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("name", tool);
            payload.put("args", args == null ? new JSONObject() : args);
        } catch (Exception ignored) {
        }
        return payload;
    }

    /** MCP error envelope for an unreachable/failed clone call. */
    private static JSONObject unreachableEnvelope(String app,
                                                  String message,
                                                  String code) {
        try {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", message == null ? "app call failed" : message);
            err.put("code", code == null || code.isEmpty()
                    ? "app_unreachable" : code);
            if (portOf(app) > 0) {
                err.put("app", app);
                err.put("port", portOf(app));
            }
            return VeloMcpTools.resultToMcp(err.toString());
        } catch (Throwable t) {
            JSONObject fallback = new JSONObject();
            try {
                fallback.put("ok", false);
                fallback.put("error", message == null
                        ? "app call failed" : message);
                fallback.put("code", "app_unreachable");
            } catch (Exception ignored) {
            }
            JSONObject block = new JSONObject();
            try {
                block.put("type", "text");
                block.put("text", fallback.toString());
            } catch (Exception ignored) {
            }
            JSONArray content = new JSONArray();
            content.put(block);
            JSONObject envelope = new JSONObject();
            try {
                envelope.put("content", content);
                envelope.put("isError", true);
            } catch (Exception ignored) {
            }
            return envelope;
        }
    }

    /**
     * Live status of this app and (on the hub) every VeloGram clone, for
     * the web panel: reachable, account counts, error. Read-only.
     */
    public static JSONArray appsStatus() {
        JSONArray out = new JSONArray();
        if (!isHub()) {
            out.put(statusEntry(appTag(), localListAccounts()));
            return out;
        }
        out.put(statusEntry(APP_MAIN, localListAccounts()));
        Map<String, Future<RemoteResult>> futures = new LinkedHashMap<>();
        for (final String app : CLONE_APPS) {
            Future<RemoteResult> future = CLONE_POOL.submit(
                    () -> postClone(app, "/internal/call",
                            internalPayload("list_accounts",
                                    new JSONObject()), 4));
            futures.put(app, future);
        }
        for (Map.Entry<String, Future<RemoteResult>> entry
                : futures.entrySet()) {
            String app = entry.getKey();
            JSONObject parsed = null;
            try {
                RemoteResult remote = entry.getValue().get(6, TimeUnit.SECONDS);
                if (remote != null && remote.body != null) {
                    parsed = envelopeStructured(remote.body);
                    if (parsed == null
                            || !parsed.optBoolean("ok", false)) {
                        parsed = null;
                    }
                }
            } catch (Throwable ignored) {
            }
            out.put(statusEntry(app, parsed));
        }
        return out;
    }

    private static JSONObject localListAccounts() {
        try {
            String json = VeloEngine.execute("list_accounts",
                    new JSONObject(), UserConfig.selectedAccount);
            JSONObject parsed = new JSONObject(json);
            return parsed.optBoolean("ok", false) ? parsed : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject statusEntry(String app, JSONObject parsed) {
        JSONObject o = new JSONObject();
        try {
            boolean reachable = parsed != null;
            o.put("app", app);
            o.put("label", labelOf(app));
            o.put("port", portOf(app));
            o.put("self", appTag().equals(app));
            o.put("reachable", reachable);
            if (reachable) {
                o.put("logged_in_accounts",
                        parsed.optInt("logged_in_accounts", 0));
                o.put("used_accounts",
                        parsed.optInt("used_accounts", 0));
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------------
    // list_accounts across main + clones
    // ------------------------------------------------------------------

    public static JSONObject listAccounts(JSONObject args) {
        try {
            boolean usedOnly = args != null
                    && args.optBoolean("used_only", false);
            String groupFilter = args == null ? ""
                    : args.optString("group", "").trim();
            JSONArray merged = new JSONArray();
            JSONArray apps = new JSONArray();
            int totalLogged = 0;
            int totalUsed = 0;

            // Main app (this process, always reachable).
            JSONObject mainParsed = null;
            String mainError = null;
            try {
                String json = VeloEngine.execute("list_accounts",
                        new JSONObject(), UserConfig.selectedAccount);
                mainParsed = new JSONObject(json);
                if (!mainParsed.optBoolean("ok", false)) {
                    mainError = mainParsed.optString("error",
                            "list_accounts failed");
                    mainParsed = null;
                }
            } catch (Throwable t) {
                mainError = String.valueOf(t.getMessage());
            }
            int[] mainCounts = appendAccounts(merged, APP_MAIN,
                    mainParsed);
            totalLogged += mainCounts[0];
            totalUsed += mainCounts[1];
            apps.put(appEntry(APP_MAIN, mainParsed != null,
                    mainCounts[0], mainCounts[1], mainError));

            // Clones in parallel (each on 127.0.0.1).
            Map<String, Future<RemoteResult>> futures =
                    new LinkedHashMap<>();
            for (final String app : CLONE_APPS) {
                Future<RemoteResult> future = CLONE_POOL.submit(
                        () -> postClone(app, "/internal/call",
                                internalPayload("list_accounts",
                                        new JSONObject()),
                                5));
                futures.put(app, future);
            }
            for (Map.Entry<String, Future<RemoteResult>> entry
                    : futures.entrySet()) {
                String app = entry.getKey();
                RemoteResult remote = null;
                String error = null;
                try {
                    remote = entry.getValue().get(8, TimeUnit.SECONDS);
                } catch (Throwable t) {
                    error = "app " + app + " did not answer in time";
                }
                JSONObject parsed = null;
                if (remote != null && remote.body != null) {
                    parsed = envelopeStructured(remote.body);
                    if (parsed == null
                            || !parsed.optBoolean("ok", false)) {
                        error = parsed == null
                                ? "app " + app + " returned an invalid "
                                + "list_accounts result"
                                : parsed.optString("error",
                                "list_accounts failed");
                        parsed = null;
                    }
                } else if (remote != null) {
                    error = remote.error;
                }
                int[] counts = appendAccounts(merged, app, parsed);
                totalLogged += counts[0];
                totalUsed += counts[1];
                apps.put(appEntry(app, parsed != null, counts[0],
                        counts[1], error));
            }

            // velo41: Velo-Config style grouping — ⭐ Used Accounts is its
            // own group; every other account is grouped by country and a
            // Used account is never counted under a country.
            JSONObject usedGroup = null;
            Map<String, JSONObject> countryGroups = new LinkedHashMap<>();
            JSONObject unknownGroup = null;
            for (int i = 0; i < merged.length(); i++) {
                JSONObject entry = merged.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                String groupKey = entry.optString("group", "unknown");
                JSONObject group;
                if ("used".equals(groupKey)) {
                    if (usedGroup == null) {
                        usedGroup = new JSONObject();
                        usedGroup.put("key", "used");
                        usedGroup.put("label", "\u2b50 Used Accounts");
                        usedGroup.put("count", 0);
                        usedGroup.put("accounts", new JSONArray());
                    }
                    group = usedGroup;
                } else if ("unknown".equals(groupKey)
                        || groupKey.isEmpty()) {
                    if (unknownGroup == null) {
                        unknownGroup = new JSONObject();
                        unknownGroup.put("key", "unknown");
                        unknownGroup.put("iso", "");
                        unknownGroup.put("country", "Unknown");
                        unknownGroup.put("label", "Unknown");
                        unknownGroup.put("count", 0);
                        unknownGroup.put("accounts", new JSONArray());
                    }
                    group = unknownGroup;
                } else {
                    group = countryGroups.get(groupKey);
                    if (group == null) {
                        group = new JSONObject();
                        group.put("key", groupKey);
                        group.put("iso", groupKey);
                        group.put("country",
                                entry.optString("country", ""));
                        group.put("calling_code",
                                entry.optString("country_code", ""));
                        group.put("flag", entry.optString("flag", ""));
                        String label = entry.optString("flag", "")
                                + " " + entry.optString("country", "")
                                + " (+" + entry.optString("country_code",
                                "") + ")";
                        group.put("label", label.trim());
                        group.put("count", 0);
                        group.put("accounts", new JSONArray());
                        countryGroups.put(groupKey, group);
                    }
                }
                group.put("count", group.optInt("count", 0) + 1);
                group.getJSONArray("accounts").put(
                        entry.optString("account", ""));
            }

            // Groups: used first, then countries by count (most first),
            // unknown last.
            List<JSONObject> sortedCountries =
                    new ArrayList<>(countryGroups.values());
            Collections.sort(sortedCountries, (a, b) -> Integer.compare(
                    b.optInt("count", 0), a.optInt("count", 0)));
            JSONArray groups = new JSONArray();
            if (usedGroup == null) {
                usedGroup = new JSONObject();
                usedGroup.put("key", "used");
                usedGroup.put("label", "\u2b50 Used Accounts");
                usedGroup.put("count", 0);
                usedGroup.put("accounts", new JSONArray());
            }
            groups.put(usedGroup);
            for (JSONObject group : sortedCountries) {
                groups.put(group);
            }
            if (unknownGroup != null) {
                groups.put(unknownGroup);
            }

            // Optional filters: used_only=true (old) or group=used|FR|unknown.
            JSONArray outAccounts = new JSONArray();
            boolean filterUsed = usedOnly
                    || "used".equalsIgnoreCase(groupFilter);
            boolean filterUnknown =
                    "unknown".equalsIgnoreCase(groupFilter)
                            || "?".equals(groupFilter);
            for (int i = 0; i < merged.length(); i++) {
                JSONObject entry = merged.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                String groupKey = entry.optString("group", "unknown");
                boolean isUsedEntry = "used".equals(groupKey);
                if (filterUsed) {
                    if (!isUsedEntry) {
                        continue;
                    }
                } else if (filterUnknown) {
                    if (!"unknown".equals(groupKey)
                            && !groupKey.isEmpty()) {
                        continue;
                    }
                } else if (!groupFilter.isEmpty()) {
                    // A country group is always the non-used accounts of
                    // that country (Used Accounts live only in used).
                    if (isUsedEntry || !groupFilter.equalsIgnoreCase(
                            entry.optString("country_iso", ""))) {
                        continue;
                    }
                }
                outAccounts.put(entry);
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("accounts", outAccounts);
            out.put("groups", groups);
            out.put("logged_in_accounts", totalLogged);
            out.put("used_accounts", totalUsed);
            out.put("apps", apps);
            out.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
            out.put("total_account_slots",
                    UserConfig.MAX_ACCOUNT_COUNT
                            * (1 + CLONE_APPS.length));
            if (usedOnly) {
                out.put("used_only", true);
            }
            if (!groupFilter.isEmpty()) {
                out.put("group_filter", groupFilter);
            }
            out.put("note", "accounts from the main VeloGram app and the "
                    + "VeloGram 2..6 clones are merged here. Pass the "
                    + "exact account value to other tools: \"main:<slot>\" "
                    + "for the main app, \"c2:<slot>\" .. \"c6:<slot>\" "
                    + "for clones. slot is the app's own account slot "
                    + "(non-contiguous; gaps are removed accounts). used "
                    + "is that app's Used Accounts flag. Each account "
                    + "also has country, country_iso (e.g. FR), "
                    + "country_code (calling code), flag and group "
                    + "(\"used\", the ISO code, or \"unknown\"). groups[] "
                    + "is the same split the app's Velo-Config shows: "
                    + "the \"used\" group first, then each country by "
                    + "count, then unknown; a Used account is counted "
                    + "ONLY in the used group and never in a country. "
                    + "filter with used_only=true or group=used | "
                    + "group=FR | group=unknown (group=FR returns the "
                    + "non-used FR accounts). current marks the selected "
                    + "account inside that app (only the main app's "
                    + "selection is the phone screen). apps[] shows "
                    + "which apps are reachable right now: a clone whose "
                    + "app is closed or whose MCP server is off is "
                    + "listed reachable=false and its accounts are "
                    + "missing until it is back.");
            return VeloMcpTools.resultToMcp(out.toString());
        } catch (Throwable t) {
            return unreachableEnvelope(APP_MAIN,
                    "list_accounts failed: " + t.getMessage(),
                    "telegram_error");
        }
    }

    /** Parsed structuredContent / first text block of a clone envelope. */
    private static JSONObject envelopeStructured(JSONObject envelope) {
        if (envelope == null) {
            return null;
        }
        JSONObject structured = envelope.optJSONObject(
                "structuredContent");
        if (structured != null) {
            return structured;
        }
        JSONArray content = envelope.optJSONArray("content");
        if (content == null) {
            return null;
        }
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block == null || !"text".equals(
                    block.optString("type", ""))) {
                continue;
            }
            try {
                JSONObject parsed = new JSONObject(
                        block.optString("text", ""));
                return parsed.has("ok") ? parsed : null;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static JSONObject appEntry(String app, boolean reachable,
                                       int loggedIn, int used,
                                       String error) throws Exception {
        JSONObject o = new JSONObject();
        o.put("app", app);
        o.put("label", labelOf(app));
        o.put("port", portOf(app));
        o.put("reachable", reachable);
        o.put("logged_in_accounts", reachable ? loggedIn : 0);
        o.put("used_accounts", reachable ? used : 0);
        if (!reachable && error != null && !error.isEmpty()) {
            o.put("error", error);
        }
        return o;
    }

    /** Rewrites entries from one app to composite account ids. */
    private static int[] appendAccounts(JSONArray merged, String app,
                                        JSONObject parsed) {
        int logged = 0;
        int used = 0;
        if (parsed == null) {
            return new int[]{0, 0};
        }
        logged = parsed.optInt("logged_in_accounts", 0);
        used = parsed.optInt("used_accounts", 0);
        JSONArray list = parsed.optJSONArray("accounts");
        if (list == null) {
            return new int[]{logged, used};
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject entry = list.optJSONObject(i);
            if (entry == null) {
                continue;
            }
            try {
                boolean isUsed = entry.optBoolean("used", false);
                int slot = entry.optInt("slot",
                        entry.optInt("account", 0));
                entry.put("app", app);
                entry.put("slot", slot);
                entry.put("account", app + ":" + slot);
                // velo41: same country detection as Velo-Config
                // (CountryUtil.byPhone over assets/countries.txt).
                String phone = entry.optString("phone", "");
                CountryUtil.Country country =
                        CountryUtil.byPhone(phone);
                String iso = country == null ? "" : country.iso;
                entry.put("country",
                        country == null ? "" : country.name);
                entry.put("country_iso", iso);
                entry.put("country_code",
                        country == null ? "" : country.callingCode);
                entry.put("flag",
                        country == null ? "" : country.flag());
                entry.put("group", isUsed ? "used"
                        : (iso.isEmpty() ? "unknown" : iso));
                merged.put(entry);
            } catch (Exception ignored) {
            }
        }
        return new int[]{logged, used};
    }

    // ------------------------------------------------------------------
    // Account field rewriting for forwarded results
    // ------------------------------------------------------------------

    private static void rewriteEnvelopeAccounts(JSONObject envelope,
                                                String app) {
        if (envelope == null) {
            return;
        }
        try {
            JSONObject structured = envelope.optJSONObject(
                    "structuredContent");
            if (structured != null) {
                rewriteJson(structured, app, true);
            }
            JSONArray content = envelope.optJSONArray("content");
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    JSONObject block = content.optJSONObject(i);
                    if (block == null || !"text".equals(
                            block.optString("type", ""))) {
                        continue;
                    }
                    try {
                        JSONObject parsed = new JSONObject(
                                block.optString("text", ""));
                        if (rewriteJson(parsed, app, true)) {
                            block.put("text", parsed.toString());
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Recursively rewrites numeric account fields of a clone result to
     * "app:slot". Returns true when anything changed.
     */
    private static boolean rewriteJson(Object node, String app,
                                       boolean topLevel) {
        boolean changed = false;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            ArrayList<String> keys = new ArrayList<>();
            Iterator<String> iterator = obj.keys();
            while (iterator.hasNext()) {
                keys.add(iterator.next());
            }
            for (String key : keys) {
                Object value = obj.opt(key);
                if (value instanceof Integer) {
                    int iv = (Integer) value;
                    boolean isAccountKey = "account".equals(key)
                            || (topLevel && ("selected_account".equals(key)
                            || "selected_account_before".equals(key)));
                    if (isAccountKey && iv >= 0) {
                        try {
                            obj.put(key, app + ":" + iv);
                            changed = true;
                        } catch (Exception ignored) {
                        }
                    }
                } else if (value instanceof JSONObject
                        || value instanceof JSONArray) {
                    if (rewriteJson(value, app, false)) {
                        changed = true;
                    }
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                Object value = arr.opt(i);
                if (value instanceof JSONObject
                        || value instanceof JSONArray) {
                    if (rewriteJson(value, app, false)) {
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Loopback HTTP to clones
    // ------------------------------------------------------------------

    private static final class RemoteResult {
        JSONObject body;
        String error;
        String code;
    }

    private static RemoteResult postClone(String app, String path,
                                          JSONObject payload,
                                          int timeoutSeconds) {
        RemoteResult result = new RemoteResult();
        int port = portOf(app);
        if (port <= 0) {
            result.code = "invalid_arguments";
            result.error = "unknown app \"" + app + "\"";
            return result;
        }
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(
                    Math.max(5000, timeoutSeconds * 1000 + 3000));
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            byte[] bytes = payload.toString()
                    .getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = connection.getOutputStream();
            try {
                os.write(bytes);
            } finally {
                os.close();
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400
                    ? connection.getErrorStream()
                    : connection.getInputStream();
            byte[] bodyBytes = readAllBounded(stream, 200L * 1024 * 1024);
            if (stream != null) {
                try {
                    stream.close();
                } catch (Throwable ignored) {
                }
            }
            if (bodyBytes == null) {
                result.code = "app_unreachable";
                result.error = labelOf(app) + " (" + app
                        + ") returned a response that is too large.";
                return result;
            }
            String text = new String(bodyBytes, StandardCharsets.UTF_8);
            JSONObject parsed;
            try {
                parsed = new JSONObject(text);
            } catch (Exception e) {
                result.code = "app_unreachable";
                result.error = labelOf(app) + " (" + app
                        + ") returned HTTP " + status
                        + " with a non-JSON body.";
                return result;
            }
            if (status != 200 || !parsed.has("content")) {
                result.code = parsed.optString("code", "app_unreachable");
                result.error = parsed.optString("error",
                        labelOf(app) + " (" + app + ") returned HTTP "
                                + status);
                return result;
            }
            result.body = parsed;
            return result;
        } catch (SocketTimeoutException e) {
            result.code = "app_timeout";
            result.error = labelOf(app) + " (" + app
                    + ") did not answer in time on 127.0.0.1:" + port
                    + ". The app may be closed or busy; the call may "
                    + "still have run there, check before retrying a "
                    + "send.";
            return result;
        } catch (ConnectException e) {
            result.code = "app_unreachable";
            result.error = labelOf(app) + " (" + app
                    + ") is not reachable on 127.0.0.1:" + port
                    + ". Open " + labelOf(app) + " once so its MCP "
                    + "server is running (it is on by default), then "
                    + "retry. The other apps are not affected.";
            return result;
        } catch (Throwable t) {
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            result.code = "app_unreachable";
            result.error = labelOf(app) + " (" + app
                    + ") call failed: " + t.getMessage();
            return result;
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static byte[] readAllBounded(InputStream stream, long limit) {
        if (stream == null) {
            return new byte[0];
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = stream.read(buffer)) >= 0) {
                if (n == 0) {
                    continue;
                }
                out.write(buffer, 0, n);
                if (out.size() > limit) {
                    return null;
                }
            }
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Phone lookups (hub routing by phone)
    // ------------------------------------------------------------------

    private static String digits(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean phoneLoggedInMain(String phone) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            if (phone.equals(digits(config.getClientPhone()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds which clone has this phone logged in. Returns "c2".."c6",
     * "AMBIGUOUS" when more than one clone has it, or null when none.
     */
    private static String phoneLoggedInClones(String phone) {
        List<Future<String>> futures = new ArrayList<>();
        for (final String app : CLONE_APPS) {
            Future<String> future = CLONE_POOL.submit(() -> {
                RemoteResult remote = postClone(app, "/internal/call",
                        internalPayload("list_accounts",
                                new JSONObject()), 5);
                if (remote.body == null) {
                    return null;
                }
                JSONObject parsed = envelopeStructured(remote.body);
                if (parsed == null) {
                    return null;
                }
                JSONArray list = parsed.optJSONArray("accounts");
                if (list == null) {
                    return null;
                }
                for (int i = 0; i < list.length(); i++) {
                    JSONObject entry = list.optJSONObject(i);
                    if (entry != null && phone.equals(
                            digits(entry.optString("phone", "")))) {
                        return app;
                    }
                }
                return null;
            });
            futures.add(future);
        }
        String found = null;
        for (Future<String> future : futures) {
            try {
                String app = future.get(8, TimeUnit.SECONDS);
                if (app == null) {
                    continue;
                }
                if (found != null && !found.equals(app)) {
                    return "AMBIGUOUS";
                }
                found = app;
            } catch (Throwable ignored) {
            }
        }
        return found;
    }
}
