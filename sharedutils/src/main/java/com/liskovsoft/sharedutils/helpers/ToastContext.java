package com.liskovsoft.sharedutils.helpers;

import android.content.Context;
import android.content.ContextWrapper;
import android.view.Display;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.WindowManager.BadTokenException;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.mylogger.Log;

/**
 * The context of a toast on Android 7.1, whose late window doesn't crash the app.<br/>
 * The system gives a toast a window token that lasts as long as the toast does. A main thread busy meanwhile adds the window once it's
 * free, with a token gone by then, and Android 7.1 throws that from the toast's own handler, where nothing of ours can catch it:
 * TSXEVZD3 #21, a toast asked for while a 5 MB manifest was parsed. Android 8 catches it in the toast itself, Android 7.0 and before have
 * no such token.<br/>
 * The toast adds its window with the window manager of its view's application context, so its view is made with this one.
 */
final class ToastContext extends ContextWrapper {
    private static final String TAG = ToastContext.class.getSimpleName();

    ToastContext(Context context) {
        super(context);
    }

    /**
     * The toast asks its view's context for it, and that one for the window manager
     */
    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Nullable
    @Override
    public Object getSystemService(String name) {
        Object service = super.getSystemService(name);

        if (service instanceof WindowManager) {
            return new ToastWindowManager((WindowManager) service);
        }

        // The toast's view is inflated with the inflater's context
        return service instanceof LayoutInflater ? ((LayoutInflater) service).cloneInContext(this) : service;
    }

    private static final class ToastWindowManager implements WindowManager {
        private final WindowManager mWindowManager;

        ToastWindowManager(WindowManager windowManager) {
            mWindowManager = windowManager;
        }

        @Override
        public void addView(View view, ViewGroup.LayoutParams params) {
            try {
                mWindowManager.addView(view, params);
            } catch (BadTokenException e) { // its time was over before it could show
                Log.e(TAG, "The toast came too late: %s", e.getMessage());
            }
        }

        @Override
        public void updateViewLayout(View view, ViewGroup.LayoutParams params) {
            mWindowManager.updateViewLayout(view, params);
        }

        @Override
        public void removeView(View view) {
            mWindowManager.removeView(view);
        }

        @Override
        public void removeViewImmediate(View view) {
            mWindowManager.removeViewImmediate(view);
        }

        @Override
        public Display getDefaultDisplay() {
            return mWindowManager.getDefaultDisplay();
        }
    }
}
