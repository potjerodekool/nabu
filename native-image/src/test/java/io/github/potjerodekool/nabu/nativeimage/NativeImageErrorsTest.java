package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The message when the executable cannot be written: the file, the reason and a hint, not only a path. */
class NativeImageErrorsTest {

    @TempDir
    Path dir;

    @Test
    void aFileSystemExceptionNamesTheFileAndTheReason() {
        final String text = NativeImage.describe(new FileSystemException("a/b.exe", null,
                "The process cannot access the file because it is being used by another process"));
        assertTrue(text.contains("cannot write a/b.exe"), text);
        assertTrue(text.contains("being used by another process"), text);
        assertTrue(text.contains("still running"), text);
    }

    @Test
    void withoutAReasonTheExceptionTypeIsGiven() {
        assertTrue(NativeImage.describe(new AccessDeniedException("x.exe")).contains("AccessDeniedException"));
    }

    @Test
    void otherIoExceptionsKeepTheirMessage() {
        assertEquals("boom", NativeImage.describe(new IOException("boom")));
        assertEquals("java.io.IOException", NativeImage.describe(new IOException()));
    }

    @Test
    void aMissingOrWritableExecutableIsNotBlocked() throws IOException {
        assertNull(NativeImage.notWritable(dir.resolve("none.exe")));
        final Path exe = Files.writeString(dir.resolve("app.exe"), "x");
        assertNull(NativeImage.notWritable(exe));
    }
}
