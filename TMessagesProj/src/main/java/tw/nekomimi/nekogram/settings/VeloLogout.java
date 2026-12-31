package tw.nekomimi.nekogram.settings;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.LaunchActivity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Logout MCP tool (velo41): logout_account.
 *
 * This is the app's own Log Out button, executed from the MCP caller:
 * {@link MessagesController#performLogout(int)} with type 1, exactly
 * like {@code LogoutActivity} (auth.logOut on the server, push
 * unregistered, wallet wiped) followed by the normal on-phone
 * bookkeeping (config cleared, appDidLogout observers, Used Accounts
 * pruned by ApplicationLoader.pruneVeloPhoneMemory, account removed
 * from SharedConfig.activeAccounts).
 *
 * Safety locks (enforced here, in code):
 * 1. The account is named EXPLICITLY in the call (account slot from
 *    list_accounts, or exact phone). There is no "current account"
 *    default for this destructive tool; a call without account/phone
 *    is refused with an explanation.
 * 2. confirm=true is required. Nothing is logged out implicitly.
 * 3. One logout at a time; nothing else is touched.
 * 4. Success is verified on the phone (config cleared, account gone
 *    from activeAccounts) before logged_out=true is reported, and
 *    performLogout(1) waits for Telegram to confirm auth.logOut
 *    (retrying transient failures) before clearing the local account.
 * 5. If another account was selected on the phone, that selection is
 *    kept (restored after the app's logout handling) so logging out
 *    one of many accounts does not move Danial's screen to another
 *    account. Reported as ui_selection_restored / selected_account.
 */
public class VeloLogout {

    private VeloLogout() {
    }

    public static final String TOOL = "logout_account";

    public static boolean isLogoutTool(String name) {
        return TOOL.equals(name);
    }

    /** Executes logout_account; never throws, never echoes secrets. */
    public static JSONObject call(int account, JSONObject args) {
        try {
            if (args == null) {
                args = new JSONObject();
            }
            if (!args.has("account") && !args.has("phone")) {
                return error("target_required",
                        "logout_account refused: name the account to "
                                + "log out explicitly with account=<slot "
                                + "from list_accounts> or phone=<number>. "
                                + "This tool never falls back to the "
                                + "currently selected account.");
            }
            if (!args.optBoolean("confirm", false)) {
                return error("safety_refused",
                        "logout_account refused: confirm=true is "
                                + "required. Retry with confirm=true "
                                + "only when the user explicitly "
                                + "ordered logging out this exact "
                                + "account.");
            }
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return error("invalid_arguments",
                        "logout_account: account " + account
                                + " is out of range.");
            }
            final int slot = account;
            final UserConfig config = UserConfig.getInstance(slot);
            if (!config.isClientActivated()) {
                JSONObject out = error("not_logged_in",
                        "logout_account: account slot " + slot
                                + " is not logged in; nothing to log "
                                + "out.");
                out.put("account", slot);
                out.put("logged_in_accounts",
                        UserConfig.getActivatedAccountsCount());
                return out;
            }

            final String phone = config.getClientPhone();
            final long userId = config.getClientUserId();
            final String name = selfName(config);
            final String username = selfUsername(config);
            final int selectedBefore = UserConfig.selectedAccount;
            final int loggedInBefore =
                    UserConfig.getActivatedAccountsCount();

            // Same call the app's Log Out button makes, on the UI
            // thread because the logout path posts notifications and
            // touches the open screens. performLogout(1) now waits for
            // Telegram to confirm auth.logOut and retries on transient
            // failures before clearing the local account.
            final CountDownLatch logoutLatch = new CountDownLatch(1);
            final AtomicReference<Throwable> failure =
                    new AtomicReference<>();
            boolean done = VeloEngine.runOnUiAndWait(() -> {
                try {
                    MessagesController.getInstance(slot)
                            .performLogout(1, logoutLatch::countDown);
                } catch (Throwable t) {
                    failure.set(t);
                    logoutLatch.countDown();
                }
            }, 30);
            if (!done) {
                JSONObject out = error("timeout",
                        "logout_account: the phone did not finish the "
                                + "logout in time. Check list_accounts "
                                + "before retrying; do not blindly call "
                                + "logout_account again.");
                out.put("account", slot);
                out.put("phone", phone);
                return out;
            }
            if (failure.get() != null) {
                JSONObject out = error("telegram_error",
                        "logout_account: the phone failed while "
                                + "logging out: "
                                + String.valueOf(failure.get()
                                .getMessage()));
                out.put("account", slot);
                out.put("phone", phone);
                return out;
            }
            boolean serverConfirmed = true;
            try {
                serverConfirmed = logoutLatch.await(45, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                serverConfirmed = false;
            }
            if (!serverConfirmed) {
                JSONObject out = error("timeout",
                        "logout_account: Telegram did not confirm the "
                                + "logout in time. The account was kept "
                                + "on the phone so it can be logged out "
                                + "again once the connection is back.");
                out.put("account", slot);
                out.put("phone", phone);
                out.put("server_logout_confirmed", false);
                return out;
            }

            boolean cleared = !UserConfig.getInstance(slot)
                    .isClientActivated();
            boolean inactive =
                    !SharedConfig.activeAccounts.contains(slot);
            boolean verified = cleared && inactive;
            if (!verified && !cleared) {
                JSONObject out = error("server_logout_failed",
                        "logout_account: Telegram did not confirm the "
                                + "logout, so the account is still "
                                + "logged in on this phone and nothing "
                                + "was deleted locally. Retry when the "
                                + "connection is back.");
                out.put("account", slot);
                out.put("phone", phone);
                out.put("server_logout_confirmed", false);
                return out;
            }
            int loggedInAfter =
                    UserConfig.getActivatedAccountsCount();
            if (verified) {
                // The prune observer lives on the GLOBAL notification
                // center while performLogout posts appDidLogout on the
                // account's own center, so Used Accounts / the Profile
                // Generator done list would only be pruned at the next
                // app start. Prune now, so a logged-out number leaves
                // those lists immediately (velo41).
                ApplicationLoader.pruneVeloPhoneMemory();
            }

            // Keep the phone where it was when another account was
            // selected: the app's logout handling switches to the
            // first available account, which is not necessarily the
            // one Danial was looking at.
            boolean restored = false;
            if (selectedBefore != slot
                    && UserConfig.isValidAccount(selectedBefore)
                    && UserConfig.selectedAccount != selectedBefore) {
                final AtomicReference<Throwable> switchFailure =
                        new AtomicReference<>();
                boolean switchDone = VeloEngine.runOnUiAndWait(() -> {
                    try {
                        if (LaunchActivity.instance == null) {
                            throw new Exception(
                                    "app window is not open right now");
                        }
                        LaunchActivity.instance.switchToAccount(
                                selectedBefore, true);
                    } catch (Throwable t) {
                        switchFailure.set(t);
                    }
                }, 20);
                restored = switchDone && switchFailure.get() == null
                        && UserConfig.selectedAccount == selectedBefore;
            }

            if (!verified) {
                JSONObject out = error("verification_failed",
                        "logout_account: the logout was triggered but "
                                + "the on-phone verification did not "
                                + "confirm it ("
                                + (cleared ? "" : "account config is "
                                + "still active")
                                + (cleared || !inactive ? "" : "; ")
                                + (inactive ? ""
                                : "account is still in activeAccounts")
                                + "). Check list_accounts before "
                                + "relying on it.");
                out.put("account", slot);
                out.put("phone", phone);
                out.put("logged_in_accounts", loggedInAfter);
                out.put("selected_account",
                        UserConfig.selectedAccount);
                return out;
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("logged_out", true);
            out.put("verified", true);
            out.put("account", slot);
            out.put("phone", phone);
            out.put("user_id", userId);
            out.put("name", name);
            out.put("username", username);
            out.put("server_logout_sent", true);
            out.put("server_logout_confirmed", true);
            out.put("logged_in_accounts_before", loggedInBefore);
            out.put("logged_in_accounts", loggedInAfter);
            out.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
            out.put("selected_account_before", selectedBefore);
            out.put("selected_account", UserConfig.selectedAccount);
            out.put("ui_selection_restored", restored);
            if (loggedInAfter == 0) {
                out.put("note", "account slot " + slot + " (" + phone
                        + ") is logged out; no accounts are logged in "
                        + "any more, so the app shows its login "
                        + "screen. Telegram was told to end this "
                        + "session (auth.logOut).");
            } else {
                out.put("note", "account slot " + slot + " (" + phone
                        + ") is logged out and its local data was "
                        + "cleared; " + loggedInAfter
                        + " accounts are still logged in. Telegram was "
                        + "told to end this session (auth.logOut); the "
                        + "selected account is now "
                        + UserConfig.selectedAccount
                        + (restored ? " (the phone selection was kept)"
                        : "") + ".");
            }
            return out;
        } catch (Throwable t) {
            String message = t.getMessage() == null
                    ? "logout failed" : t.getMessage();
            return error("telegram_error", message);
        }
    }

    private static String selfName(UserConfig config) {
        try {
            if (config.getCurrentUser() == null) {
                return "";
            }
            String first = config.getCurrentUser().first_name == null
                    ? "" : config.getCurrentUser().first_name;
            String last = config.getCurrentUser().last_name == null
                    ? "" : config.getCurrentUser().last_name;
            return (first + " " + last).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String selfUsername(UserConfig config) {
        try {
            if (config.getCurrentUser() == null
                    || config.getCurrentUser().username == null) {
                return "";
            }
            return config.getCurrentUser().username;
        } catch (Throwable t) {
            return "";
        }
    }

    private static JSONObject error(String errorCode, String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message);
            out.put("code", errorCode);
        } catch (Exception ignored) {
            // String puts cannot fail; keep error() throw-free so the
            // top-level catch in call() can always report.
        }
        return out;
    }
}
