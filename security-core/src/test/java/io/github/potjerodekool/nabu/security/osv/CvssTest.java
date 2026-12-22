package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CvssTest {

    @Test
    void scoresOfTheSpecificationExamples() {
        assertEquals(9.8, Cvss.baseScore("CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H"));
        assertEquals(7.5, Cvss.baseScore("CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:N/A:N"));
        assertEquals(10.0, Cvss.baseScore("CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:C/C:H/I:H/A:H"));
        assertEquals(6.1, Cvss.baseScore("CVSS:3.1/AV:N/AC:L/PR:N/UI:R/S:C/C:L/I:L/A:N"));
        assertEquals(4.3, Cvss.baseScore("CVSS:3.0/AV:N/AC:L/PR:L/UI:N/S:U/C:N/I:L/A:N"));
        assertEquals(0.0, Cvss.baseScore("CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:N/I:N/A:N"));
    }

    @Test
    void whatIsNotAV3VectorIsNotScored() {
        assertEquals(-1, Cvss.baseScore("AV:N/AC:L/Au:N/C:P/I:P/A:P"));
        assertEquals(-1, Cvss.baseScore("CVSS:4.0/AV:N/AC:L/AT:N/PR:N/UI:N/VC:H/VI:H/VA:H/SC:N/SI:N/SA:N"));
        assertEquals(-1, Cvss.baseScore("CVSS:3.1/AV:N/AC:L"));
        assertEquals(-1, Cvss.baseScore(null));
    }

    @Test
    void theBandsOfTheSpecification() {
        assertEquals(Severity.CRITICAL, Cvss.severity(9.0));
        assertEquals(Severity.HIGH, Cvss.severity(8.9));
        assertEquals(Severity.HIGH, Cvss.severity(7.0));
        assertEquals(Severity.MEDIUM, Cvss.severity(6.9));
        assertEquals(Severity.MEDIUM, Cvss.severity(4.0));
        assertEquals(Severity.LOW, Cvss.severity(3.9));
        assertEquals(Severity.LOW, Cvss.severity(0.1));
        assertEquals(Severity.INFO, Cvss.severity(0));
    }
}
