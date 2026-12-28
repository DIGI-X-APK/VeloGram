package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runtime plumbing shared by the VeloGram MCP server:
 *  - the "current chat" the user is in / last was in (get_current_chat);
 *  - fresh screenshots of the current screen, with black-frame retries;
 *  - per-thread pending image queue for tool previews/screenshots
 *    returned ONLY to the MCP caller.
 */
public class VeloRuntime {

    private static final VeloRuntime INSTANCE = new VeloRuntime();

    public static VeloRuntime getInstance() {
        return INSTANCE;
    }

    // The chat the user is in / last was in. Persisted (VeloMcpConfig) and
    // only overwritten when a real chat is actually seen.
    private volatile long currentChatDialogId = 0;
    private volatile String currentChatTitle = "";
    private volatile String currentChatType = "";
    private volatile boolean currentChatIsOpen = false;

    // Images tools produced for the caller (sticker/GIF previews,
    // screenshots). The MCP server drains them after each tool call.
    private final ArrayList<File> pendingImages = new ArrayList<>();
    private final ArrayList<String> pendingImageLabels = new ArrayList<>();

    /** One queued tool image plus its caller-facing label (may be null). */
    public static class PendingImage {
        public final File file;
        public final String label;

        PendingImage(File file, String label) {
            this.file = file;
            this.label = label;
        }
    }

    private VeloRuntime() {
        currentChatDialogId = VeloMcpConfig.getLastChatId();
        currentChatTitle = VeloMcpConfig.getLastChatTitle();
        currentChatType = VeloMcpConfig.getLastChatType();
    }

    private static final java.util.Set<Integer> legacyCleanupDone =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<Integer>());
    private static volatile boolean legacyFilesCleaned;

    /**
     * Removes the legacy local virtual chat (id 4242424242) that old
     * versions stored in the on-device databases from one account, both in
     * storage and in memory, plus its old cache/files/settings. Purely
     * local: no server request is made. Idempotent per account per process,
     * so every activated account (including clone apps and accounts loaded
     * later) is cleaned instead of only the first one.
     */
    public static void cleanupLegacyVirtualChatForAccount(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        if (!UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        if (!legacyCleanupDone.add(account)) {
            return;
        }
        final int acc = account;
        final long legacyId = 4242424242L;
        try {
            org.telegram.messenger.MessagesStorage storage =
                    org.telegram.messenger.MessagesStorage.getInstance(acc);
            // Queue storage deletion first; then remove the in-memory
            // dialog only after that storage task has run, so a dialog
            // load already queued on the storage thread cannot add the
            // virtual chat back afterwards.
            storage.deleteDialog(legacyId, 0);
            storage.getStorageQueue().postRunnable(() -> {
                try {
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            MessagesController.getInstance(acc)
                                    .deleteLocalDialog(legacyId);
                        } catch (Throwable e) {
                            FileLog.e(e);
                        }
                    });
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
        } catch (Throwable e) {
            try {
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        MessagesController.getInstance(acc)
                                .deleteLocalDialog(legacyId);
                    } catch (Throwable e2) {
                        FileLog.e(e2);
                    }
                });
            } catch (Throwable ignored) {
            }
            FileLog.e(e);
        }
        cleanupLegacyVirtualChatFiles();
    }

    public static void cleanupLegacyVirtualChat() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            cleanupLegacyVirtualChatForAccount(a);
        }
        cleanupLegacyVirtualChatFiles();
    }

    private static void cleanupLegacyVirtualChatFiles() {
        if (legacyFilesCleaned) {
            return;
        }
        legacyFilesCleaned = true;
        try {
            // Make sure the old prefs were migrated to VeloMcpConfig first.
            try {
                VeloMcpConfig.isMcpEnabled();
            } catch (Throwable ignored) {
            }
            ApplicationLoader.applicationContext
                    .getSharedPreferences("velo_" + "ai",
                            android.content.Context.MODE_PRIVATE)
                    .edit().clear().apply();
        } catch (Throwable ignored) {
        }
        try {
            File files = ApplicationLoader.applicationContext.getFilesDir();
            File cache = ApplicationLoader.applicationContext.getCacheDir();
            String prefix = "velo_" + "ai";
            new File(files, prefix + "_history.json").delete();
            new File(files, prefix + "_media.json").delete();
            File[] cached = cache.listFiles();
            if (cached != null) {
                for (File f : cached) {
                    if (f != null && f.getName().startsWith(prefix + "_")) {
                        f.delete();
                    }
                }
            }
            // Old avatar cache files for the fake assistant user.
            long uid = 4242424242L;
            String[] avatarNames = new String[]{
                    (-uid) + "_" + ((int) 'a') + ".jpg",
                    (-uid) + "_" + ((int) 'c') + ".jpg"
            };
            File[] dirs = new File[]{
                    cache,
                    org.telegram.messenger.FileLoader.getDirectory(
                            org.telegram.messenger.FileLoader.MEDIA_DIR_CACHE),
                    org.telegram.messenger.FileLoader.getDirectory(
                            org.telegram.messenger.FileLoader.MEDIA_DIR_IMAGE)
            };
            for (File dir : dirs) {
                if (dir == null) {
                    continue;
                }
                for (String name : avatarNames) {
                    new File(dir, name).delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Current chat ("this chat" for tools)
    // ------------------------------------------------------------------

    /**
     * Remembers the chat the user is in right now (the top ChatActivity, or
     * the topmost ChatActivity on the fragment stack). When no real chat is
     * on screen the previously remembered chat is kept (never wiped).
     * Never throws.
     */
    public void captureCurrentChat() {
        try {
            ChatActivity chat = null;
            BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
            if (top instanceof ChatActivity) {
                chat = (ChatActivity) top;
            } else if (LaunchActivity.instance != null
                    && LaunchActivity.instance.actionBarLayout != null) {
                List<BaseFragment> stack =
                        LaunchActivity.instance.actionBarLayout.getFragmentStack();
                for (int i = stack.size() - 1; i >= 0; i--) {
                    if (stack.get(i) instanceof ChatActivity) {
                        chat = (ChatActivity) stack.get(i);
                        break;
                    }
                }
            }
            if (chat != null && chat.getDialogId() != 0) {
                setCurrentChat(UserConfig.selectedAccount, chat.getDialogId());
                currentChatIsOpen = true;
            } else {
                // Not in a real chat right now (chat list, settings, ...):
                // keep the last remembered chat as the context.
                currentChatIsOpen = false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            currentChatIsOpen = false;
        }
    }

    /**
     * Records {@code dialogId} as the current chat (title/type resolved from
     * the account, persisted). Used by captureCurrentChat and by visible
     * navigation after a tool opens a chat on screen. Never throws.
     */
    public void setCurrentChat(int account, long dialogId) {
        try {
            if (dialogId == 0) {
                return;
            }
            TLObject obj = MessagesController.getInstance(account).getUserOrChat(dialogId);
            String title = "";
            String type = "unknown";
            if (obj instanceof TLRPC.User) {
                TLRPC.User user = (TLRPC.User) obj;
                title = ((user.first_name == null ? "" : user.first_name) + " "
                        + (user.last_name == null ? "" : user.last_name)).trim();
                type = user.bot ? "bot" : "user";
            } else if (obj instanceof TLRPC.Chat) {
                TLRPC.Chat c = (TLRPC.Chat) obj;
                title = c.title == null ? "" : c.title;
                type = ChatObject.isChannel(c)
                        ? (c.megagroup ? "supergroup" : "channel") : "group";
            }
            currentChatDialogId = dialogId;
            currentChatTitle = title;
            currentChatType = type;
            VeloMcpConfig.setLastChat(dialogId, title, type, account);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public long getCurrentChatDialogId() {
        return currentChatDialogId;
    }

    public String getCurrentChatTitle() {
        return currentChatTitle;
    }

    public String getCurrentChatType() {
        return currentChatType;
    }

    public boolean isCurrentChatOpen() {
        return currentChatIsOpen;
    }

    // ------------------------------------------------------------------
    // Screenshot + tool preview images
    // ------------------------------------------------------------------

    // Outcome of the last capture, for honest screen_state.
    private static volatile boolean lastScreenshotBlack;
    private static volatile int lastScreenshotAttempts;

    public static boolean lastScreenshotBlack() {
        return lastScreenshotBlack;
    }

    /**
     * Internal UI state snapshot used by the MCP hub to route a screenshot
     * to whichever app (main or clone) is actually on screen.
     */
    public static org.json.JSONObject uiState() {
        org.json.JSONObject out = new org.json.JSONObject();
        try {
            LaunchActivity activity = LaunchActivity.instance;
            boolean hasActivity = activity != null;
            boolean resumed = hasActivity && LaunchActivity.isResumed();
            boolean active = hasActivity && LaunchActivity.isActive();
            boolean windowReady = false;
            if (hasActivity && activity.getWindow() != null) {
                View decor = activity.getWindow().getDecorView();
                windowReady = decor != null && decor.getWidth() > 0
                        && decor.getHeight() > 0;
            }
            out.put("ok", true);
            out.put("resumed", resumed);
            out.put("active", active);
            out.put("window_ready", windowReady);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("resumed", false);
                out.put("active", false);
                out.put("window_ready", false);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    public static int lastScreenshotAttempts() {
        return lastScreenshotAttempts;
    }

    /**
     * Captures a FRESH screenshot of the current screen, blocking: the
     * result is always what is on screen right now. Worker thread (on the
     * UI thread it captures directly). Returns null for a protected
     * FLAG_SECURE screen or when no window is open. A fully black frame
     * (window not yet drawn, app just foregrounded, display waking) is
     * retried with a short wait instead of being delivered as a successful
     * screenshot; if every attempt is black the last frame is still
     * returned, flagged via lastScreenshotBlack().
     */
    public File captureFreshScreenshot() {
        File shot = null;
        lastScreenshotBlack = false;
        lastScreenshotAttempts = 0;
        for (int attempt = 0; attempt < 4; attempt++) {
            lastScreenshotAttempts++;
            shot = captureFreshScreenshotOnce();
            if (shot == null) {
                return null;
            }
            if (!isBlackImageFile(shot)) {
                lastScreenshotBlack = false;
                return shot;
            }
            lastScreenshotBlack = true;
            if (Looper.myLooper() == Looper.getMainLooper()) {
                break;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return shot;
    }

    private File captureFreshScreenshotOnce() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return captureCurrentScreen();
        }
        AtomicReference<File> captured = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                captured.set(captureCurrentScreen());
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return captured.get();
    }

    /** True when every sampled pixel is (near) black. */
    private static boolean isBlackImageFile(File file) {
        try {
            android.graphics.BitmapFactory.Options options =
                    new android.graphics.BitmapFactory.Options();
            options.inSampleSize = 8;
            Bitmap bitmap = android.graphics.BitmapFactory
                    .decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) {
                return false;
            }
            try {
                int stepX = Math.max(1, bitmap.getWidth() / 24);
                int stepY = Math.max(1, bitmap.getHeight() / 24);
                for (int y = 0; y < bitmap.getHeight(); y += stepY) {
                    for (int x = 0; x < bitmap.getWidth(); x += stepX) {
                        int pixel = bitmap.getPixel(x, y);
                        int r = (pixel >> 16) & 0xFF;
                        int g = (pixel >> 8) & 0xFF;
                        int b = pixel & 0xFF;
                        if (r > 12 || g > 12 || b > 12) {
                            return false;
                        }
                    }
                }
                return true;
            } finally {
                bitmap.recycle();
            }
        } catch (Throwable e) {
            return false;
        }
    }

    /** Queues an image for the caller to look at after the current tool call. */
    public void queuePendingImage(File file) {
        queuePendingImage(file, null);
    }

    // Per-thread capture: the MCP server runs tools on its own thread and
    // must receive exactly the preview images that thread queued.
    // beginThreadImageCapture arms capture on the calling thread;
    // queuePendingImage also records into it while armed.
    private static final ThreadLocal<ArrayList<PendingImage>> threadImages =
            new ThreadLocal<>();

    public void beginThreadImageCapture() {
        threadImages.set(new ArrayList<PendingImage>());
    }

    public List<PendingImage> drainThreadImages() {
        ArrayList<PendingImage> captured = threadImages.get();
        threadImages.remove();
        return captured == null ? new ArrayList<PendingImage>() : captured;
    }

    /** Queues a labelled image. */
    public void queuePendingImage(File file, String label) {
        if (file == null) {
            return;
        }
        synchronized (pendingImages) {
            pendingImages.add(file);
            pendingImageLabels.add(label);
        }
        ArrayList<PendingImage> captured = threadImages.get();
        if (captured != null) {
            captured.add(new PendingImage(file, label));
        }
    }

    /**
     * Captures the current app screen to a PNG file in the cache dir.
     * Must be called on the UI thread. Returns null when the screen cannot
     * be captured (no window open, or a protected FLAG_SECURE window).
     */
    public static File captureCurrentScreen() {
        try {
            LaunchActivity activity = LaunchActivity.instance;
            if (activity == null || activity.getWindow() == null) {
                return null;
            }
            if ((activity.getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                return null; // secret chat / protected screen
            }
            View view = activity.getWindow().getDecorView();
            if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return null;
            }
            Bitmap bitmap = Bitmap.createBitmap(
                    view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            // draw dialog/popup windows too, not only the main window, so
            // menus and sheets are visible in screenshots.
            if (!VeloUiControl.drawAllRoots(canvas)) {
                view.draw(canvas);
            }
            File file = new File(ApplicationLoader.applicationContext.getCacheDir(),
                    "velo_shot_" + System.currentTimeMillis() + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return file;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }
}
