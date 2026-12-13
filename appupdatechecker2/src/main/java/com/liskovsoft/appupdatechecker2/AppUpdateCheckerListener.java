package com.liskovsoft.appupdatechecker2;

import java.util.List;
import java.util.Map;

public interface AppUpdateCheckerListener {
    String UPDATE_CHECK_DISABLED = "Update check disabled";
    String LATEST_VERSION = "Latest version";
    /**
     * Callback fired when update is found and apk is downloaded and ready to install.
     * @param changelog items what is changed: of every version newer than the installed one, in one list
     */
    void onUpdateFound(String versionName, List<String> changelog, String apkPath);

    /**
     * The one the checker calls: {@link #onUpdateFound(String, List, String)} with each version's changes apart as well. A listener
     * that doesn't override it gets the changes in one list only.
     * @param changelogByVersion the changes of {@code changelog}, each version's under its name, the newest first (a version
     *                           without changes isn't in it)
     */
    default void onUpdateFound(String versionName, List<String> changelog, Map<String, List<String>> changelogByVersion,
                               String apkPath) {
        onUpdateFound(versionName, changelog, apkPath);
    }

    void onUpdateError(Exception error);
}
