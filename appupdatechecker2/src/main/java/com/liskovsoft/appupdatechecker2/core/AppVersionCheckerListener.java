package com.liskovsoft.appupdatechecker2.core;

import android.net.Uri;

import java.util.List;
import java.util.Map;

public interface AppVersionCheckerListener {
	/**
	 * @param changelog the changes of every version newer than the installed one in one list, the newest version's first
	 * @param changelogByVersion the same changes, each version's apart under its name, the newest first
	 */
	void onChangelogReceived(boolean isLatestVersion, String latestVersionName, int latestVersionNumber, List<String> changelog,
			Map<String, List<String>> changelogByVersion, Uri[] downloadUris);
	void onCheckError(Exception e);
	void processDownloadUrls(Uri[] downloadUrls);
}
