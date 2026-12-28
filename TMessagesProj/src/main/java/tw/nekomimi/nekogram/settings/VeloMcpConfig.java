package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;

import java.security.SecureRandom;

/**
 * VeloGram MCP settings stored in app-private preferences: the MCP server
 * on/off flag, bearer token and the last-chat context used by
 * get_current_chat.
 */
public class VeloMcpConfig {

    public static final String PREFS_NAME = "velo_mcp";

    private static SharedPreferences cached;

    private static synchronized SharedPreferences prefs() {
        if (cached != null) {
            return cached;
        }
        Context ctx = ApplicationLoader.applicationContext;
        SharedPreferences p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!p.getBoolean("mcp_migrated_v1", false)) {
            // One-time copy from the old preferences file used before the
            // assistant removal, so the existing MCP token/settings survive.
            SharedPreferences old = ctx.getSharedPreferences("velo_" + "ai",
                    Context.MODE_PRIVATE);
            SharedPreferences.Editor e = p.edit();
            for (java.util.Map.Entry<String, ?> entry : old.getAll().entrySet()) {
                String key = entry.getKey();
                Object v = entry.getValue();
                if (key == null || v == null) {
                    continue;
                }
                if (v instanceof String) {
                    e.putString(key, (String) v);
                } else if (v instanceof Boolean) {
                    e.putBoolean(key, (Boolean) v);
                } else if (v instanceof Integer) {
                    e.putInt(key, (Integer) v);
                } else if (v instanceof Long) {
                    e.putLong(key, (Long) v);
                } else if (v instanceof Float) {
                    e.putFloat(key, (Float) v);
                } else if (v instanceof java.util.Set) {
                    java.util.Set<String> copy = new java.util.HashSet<>();
                    for (Object item : (java.util.Set<?>) v) {
                        if (item != null) {
                            copy.add(String.valueOf(item));
                        }
                    }
                    e.putStringSet(key, copy);
                }
            }
            e.putBoolean("mcp_migrated_v1", true);
            e.apply();
            old.edit().clear().apply();
        }
        cached = p;
        return cached;
    }

    /**
     * MCP server on/off. velo41: on by default — on the first launch after
     * the update every app (main host and all clones) turns its server on
     * once (one-time migration flag); after that the user's on/off choice
     * sticks.
     */
    public static boolean isMcpEnabled() {
        SharedPreferences p = prefs();
        if (!p.contains("mcp_default_on_v1")) {
            p.edit().putBoolean("mcp_default_on_v1", true)
                    .putBoolean("mcp_enabled", true).apply();
        }
        return p.getBoolean("mcp_enabled", false);
    }

    public static void setMcpEnabled(boolean enabled) {
        prefs().edit().putBoolean("mcp_enabled", enabled).apply();
    }

    /**
     * One-time flag: true only on the first launch after the assistant
     * removal, so the legacy local virtual-chat data is cleaned up once.
     */
    public static boolean needsLegacyCleanup() {
        SharedPreferences p = prefs();
        if (p.getBoolean("legacy_cleanup_v1", false)) {
            return false;
        }
        p.edit().putBoolean("legacy_cleanup_v1", true).apply();
        return true;
    }

    /**
     * Tool navigation behaviour for open_chat/screenshot tools: always on.
     */
    public static boolean isShowAgentWork() {
        return true;
    }

    /**
     * Last real chat the user was in (dialog id + title + type + account).
     * Persisted so "this chat" survives opening other screens or a restart
     * instead of failing with "no chat is currently open".
     */
    public static void setLastChat(long dialogId, String title, String type, int account) {
        prefs().edit()
                .putLong("last_chat_id", dialogId)
                .putString("last_chat_title", title == null ? "" : title)
                .putString("last_chat_type", type == null ? "" : type)
                .putInt("last_chat_account", account)
                .apply();
    }

    public static long getLastChatId() {
        return prefs().getLong("last_chat_id", 0);
    }

    public static String getLastChatTitle() {
        String title = prefs().getString("last_chat_title", "");
        return title == null ? "" : title;
    }

    public static String getLastChatType() {
        String type = prefs().getString("last_chat_type", "");
        return type == null ? "" : type;
    }

    public static int getLastChatAccount() {
        return prefs().getInt("last_chat_account", -1);
    }

    // ------------------------------------------------------------------
    // MCP server (velo26): LAN JSON-RPC server on 0.0.0.0:9010. The token
    // is generated on the phone and stored only in app-private
    // preferences; it is never hardcoded or committed.
    // ------------------------------------------------------------------

    public static final int MCP_PORT = BuildConfig.VELO_MCP_PORT; // main 9010, clones 9012..9016

    // ------------------------------------------------------------------
    // MCP skill injection (velo47): off by default. Only the skill.md
    // uploaded by the user from the web panel is ever injected.
    // ------------------------------------------------------------------

    public static boolean isSkillInjectionEnabled() {
        return prefs().getBoolean("skill_injection_enabled", false);
    }

    public static void setSkillInjectionEnabled(boolean enabled) {
        prefs().edit().putBoolean("skill_injection_enabled", enabled).apply();
    }

    public static String getCustomSkill() {
        String text = prefs().getString("skill_md_text", "");
        return text == null ? "" : text;
    }

    public static void setCustomSkill(String text) {
        prefs().edit().putString("skill_md_text",
                text == null ? "" : text).apply();
    }

    public static void clearCustomSkill() {
        prefs().edit().remove("skill_md_text").apply();
    }

    /** The MCP bearer token, generated on first use. Empty never happens. */
    public static String getMcpToken() {
        String token = prefs().getString("mcp_token", "");
        if (token == null || token.trim().isEmpty()) {
            token = generateMcpToken();
            prefs().edit().putString("mcp_token", token).apply();
        }
        return token.trim();
    }

    /** Generates and stores a fresh MCP token; the old one stops working. */
    public static String regenerateMcpToken() {
        String token = generateMcpToken();
        prefs().edit().putString("mcp_token", token).apply();
        return token;
    }

    private static String generateMcpToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
