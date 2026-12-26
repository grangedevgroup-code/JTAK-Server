package org.jtak.util;

import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What people read when something fails. */
class FailuresTest {
    @Test
    void aFailureWithoutAMessageIsNamedByItsKind() {
        assertEquals("disk full", Failures.reason(new java.io.IOException("disk full")));
        assertEquals("IOException", Failures.reason(new java.io.IOException()));
    }

    @Test
    void aStepThatEveryJavaCanDoSaysWhenThisOneCannot() {
        assertEquals("SHA-256", Failures.builtIn(() -> MessageDigest.getInstance("SHA-256")).getAlgorithm());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> Failures.builtIn(() -> MessageDigest.getInstance("none")));
        assertEquals("this Java installation is broken; install it again: none MessageDigest not available", e.getMessage());
    }

    /** Java names only the file or the host, which does not say what to do about it. */
    @Test
    void whatIsWrongWithAFileOrAnAddressIsSaid() {
        assertEquals("/a does not exist", Failures.reason(new NoSuchFileException("/a")));
        assertEquals("/a cannot be opened or changed without permission", Failures.reason(new AccessDeniedException("/a")));
        assertEquals("/a already exists", Failures.reason(new FileAlreadyExistsException("/a")));
        assertEquals("/a is a folder that is not empty", Failures.reason(new DirectoryNotEmptyException("/a")));
        assertEquals("/a failed with FileSystemLoopException", Failures.reason(new FileSystemLoopException("/a")));
        assertEquals("/a: No space left on device", Failures.reason(new FileSystemException("/a", null, "No space left on device")));
        assertEquals("the address tak.example cannot be found", Failures.reason(new UnknownHostException("tak.example")));
        assertEquals("tak.example: Name or service not known", Failures.reason(new UnknownHostException("tak.example: Name or service not known")));
    }
}
