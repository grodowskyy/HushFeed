/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 */
package app.morphe.extension.tiktok.inbox;

import android.content.Context;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.tiktok.SignedInUser;
import app.morphe.extension.tiktok.blockauthor.Reflect;
import app.morphe.extension.tiktok.download.StoryArchiveMedia;
import app.morphe.extension.tiktok.settings.L10n;
import app.morphe.extension.tiktok.settings.Settings;

/**
 * Stores stories loaded by TikTok's stories trays or story viewer so stories deleted within
 * their 24-hour window remain preserved locally and can be exported to the gallery.
 *
 * <p>Only stories that TikTok actually loaded while the feature was enabled can be captured.
 * Files stay in private app storage under {@code getFilesDir()/hushfeed_deleted_stories/} until
 * the user explicitly exports them.
 */
public final class DeletedStories {
    private static final String DIR_NAME = "hushfeed_deleted_stories";
    private static final String MEDIA_DIR_NAME = "media";
    private static final String INDEX_FILE = "index.json";
    private static final long STORY_LIFETIME_MS = 24L * 60 * 60 * 1000L;
    private static final int MAX_STORIES = 120;
    private static final int MAX_AUTHORS = 300;
    private static final long MAX_BYTES = 200L * 1024 * 1024;
    private static final Object LOCK = new Object();

    private static final ExecutorService DOWNLOADER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "hushfeed-deleted-stories");
        thread.setDaemon(true);
        return thread;
    });

    private static final Set<String> IN_FLIGHT = Collections.synchronizedSet(new HashSet<>());
    private static Map<String, Entry> entries;
    private static Map<String, Person> seenAuthors;
    private static boolean dirtyAuthors;

    static final class MediaFile {
        final String name;
        final String mime;

        MediaFile(String name, String mime) {
            this.name = name;
            this.mime = mime;
        }
    }

    static final class Entry {
        final String aid;
        final String ownerUid;
        final String authorUid;
        final String handle;
        final String displayName;
        final String caption;
        final long createTimeMs;
        final long seenAtMs;
        long deletedAtMs;
        final boolean isVideo;
        final List<MediaFile> files;

        Entry(String aid, String ownerUid, String authorUid, String handle, String displayName,
              String caption, long createTimeMs, long seenAtMs, long deletedAtMs, boolean isVideo,
              List<MediaFile> files) {
            this.aid = aid;
            this.ownerUid = ownerUid;
            this.authorUid = authorUid;
            this.handle = handle;
            this.displayName = displayName;
            this.caption = caption;
            this.createTimeMs = createTimeMs;
            this.seenAtMs = seenAtMs;
            this.deletedAtMs = deletedAtMs;
            this.isVideo = isVideo;
            this.files = files;
        }
    }

    static final class Person {
        final String uid;
        final String handle;
        final String displayName;
        final long lastSeenMs;

        Person(String uid, String handle, String displayName, long lastSeenMs) {
            this.uid = uid;
            this.handle = handle;
            this.displayName = displayName;
            this.lastSeenMs = lastSeenMs;
        }
    }

    private DeletedStories() {}

    static boolean enabled() {
        return Settings.STORE_DELETED_STORIES.get();
    }

    /** Normalized handles selected by the user (lowercase, without leading @). */
    public static Set<String> selectedHandles() {
        Set<String> handles = new LinkedHashSet<>();
        String raw = Settings.DELETED_STORIES_PEOPLE.get();
        if (raw == null || raw.isEmpty()) return handles;
        for (String token : raw.split("[,\\r\\n]+")) {
            String handle = StreakMessenger.handleOf(token).toLowerCase(Locale.ROOT);
            if (!handle.isEmpty()) handles.add(handle);
        }
        return handles;
    }

    static boolean shouldTrack(String handle) {
        if (!enabled()) return false;
        if (Settings.DELETED_STORIES_ALL.get()) return true;
        if (handle == null || handle.isEmpty()) return false;
        return selectedHandles().contains(handle.toLowerCase(Locale.ROOT));
    }

    /**
     * Observes a stories tray update from Following or Inbox. Called before any sorting early
     * return so deleted story detection works even when {@code Newest stories first} is off.
     */
    public static void observeTray(List<?> items, int scene) {
        if (items == null || items.isEmpty() || !enabled()) return;
        try {
            Context context = Utils.getContext();
            String owner = SignedInUser.id();
            if (context == null || owner == null || owner.isEmpty()) return;
            long now = System.currentTimeMillis();
            boolean saveNeeded = false;
            List<Object[]> toDownload = new ArrayList<>();
            synchronized (LOCK) {
                ensureLoaded(context);
                for (Object item : items) {
                    if (item == null || !"story".equals(Reflect.invoke(item, "getCellType"))) continue;
                    String uid = stringValue(Reflect.invoke(item, "getUid"));
                    if (!isSafeId(uid)) continue;
                    Object collection = Reflect.invoke(item, "getStoryCollection");
                    Object author = Reflect.property(collection, "getAuthor", "author");
                    String handle = handleOfUser(author, uid);
                    String displayName = nameOfUser(author, handle);
                    if (rememberAuthorLocked(uid, handle, displayName, now)) saveNeeded = true;

                    Object userStory = Reflect.invoke(collection, "getUserStory");
                    if (userStory == null
                            || Boolean.TRUE.equals(Reflect.invoke(userStory, "isStoryGuideCard"))
                            || Boolean.TRUE.equals(Reflect.invoke(userStory, "getFakeSelfStoryCollection"))) {
                        continue;
                    }
                    Object postsObj = Reflect.invoke(userStory, "getStories");
                    if (!(postsObj instanceof List<?>)) continue;
                    List<?> posts = new ArrayList<>((List<?>) postsObj);
                    Object totalObj = Reflect.invoke(userStory, "getTotalCount");
                    int totalCount = totalObj instanceof Number ? ((Number) totalObj).intValue() : posts.size();

                    Set<String> presentIds = new HashSet<>();
                    long oldestLoadedMs = Long.MAX_VALUE;
                    for (Object post : posts) {
                        if (post == null) continue;
                        Object postAuthor = Reflect.property(post, "getAuthor", "author");
                        String postHandle = handle.isEmpty() ? handleOfUser(postAuthor, uid) : handle;
                        String postName = displayName.isEmpty() ? nameOfUser(postAuthor, postHandle) : displayName;
                        if (!postHandle.isEmpty() && handle.isEmpty()) {
                            handle = postHandle;
                            displayName = postName;
                            if (rememberAuthorLocked(uid, handle, displayName, now)) saveNeeded = true;
                        }
                        String aid = Reflect.string(post, "getAid", "aid");
                        if (!isSafeId(aid)) continue;
                        presentIds.add(aid);
                        long createdMs = createTimeMs(post);
                        if (createdMs > 0) oldestLoadedMs = Math.min(oldestLoadedMs, createdMs);
                        if (shouldTrack(postHandle) && !entries.containsKey(aid) && IN_FLIGHT.add(aid)) {
                            toDownload.add(new Object[]{post, owner, uid, postHandle, postName, aid, createdMs});
                        }
                    }

                    // Mark previously seen active stories as deleted if this person's refreshed
                    // list no longer includes them while still inside their 24h window.
                    boolean completeList = presentIds.size() >= totalCount;
                    if (!presentIds.isEmpty()) {
                        for (Entry entry : entries.values()) {
                            if (!owner.equals(entry.ownerUid) || !uid.equals(entry.authorUid)) continue;
                            if (entry.deletedAtMs > 0 || presentIds.contains(entry.aid)) continue;
                            if (entry.createTimeMs <= 0 || now - entry.createTimeMs >= STORY_LIFETIME_MS) continue;
                            if (completeList || (oldestLoadedMs != Long.MAX_VALUE && entry.createTimeMs > oldestLoadedMs)) {
                                entry.deletedAtMs = now;
                                saveNeeded = true;
                            }
                        }
                    }
                }
                if (pruneLocked(context, now) || saveNeeded || dirtyAuthors) {
                    saveIndexLocked(context);
                }
            }
            for (Object[] task : toDownload) {
                scheduleDownload(context.getApplicationContext(), task[0], (String) task[1], (String) task[2],
                        (String) task[3], (String) task[4], (String) task[5], (Long) task[6]);
            }
        } catch (Throwable error) {
            Logger.printInfo(() -> "Deleted stories: tray check skipped");
        }
    }

    /** Observes a story model bound in the story viewer. */
    public static void observeStory(Object aweme) {
        if (aweme == null || !enabled()) return;
        try {
            Context context = Utils.getContext();
            String owner = SignedInUser.id();
            if (context == null || owner == null || owner.isEmpty()) return;
            long now = System.currentTimeMillis();
            Object userStory = Reflect.invoke(aweme, "getUserStory");
            List<Object> candidates = new ArrayList<>();
            if (userStory != null) {
                Object list = Reflect.invoke(userStory, "getStories");
                if (list instanceof List<?>) candidates.addAll((List<?>) list);
            }
            if (candidates.isEmpty()) candidates.add(aweme);

            List<Object[]> toDownload = new ArrayList<>();
            boolean saveNeeded = false;
            synchronized (LOCK) {
                ensureLoaded(context);
                for (Object post : candidates) {
                    if (post == null) continue;
                    String aid = Reflect.string(post, "getAid", "aid");
                    if (!isSafeId(aid)) continue;
                    Object author = Reflect.property(post, "getAuthor", "author");
                    String uid = Reflect.string(author, "getUid", "uid");
                    if (!isSafeId(uid)) continue;
                    String handle = handleOfUser(author, uid);
                    String displayName = nameOfUser(author, handle);
                    if (rememberAuthorLocked(uid, handle, displayName, now)) saveNeeded = true;
                    if (shouldTrack(handle) && !entries.containsKey(aid) && IN_FLIGHT.add(aid)) {
                        toDownload.add(new Object[]{post, owner, uid, handle, displayName, aid, createTimeMs(post)});
                    }
                }
                if (saveNeeded || dirtyAuthors) saveIndexLocked(context);
            }
            for (Object[] task : toDownload) {
                scheduleDownload(context.getApplicationContext(), task[0], (String) task[1], (String) task[2],
                        (String) task[3], (String) task[4], (String) task[5], (Long) task[6]);
            }
        } catch (Throwable error) {
            Logger.printInfo(() -> "Deleted stories: viewer check skipped");
        }
    }

    private static void scheduleDownload(Context app, Object aweme, String owner, String authorUid,
                                         String handle, String displayName, String aid, long createdMs) {
        String caption = safeCaption(Reflect.string(aweme, "getDesc", "desc"));
        DOWNLOADER.execute(() -> {
            try {
                File dir = mediaDirFor(app, aid);
                List<String> fileNames = new ArrayList<>();
                List<String> mimes = new ArrayList<>();
                if (!StoryArchiveMedia.downloadStory(app, aweme, dir, fileNames, mimes) || fileNames.isEmpty()) {
                    deleteRecursively(dir);
                    return;
                }
                List<MediaFile> savedFiles = new ArrayList<>();
                boolean isVideo = false;
                for (int i = 0; i < fileNames.size(); i++) {
                    String name = fileNames.get(i);
                    String mime = mimes.get(i);
                    if (isSafeFileName(name)) {
                        savedFiles.add(new MediaFile(name, mime));
                        if ("video/mp4".equals(mime)) isVideo = true;
                    }
                }
                if (savedFiles.isEmpty()) {
                    deleteRecursively(dir);
                    return;
                }
                long now = System.currentTimeMillis();
                synchronized (LOCK) {
                    ensureLoaded(app);
                    if (!entries.containsKey(aid)) {
                        entries.put(aid, new Entry(aid, owner, authorUid, handle, displayName, caption,
                                createdMs, now, 0L, isVideo, savedFiles));
                        pruneLocked(app, now);
                        saveIndexLocked(app);
                    }
                }
            } catch (Throwable error) {
                Logger.printInfo(() -> "Deleted stories: caching failed");
            } finally {
                IN_FLIGHT.remove(aid);
            }
        });
    }

    /** People available in the selector dialog: seen story authors merged with IM contacts. */
    static List<Person> knownPeople(Context context, String owner) {
        Map<String, Person> byHandle = new LinkedHashMap<>();
        synchronized (LOCK) {
            ensureLoaded(context);
            for (Person person : seenAuthors.values()) {
                if (person.handle != null && !person.handle.isEmpty()) {
                    byHandle.put(person.handle.toLowerCase(Locale.ROOT), person);
                }
            }
        }
        if (owner != null && !owner.isEmpty()) {
            for (StreakContacts.Friend friend : StreakContacts.friends(context, owner)) {
                String key = friend.handle.toLowerCase(Locale.ROOT);
                if (!byHandle.containsKey(key)) {
                    byHandle.put(key, new Person("", key, friend.name, friend.updated));
                }
            }
        }
        List<Person> list = new ArrayList<>(byHandle.values());
        Collections.sort(list, (a, b) -> {
            int cmp = Long.compare(b.lastSeenMs, a.lastSeenMs);
            return cmp != 0 ? cmp : String.CASE_INSENSITIVE_ORDER.compare(a.displayName, b.displayName);
        });
        return list;
    }

    static List<Entry> entriesForOwner(Context context, String owner, boolean deletedOnly) {
        List<Entry> result = new ArrayList<>();
        synchronized (LOCK) {
            ensureLoaded(context);
            for (Entry entry : entries.values()) {
                if (owner != null && !owner.equals(entry.ownerUid)) continue;
                if (deletedOnly && entry.deletedAtMs <= 0) continue;
                result.add(entry);
            }
        }
        Collections.sort(result, (a, b) -> {
            int del = Long.compare(b.deletedAtMs, a.deletedAtMs);
            return del != 0 ? del : Long.compare(b.seenAtMs, a.seenAtMs);
        });
        return result;
    }

    static int[] counts(Context context) {
        String owner = SignedInUser.id();
        int deleted = 0;
        int cached = 0;
        synchronized (LOCK) {
            ensureLoaded(context);
            for (Entry entry : entries.values()) {
                if (owner != null && !owner.equals(entry.ownerUid)) continue;
                if (entry.deletedAtMs > 0) deleted++;
                cached++;
            }
        }
        return new int[]{deleted, cached};
    }

    public static String statusLine(Context context) {
        if (!enabled()) return null;
        if (!Settings.DELETED_STORIES_ALL.get() && selectedHandles().isEmpty()) {
            return L10n.t(context, "Choose who to store below to start.");
        }
        int[] stats = counts(context);
        return L10n.f(context, "Deleted: %1$d · Cached: %2$d", stats[0], stats[1]);
    }

    public static String peopleNote(Context context, String raw) {
        Set<String> handles = new LinkedHashSet<>();
        if (raw != null) {
            for (String token : raw.split("[,\\r\\n]+")) {
                String handle = StreakMessenger.handleOf(token).toLowerCase(Locale.ROOT);
                if (!handle.isEmpty()) handles.add(handle);
            }
        }
        if (handles.isEmpty()) return null;
        return L10n.quantity(context, handles.size(), "Storing stories from 1 person.",
                "Storing stories from %1$d people.");
    }

    static boolean exportEntry(Context context, Entry entry) {
        if (context == null || entry == null || !isSafeId(entry.aid)) return false;
        File dir = mediaDirFor(context, entry.aid);
        boolean allOk = !entry.files.isEmpty();
        for (int i = 0; i < entry.files.size(); i++) {
            MediaFile mf = entry.files.get(i);
            if (!isSafeFileName(mf.name)) continue;
            File file = new File(dir, mf.name);
            String ext = mf.name.contains(".") ? mf.name.substring(mf.name.lastIndexOf('.')) : (entry.isVideo ? ".mp4" : ".jpg");
            String safeHandle = entry.handle.replaceAll("[^A-Za-z0-9._-]", "");
            if (safeHandle.isEmpty()) safeHandle = "story";
            String exportName = "deleted_" + safeHandle + "_" + entry.aid + (entry.files.size() > 1 ? "_" + (i + 1) : "") + ext;
            boolean isVideo = "video/mp4".equals(mf.mime);
            if (!StoryArchiveMedia.exportToGallery(context, file, exportName, mf.mime, isVideo, entry.createTimeMs)) {
                allOk = false;
            }
        }
        return allOk;
    }

    static void removeEntry(Context context, String aid) {
        if (!isSafeId(aid)) return;
        synchronized (LOCK) {
            ensureLoaded(context);
            entries.remove(aid);
            deleteRecursively(mediaDirFor(context, aid));
            saveIndexLocked(context);
        }
    }

    static int clear(Context context, String owner, boolean deletedOnly) {
        int removed = 0;
        synchronized (LOCK) {
            ensureLoaded(context);
            Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Entry entry = it.next().getValue();
                if (owner != null && !owner.equals(entry.ownerUid)) continue;
                if (deletedOnly && entry.deletedAtMs <= 0) continue;
                deleteRecursively(mediaDirFor(context, entry.aid));
                it.remove();
                removed++;
            }
            saveIndexLocked(context);
        }
        return removed;
    }

    static String updateSelectedPeople(String original, List<Person> people, Set<String> selected) {
        Set<String> listed = new HashSet<>();
        for (Person person : people) {
            if (!person.handle.isEmpty()) listed.add(person.handle.toLowerCase(Locale.ROOT));
        }
        Map<String, String> kept = new LinkedHashMap<>();
        if (original != null) {
            for (String token : original.split("[,\\r\\n]+")) {
                String handle = StreakMessenger.handleOf(token).toLowerCase(Locale.ROOT);
                if (!handle.isEmpty() && (!listed.contains(handle) || selected.contains(handle))) {
                    kept.put(handle, "@" + handle);
                }
            }
        }
        for (Person person : people) {
            String key = person.handle.toLowerCase(Locale.ROOT);
            if (!key.isEmpty() && selected.contains(key) && !kept.containsKey(key)) {
                kept.put(key, "@" + key);
            }
        }
        return TextUtils.join(", ", kept.values());
    }

    private static boolean rememberAuthorLocked(String uid, String handle, String displayName, long now) {
        if (handle == null || handle.isEmpty()) return false;
        String key = handle.toLowerCase(Locale.ROOT);
        Person previous = seenAuthors.get(key);
        if (previous != null && now - previous.lastSeenMs < 60 * 60 * 1000L
                && previous.displayName.equals(displayName)) {
            return false;
        }
        seenAuthors.put(key, new Person(uid, key, displayName == null || displayName.isEmpty() ? key : displayName, now));
        while (seenAuthors.size() > MAX_AUTHORS) {
            Iterator<String> it = seenAuthors.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        dirtyAuthors = true;
        return true;
    }

    private static boolean pruneLocked(Context context, long now) {
        boolean changed = false;
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            if (entry.deletedAtMs <= 0 && entry.createTimeMs > 0
                    && now - entry.createTimeMs > STORY_LIFETIME_MS + 60 * 60 * 1000L) {
                deleteRecursively(mediaDirFor(context, entry.aid));
                it.remove();
                changed = true;
            }
        }
        while (entries.size() > MAX_STORIES || totalBytes(context) > MAX_BYTES) {
            Entry victim = oldestVictimLocked();
            if (victim == null) break;
            deleteRecursively(mediaDirFor(context, victim.aid));
            entries.remove(victim.aid);
            changed = true;
        }
        return changed;
    }

    private static Entry oldestVictimLocked() {
        Entry nonDeleted = null;
        Entry deleted = null;
        for (Entry entry : entries.values()) {
            if (entry.deletedAtMs <= 0) {
                if (nonDeleted == null || entry.seenAtMs < nonDeleted.seenAtMs) nonDeleted = entry;
            } else if (deleted == null || entry.deletedAtMs < deleted.deletedAtMs) {
                deleted = entry;
            }
        }
        return nonDeleted != null ? nonDeleted : deleted;
    }

    private static long totalBytes(Context context) {
        File mediaRoot = new File(baseDir(context), MEDIA_DIR_NAME);
        return folderSize(mediaRoot);
    }

    private static long folderSize(File file) {
        if (file == null || !file.exists()) return 0L;
        if (file.isFile()) return file.length();
        File[] children = file.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) total += folderSize(child);
        return total;
    }

    private static void ensureLoaded(Context context) {
        if (entries != null) return;
        entries = new LinkedHashMap<>();
        seenAuthors = new LinkedHashMap<>();
        File index = new File(baseDir(context), INDEX_FILE);
        if (!index.isFile()) return;
        try {
            JSONObject root = new JSONObject(readText(index));
            JSONArray stored = root.optJSONArray("entries");
            if (stored != null) {
                for (int i = 0; i < stored.length(); i++) {
                    JSONObject obj = stored.optJSONObject(i);
                    if (obj == null) continue;
                    String aid = obj.optString("aid", "");
                    if (!isSafeId(aid)) continue;
                    JSONArray filesJson = obj.optJSONArray("files");
                    List<MediaFile> files = new ArrayList<>();
                    if (filesJson != null) {
                        for (int j = 0; j < filesJson.length(); j++) {
                            JSONObject f = filesJson.optJSONObject(j);
                            if (f == null) continue;
                            String name = f.optString("name", "");
                            if (isSafeFileName(name)) files.add(new MediaFile(name, f.optString("mime", "image/jpeg")));
                        }
                    }
                    if (files.isEmpty()) continue;
                    entries.put(aid, new Entry(aid, obj.optString("owner", ""), obj.optString("authorUid", ""),
                            obj.optString("handle", ""), obj.optString("name", ""), obj.optString("caption", ""),
                            obj.optLong("createdAt", 0L), obj.optLong("seenAt", 0L), obj.optLong("deletedAt", 0L),
                            obj.optBoolean("video", false), files));
                }
            }
            JSONArray authors = root.optJSONArray("authors");
            if (authors != null) {
                for (int i = 0; i < authors.length(); i++) {
                    JSONObject obj = authors.optJSONObject(i);
                    if (obj == null) continue;
                    String handle = obj.optString("handle", "").toLowerCase(Locale.ROOT);
                    if (handle.isEmpty()) continue;
                    seenAuthors.put(handle, new Person(obj.optString("uid", ""), handle,
                            obj.optString("name", handle), obj.optLong("at", 0L)));
                }
            }
        } catch (JSONException | IOException error) {
            entries.clear();
            seenAuthors.clear();
        }
    }

    private static void saveIndexLocked(Context context) {
        File dir = baseDir(context);
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        try {
            JSONArray stored = new JSONArray();
            for (Entry entry : entries.values()) {
                JSONArray filesJson = new JSONArray();
                for (MediaFile mf : entry.files) {
                    filesJson.put(new JSONObject().put("name", mf.name).put("mime", mf.mime));
                }
                stored.put(new JSONObject()
                        .put("aid", entry.aid)
                        .put("owner", entry.ownerUid)
                        .put("authorUid", entry.authorUid)
                        .put("handle", entry.handle)
                        .put("name", entry.displayName)
                        .put("caption", entry.caption)
                        .put("createdAt", entry.createTimeMs)
                        .put("seenAt", entry.seenAtMs)
                        .put("deletedAt", entry.deletedAtMs)
                        .put("video", entry.isVideo)
                        .put("files", filesJson));
            }
            JSONArray authors = new JSONArray();
            for (Person person : seenAuthors.values()) {
                authors.put(new JSONObject()
                        .put("uid", person.uid)
                        .put("handle", person.handle)
                        .put("name", person.displayName)
                        .put("at", person.lastSeenMs));
            }
            JSONObject root = new JSONObject().put("entries", stored).put("authors", authors);
            File target = new File(dir, INDEX_FILE);
            File temp = new File(dir, INDEX_FILE + ".tmp");
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(root.toString().getBytes("UTF-8"));
            }
            if (!temp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                //noinspection ResultOfMethodCallIgnored
                temp.renameTo(target);
            }
            dirtyAuthors = false;
        } catch (JSONException | IOException error) {
            Logger.printInfo(() -> "Deleted stories: could not save index");
        }
    }

    private static File baseDir(Context context) {
        return new File(context.getFilesDir(), DIR_NAME);
    }

    private static File mediaDirFor(Context context, String aid) {
        return new File(new File(baseDir(context), MEDIA_DIR_NAME), aid);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static boolean isSafeId(String value) {
        return value != null && value.matches("[0-9]{1,30}");
    }

    private static boolean isSafeFileName(String value) {
        return value != null && value.matches("[A-Za-z0-9._-]{1,80}") && !value.contains("..");
    }

    private static long createTimeMs(Object aweme) {
        Object value = Reflect.property(aweme, "getCreateTime", "createTime");
        if (!(value instanceof Number)) return 0L;
        long time = ((Number) value).longValue();
        if (time <= 0L) return 0L;
        return time < 100_000_000_000L ? time * 1000L : time;
    }

    private static String handleOfUser(Object author, String fallbackUid) {
        String unique = Reflect.string(author, "getUniqueId", "uniqueId");
        if (unique != null && !unique.isEmpty()) return unique.toLowerCase(Locale.ROOT);
        String shortId = Reflect.string(author, "getShortId", "shortId");
        if (shortId != null && !shortId.isEmpty()) return shortId.toLowerCase(Locale.ROOT);
        return "";
    }

    private static String nameOfUser(Object author, String fallbackHandle) {
        String nick = Reflect.string(author, "getNickname", "nickname");
        if (nick != null && !nick.isEmpty()) return nick;
        return fallbackHandle == null ? "" : fallbackHandle;
    }

    private static String safeCaption(String caption) {
        if (caption == null) return "";
        String trimmed = caption.trim();
        return trimmed.length() > 160 ? trimmed.substring(0, 160) : trimmed;
    }

    private static String stringValue(Object value) {
        return value instanceof String ? (String) value : "";
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int length;
            while ((length = in.read(buffer)) > 0) out.write(buffer, 0, length);
            return out.toString("UTF-8");
        }
    }
}
