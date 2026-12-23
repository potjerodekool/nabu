package io.github.potjerodekool.nabu.security.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyringTest {

    private static final String KEY = "ed25519:" + "A".repeat(43);

    @Test
    void aPublisherIsOnlyInTheKeyringWithAReviewThatCanBeLookedUp() {
        final var entries = Keyring.parse("""
                # a comment
                good %s https://github.com/potjerodekool/nabu/pull/1   # the review
                no-review %s
                http-review %s http://example.org/review
                empty-review %s https://
                not-a-key ed448:xyz https://example.org/review
                good-two %s https://example.org/review/2
                """.formatted(KEY, KEY, KEY, KEY, KEY));
        assertEquals(2, entries.size(), entries.toString());
        assertEquals(new Keyring.Entry("good", KEY, "https://github.com/potjerodekool/nabu/pull/1"), entries.get(0));
        assertEquals("good-two", entries.get(1).name());
        assertTrue(Keyring.parse("").isEmpty());
    }

    @Test
    void theKeyringThatComesWithNabuHasNoEntryWithoutAReview() {
        Keyring.entries().forEach(e -> assertTrue(e.review().startsWith("https://"), e.toString()));
    }
}
