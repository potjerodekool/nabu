package io.github.potjerodekool.nabu.security.osv;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class MatcherTest {

    private static final Advisory GUAVA = OsvParser.parse("osv", OsvFixture.GUAVA);
    private static final String NAME = "com.google.guava:guava";

    @Test
    void aVersionInTheRangeIsAffectedAndTheFixIsTheRemedy() {
        final var match = Matcher.match(GUAVA, NAME, "32.1.2-jre");
        assertNotNull(match);
        assertEquals(List.of("32.1.3-jre"), match.fixedIn());
    }

    @Test
    void theFixedVersionAndLaterOnesAreNotAffected() {
        assertNull(Matcher.match(GUAVA, NAME, "32.1.3-jre"));
        assertNull(Matcher.match(GUAVA, NAME, "33.0.0-jre"));
    }

    @Test
    void versionsBeforeIntroducedAreNotAffectedAndIntroducedItselfIs() {
        assertNull(Matcher.match(GUAVA, NAME, "31.1-jre"));
        assertNotNull(Matcher.match(GUAVA, NAME, "32.0.0"));
        assertNull(Matcher.match(GUAVA, NAME, "32.0.0-rc1"));
    }

    @Test
    void anotherPackageIsNeverAffected() {
        assertNull(Matcher.match(GUAVA, "com.google.guava:failureaccess", "32.1.2-jre"));
    }

    @Test
    void aListedVersionIsAffectedWithoutARange() {
        final var slf4j = OsvParser.parse("osv", OsvFixture.SLF4J);
        assertNotNull(Matcher.match(slf4j, "org.slf4j:slf4j-api", "2.0.9"));
        assertNull(Matcher.match(slf4j, "org.slf4j:slf4j-api", "2.0.10"));
        assertEquals(List.of(), Matcher.match(slf4j, "org.slf4j:slf4j-api", "2.0.8").fixedIn());
    }

    @Test
    void lastAffectedIsAffectedAndWhatComesAfterIsNot() {
        final var lib = OsvParser.parse("osv", OsvFixture.LIB);
        assertNotNull(Matcher.match(lib, "org.example:lib", "0.1"));
        assertNotNull(Matcher.match(lib, "org.example:lib", "1.0"));
        assertNull(Matcher.match(lib, "org.example:lib", "1.0.1"));
        assertEquals(List.of(), Matcher.match(lib, "org.example:lib", "1.0").fixedIn());
    }

    @Test
    void severalRangesInOneRecordAndTheLowestFixAbove() {
        final var json = """
                {"id":"X-2","affected":[{"package":{"ecosystem":"Maven","name":"g:a"},"ranges":[{"type":"ECOSYSTEM","events":
                  [{"introduced":"0"},{"fixed":"1.5"},{"introduced":"2.0"},{"fixed":"2.3"}]}]}]}""";
        final var a = OsvParser.parse("osv", json);
        assertEquals(List.of("1.5"), Matcher.match(a, "g:a", "1.0").fixedIn());
        assertNull(Matcher.match(a, "g:a", "1.7"));
        assertEquals(List.of("2.3"), Matcher.match(a, "g:a", "2.1").fixedIn());
        assertNull(Matcher.match(a, "g:a", "2.3"));
    }

    @Test
    void theEventsAreReadInOrderOfVersionAndNotInTheOrderOfTheRecord() {
        final var json = """
                {"id":"X-3","affected":[{"package":{"ecosystem":"Maven","name":"g:a"},"ranges":[{"type":"ECOSYSTEM","events":
                  [{"fixed":"2.0"},{"introduced":"1.0"}]}]}]}""";
        final var a = OsvParser.parse("osv", json);
        assertNotNull(Matcher.match(a, "g:a", "1.5"));
        assertNull(Matcher.match(a, "g:a", "2.0"));
        assertNull(Matcher.match(a, "g:a", "0.9"));
    }

    @Test
    void aVersionThatCannotBeReadIsNotMatchedAndDoesNotFail() {
        assertNull(Matcher.match(GUAVA, NAME, "not a version!"));
    }
}
