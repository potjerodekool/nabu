package io.github.potjerodekool.nabu.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MarketplaceTest {

    private final List<URI> asked = new ArrayList<>();

    private URI ask(final Path settings, final Map<String, String> environment) {
        final var marketplace = Marketplace.of(settings, environment, (uri, target) -> {
            asked.add(uri);
            return false;
        });
        assertThrows(BuildException.class, () -> marketplace.plugin("com.acme.marking"));
        return asked.getLast();
    }

    @Test
    void thePublicMarketplaceIsAskedWhenNoAddressIsSet(@TempDir final Path dir) {
        assertEquals(URI.create("https://potjerodekool.ddns.net/marketplace-api/api/v1/plugins/com.acme.marking"),
                ask(dir.resolve("settings.toml"), Map.of()));
    }

    @Test
    void anAddressOfTheUserWins(@TempDir final Path dir) throws IOException {
        final Path settings = Files.writeString(dir.resolve("settings.toml"), "[marketplace]\nurl = \"https://own.example/\"\n");

        assertEquals("own.example", ask(settings, Map.of()).getHost());
        assertEquals("env.example", ask(settings, Map.of("NABU_MARKETPLACE_URL", "https://env.example")).getHost());
    }
}
