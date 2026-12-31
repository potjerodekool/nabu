package io.github.potjerodekool.nabu.security.osv;

/** The ecosystems of OSV that Nabu Secure can match. Maven is what Nabu itself builds; the others come from lock files and SBOMs of other tools. */
public enum Ecosystem {

    MAVEN("Maven", "osv", "pkg:maven/"),
    NPM("npm", "osv-npm", "pkg:npm/"),
    CARGO("crates.io", "osv-crates.io", "pkg:cargo/"),
    PYPI("PyPI", "osv-pypi", "pkg:pypi/"),
    GO("Go", "osv-go", "pkg:golang/");

    private final String id;
    private final String source;
    private final String purlPrefix;

    Ecosystem(final String id, final String source, final String purlPrefix) {
        this.id = id;
        this.source = source;
        this.purlPrefix = purlPrefix;
    }

    public String purlPrefix() {
        return purlPrefix;
    }

    /** The name of a package as it is compared: PyPI does not tell {@code Django_x}, {@code django.x} and {@code django-x} apart. */
    public String normalize(final String name) {
        return this == PYPI ? name.toLowerCase(java.util.Locale.ROOT).replaceAll("[-_.]+", "-") : name;
    }

    /** The name in OSV records and in the address of the archive. */
    public String id() {
        return id;
    }

    /** For a sentence: "a Maven package", "an npm package". */
    String aPackage() {
        return (this == NPM ? "an " : "a ") + id + " package";
    }

    /** The name of the source in the database state. */
    public String source() {
        return source;
    }

    public String url() {
        return "https://osv-vulnerabilities.storage.googleapis.com/" + id + "/all.zip";
    }

    /** The ecosystem of a package URL, or null if it is none of these. */
    public static Ecosystem ofPurl(final String purl) {
        for (final var e : values()) {
            if (purl != null && purl.startsWith(e.purlPrefix)) {
                return e;
            }
        }
        return null;
    }

    /** The ecosystem of the given name ({@code maven}, {@code npm}, {@code crates.io}, {@code pypi}, {@code go}), or null. */
    public static Ecosystem of(final String name) {
        for (final var e : values()) {
            if (e.id.equalsIgnoreCase(name)) {
                return e;
            }
        }
        return null;
    }

    /** Also of an extra source, which is named after that of its ecosystem: {@code osv+acme}. */
    static Ecosystem ofSource(final String source) {
        for (final var e : values()) {
            if (source.equals(e.source) || source.startsWith(e.source + "+")) {
                return e;
            }
        }
        return MAVEN;
    }
}
