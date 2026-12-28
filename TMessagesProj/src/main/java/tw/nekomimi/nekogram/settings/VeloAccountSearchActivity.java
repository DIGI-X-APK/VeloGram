package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.LaunchActivity;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Account search page (VeloGram): search a logged-in account by phone
 * number (also matches name/username) and tap to switch to it. The current
 * account carries a Telegram-style green online dot on its avatar that
 * softly blinks, instead of a text marker.
 */
public class VeloAccountSearchActivity extends BaseFragment {

    /** Telegram's online green. */
    private static final int ONLINE_GREEN = 0xFF4DCD5E;

    private ActionBarMenuItem searchItem;
    private String query = "";
    private boolean searchOpened;
    private RecyclerListView listView;
    private EmptyTextProgressView emptyView;
    private AccountAdapter adapter;
    private final ArrayList<Integer> accounts = new ArrayList<>();

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        // Required: BaseFragment only attaches the simple action bar (and its
        // search field) to the screen when it gets the list it scrolls under.
        return listView;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
        simpleActionBar.setTitle(LocaleController.getString(R.string.Search));
        simpleActionBar.setActionBarMenuOnItemClick(
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                });
        SimpleActionBarMenu menu = simpleActionBar.createMenu();
        searchItem = menu.addItem(0, R.drawable.outline_header_search)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(
                        new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                            @Override
                            public void onSearchExpand() {
                                searchOpened = true;
                            }

                            @Override
                            public void onSearchCollapse() {
                                searchOpened = false;
                                query = "";
                                refreshList();
                            }

                            @Override
                            public void onTextChanged(EditText editText) {
                                query = editText.getText().toString();
                                refreshList();
                            }
                        });
        searchItem.setSearchFieldHint("Phone number");

        FrameLayout content = new FrameLayout(context);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        emptyView = new EmptyTextProgressView(context);
        emptyView.setText("No account matches this phone number");
        emptyView.showTextView();
        emptyView.setShowAtCenter(true);

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context,
                LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setEmptyView(emptyView);
        adapter = new AccountAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= accounts.size()) {
                return;
            }
            switchToAccount(accounts.get(position));
        });

        content.addView(emptyView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        content.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fragmentView = content;
        simpleActionBar.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> applyListTopPadding());
        refreshList();
        return content;
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        super.onInsets(left, top, right, bottom);
        if (listView != null) {
            listView.post(this::applyListTopPadding);
        }
    }

    /**
     * Keeps the first account row below the full header/search bar. The
     * simple glass header overlays the list with a negative top margin, so
     * its real measured height (including the status bar and extra height)
     * must be added to the list top padding.
     */
    private void applyListTopPadding() {
        if (listView == null || simpleActionBar == null) {
            return;
        }
        int headerHeight = simpleActionBar.getHeight();
        if (headerHeight <= 0) {
            return;
        }
        int overscan = BaseFragmentSimpleGlass.getOverscan(mSystemInsets.top);
        int topPadding = headerHeight + overscan + AndroidUtilities.dp(4);
        if (listView.getPaddingTop() != topPadding) {
            listView.setPadding(0, topPadding, 0, listView.getPaddingBottom());
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshList();
        if (!searchOpened && searchItem != null) {
            // Open the search field and the keyboard as soon as the page shows.
            AndroidUtilities.runOnUIThread(() -> {
                if (searchItem != null && !searchOpened) {
                    searchItem.openSearch(true);
                }
            }, 150);
        }
    }

    private List<Integer> matchedAccounts() {
        String q = query == null ? "" : query.trim();
        String qLower = q.toLowerCase(Locale.US);
        StringBuilder digitsBuilder = new StringBuilder();
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c >= '0' && c <= '9') {
                digitsBuilder.append(c);
            }
        }
        String digits = digitsBuilder.toString();
        boolean hasText = !TextUtils.isEmpty(q);
        List<Integer> result = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            String phone = config.getClientPhone();
            if (phone == null) {
                phone = "";
            }
            TLRPC.User user = config.getCurrentUser();
            String name = "";
            String username = "";
            if (user != null) {
                String first = user.first_name == null ? "" : user.first_name;
                String last = user.last_name == null ? "" : user.last_name;
                name = (first + " " + last).trim().toLowerCase(Locale.US);
                username = user.username == null ? ""
                        : user.username.toLowerCase(Locale.US);
            }
            boolean match;
            if (!hasText) {
                match = true;
            } else if (!digits.isEmpty() && phone.contains(digits)) {
                match = true;
            } else {
                match = name.contains(qLower) || username.contains(qLower);
            }
            if (match) {
                result.add(a);
            }
        }
        Collections.sort(result, (a, b) -> {
            String pa = UserConfig.getInstance(a).getClientPhone();
            String pb = UserConfig.getInstance(b).getClientPhone();
            return String.valueOf(pa).compareTo(String.valueOf(pb));
        });
        return result;
    }

    private void refreshList() {
        accounts.clear();
        accounts.addAll(matchedAccounts());
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (listView != null) {
            listView.setVisibility(accounts.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (emptyView != null) {
            emptyView.setVisibility(accounts.isEmpty() ? View.VISIBLE : View.GONE);
            emptyView.setText(!TextUtils.isEmpty(query == null ? "" : query.trim())
                    ? "No logged-in account matches this phone number"
                    : "No logged-in accounts");
        }
    }

    private void switchToAccount(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT
                || !UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        if (LaunchActivity.instance != null) {
            LaunchActivity.instance.switchToAccount(account, true);
        }
    }

    private class AccountAdapter extends
            RecyclerView.Adapter<AccountAdapter.Holder> {

        private final Context context;

        AccountAdapter(Context context) {
            this.context = context;
        }

        class Holder extends RecyclerView.ViewHolder {
            final AccountRow row;

            Holder(AccountRow row) {
                super(row);
                this.row = row;
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent,
                                         int viewType) {
            AccountRow row = new AccountRow(context);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    AndroidUtilities.dp(60)));
            return new Holder(row);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            int account = accounts.get(position);
            UserConfig config = UserConfig.getInstance(account);
            TLRPC.User user = config.getCurrentUser();
            String phone = config.getClientPhone();
            if (phone == null) {
                phone = "";
            }
            holder.row.bind(account, user, phone,
                    account == UserConfig.selectedAccount);
        }

        @Override
        public int getItemCount() {
            return accounts.size();
        }
    }

    /** Telegram-style account row: avatar, name, phone and blinking green dot. */
    private static class AccountRow extends FrameLayout {

        private final BackupImageView avatar;
        private final TextView title;
        private final TextView subtitle;
        private final View dot;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private AlphaAnimation blink;

        AccountRow(Context context) {
            super(context);
            setBackground(null);
            ThemeBind.backgroundColor(this, Theme.key_windowBackgroundWhite);
            setForeground(Theme.createSelectorDrawable(
                    Theme.getColor(Theme.key_listSelector),
                    Theme.RIPPLE_MASK_ALL));

            avatar = new BackupImageView(context);
            avatar.setRoundRadius(AndroidUtilities.dp(22));
            addView(avatar, LayoutHelper.createFrame(44, 44,
                    Gravity.LEFT | Gravity.CENTER_VERTICAL, 13, 0, 0, 0));

            title = new TextView(context);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            title.setTypeface(AndroidUtilities.bold());
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            ThemeBind.textColor(title,
                    Theme.key_windowBackgroundWhiteBlackText);
            addView(title, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.TOP, 70, 9, 16, 0));

            subtitle = new TextView(context);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            subtitle.setSingleLine(true);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            ThemeBind.textColor(subtitle,
                    Theme.key_windowBackgroundWhiteGrayText2);
            addView(subtitle, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.TOP, 70, 32, 16, 0));

            // Green online dot with a white ring on the avatar's bottom-right.
            dot = new View(context);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(ONLINE_GREEN);
            circle.setStroke(AndroidUtilities.dp(2),
                    Theme.getColor(Theme.key_windowBackgroundWhite));
            dot.setBackground(circle);
            addView(dot, LayoutHelper.createFrame(15, 15,
                    Gravity.LEFT | Gravity.TOP, 13 + 44 - 12, 41, 0, 0));
            dot.setVisibility(GONE);
        }

        void bind(int account, TLRPC.User user, String phone,
                  boolean isCurrent) {
            if (user != null) {
                avatarDrawable.setInfo(account, user);
                avatar.setForUserOrChat(user, avatarDrawable);
                title.setText(org.telegram.messenger.ContactsController
                        .formatName(user.first_name, user.last_name));
            } else {
                avatar.setImageDrawable(null);
                title.setText("+" + phone);
            }
            subtitle.setText("+" + phone);
            dot.setVisibility(isCurrent ? VISIBLE : GONE);
            if (isCurrent) {
                startBlink();
            } else {
                stopBlink();
            }
        }

        private void startBlink() {
            stopBlink();
            blink = new AlphaAnimation(1f, 0.25f);
            blink.setDuration(700);
            blink.setRepeatMode(Animation.REVERSE);
            blink.setRepeatCount(Animation.INFINITE);
            dot.startAnimation(blink);
        }

        private void stopBlink() {
            dot.clearAnimation();
            blink = null;
        }

        @Override
        protected void onDetachedFromWindow() {
            stopBlink();
            super.onDetachedFromWindow();
        }
    }
}
