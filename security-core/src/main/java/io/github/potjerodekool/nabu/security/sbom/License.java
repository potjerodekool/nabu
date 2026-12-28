package io.github.potjerodekool.nabu.security.sbom;

import java.util.Locale;
import java.util.Map;

/**
 * A license of a component: what was written (name, url), and the SPDX id when the name or url is one of those that can only mean that license.
 * A name that leaves room (which BSD, "or later" or not) is not mapped: it stays a name.
 */
public record License(String name, String url) {

    private static final Map<String, String> SPDX = Map.ofEntries(
            Map.entry("apache-2.0", "Apache-2.0"),
            Map.entry("apache license, version 2.0", "Apache-2.0"),
            Map.entry("apache license version 2.0", "Apache-2.0"),
            Map.entry("apache license 2.0", "Apache-2.0"),
            Map.entry("the apache license, version 2.0", "Apache-2.0"),
            Map.entry("the apache software license, version 2.0", "Apache-2.0"),
            Map.entry("apache.org/licenses/license-2.0", "Apache-2.0"),
            Map.entry("apache.org/licenses/license-2.0.txt", "Apache-2.0"),
            Map.entry("apache.org/licenses/license-2.0.html", "Apache-2.0"),
            Map.entry("mit", "MIT"),
            Map.entry("mit license", "MIT"),
            Map.entry("the mit license", "MIT"),
            Map.entry("the mit license (mit)", "MIT"),
            Map.entry("opensource.org/licenses/mit", "MIT"),
            Map.entry("opensource.org/license/mit", "MIT"),
            Map.entry("epl-2.0", "EPL-2.0"),
            Map.entry("eclipse public license 2.0", "EPL-2.0"),
            Map.entry("eclipse public license v2.0", "EPL-2.0"),
            Map.entry("eclipse public license - v 2.0", "EPL-2.0"),
            Map.entry("eclipse.org/legal/epl-2.0", "EPL-2.0"),
            Map.entry("epl-1.0", "EPL-1.0"),
            Map.entry("eclipse public license 1.0", "EPL-1.0"),
            Map.entry("eclipse public license - v 1.0", "EPL-1.0"),
            Map.entry("eclipse distribution license - v 1.0", "BSD-3-Clause"),
            Map.entry("bsd-3-clause", "BSD-3-Clause"),
            Map.entry("bsd-2-clause", "BSD-2-Clause"),
            Map.entry("mpl-2.0", "MPL-2.0"),
            Map.entry("mozilla public license 2.0", "MPL-2.0"),
            Map.entry("cc0-1.0", "CC0-1.0"));

    /** The SPDX id, or null. */
    public String spdxId() {
        final var byName = name == null ? null : SPDX.get(name.toLowerCase(Locale.ROOT).strip());
        final var byUrl = url == null ? null : SPDX.get(url.toLowerCase(Locale.ROOT).strip().replaceFirst("^https?://(www\\.)?", ""));
        if (byName != null && byUrl != null && !byName.equals(byUrl)) {
            return null; // they contradict each other
        }
        return byName != null ? byName : byUrl;
    }
}
