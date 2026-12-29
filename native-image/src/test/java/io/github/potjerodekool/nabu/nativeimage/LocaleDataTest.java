package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocaleDataTest {

    @TempDir
    Path temp;

    @Test
    void englishOfTheUnitedStatesNeedsNoData() {
        assertEquals(List.of(), LocaleData.locales(List.of("en", "en-US")));
        assertEquals(List.of(Locale.of("nl", "NL"), Locale.UK), LocaleData.locales(List.of("nl_NL", "en-GB", "en-US")));
    }

    @Test
    void theConfigurationNamesTheDataOfTheLanguages() throws IOException {
        LocaleData.write(temp, List.of(Locale.of("nl", "NL")));

        final String config = Files.readString(temp.resolve("META-INF/native-image/reflect-config.json"));
        assertTrue(config.contains("\"sun.text.resources.cldr.ext.FormatData_nl\""), config);
        assertTrue(config.contains("\"sun.util.resources.cldr.ext.CurrencyNames_nl\""), config);
        assertTrue(!config.contains("FormatData_de\""), config);
        assertTrue(!Files.readString(temp.resolve("META-INF/services/sun.util.locale.provider.LocaleDataMetaInfo")).isBlank());
    }
}
