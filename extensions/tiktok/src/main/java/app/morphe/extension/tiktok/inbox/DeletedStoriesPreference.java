/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 */
package app.morphe.extension.tiktok.inbox;

import android.app.AlertDialog;
import android.content.Context;
import android.preference.Preference;
import android.text.format.DateFormat;
import android.view.View;

import java.util.Date;
import java.util.List;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.preference.ImmediateAction;
import app.morphe.extension.tiktok.SignedInUser;
import app.morphe.extension.tiktok.settings.L10n;
import app.morphe.extension.tiktok.settings.preference.SettingsUi;
import app.morphe.extension.tiktok.spoof.region.RegionSpoof;

/** Opens the list of deleted (or cached) stories preserved on this phone. */
@SuppressWarnings("deprecation")
public final class DeletedStoriesPreference extends Preference implements ImmediateAction {
    static final String KEY = "action_view_deleted_stories";
    private final Runnable refresh;

    public DeletedStoriesPreference(Context context, Runnable refresh) {
        super(context);
        this.refresh = refresh;
        setPersistent(false);
        setKey(KEY);
        setTitle(L10n.t(context, "Stored stories"));
        setSummary(L10n.t(context, "View deleted and cached stories, save them to your gallery, or clear them."));
        setOnPreferenceClickListener(pref -> {
            showList(false);
            return true;
        });
    }

    @Override public boolean actsOnTap() { return true; }

    @Override protected void onBindView(View view) {
        super.onBindView(view);
        SettingsUi.styleTitleAndSummary(view);
    }

    private void showList(boolean deletedOnly) {
        Context context = getContext();
        String owner = SignedInUser.id();
        List<DeletedStories.Entry> list = DeletedStories.entriesForOwner(context, owner, deletedOnly);
        if (list.isEmpty()) {
            if (deletedOnly) {
                Utils.showToastShort(L10n.t(context, "No deleted stories stored yet"));
                return;
            }
            Utils.showToastShort(L10n.t(context, "No stories stored yet"));
            return;
        }
        if (SettingsUi.dialogOpen(KEY, context)) return;
        java.text.DateFormat dateFormat = RegionSpoof.phoneClock(DateFormat.getMediumDateFormat(context));
        java.text.DateFormat timeFormat = RegionSpoof.phoneClock(DateFormat.getTimeFormat(context));
        CharSequence[] labels = new CharSequence[list.size()];
        for (int i = 0; i < list.size(); i++) {
            DeletedStories.Entry entry = list.get(i);
            long when = entry.deletedAtMs > 0 ? entry.deletedAtMs : entry.seenAtMs;
            String tag = entry.deletedAtMs > 0 ? L10n.t(context, "Deleted") : L10n.t(context, "Cached");
            String kind = entry.isVideo ? L10n.t(context, "Video") : L10n.t(context, "Photos");
            String who = entry.handle.isEmpty() ? entry.displayName : "@" + entry.handle;
            StringBuilder line = new StringBuilder(who).append(" · ").append(tag).append(" · ").append(kind)
                    .append('\n').append(dateFormat.format(new Date(when))).append(' ').append(timeFormat.format(new Date(when)));
            if (!entry.caption.isEmpty()) line.append('\n').append(entry.caption);
            labels[i] = line.toString();
        }
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(deletedOnly ? L10n.t(context, "Deleted stories") : L10n.t(context, "Stored stories"))
                .setItems(labels, (d, which) -> showItemActions(list.get(which), deletedOnly))
                .setNeutralButton(deletedOnly ? L10n.t(context, "Show all cached") : L10n.t(context, "Deleted only"),
                        (d, which) -> {
                            d.dismiss();
                            Utils.runOnMainThread(() -> showList(!deletedOnly));
                        })
                .setPositiveButton(L10n.t(context, "Clear"), (d, which) -> {
                    DeletedStories.clear(context, owner, deletedOnly);
                    refresh.run();
                    Utils.showToastShort(L10n.t(context, "Stored stories cleared"));
                })
                .setNegativeButton(L10n.t(context, "Close"), null)
                .show();
        SettingsUi.dialogOpened(KEY, context, dialog);
        SettingsUi.styleStandardAlertDialog(dialog);
    }

    private void showItemActions(DeletedStories.Entry entry, boolean deletedOnly) {
        Context context = getContext();
        CharSequence[] options = {L10n.t(context, "Save to gallery"), L10n.t(context, "Remove")};
        String title = entry.handle.isEmpty() ? entry.displayName : "@" + entry.handle;
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(title)
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        Utils.runOnBackgroundThread(() -> {
                            boolean ok = DeletedStories.exportEntry(context.getApplicationContext(), entry);
                            Utils.runOnMainThread(() -> Utils.showToastShort(ok
                                    ? L10n.t(context, "Saved to gallery")
                                    : L10n.t(context, "The story couldn't be saved. Try again.")));
                        });
                    } else {
                        DeletedStories.removeEntry(context, entry.aid);
                        refresh.run();
                        Utils.showToastShort(L10n.t(context, "Story removed"));
                    }
                })
                .setNegativeButton(L10n.t(context, "Close"), (d, which) -> {
                    d.dismiss();
                    Utils.runOnMainThread(() -> showList(deletedOnly));
                })
                .show();
        SettingsUi.styleStandardAlertDialog(dialog);
    }
}
