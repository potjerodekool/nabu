package io.github.potjerodekool.nabu.maven;

import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CompilerPluginsTest {

    @Test
    void coordinatesOrAnIdOfTheMarketplace() throws MojoExecutionException {
        assertEquals(new CompilerPlugins.Declaration("com.acme", "scanner", "3.1"),
                CompilerPlugins.Declaration.parse(" com.acme:scanner:3.1 "));
        assertEquals(new CompilerPlugins.Declaration("com.acme.jpa", null, "1.2.0"),
                CompilerPlugins.Declaration.parse("com.acme.jpa:1.2.0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.acme.jpa", "a:b:c:d", "a::1.0", ""})
    void anythingElseIsRefused(final String text) {
        assertThrows(MojoExecutionException.class, () -> CompilerPlugins.Declaration.parse(text));
    }
}
