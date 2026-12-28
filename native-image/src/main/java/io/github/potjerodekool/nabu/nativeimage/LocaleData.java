package io.github.potjerodekool.nabu.nativeimage;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The locale data of the JDK that an executable needs to write numbers and dates of other languages than English as the
 * JVM does. A native executable looks classes up by name, so the data of the chosen languages is named in a
 * {@code META-INF/native-image} configuration that is put on the class path of the build.
 */
final class LocaleData {

    private LocaleData() {
    }

    /**
     * The languages a build includes: those of {@code --include-locales}, or else those of the machine that builds.
     * Empty when they are all English as in the United States, which the executable has without this data.
     */
    static List<Locale> locales(final List<String> requested) {
        final Set<Locale> locales = new LinkedHashSet<>();
        if (requested.isEmpty()) {
            locales.add(Locale.getDefault(Locale.Category.DISPLAY));
            locales.add(Locale.getDefault(Locale.Category.FORMAT));
        } else {
            requested.forEach(tag -> locales.add(Locale.forLanguageTag(tag.replace('_', '-'))));
        }
        locales.removeIf(locale -> locale.getLanguage().isEmpty()
                || "en".equals(locale.getLanguage()) && ("US".equals(locale.getCountry()) || locale.getCountry().isEmpty()));
        return List.copyOf(locales);
    }

    /** Writes the configuration for these languages into {@code directory}, which goes on the class path. */
    static void write(final Path directory, final List<Locale> locales) throws IOException {
        final var classes = new TreeSet<String>();
        classes.add("sun.util.cldr.CLDRLocaleProviderAdapter");
        classes.add("sun.util.cldr.CLDRBaseLocaleDataMetaInfo");
        classes.add("sun.util.resources.provider.LocaleDataProvider");
        final var metaInfo = new ArrayList<String>();
        // English is what the others fall back on
        final var all = new ArrayList<>(locales);
        all.add(Locale.US);
        final Pattern data = dataClasses(all);

        final FileSystem jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
        for (final String module : List.of("java.base", "jdk.localedata")) {
            final Path root = jrt.getPath("modules", module);
            try (Stream<Path> files = Files.walk(root.resolve("sun"))) {
                for (final Path file : files.toList()) {
                    final String name = root.relativize(file).toString();
                    if (!name.endsWith(".class")) {
                        continue;
                    }
                    final String type = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                    if (type.startsWith("sun.util.resources.cldr.provider.")) {
                        classes.add(type);
                        metaInfo.add(type);
                    } else if (data.matcher(type).matches()) {
                        classes.add(type);
                    }
                }
            }
        }

        final Path config = Files.createDirectories(directory.resolve("META-INF/native-image"));
        final var entries = classes.stream()
                .map(type -> "  {\"name\": \"" + type + "\", \"allDeclaredConstructors\": true, \"allPublicMethods\": true}")
                .toList();
        Files.writeString(config.resolve("reflect-config.json"), "[\n" + String.join(",\n", entries) + "\n]\n",
                StandardCharsets.UTF_8);
        final Path services = Files.createDirectories(directory.resolve("META-INF/services"));
        Files.write(services.resolve("sun.util.locale.provider.LocaleDataMetaInfo"), metaInfo);
        Files.writeString(services.resolve("sun.util.resources.LocaleData$CommonResourceBundleProvider"),
                "sun.util.resources.provider.LocaleDataProvider\n");
    }

    /**
     * The data classes of these languages: of the language itself, its script, its countries and the regions that they
     * inherit from ({@code en_001}), and the root data that everything falls back on.
     */
    static Pattern dataClasses(final List<Locale> locales) {
        final var suffixes = new LinkedHashSet<String>();
        for (final Locale locale : locales) {
            final String language = locale.getLanguage();
            suffixes.add(language);
            suffixes.add(language + "_[0-9]{3}");
            if (!locale.getScript().isEmpty()) {
                suffixes.add(language + "_" + locale.getScript());
            }
            if (!locale.getCountry().isEmpty()) {
                suffixes.add(language + "_" + locale.getCountry());
                if (!locale.getScript().isEmpty()) {
                    suffixes.add(language + "_" + locale.getScript() + "_" + locale.getCountry());
                }
            }
        }
        return Pattern.compile("sun\\.(text|util)\\.resources\\.([a-z]+\\.)*"
                + "(FormatData|CalendarData|CurrencyNames|LocaleNames|TimeZoneNames)(_(" + String.join("|", suffixes) + "))?");
    }
}
