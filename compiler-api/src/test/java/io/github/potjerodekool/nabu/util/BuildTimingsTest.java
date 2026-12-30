package io.github.potjerodekool.nabu.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildTimingsTest {

    @Test
    void eachStepEndsTheOneBeforeIt() {
        BuildTimings.start("first");
        BuildTimings.step("second");
        final List<BuildTimings.Step> steps = BuildTimings.stop();

        assertEquals(List.of("first", "second"), steps.stream().map(BuildTimings.Step::name).toList());
        assertTrue(steps.stream().allMatch(step -> step.wallMillis() >= 0 && step.peakBytes() != 0));
    }

    @Test
    void withoutAStartNothingIsMeasured() {
        BuildTimings.step("ignored");

        assertEquals(List.of(), BuildTimings.stop());
    }

    @Test
    void theReportsNameTheStepsAndTheTotal() {
        final List<BuildTimings.Step> steps = List.of(new BuildTimings.Step("emit", 1500, 3000, 2L << 30),
                new BuildTimings.Step("link \"it\"", 500, -1, -1));

        final String table = BuildTimings.table(steps);
        final String json = BuildTimings.json(steps);

        assertTrue(table.contains("emit") && table.contains("2.0 GB") && table.contains("total"), table);
        assertTrue(json.contains("\"name\": \"link \\\"it\\\"\", \"wallMillis\": 500, \"cpuMillis\": -1"), json);
    }

    @Test
    void theResidentMemoryOfLinuxIsInKilobytes() {
        assertEquals(2048 * 1024, BuildTimings.residentBytes(List.of("VmPeak:  9999 kB", "VmRSS:\t  2048 kB")));
        assertEquals(-1, BuildTimings.residentBytes(List.of()));
    }
}
