/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 */
package app.morphe.extension.tiktok.inbox;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.preference.Preference;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.preference.ImmediateAction;
import app.morphe.extension.tiktok.SignedInUser;
import app.morphe.extension.tiktok.settings.L10n;
import app.morphe.extension.tiktok.settings.Settings;
import app.morphe.extension.tiktok.settings.preference.InputTextPreference;
import app.morphe.extension.tiktok.settings.preference.SettingsUi;

import static app.morphe.extension.tiktok.settings.preference.SettingsUi.dp;

/** Multi-select picker for choosing whose stories {@link DeletedStories} caches locally. */
@SuppressWarnings("deprecation")
public final class DeletedStoriesPicker extends Preference implements ImmediateAction {
    static final String KEY = "action_pick_deleted_story_people";
    private final InputTextPreference input;
    private final Runnable refresh;

    public DeletedStoriesPicker(Context context, InputTextPreference input, Runnable refresh) {
        super(context);
        this.input = input;
        this.refresh = refresh;
        setPersistent(false);
        setKey(KEY);
        setTitle(L10n.t(context, "Choose people to store"));
        setSummary(L10n.t(context, "Pick from story authors you saw and your message contacts."));
        setOnPreferenceClickListener(pref -> {
            open();
            return true;
        });
    }

    @Override public boolean actsOnTap() { return true; }

    @Override protected void onBindView(View view) {
        super.onBindView(view);
        SettingsUi.styleTitleAndSummary(view);
    }

    private void open() {
        Context context = getContext();
        if (SettingsUi.dialogOpen(KEY, context)) return;
        String owner = SignedInUser.id();
        if (owner == null || owner.isEmpty()) {
            Utils.showToastShort(L10n.t(context, "Sign in to TikTok first"));
            return;
        }
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        int gap = dp(context, 12);
        body.setPadding(gap, 0, gap, 0);
        body.addView(new ProgressBar(context), -1, dp(context, 72));
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(getTitle())
                .setView(body)
                .setPositiveButton(L10n.t(context, "Done"), null)
                .setNegativeButton(L10n.t(context, "Cancel"), null)
                .show();
        SettingsUi.dialogOpened(KEY, context, dialog);
        SettingsUi.styleStandardAlertDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);

        boolean started = Utils.runOnBackgroundThread(() -> {
            try {
                List<DeletedStories.Person> people = DeletedStories.knownPeople(context, owner);
                Utils.runOnMainThread(() -> {
                    if (!dialog.isShowing()) return;
                    if (!owner.equals(SignedInUser.id())) {
                        unavailable(dialog);
                        return;
                    }
                    body.removeAllViews();
                    showList(owner, dialog, body, people);
                });
            } catch (RuntimeException failure) {
                Logger.printException(() -> "Deleted stories: could not load people", failure);
                Utils.runOnMainThread(() -> unavailable(dialog));
            }
        });
        if (!started) unavailable(dialog);
    }

    private void unavailable(AlertDialog dialog) {
        if (!dialog.isShowing()) return;
        dialog.dismiss();
        Utils.showToastShort(L10n.t(getContext(), "Couldn't load the list. Try again."));
    }

    private void showList(String owner, AlertDialog dialog, LinearLayout body, List<DeletedStories.Person> people) {
        Context context = getContext();
        if (people.isEmpty()) {
            dialog.dismiss();
            Utils.showToastShort(L10n.t(context, "Open your stories or Inbox first"));
            return;
        }
        String before = Settings.DELETED_STORIES_PEOPLE.get();
        Set<String> selected = new HashSet<>(DeletedStories.selectedHandles());
        List<DeletedStories.Person> shown = new ArrayList<>(people);
        EditText search = new EditText(context);
        search.setSingleLine();
        search.setHint(L10n.t(context, "Search"));
        body.addView(search, -1, -2);
        GridView grid = new GridView(context);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(context, 92));
        grid.setHorizontalSpacing(dp(context, 6));
        grid.setVerticalSpacing(dp(context, 6));
        body.addView(grid, -1, SettingsUi.dialogListHeight(context, 360));
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int index) { return shown.get(index); }
            @Override public long getItemId(int index) { return index; }

            @Override public View getView(int index, View recycled, ViewGroup parent) {
                DeletedStories.Person person = shown.get(index);
                boolean picked = selected.contains(person.handle.toLowerCase(Locale.ROOT));
                TextView cell = recycled instanceof TextView ? (TextView) recycled : new TextView(context);
                cell.setText((picked ? "✓ " : "") + person.displayName + "\n@" + person.handle);
                cell.setMaxLines(3);
                cell.setGravity(Gravity.CENTER);
                cell.setTextSize(13);
                cell.setTextColor(SettingsUi.textPrimary());
                GradientDrawable background = new GradientDrawable();
                background.setColor(SettingsUi.surface());
                background.setCornerRadius(dp(context, 14));
                if (picked) background.setStroke(dp(context, 2), SettingsUi.accent());
                cell.setBackground(background);
                cell.setSelected(picked);
                int pad = dp(context, 6);
                cell.setPadding(pad, pad, pad, pad);
                cell.setLayoutParams(new AbsListView.LayoutParams(-1, dp(context, 92)));
                return cell;
            }
        };
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> {
            String key = shown.get(position).handle.toLowerCase(Locale.ROOT);
            if (!selected.add(key)) selected.remove(key);
            adapter.notifyDataSetChanged();
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable value) {
                String q = value.toString().trim().toLowerCase(Locale.ROOT);
                shown.clear();
                for (DeletedStories.Person person : people) {
                    if (person.displayName.toLowerCase(Locale.ROOT).contains(q)
                            || ("@" + person.handle).contains(q)) {
                        shown.add(person);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!owner.equals(SignedInUser.id())) {
                unavailable(dialog);
                return;
            }
            String after = DeletedStories.updateSelectedPeople(before, people, selected);
            if (!Settings.DELETED_STORIES_PEOPLE.save(after)) {
                Utils.showToastShort(L10n.t(context, "Couldn't save the change. Try again."));
                return;
            }
            input.setText(after);
            refresh.run();
            dialog.dismiss();
        });
    }
}
