package io.github.potjerodekool.nabu.compiler.daemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** The secret of one run of the daemon: only a client that can read the file of it may give the daemon work. */
final class DaemonToken {

    private final byte[] value;

    private DaemonToken(final byte[] value) {
        this.value = value;
    }

    /**
     * A new token, written to {@code file}. On a POSIX system the file can be read by its owner only from the moment it exists; on Windows it has the
     * permissions of the directory, which for the profile of a user keep other users out.
     */
    static DaemonToken create(final Path file) throws IOException {
        final var value = new byte[Protocol.TOKEN_SIZE];
        new SecureRandom().nextBytes(value);
        final var directory = file.toAbsolutePath().getParent();
        Files.createDirectories(directory);
        final FileAttribute<?>[] ownerOnly = directory.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                : new FileAttribute<?>[0];
        // a new file under another name, then moved over the old one: a client never reads half a token
        final var temporary = Files.createTempFile(directory, "daemon-", ".tmp", ownerOnly);
        try {
            Files.write(temporary, value);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return new DaemonToken(value);
    }

    boolean matches(final byte[] given) {
        return MessageDigest.isEqual(value, given);
    }
}
