package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.BundleSupport;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.NativeProcess;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.RandomSupport;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.SecurityDefaults;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.StackTraceSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/**
 * The substitutions that hand their call to the runtime, or are small enough to run here. What the runtime itself
 * does is native and left to the integration tests, as is {@code ThreadGroupSubstitution}: it can only run as
 * {@code java.lang.ThreadGroup}.
 */
class DelegatingSubstitutionsTest {

    @TempDir
    Path temp;

    @Test
    void resourceBundlesComeFromBundleSupport() {
        final var bundle = mock(ResourceBundle.class);
        final var control = ResourceBundle.Control.getControl(ResourceBundle.Control.FORMAT_PROPERTIES);
        final var dutch = Locale.of("nl", "NL");
        final var module = Object.class.getModule();
        final var loader = getClass().getClassLoader();
        final var current = Locale.getDefault();

        try (MockedStatic<BundleSupport> support = mockStatic(BundleSupport.class)) {
            support.when(() -> BundleSupport.getBundle(any(), any(), any())).thenReturn(bundle);

            assertSame(bundle, ResourceBundleSubstitution.getBundle("a"));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("b", control));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("c", dutch));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("d", module));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("e", dutch, module));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("f", dutch, control));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("g", dutch, loader));
            assertSame(bundle, ResourceBundleSubstitution.getBundle("h", dutch, loader, control));

            support.verify(() -> BundleSupport.getBundle("a", current, null));
            support.verify(() -> BundleSupport.getBundle("b", current, control));
            support.verify(() -> BundleSupport.getBundle("c", dutch, null));
            support.verify(() -> BundleSupport.getBundle("d", current, null));
            support.verify(() -> BundleSupport.getBundle("e", dutch, null));
            support.verify(() -> BundleSupport.getBundle("f", dutch, control));
            support.verify(() -> BundleSupport.getBundle("g", dutch, null));
            support.verify(() -> BundleSupport.getBundle("h", dutch, control));
        }
    }

    @Test
    void theSeedComesFromTheOperatingSystem() {
        try (MockedStatic<RandomSupport> random = mockStatic(RandomSupport.class)) {
            final byte[] seed = new byte[3];
            SeedGeneratorSubstitution.generateSeed(seed);
            random.verify(() -> RandomSupport.fill(seed));

            final byte[] entropy = SeedGeneratorSubstitution.getSystemEntropy();
            assertEquals(20, entropy.length);
            random.verify(() -> RandomSupport.fill(entropy));
        }
    }

    @Test
    void theSecurityPropertiesAreTheDefaults() throws Exception {
        final var master = SecurityPropertiesSubstitution.class.getDeclaredMethod("loadMaster");
        final var props = SecurityPropertiesSubstitution.class.getDeclaredMethod("loadProps",
                File.class, String.class, boolean.class);
        master.setAccessible(true);
        props.setAccessible(true);

        try (MockedStatic<SecurityDefaults> defaults = mockStatic(SecurityDefaults.class)) {
            assertEquals(true, props.invoke(null, null, "x", false));
            defaults.verify(SecurityDefaults::apply, never());
            master.invoke(null);
            assertEquals(true, props.invoke(null, new File("java.security"), null, false));
            defaults.verify(SecurityDefaults::apply, times(2));
        }
    }

    @Test
    void aStackTraceIsCapturedAndNamedLater() throws Exception {
        final var constructor = ThrowableSubstitution.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final var trace = ThrowableSubstitution.class.getDeclaredMethod("getOurStackTrace");
        trace.setAccessible(true);
        final var depth = ThrowableSubstitution.class.getDeclaredField("depth");
        depth.setAccessible(true);
        final var throwable = constructor.newInstance();
        final long[] frames = {1, 2};
        final StackTraceElement[] elements = {new StackTraceElement("A", "b", "A.java", 1)};

        // the class initializer of the substitute is not copied: Throwable's own makes this stack
        final var unassigned = ThrowableSubstitution.class.getDeclaredField("UNASSIGNED_STACK");
        unassigned.setAccessible(true);
        final var none = new StackTraceElement[0];
        unassigned.set(null, none);

        try (MockedStatic<StackTraceSupport> support = mockStatic(StackTraceSupport.class)) {
            assertSame(none, trace.invoke(throwable), "nothing captured: the unassigned stack");

            support.when(StackTraceSupport::capture).thenReturn(frames);
            support.when(() -> StackTraceSupport.elements(frames)).thenReturn(elements);
            assertSame(throwable, throwable.fillInStackTrace(0));
            assertEquals(2, depth.get(throwable));
            assertSame(elements, trace.invoke(throwable));
            assertSame(elements, trace.invoke(throwable));
            support.verify(() -> StackTraceSupport.elements(frames), times(1));

            support.when(StackTraceSupport::capture).thenReturn(null);
            throwable.fillInStackTrace(0);
            assertEquals(0, depth.get(throwable));
        }
    }

    @Test
    void aChildProcessIsStartedByTheRuntime() throws IOException {
        final String[] command = {"echo"};
        final Map<String, String> environment = Map.of("A", "b");
        final var redirects = new ProcessBuilder.Redirect[0];
        final var process = mock(Process.class);

        try (MockedStatic<NativeProcess> runtime = mockStatic(NativeProcess.class)) {
            runtime.when(() -> NativeProcess.start(command, environment, "dir", redirects, true)).thenReturn(process);
            assertSame(process, ProcessImplSubstitution.start(command, environment, "dir", redirects, true));
        }
    }

    @Test
    void aFileChannelIsOpened() throws IOException {
        final Path file = Files.writeString(temp.resolve("a"), "abc");

        try (var channel = FileChannelSubstitution.open(file)) {
            assertEquals(3, channel.size());
        }
        try (var channel = FileChannelSubstitution.open(file, Set.of(StandardOpenOption.APPEND))) {
            assertEquals(3, channel.position());
        }
    }

    @Test
    void aPathBecomesARealPathAndAUri() throws IOException {
        final File file = Files.writeString(temp.resolve("a b"), "").toFile();
        final File missing = temp.resolve("missing").toFile();
        for (final Class<? extends Path> type : List.of(WindowsPathSubstitution.class, UnixPathSubstitution.class)) {
            final Path path = mock(type, CALLS_REAL_METHODS);
            doReturn(file).when(path).toFile();

            assertEquals(file.getCanonicalFile().toPath(), path.toRealPath());
            final URI uri = path.toUri();
            assertEquals(file.toPath().toUri(), uri);
            assertTrue(uri.toString().startsWith("file:///"), uri.toString());

            doReturn(missing).when(path).toFile();
            assertThrows(NoSuchFileException.class, () -> path.toRealPath());
        }
    }

    @Test
    void accessIsChecked() throws IOException {
        final var provider = mock(FileSystemProviderSubstitution.class, CALLS_REAL_METHODS);
        final Path file = Files.writeString(temp.resolve("a"), "");

        provider.checkAccess(file);
        provider.checkAccess(file, AccessMode.READ, AccessMode.WRITE);
        assertThrows(NoSuchFileException.class, () -> provider.checkAccess(temp.resolve("missing")));

        assertTrue(file.toFile().setWritable(false));
        try {
            provider.checkAccess(file, AccessMode.READ);
            assertThrows(AccessDeniedException.class, () -> provider.checkAccess(file, AccessMode.WRITE));
        } finally {
            assertTrue(file.toFile().setWritable(true));
        }
    }

    @Test
    void securityEventsAreNotLogged() {
        assertFalse(EventHelperSubstitution.isLoggingSecurity());
    }

    @Test
    void aBoundVirtualThreadRunsItsTask() throws Exception {
        final var constructor = BoundVirtualThreadSubstitution.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final var task = BoundVirtualThreadSubstitution.class.getDeclaredField("task");
        task.setAccessible(true);
        final var thread = constructor.newInstance();
        final var ran = new AtomicBoolean();
        task.set(thread, (Runnable) () -> ran.set(true));

        thread.run();

        assertNotNull(thread);
        assertTrue(ran.get());
    }

    @Test
    void theByteArrayViewsReadAndWriteBooleansAndRawFloats() {
        final byte[] bytes = new byte[13];
        final int nan = 0x7fc00001;
        ByteArraySubstitution.setBoolean(bytes, 0, true);
        ByteArraySubstitution.setFloatRaw(bytes, 1, Float.intBitsToFloat(nan));
        ByteArraySubstitution.setDoubleRaw(bytes, 5, -2.5);
        assertTrue(ByteArraySubstitution.getBoolean(bytes, 0));
        assertEquals(nan, Float.floatToRawIntBits(ByteArraySubstitution.getFloatRaw(bytes, 1)));
        assertEquals(-2.5, ByteArraySubstitution.getDoubleRaw(bytes, 5));
        final byte[] big = bytes.clone();

        ByteArrayLittleEndianSubstitution.setBoolean(bytes, 0, false);
        ByteArrayLittleEndianSubstitution.setFloatRaw(bytes, 1, Float.intBitsToFloat(nan));
        ByteArrayLittleEndianSubstitution.setDoubleRaw(bytes, 5, -2.5);
        assertFalse(ByteArrayLittleEndianSubstitution.getBoolean(bytes, 0));
        assertFalse(ByteArraySubstitution.getBoolean(bytes, 0));
        assertEquals(nan, Float.floatToRawIntBits(ByteArrayLittleEndianSubstitution.getFloatRaw(bytes, 1)));
        assertEquals(-2.5, ByteArrayLittleEndianSubstitution.getDoubleRaw(bytes, 5));

        final byte[] reversed = {big[4], big[3], big[2], big[1]};
        final byte[] little = {bytes[1], bytes[2], bytes[3], bytes[4]};
        assertArrayEquals(reversed, little);
    }
}
