package io.github.potjerodekool.nabu.security.gate;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The images that Kubernetes manifests name. A tag can be moved to another image after the release was checked, so every image of a container
 * ({@code containers}, {@code initContainers}, {@code ephemeralContainers}, and an image volume), wherever it is in a document, must be named
 * by its digest ({@code name@sha256:...}). A file that is not YAML or JSON, such as a Helm template, cannot be checked: render it first.
 */
final class Manifests {

    private static final long MAX_SIZE = 8L * 1024 * 1024;
    private static final Pattern PINNED = Pattern.compile("[^\\s@]+@sha256:[0-9a-f]{64}");
    private static final List<String> CONTAINERS = List.of("containers", "initContainers", "ephemeralContainers");

    private Manifests() {
    }

    /** Adds a failure for every image that is not pinned, and what could not be read; @return the number of images looked at */
    static int images(final Path directory, final boolean requireDigest, final List<String> failures, final java.util.Set<String> incomplete) {
        final List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.sorted().toList();
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read " + directory + ": " + e.getMessage(), e);
        }
        final var images = new ArrayList<String[]>();
        for (final var file : files) {
            final var name = directory.relativize(file).toString().replace('\\', '/');
            if (Files.isSymbolicLink(file)) {
                failures.add(name + " is a link: only files are rolled out");
                continue;
            }
            if (!Files.isRegularFile(file) || !name.matches("(?i).*\\.(ya?ml|json)")) {
                continue;
            }
            try {
                if (Files.size(file) > MAX_SIZE) {
                    incomplete.add(name + " is larger than " + MAX_SIZE + " bytes: not read");
                    continue;
                }
                final var options = new LoaderOptions();
                options.setAllowDuplicateKeys(false);
                // SafeConstructor makes no objects of classes that a file names
                for (final var document : new Yaml(new SafeConstructor(options)).loadAll(Files.readString(file, StandardCharsets.UTF_8))) {
                    collect(document, name, images, incomplete, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
                }
            } catch (final IOException | RuntimeException e) {
                incomplete.add(name + " is not YAML or JSON that can be read (render a template first): " + e.getMessage().lines().findFirst().orElse(""));
            }
        }
        if (images.isEmpty()) {
            incomplete.add("no container image is named in the manifests of " + directory);
        }
        for (final var image : images) {
            if (image[1] != null && image[1].isEmpty()) {
                continue; // said above
            }
            if (image[1] == null) {
                failures.add(image[0] + ": a container has no image");
            } else if (requireDigest && !PINNED.matcher(image[1]).matches()) {
                failures.add(image[0] + ": the image " + image[1] + " is not pinned to a digest (name@sha256:...)");
            }
        }
        return images.size();
    }

    /** An image that is there and is not a text is most likely a template that was not rendered ({@code {{ ... }}} is a mapping in YAML). */
    private static String text(final Object image, final String file, final java.util.Set<String> incomplete) {
        if (image != null && !(image instanceof String)) {
            incomplete.add(file + ": an image is not a text (render a template first)");
            return "";
        }
        return (String) image;
    }

    /** Every place where a pod can be: in a workload, a CronJob, a List or a resource of an operator. */
    private static void collect(final Object node, final String file, final List<String[]> images, final java.util.Set<String> incomplete,
                                final Set<Object> seen, final int depth) {
        if (node == null || depth > 64 || !(node instanceof Map<?, ?> || node instanceof List<?>) || !seen.add(node)) {
            return;
        }
        if (node instanceof List<?> list) {
            list.forEach(item -> collect(item, file, images, incomplete, seen, depth + 1));
            return;
        }
        final var map = (Map<?, ?>) node;
        for (final var key : CONTAINERS) {
            if (map.get(key) instanceof List<?> containers) {
                for (final var container : containers) {
                    if (container instanceof Map<?, ?> c) {
                        images.add(new String[]{file, text(c.get("image"), file, incomplete)});
                    }
                }
            }
        }
        if (map.get("volumes") instanceof List<?> volumes) {
            for (final var volume : volumes) {
                if (volume instanceof Map<?, ?> v && v.get("image") instanceof Map<?, ?> image) {
                    images.add(new String[]{file, text(image.get("reference"), file, incomplete)});
                }
            }
        }
        map.values().forEach(value -> collect(value, file, images, incomplete, seen, depth + 1));
    }
}
