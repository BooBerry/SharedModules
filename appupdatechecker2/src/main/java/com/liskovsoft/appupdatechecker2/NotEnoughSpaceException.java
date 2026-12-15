package com.liskovsoft.appupdatechecker2;

import androidx.annotation.Nullable;

/**
 * No room for the update (see InstallSpace): its download refused before it began, or its install before the installer was asked
 */
public class NotEnoughSpaceException extends IllegalStateException {
    private final InstallSpace mSpace;

    public NotEnoughSpaceException(InstallSpace space) {
        super("Not enough space: " + space);
        mSpace = space;
    }

    public InstallSpace getSpace() {
        return mSpace;
    }

    /**
     * Among the error and its causes, null when none is
     */
    @Nullable
    public static NotEnoughSpaceException find(@Nullable Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NotEnoughSpaceException) {
                return (NotEnoughSpaceException) cause;
            }

            if (cause.getCause() == cause) {
                break;
            }
        }

        return null;
    }
}
