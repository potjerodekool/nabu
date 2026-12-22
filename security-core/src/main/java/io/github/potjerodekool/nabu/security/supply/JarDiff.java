package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** How two jars differ: by bytes, and if they do, entry by entry (the order, the time and the contents of every entry). */
public final class JarDiff {

    private JarDiff() {
    }

    /** @return empty if the two files have the same bytes; otherwise what differs, at most 20 lines */
    public static List<String> compare(final Path a, final Path b) {
        try {
            if (Signatures.sha256(a).equals(Signatures.sha256(b))) {
                return List.of();
            }
            final var differences = new ArrayList<String>();
            final var left = entries(a);
            final var right = entries(b);
            if (!List.copyOf(left.keySet()).equals(List.copyOf(right.keySet()))) {
                final var only = new ArrayList<>(left.keySet());
                only.removeAll(right.keySet());
                final var other = new ArrayList<>(right.keySet());
                other.removeAll(left.keySet());
                if (only.isEmpty() && other.isEmpty()) {
                    differences.add("the entries are in another order");
                }
                only.forEach(e -> differences.add("only in the first build: " + e));
                other.forEach(e -> differences.add("only in the second build: " + e));
            }
            for (final var entry : left.entrySet()) {
                final var o = right.get(entry.getKey());
                if (o != null && !o.equals(entry.getValue())) {
                    differences.add(entry.getKey() + " differs (" + entry.getValue() + " against " + o + ")");
                }
            }
            if (differences.isEmpty()) {
                differences.add("the bytes of the jar differ, the entries do not (the zip structure: extra fields or compression)");
            }
            return differences.size() > 20 ? differences.subList(0, 20) : differences;
        } catch (final IOException e) {
            throw new SupplyException("cannot compare " + a + " and " + b + ": " + e.getMessage());
        }
    }

    private static Map<String, String> entries(final Path jar) throws IOException {
        final var result = new LinkedHashMap<String, String>();
        try (var zip = new ZipFile(jar.toFile())) {
            for (final var entries = zip.entries(); entries.hasMoreElements(); ) {
                final var e = entries.nextElement();
                final var digest = MessageDigest.getInstance("SHA-256");
                try (var in = zip.getInputStream(e)) {
                    digest.update(in.readAllBytes());
                }
                result.put(e.getName(), HexFormat.of().formatHex(digest.digest()).substring(0, 12) + " @" + e.getTime());
            }
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }
}
