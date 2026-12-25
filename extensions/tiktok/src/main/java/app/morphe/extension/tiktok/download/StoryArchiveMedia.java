/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 */
package app.morphe.extension.tiktok.download;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.tiktok.blockauthor.Reflect;

/**
 * Bridges private story caching and gallery export for {@code DeletedStories}, reusing
 * Hushfeed's existing safe media fetcher, validator and MediaStore publisher.
 */
public final class StoryArchiveMedia {
    private static final long MAX_STORY_CACHE_BYTES = 80L * 1024 * 1024;

    private StoryArchiveMedia() {}

    /**
     * Downloads one story Aweme's video or photos into {@code destDir}.
     * Checks {@link SaveNetwork#allowed()} before opening any connection.
     */
    public static boolean downloadStory(Context app, Object aweme, File destDir,
                                        List<String> outFileNames, List<String> outMimes) {
        if (app == null || aweme == null || destDir == null || !SaveNetwork.allowed()) return false;
        if (!destDir.isDirectory() && !destDir.mkdirs()) return false;
        try {
            List<List<String>> clips = SlideshowVideo.clips(aweme);
            List<List<String>> photos = OriginalPhotos.sources(aweme, clips);
            if (!photos.isEmpty()) {
                return downloadPhotos(app, destDir, photos, clips, outFileNames, outMimes);
            }
            Object video = Reflect.property(aweme, "getVideo", "video");
            StoryDownloads.VideoSource source = StoryDownloads.videoSource(video);
            if (source.urls.isEmpty()) return false;
            MediaBudget.checkDiskSpace(destDir, -1L);
            File temp = MediaCache.createTempFile(app, "dst-", ".mp4");
            try {
                RemoteMedia.fetch(source.urls, temp, RemoteMedia.Kind.VIDEO);
                if (temp.length() <= 0 || temp.length() > MAX_STORY_CACHE_BYTES) return false;
                PlayableVideo.check(temp);
                String name = "story.mp4";
                File target = new File(destDir, name);
                if (!moveFile(temp, target)) return false;
                outFileNames.add(name);
                outMimes.add("video/mp4");
                return true;
            } finally {
                MediaCache.delete(temp);
            }
        } catch (IOException | RuntimeException failure) {
            Logger.printInfo(() -> "Deleted stories: could not cache story media");
            return false;
        }
    }

    private static boolean downloadPhotos(Context app, File destDir, List<List<String>> photos,
                                          List<List<String>> clips, List<String> outFileNames,
                                          List<String> outMimes) throws IOException {
        boolean any = false;
        for (int i = 0; i < photos.size(); i++) {
            if (!SaveNetwork.allowed()) break;
            MediaBudget.checkDiskSpace(destDir, -1L);
            if (i < clips.size() && !clips.get(i).isEmpty()) {
                File temp = MediaCache.createTempFile(app, "dst-clip-", ".mp4");
                try {
                    RemoteMedia.fetch(clips.get(i), temp, RemoteMedia.Kind.VIDEO);
                    if (temp.length() <= 0 || temp.length() > MAX_STORY_CACHE_BYTES) continue;
                    PlayableVideo.check(temp);
                    String name = "slide_" + (i + 1) + ".mp4";
                    if (moveFile(temp, new File(destDir, name))) {
                        outFileNames.add(name);
                        outMimes.add("video/mp4");
                        any = true;
                    }
                } finally {
                    MediaCache.delete(temp);
                }
                continue;
            }
            if (photos.get(i).isEmpty()) continue;
            File temp = MediaCache.createTempFile(app, "dst-img-", ".tmp");
            try {
                String detected = RemoteMedia.fetch(photos.get(i), temp, RemoteMedia.Kind.IMAGE);
                String ext = PhotoToJpeg.convert(app, temp, detected);
                if (temp.length() <= 0 || temp.length() > MAX_STORY_CACHE_BYTES) continue;
                String safeExt = ("jpg".equals(ext) || "png".equals(ext) || "webp".equals(ext)) ? ext : "jpg";
                String name = "slide_" + (i + 1) + "." + safeExt;
                String mime = "jpg".equals(safeExt) ? "image/jpeg" : "image/" + safeExt;
                if (moveFile(temp, new File(destDir, name))) {
                    outFileNames.add(name);
                    outMimes.add(mime);
                    any = true;
                }
            } finally {
                MediaCache.delete(temp);
            }
        }
        return any;
    }

    /** Copies a privately cached story file into the user's configured Hushfeed download folder. */
    public static boolean exportToGallery(Context context, File file, String displayName,
                                          String mime, boolean isVideo, long postedMillis) {
        if (context == null || file == null || !file.isFile()) return false;
        File temp = null;
        try {
            Context app = context.getApplicationContext();
            temp = MediaCache.createTempFile(app, "dst-exp-", isVideo ? ".mp4" : ".tmp");
            copyFile(file, temp);
            String folder = isVideo ? DownloadsPatch.getVideoDownloadPath() : DownloadsPatch.getPhotoDownloadPath();
            MediaFileWriter.Saved saved = MediaDates.publish(app, temp, displayName, mime, folder, isVideo, postedMillis);
            return saved != null;
        } catch (IOException | RuntimeException failure) {
            Logger.printException(() -> "Deleted stories: gallery export failed", failure);
            return false;
        } finally {
            if (temp != null) MediaCache.delete(temp);
        }
    }

    private static boolean moveFile(File source, File target) throws IOException {
        if (target.exists()) //noinspection ResultOfMethodCallIgnored
            target.delete();
        if (source.renameTo(target)) return true;
        copyFile(source, target);
        return target.isFile() && target.length() == source.length();
    }

    private static void copyFile(File source, File target) throws IOException {
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
    }
}
