package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The secrets behind {@code keychain:NAME}, kept by the operating system: the Credential Manager of Windows (the generic credential {@code nabu:NAME}, through Windows PowerShell), the
 * keychain of macOS ({@code security}, service {@code nabu}, account {@code NAME}) and the Secret Service of Linux ({@code secret-tool}, attributes {@code service nabu name NAME}).
 * <p>
 * The programs are named by their full path, so that nothing in the working directory is run instead; a secret goes to them on their input, never in an argument, and never into a message.
 * <b>What this protects against</b> is a key in a file that is copied, committed or backed up. It does not protect against a program that runs as the same user, which can ask the
 * keychain for the secret as Nabu does.
 */
public interface Keychain {

    /** The secret of this name, or null if there is none. */
    String read(String name);

    /** Keeps the secret under this name. */
    void write(String name, String secret);

    /** A program to run: its command line, what it reads, extra environment. */
    record Command(List<String> arguments, String input, Map<String, String> environment) {
    }

    /** How it went: {@code complained} says that the program wrote something on its error output, which is not kept. */
    record Outcome(int exit, String output, boolean complained) {
    }

    /** Runs a command; a test replaces it. */
    interface Runner {
        Outcome run(Command command) throws IOException;
    }

    static Keychain system() {
        return of(System.getProperty("os.name", ""), Keychain::execute);
    }

    static Keychain of(final String os, final Runner runner) {
        if (os.startsWith("Windows")) {
            return new Windows(runner);
        }
        if (os.startsWith("Mac")) {
            return new Mac(runner);
        }
        return new Linux(runner);
    }

    private static Outcome outcome(final Runner runner, final Command command) {
        try {
            return runner.run(command);
        } catch (final IOException e) {
            throw new SupplyException("cannot use the keychain: " + e.getMessage());
        }
    }

    private static SupplyException failed(final String what, final String name, final Outcome outcome) {
        // not the output: a program that fails may have written the secret
        return new SupplyException("cannot " + what + " keychain:" + name + " (the keychain program ended with " + outcome.exit() + "; is the keychain unlocked?)");
    }

    /** One line without white space around it, or null when there is nothing. */
    private static String line(final String output) {
        final var text = output.strip();
        return text.isEmpty() ? null : text;
    }

    final class Mac implements Keychain {
        private static final String SECURITY = "/usr/bin/security";
        private static final int NOT_FOUND = 44;
        private final Runner runner;

        private Mac(final Runner runner) {
            this.runner = runner;
        }

        @Override
        public String read(final String name) {
            final var result = outcome(runner, new Command(List.of(SECURITY, "find-generic-password", "-s", "nabu", "-a", name, "-w"), "", Map.of()));
            if (result.exit() == NOT_FOUND) {
                return null;
            }
            if (result.exit() != 0) {
                throw failed("read", name, result);
            }
            return line(result.output());
        }

        @Override
        public void write(final String name, final String secret) {
            // "security -i" reads the command from its input: the secret is not an argument of a process. The name and a base64 secret hold nothing that needs quoting.
            final var result = outcome(runner, new Command(List.of(SECURITY, "-i"), "add-generic-password -U -s nabu -a " + name + " -w " + secret + "\n", Map.of()));
            if (result.exit() != 0 || !secret.equals(read(name))) {
                throw failed("write", name, result);
            }
        }
    }

    final class Linux implements Keychain {
        private final Runner runner;

        private Linux(final Runner runner) {
            this.runner = runner;
        }

        private static String secretTool() {
            for (final var path : List.of("/usr/bin/secret-tool", "/bin/secret-tool", "/usr/local/bin/secret-tool")) {
                if (Files.isExecutable(Path.of(path))) {
                    return path;
                }
            }
            return "/usr/bin/secret-tool";
        }

        @Override
        public String read(final String name) {
            final var result = outcome(runner, new Command(List.of(secretTool(), "lookup", "service", "nabu", "name", name), "", Map.of()));
            // secret-tool ends with 1 and says nothing when there is no such secret; when it cannot reach the keychain it says why
            if (result.exit() == 1 && result.output().isBlank() && !result.complained()) {
                return null;
            }
            if (result.exit() != 0) {
                throw failed("read", name, result);
            }
            return line(result.output());
        }

        @Override
        public void write(final String name, final String secret) {
            final var result = outcome(runner, new Command(List.of(secretTool(), "store", "--label=nabu " + name, "service", "nabu", "name", name), secret, Map.of()));
            if (result.exit() != 0) {
                throw failed("write", name, result);
            }
        }
    }

    final class Windows implements Keychain {
        private static final int NOT_FOUND = 3;
        /** The name comes from the environment and the secret from the input, so that neither is part of the script. */
        private static final String TYPE = """
                $ProgressPreference = 'SilentlyContinue'
                $ErrorActionPreference = 'Stop'
                Add-Type -TypeDefinition @'
                using System;
                using System.Runtime.InteropServices;
                public static class NabuCredential {
                  [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
                  struct CREDENTIAL {
                    public int Flags; public int Type; public string TargetName; public string Comment; public long LastWritten;
                    public int CredentialBlobSize; public IntPtr CredentialBlob; public int Persist; public int AttributeCount;
                    public IntPtr Attributes; public string TargetAlias; public string UserName;
                  }
                  [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool CredReadW(string target, int type, int flags, out IntPtr credential);
                  [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)] static extern bool CredWriteW(ref CREDENTIAL credential, int flags);
                  [DllImport("advapi32.dll")] static extern void CredFree(IntPtr buffer);
                  public static string Read(string target) {
                    IntPtr pointer;
                    if (!CredReadW(target, 1, 0, out pointer)) {
                      if (Marshal.GetLastWin32Error() == 1168) return null;
                      throw new Exception("CredRead failed");
                    }
                    try {
                      var c = (CREDENTIAL) Marshal.PtrToStructure(pointer, typeof(CREDENTIAL));
                      var bytes = new byte[c.CredentialBlobSize];
                      Marshal.Copy(c.CredentialBlob, bytes, 0, bytes.Length);
                      return System.Text.Encoding.UTF8.GetString(bytes);
                    } finally { CredFree(pointer); }
                  }
                  public static void Write(string target, string secret) {
                    var bytes = System.Text.Encoding.UTF8.GetBytes(secret);
                    var c = new CREDENTIAL();
                    c.Type = 1; c.TargetName = target; c.UserName = "nabu"; c.Persist = 2; c.CredentialBlobSize = bytes.Length;
                    c.CredentialBlob = Marshal.AllocHGlobal(bytes.Length);
                    try {
                      Marshal.Copy(bytes, 0, c.CredentialBlob, bytes.Length);
                      if (!CredWriteW(ref c, 0)) throw new Exception("CredWrite failed");
                    } finally { Marshal.FreeHGlobal(c.CredentialBlob); }
                  }
                }
                '@
                """;
        private static final String READ = TYPE + "$s = [NabuCredential]::Read('nabu:' + $env:NABU_KEYCHAIN_NAME)\nif ($s -eq $null) { exit 3 }\n[Console]::Out.Write($s)\n";
        private static final String WRITE = TYPE + "[NabuCredential]::Write('nabu:' + $env:NABU_KEYCHAIN_NAME, [Console]::In.ReadToEnd().Trim())\n";
        private final Runner runner;

        private Windows(final Runner runner) {
            this.runner = runner;
        }

        private static Command command(final String script, final String name, final String input) {
            final var root = System.getenv("SystemRoot") == null ? "C:\\Windows" : System.getenv("SystemRoot");
            final var arguments = new ArrayList<String>();
            arguments.add(root + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe");
            arguments.addAll(List.of("-NoProfile", "-NonInteractive", "-EncodedCommand", Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE))));
            return new Command(List.copyOf(arguments), input, Map.of("NABU_KEYCHAIN_NAME", name));
        }

        @Override
        public String read(final String name) {
            final var result = outcome(runner, command(READ, name, ""));
            if (result.exit() == NOT_FOUND) {
                return null;
            }
            if (result.exit() != 0) {
                throw failed("read", name, result);
            }
            return line(result.output());
        }

        @Override
        public void write(final String name, final String secret) {
            final var result = outcome(runner, command(WRITE, name, secret));
            if (result.exit() != 0) {
                throw failed("write", name, result);
            }
        }
    }

    private static Outcome execute(final Command command) throws IOException {
        final var builder = new ProcessBuilder(command.arguments());
        builder.environment().putAll(command.environment());
        final var process = builder.start();
        final var complained = CompletableFuture.supplyAsync(() -> {
            try (InputStream stream = process.getErrorStream()) {
                var any = false;
                final var buffer = new byte[4096];
                for (int n = stream.read(buffer); n >= 0; n = stream.read(buffer)) {
                    any |= !new String(buffer, 0, n, StandardCharsets.UTF_8).isBlank();
                }
                return any;
            } catch (final IOException e) {
                return true;
            }
        });
        try (var in = process.getOutputStream()) {
            in.write(command.input().getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            // the program ended without reading: its exit code says what happened
        }
        final var output = CompletableFuture.supplyAsync(() -> {
            try (InputStream stream = process.getInputStream()) {
                return new String(stream.readNBytes(65536), StandardCharsets.UTF_8);
            } catch (final IOException e) {
                return "";
            }
        });
        try {
            // a keychain may ask the person to unlock it
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("the keychain did not answer within two minutes");
            }
            return new Outcome(process.exitValue(), output.get(10, TimeUnit.SECONDS), complained.get(10, TimeUnit.SECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("interrupted");
        } catch (final java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IOException("the output of the keychain program cannot be read");
        }
    }
}
