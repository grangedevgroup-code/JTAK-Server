package org.jtak.util;

import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.Callable;

/** Puts failures into words for the people who read them. */
public final class Failures {
    private Failures() {
    }

    /** Runs a step that needs only what every Java installation has, so a failure means that this one is broken. */
    public static <T> T builtIn(Callable<T> step) {
        try {
            return step.call();
        } catch (Exception e) {
            throw new IllegalStateException("this Java installation is broken; install it again: " + reason(e), e);
        }
    }

    /** The message of a failure, or its kind when it came without one. */
    public static String reason(Throwable failure) {
        String message = failure.getMessage();
        if (message == null) {
            return failure.getClass().getSimpleName();
        }
        if (failure instanceof FileSystemException file && file.getReason() == null) {
            return reasonOfFile(file);
        }
        boolean isOnlyAName = failure instanceof UnknownHostException && message.indexOf(' ') < 0;
        return isOnlyAName ? "the address " + message + " cannot be found" : message;
    }

    // Java names only the file in these, and leaves the rest to the kind of failure.
    private static String reasonOfFile(FileSystemException failure) {
        return failure.getMessage() + " " + problemWithFile(failure);
    }

    private static String problemWithFile(FileSystemException failure) {
        if (failure instanceof NoSuchFileException) {
            return "does not exist";
        }
        if (failure instanceof AccessDeniedException) {
            return "cannot be opened or changed without permission";
        }
        if (failure instanceof FileAlreadyExistsException) {
            return "already exists";
        }
        if (failure instanceof DirectoryNotEmptyException) {
            return "is a folder that is not empty";
        }
        return "failed with " + failure.getClass().getSimpleName();
    }
}
