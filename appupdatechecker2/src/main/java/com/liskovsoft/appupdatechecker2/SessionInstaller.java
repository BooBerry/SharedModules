package com.liskovsoft.appupdatechecker2;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import com.liskovsoft.sharedutils.mylogger.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Installs the update in an install session of the app's own: the system's installer only asks the user to confirm it, where
 * Helpers#installPackage has it do the whole install.<br/>
 * For Android 14 and an app installed by a store or an updater that asked to be its update owner
 * (PackageInstaller.SessionParams#setRequestUpdateOwnership). The system then has the user confirm an update by anyone else, and asks
 * whoever made the session to show that: for an apk opened in the system's installer, the installer itself. Android 14's first one
 * shows it from a receiver without FLAG_ACTIVITY_NEW_TASK (EventResultPersister#onEventReceived) and crashes, each time, so the app
 * can't be updated: "Unable to start receiver com.android.packageinstaller.InstallEventReceiver" (three times or more on a Chromecast
 * HD, UTTA.260813.002, 2026-12-18; its log doesn't say for which app). In a session of the app's, the app is asked and shows it
 * right.<br/>
 * Once updated by the app, it has no update owner any more, and the next update is installed as usual.
 */
final class SessionInstaller {
    private static final String TAG = SessionInstaller.class.getSimpleName();
    private static final String ACTION_STATUS = "com.liskovsoft.appupdatechecker2.INSTALL_STATUS";
    private static final String APK_NAME = "update.apk";
    private static final int BUFFER_BYTES = 256 * 1024;
    /**
     * The start of the status message when the user said no, or a newer session took this one's place (PackageManager
     * #INSTALL_FAILED_ABORTED). STATUS_FAILURE_ABORTED alone is also an apk the system's verifier refused.
     */
    private static final String MESSAGE_ABORTED = "INSTALL_FAILED_ABORTED";
    /**
     * From an install's start to its commit: its session isn't given up meanwhile, by another Install update or a check of the storage
     */
    private static final AtomicBoolean sIsCopying = new AtomicBoolean();

    private SessionInstaller() {
    }

    /**
     * The system's installer may crash on the update (see the class). Only Android 14's: 15's has the flag.
     */
    static boolean isNeeded(Context context) {
        if (Build.VERSION.SDK_INT == 34) {
            try {
                // The owner is visible to the app it owns, no <queries> needed
                return context.getPackageManager().getInstallSourceInfo(context.getPackageName()).getUpdateOwnerPackageName() != null;
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                Log.e(TAG, "Can't get the update owner: " + e);
            }
        }

        return false;
    }

    /**
     * Copies the apk into a session and commits it, off the caller's thread. The system then has the app show its confirmation, and
     * kills the app as it's updated. Nothing while another install is copying.
     *
     * @param onError on the main thread. Not for an install the user said no to.
     */
    static void install(Context context, File apk, Consumer<Exception> onError) {
        if (!sIsCopying.compareAndSet(false, true)) {
            return;
        }

        AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
            try {
                commit(context, apk, onError);
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "Can't install " + apk + ": " + e);
                new Handler(Looper.getMainLooper()).post(() -> onError.accept(e));
            } finally {
                sIsCopying.set(false);
            }
        });
    }

    /**
     * Gives up the install that was never confirmed, e.g. its confirmation left with Home: its session keeps its copy of the apk for
     * days, which a check of the storage would count as used (see InstallSpace) and refuse the next try for
     */
    @WorkerThread
    static void dropUnconfirmed(Context context) {
        if (Build.VERSION.SDK_INT != 34 || sIsCopying.get()) {
            return;
        }

        synchronized (SessionInstaller.class) {
            // One that began meanwhile waits for the lock, and drops them itself
            if (!sIsCopying.get()) {
                try {
                    abandonAll(context.getPackageManager().getPackageInstaller());
                } catch (RuntimeException e) {
                    Log.e(TAG, "Can't drop the unconfirmed install: " + e);
                }
            }
        }
    }

    private static void abandonAll(PackageInstaller installer) {
        for (PackageInstaller.SessionInfo session : installer.getMySessions()) {
            abandon(installer, session.getSessionId());
        }
    }

    @WorkerThread
    private static synchronized void commit(Context context, File apk, Consumer<Exception> onError) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();

        abandonAll(installer);

        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(apk.length());

        int sessionId = installer.createSession(params);
        StatusReceiver receiver = new StatusReceiver(context, sessionId, onError);

        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            write(apk, session);
            ContextCompat.registerReceiver(context, receiver, new IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED);
            receiver.mIsRegistered = true;
            session.commit(createStatusSender(context, sessionId));
        } catch (IOException | RuntimeException e) {
            receiver.unregister();
            abandon(installer, sessionId);
            throw e;
        }
    }

    private static void write(File apk, PackageInstaller.Session session) throws IOException {
        try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite(APK_NAME, 0, apk.length())) {
            byte[] buffer = new byte[BUFFER_BYTES];
            int count;

            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }

            session.fsync(out);
        }
    }

    /**
     * Mutable: the system adds the status to its intent
     */
    private static IntentSender createStatusSender(Context context, int sessionId) {
        Intent intent = new Intent(ACTION_STATUS).setPackage(context.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);

        return PendingIntent.getBroadcast(context, sessionId, intent, flags).getIntentSender();
    }

    private static void abandon(PackageInstaller installer, int sessionId) {
        try {
            installer.abandonSession(sessionId);
        } catch (RuntimeException e) { // SecurityException: it's gone already
            Log.d(TAG, "Can't abandon the session " + sessionId + ": " + e);
        }
    }

    /**
     * What the system says of the session, till its end
     */
    private static final class StatusReceiver extends BroadcastReceiver {
        private final Context mContext;
        private final int mSessionId;
        private final Consumer<Exception> mOnError;
        private volatile boolean mIsRegistered;

        StatusReceiver(Context context, int sessionId, Consumer<Exception> onError) {
            mContext = context;
            mSessionId = sessionId;
            mOnError = onError;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != mSessionId) {
                return;
            }

            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);

            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                confirm(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent.class));
                return;
            }

            unregister();

            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            boolean isAborted = message != null && message.startsWith(MESSAGE_ABORTED);

            if (status != PackageInstaller.STATUS_SUCCESS && !isAborted) {
                mOnError.accept(new IllegalStateException(message != null ? message : "Install status " + status));
            }
        }

        /**
         * The system's question, e.g. "Update this app from Electric Eel?": what its own installer crashes on (see the class)
         */
        private void confirm(Intent confirmation) {
            try {
                if (confirmation == null) {
                    throw new IllegalStateException("No confirmation to show");
                }

                // In a fresh task: the same intent as the last one's only brings that one's task back (see Helpers#installPackage)
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                mContext.startActivity(confirmation);
            } catch (RuntimeException e) { // e.g. an ActivityNotFoundException
                unregister();
                abandon(mContext.getPackageManager().getPackageInstaller(), mSessionId);
                mOnError.accept(e);
            }
        }

        void unregister() {
            if (mIsRegistered) {
                mIsRegistered = false;
                mContext.unregisterReceiver(this);
            }
        }
    }
}
