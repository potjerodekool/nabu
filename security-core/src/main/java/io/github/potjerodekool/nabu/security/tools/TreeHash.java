package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.supply.Signatures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The hash of a whole installation: a manifest with a line for every file of the directory (type, size, SHA-256 and path, sorted by path), and the SHA-256 of that text.
 * A tool that is a bundle (Python and wheels) is not one file, and a changed, added or removed file anywhere in it (a {@code .py}, a {@code .pth}, a {@code .pyc} that Python would
 * import) changes the hash. A link or another file that is not a regular file is in the manifest as what it is, never followed. Permissions and dates are not.
 */
final class TreeHash {

    private TreeHash() {
    }

    /** @return the manifest of the files under {@code dir}, one line each: {@code f<TAB>size<TAB>sha256<TAB>path}, sorted by path */
    static String manifest(final Path dir) throws IOException {
        final var lines = new TreeMap<String, String>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (final var path : walk.toList()) {
                if (path.equals(dir)) {
                    continue;
                }
                final var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isDirectory()) {
                    continue;
                }
                final var name = escape(dir.relativize(path).toString().replace('\\', '/'));
                if (attributes.isSymbolicLink()) {
                    lines.put(name, "l\t0\t" + escape(String.valueOf(Files.readSymbolicLink(path))) + "\t" + name);
                } else if (attributes.isRegularFile()) {
                    lines.put(name, "f\t" + attributes.size() + "\t" + Signatures.sha256(path) + "\t" + name);
                } else {
                    lines.put(name, "o\t0\t-\t" + name);
                }
            }
        }
        final var sb = new StringBuilder();
        lines.values().forEach(l -> sb.append(l).append('\n'));
        return sb.toString();
    }

    static String hash(final String manifest) {
        return Signatures.sha256(manifest.getBytes(StandardCharsets.UTF_8));
    }

    /** What differs between two manifests, as short lines ({@code changed x}, {@code added x}, {@code removed x}); at most {@code max}, then a count of the rest. */
    static List<String> differences(final String recorded, final String current, final int max) {
        final var before = lines(recorded);
        final var after = lines(current);
        final var out = new ArrayList<String>();
        int total = 0;
        for (final var e : before.entrySet()) {
            final var now = after.get(e.getKey());
            final var what = now == null ? "removed " : now.equals(e.getValue()) ? null : "changed ";
            if (what != null) {
                total++;
                if (out.size() < max) {
                    out.add(what + e.getKey());
                }
            }
        }
        for (final var key : after.keySet()) {
            if (!before.containsKey(key)) {
                total++;
                if (out.size() < max) {
                    out.add("added " + key);
                }
            }
        }
        if (total > out.size()) {
            out.add("and " + (total - out.size()) + " more");
        }
        return out;
    }

    private static Map<String, String> lines(final String manifest) {
        final var map = new HashMap<String, String>();
        for (final var line : manifest.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            final int last = line.lastIndexOf('\t');
            map.put(line.substring(last + 1), line.substring(0, last));
        }
        return map;
    }

    /** A tab, a line break or a percent sign in a name would break the lines: they are written as %09, %0A, %0D and %25. */
    private static String escape(final String name) {
        return name.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A").replace("\r", "%0D");
    }
}
