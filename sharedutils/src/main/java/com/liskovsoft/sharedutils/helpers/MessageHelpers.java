package com.liskovsoft.sharedutils.helpers;

import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.R;

public class MessageHelpers {
    private static final int MAX_LEN = 300;
    private static final int CLEANUP_TIMEOUT_MS = 5_000;
    /**
     * A toast is on the screen some tens of ms after it's asked for, and stays there for 2 s at least
     */
    private static final int SHOWN_CHECK_MS = 500;
    private static @Nullable Toast sLastToast;
    private static @Nullable Runnable sShownCheck;
    private static final Runnable sCleanupContext = MessageHelpers::cancelToasts;
    private static final Handler sHandler = new Handler(Looper.getMainLooper());
    private static float sTextSize;

    public static void showMessage(final Context ctx, final String TAG, final Throwable ex) {
        showMessage(ctx, TAG + ": %s", Helpers.toString(ex));
    }

    public static void showMessage(final Context ctx, final String template, Object... params) {
        showMessage(ctx, String.format(template, params));
    }

    public static void showMessage(final Context ctx, final String msg) {
        showMessage(ctx, msg, false);
    }

    public static void showMessage(final Context ctx, final String msg, final boolean isLong) {
        showMessage(ctx, msg, isLong, false);
    }

    /**
     * Of an app that ends right after it (e.g. to take the settings restored): always the system's toast. It stays when the app is gone,
     * one with a view of the app's goes with it. Two lines at most (see isSystemToastCut).
     */
    public static void showLastMessage(Context ctx, int resId, boolean isLong) {
        if (ctx != null) {
            showMessage(ctx, ctx.getResources().getString(resId), isLong, true);
        }
    }

    private static void showMessage(final Context ctx, final String msg, final boolean isLong, final boolean isLast) {
        if (ctx == null || msg == null || msg.isEmpty()) {
            return;
        }

        final Context context = ctx.getApplicationContext(); // memory leak fix

        Runnable toast = () -> showToast(context, Helpers.ellipsize(msg, MAX_LEN), isLong ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT,
                !isLast && isSystemToastCut() && Helpers.isAppInForeground());

        if (Looper.myLooper() == Looper.getMainLooper()) {
            toast.run();
        } else {
            new Handler(Looper.getMainLooper()).post(toast);
        }
    }

    /**
     * @param isOwn with a view of the app's, which shows every line, not the system's (see isSystemToastCut)
     */
    private static void showToast(Context context, String msg, int duration, boolean isOwn) {
        try {
            // In the system's sizes, as its own toast: the app's resources may have other ones (its UI scale, its density on some displays)
            Context toastContext = isOwn ? context.createConfigurationContext(Resources.getSystem().getConfiguration())
                    : Build.VERSION.SDK_INT == Build.VERSION_CODES.N_MR1 ? new ToastContext(context) : context;
            Toast currentToast = Toast.makeText(toastContext, msg, duration);
            View ownView = isOwn ? createToastView(toastContext, msg) : null;

            if (ownView != null) {
                currentToast.setView(ownView);
            } else {
                fixTextSize(currentToast, context);
            }

            addAndCancelPrev(currentToast);
            currentToast.show();

            setupCleanup();

            if (ownView != null) {
                setupShownCheck(context, msg, duration, ownView);
            }
        } catch (Exception ex) { // NPE fix
            ex.printStackTrace();
        }
    }

    /**
     * Android 12 and up cut the text of a toast they draw to two lines, for an app that targets them. One with a view of its own isn't
     * cut, but shows only while an activity of the app is resumed.
     */
    private static boolean isSystemToastCut() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
    }

    private static View createToastView(Context context, String msg) {
        View view = LayoutInflater.from(context).inflate(R.layout.message_toast, null);

        ((ImageView) view.findViewById(android.R.id.icon))
                .setImageDrawable(context.getPackageManager().getApplicationIcon(context.getApplicationInfo()));
        ((TextView) view.findViewById(android.R.id.message)).setText(msg);

        return view;
    }

    /**
     * Android drops a toast with a view of the app's, without a word, when no activity of the app is resumed: in picture-in-picture, or
     * while one activity opens another. The system's own shows then: cut, but there.
     */
    private static void setupShownCheck(Context context, String msg, int duration, View view) {
        sShownCheck = () -> {
            sShownCheck = null;

            if (view.getParent() == null) { // no window has it
                showToast(context, msg, duration, false);
            }
        };
        sHandler.postDelayed(sShownCheck, SHOWN_CHECK_MS);
    }

    /**
     * Shows toast message.<br/>
     * Uses resource id as message.
     * @param ctx context
     * @param resId resource id
     */
    public static void showMessage(Context ctx, int resId) {
        if (ctx != null) {
            showMessage(ctx, ctx.getResources().getString(resId));
        }
    }

    /**
     * Shows formatted toast message.<br/>
     * Uses resource id as message.
     * @param ctx context
     * @param resId resource id
     * @param formatArgs format arguments
     */
    public static void showMessage(Context ctx, int resId, Object... formatArgs) {
        if (ctx != null) {
            showMessage(ctx, ctx.getResources().getString(resId, formatArgs));
        }
    }

    /**
     * Shows long toast message.<br/>
     * Uses resource id as message.
     * @param ctx context
     * @param resId resource id
     */
    public static void showLongMessage(Context ctx, int resId) {
        if (ctx != null) {
            showLongMessage(ctx, ctx.getResources().getString(resId));
        }
    }

    public static void showLongMessage(Context ctx, String msg) {
        if (ctx != null) {
            showMessage(ctx, msg, true);
        }
    }

    public static void showLongMessage(Context ctx, String template, Object... params) {
        if (ctx != null) {
            showMessage(ctx, String.format(template, params), true);
        }
    }

    public static void showLongMessageEndPause(Context context, int resId) {
        showLongMessage(context, resId);

        try {
            Thread.sleep(5_000);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }

    public static void cancelToasts() {
        if (sShownCheck != null) {
            sHandler.removeCallbacks(sShownCheck);
            sShownCheck = null;
        }

        if (sLastToast != null) {
            sLastToast.cancel();
            sLastToast = null;
        }
    }

    private static void fixTextSize(Toast toast, Context context) {
        if (sTextSize == 0) {
            // Maintain text size between app rebooting
            sTextSize = context.getResources().getDimension(R.dimen.dialog_text_size);
        }

        TextView messageTextView = extractMessageView(toast);

        if (messageTextView != null) {
            messageTextView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sTextSize);
        }
    }

    private static void addAndCancelPrev(Toast newToast) {
        cancelToasts();

        sLastToast = newToast;
    }

    private static @Nullable TextView extractMessageView(Toast toast) {
        ViewGroup group = (ViewGroup) toast.getView();

        if (group == null) {
            return null;
        }

        return (TextView) group.getChildAt(0);
    }

    private static void setupCleanup() {
        sHandler.removeCallbacks(sCleanupContext);
        sHandler.postDelayed(sCleanupContext, CLEANUP_TIMEOUT_MS);
    }
}
