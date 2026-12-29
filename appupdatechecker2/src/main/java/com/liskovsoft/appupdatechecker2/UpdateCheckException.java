package com.liskovsoft.appupdatechecker2;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * An update check that failed, with each URL it tried and what came back from it: what a report of the failure needs (the app's
 * diagnostics), where the error alone told the last URL's exception and nothing of the server's answer. Its cause is the last try's
 * error.
 */
public class UpdateCheckException extends Exception {
    /**
     * The update manifest (the JSON of the versions): not downloaded, not JSON, or not a manifest
     */
    public static final String STAGE_MANIFEST = "manifest";
    /**
     * The apk of the newer version the manifest named: not downloaded, or not an update of the app
     */
    public static final String STAGE_APK = "apk";
    /**
     * The apk downloaded, not given to the installer: no room for its copies (see InstallSpace). Or its install by the app itself failed
     * (see SessionInstaller).
     */
    public static final String STAGE_INSTALL = "install";
    /**
     * Of a body that wasn't what was asked for (see Try#bodyStart): enough for a page's title or a server's error
     */
    public static final int BODY_START_CHARS = 200;
    private final String mStage;
    private final List<Try> mTries;
    @Nullable
    private final String mVersionName;

    /**
     * One URL tried
     */
    public static final class Try {
        public final String url;
        /**
         * Of the server it ended at, which answered or failed: after a redirect it isn't the URL's (see DownloadManager#getHost). Null
         * when no request was made.
         */
        @Nullable
        public final String host;
        /**
         * From the request to the end of the body, or to the error
         */
        public final long durationMs;
        /**
         * Of the server's answer, -1 when none came
         */
        public final int httpCode;
        @Nullable
        public final String contentType;
        /**
         * Of the body read, -1 when none was
         */
        public final long bytes;
        /**
         * The start of a body that wasn't what was asked for (e.g. a captive portal's page): null for one that was, or when none was read
         */
        @Nullable
        public final String bodyStart;
        /**
         * Why it failed, null for a try that got what it asked for
         */
        @Nullable
        public final Throwable error;

        public Try(String url, long durationMs, int httpCode, @Nullable String contentType, long bytes, @Nullable String bodyStart,
                   @Nullable Throwable error) {
            this(url, null, durationMs, httpCode, contentType, bytes, bodyStart, error);
        }

        public Try(String url, @Nullable String host, long durationMs, int httpCode, @Nullable String contentType, long bytes,
                   @Nullable String bodyStart, @Nullable Throwable error) {
            this.url = url;
            this.host = host;
            this.durationMs = durationMs;
            this.httpCode = httpCode;
            this.contentType = contentType;
            this.bytes = bytes;
            this.bodyStart = bodyStart;
            this.error = error;
        }

        /**
         * The same try, failed after all: e.g. a manifest downloaded whole that isn't one
         */
        public Try withError(Throwable error, @Nullable String bodyStart) {
            return new Try(url, host, durationMs, httpCode, contentType, bytes, bodyStart, error);
        }
    }

    /**
     * Caused by the last try's error
     *
     * @param versionName of the apk downloaded (STAGE_APK), null when not known
     */
    public UpdateCheckException(String stage, String message, List<Try> tries, @Nullable String versionName) {
        this(stage, message, tries, versionName, lastError(tries));
    }

    public UpdateCheckException(String stage, String message, List<Try> tries, @Nullable String versionName, @Nullable Throwable cause) {
        super(message, cause);
        mStage = stage;
        mTries = Collections.unmodifiableList(new ArrayList<>(tries));
        mVersionName = versionName;
    }

    /**
     * STAGE_MANIFEST, STAGE_APK or STAGE_INSTALL
     */
    public String getStage() {
        return mStage;
    }

    /**
     * In the order tried
     */
    public List<Try> getTries() {
        return mTries;
    }

    @Nullable
    public String getVersionName() {
        return mVersionName;
    }

    /**
     * The first {@link #BODY_START_CHARS} of a body, its runs of white space as one: null for none
     */
    @Nullable
    public static String bodyStart(@Nullable String body) {
        if (body == null) {
            return null;
        }

        String text = body.replaceAll("\\s+", " ").trim();

        return text.length() > BODY_START_CHARS ? text.substring(0, BODY_START_CHARS) + "…" : text;
    }

    @Nullable
    private static Throwable lastError(List<Try> tries) {
        for (int i = tries.size() - 1; i >= 0; i--) {
            if (tries.get(i).error != null) {
                return tries.get(i).error;
            }
        }

        return null;
    }
}
