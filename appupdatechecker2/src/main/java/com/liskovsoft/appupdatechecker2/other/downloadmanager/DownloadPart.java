package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What a download that was cut left in its file, noted in a file beside it (the file's name and ".part"): the URL, the size of the
 * whole file, what tells the server's file from another one (its ETag or its date), and the ranges that aren't read yet. The next
 * try of the same URL asks for those ranges only (see DownloadManager#resumePart), each with an If-Range of that validator: a server
 * whose file changed answers with the whole of it, and the download begins again. electriceel F5D7BVNY #29, #42: an apk from
 * github.com cut at 1.0-2.4 MB after a minute at 16-21 KB/s, four times in four days, each try from zero.
 * <p>
 * One part at a time, of one URL: a download of another URL to the same file drops the note first (see #delete), then writes.
 */
final class DownloadPart {
    private static final String SUFFIX = ".part";
    private static final String VERSION = "1";
    final String url;
    final long totalBytes;
    final String validator;
    /**
     * Each a start and an end (exclusive), in the file's order, none over another
     */
    final List<long[]> rest;

    private DownloadPart(String url, long totalBytes, String validator, List<long[]> rest) {
        this.url = url;
        this.totalBytes = totalBytes;
        this.validator = validator;
        this.rest = rest;
    }

    /**
     * What a server's answer tells its file by, for an If-Range: its ETag when that's a strong one, else its date. Null with
     * neither: nothing would tell a changed file, and no part is kept.
     */
    @Nullable
    static String pickValidator(@Nullable String etag, @Nullable String lastModified) {
        if (etag != null && !etag.trim().isEmpty() && !etag.trim().startsWith("W/")) {
            return etag.trim();
        }

        return lastModified != null && !lastModified.trim().isEmpty() ? lastModified.trim() : null;
    }

    static File noteOf(File file) {
        return new File(file.getPath() + SUFFIX);
    }

    /**
     * Notes what the file has of the download. Not when there's nothing to go on from (none of it is read, or all of it), or
     * nothing to tell the server's file by.
     *
     * @param rest the ranges not read yet (start, end exclusive), in the file's order
     * @return whether the part is kept: when it isn't, the file is the caller's to delete
     */
    static boolean save(File file, String url, long totalBytes, @Nullable String validator, List<long[]> rest) {
        DownloadPart part = validator != null && url != null ? new DownloadPart(url, totalBytes, validator, rest) : null;

        if (part == null || !part.isValidFor(file)) {
            delete(file);
            return false;
        }

        StringBuilder note = new StringBuilder();
        note.append(VERSION).append('\n').append(url).append('\n').append(totalBytes).append('\n').append(validator).append('\n');

        for (long[] range : rest) {
            note.append(range[0]).append('-').append(range[1]).append('\n');
        }

        // Not java.nio.file: Android 7 doesn't have it
        try (OutputStream out = new FileOutputStream(noteOf(file))) {
            out.write(note.toString().getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException | RuntimeException e) {
            delete(file);
            return false;
        }
    }

    /**
     * The part kept in the file, null for none: no note, one that can't be read, or one the file doesn't go with
     */
    @Nullable
    static DownloadPart load(File file) {
        File note = noteOf(file);

        if (!note.isFile()) {
            return null;
        }

        List<String> lines = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(note), StandardCharsets.UTF_8))) {
            String read;

            while ((read = reader.readLine()) != null) {
                lines.add(read);
            }

            if (lines.size() < 5 || !VERSION.equals(lines.get(0))) {
                return null;
            }

            List<long[]> rest = new ArrayList<>();

            for (String line : lines.subList(4, lines.size())) {
                int dash = line.indexOf('-');

                if (line.isEmpty()) {
                    continue;
                }

                rest.add(new long[]{Long.parseLong(line.substring(0, dash)), Long.parseLong(line.substring(dash + 1))});
            }

            DownloadPart part = new DownloadPart(lines.get(1), Long.parseLong(lines.get(2)), lines.get(3),
                    Collections.unmodifiableList(rest));

            return part.isValidFor(file) ? part : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The file's note is dropped: what the file has from here on is another download's
     */
    static void delete(File file) {
        noteOf(file).delete();
    }

    /**
     * Of the whole file, what the part has
     */
    long getKeptBytes() {
        long restBytes = 0;

        for (long[] range : rest) {
            restBytes += range[1] - range[0];
        }

        return totalBytes - restBytes;
    }

    /**
     * What the file holds on the disk, for the room a download to it needs: with a part, its bytes read (see #getKeptBytes), not its
     * length, which counts the holes between the ranges read (see RangeDownloader). Else its length, 0 for no file.
     */
    static long getHeldBytes(File file) {
        DownloadPart part = load(file);

        return part != null ? part.getKeptBytes() : file.length();
    }

    /**
     * Something to go on from, and a file that has it: ranges in order within the file's size, with bytes read before or between
     * them, and the file as long as where the first one begins
     */
    private boolean isValidFor(File file) {
        if (url.isEmpty() || validator.isEmpty() || url.indexOf('\n') >= 0 || validator.indexOf('\n') >= 0 || totalBytes <= 0
                || rest.isEmpty()) {
            return false;
        }

        long last = 0;

        for (long[] range : rest) {
            if (range[0] < last || range[1] <= range[0] || range[1] > totalBytes) {
                return false;
            }

            last = range[1];
        }

        return getKeptBytes() > 0 && file.isFile() && file.length() >= rest.get(0)[0] && file.length() <= totalBytes;
    }
}
