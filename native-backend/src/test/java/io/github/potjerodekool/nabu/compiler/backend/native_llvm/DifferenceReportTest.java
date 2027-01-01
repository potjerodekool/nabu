package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.ClosureInfo;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DifferenceReportTest {

    @Test
    void saysWhyAMethodHasNoImplementationAndWhoCallsIt() {
        ClosureInfo.reset(node -> node.startsWith("app/Native")
                ? List.of(node, "app/Main.main([Ljava/lang/String;)V", "reflection config")
                : List.of(node));
        ClosureInfo.add("app.Native_read", ClosureInfo.Kind.NATIVE, "app/Native.read(I)I");
        ClosureInfo.add("app.Gone_run", ClosureInfo.Kind.MISSING, "app/Gone.run()V");
        ClosureInfo.add("java.util.List_size", ClosureInfo.Kind.ABSTRACT, "java/util/List.size()I");

        final var findings = DifferenceReport.findings(
                List.of("app.Gone_run", "app.Native_read$I32", "java.util.List_size", "x.Unknown_call",
                        "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ReferenceSupport_get0",
                        // written in the runtime as JCL_NS("accept0"): the runtime has it
                        "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.NetSupport_accept0"),
                List.of("app.Other_field"));

        assertEquals(List.of("NABU-N003 app.Gone_run", "NABU-N001 app.Native_read$I32", "NABU-N005 x.Unknown_call",
                        "NABU-N006 app.Other_field"),
                findings.stream().map(finding -> finding.code().id() + " " + finding.subject()).toList());
        final String text = String.join("\n", DifferenceReport.lines(findings));
        assertTrue(text.contains("""
                app.Native_read$I32
                    from a root of the build
                      -> app.Main.main
                      -> app.Native.read"""), text);
    }

    @Test
    void listsThePlacesOfOneClassTogetherWithTheCallersOfOne() {
        ClosureInfo.reset(node -> node.startsWith("app/Native.far")
                ? List.of(node, "app/Main.run()V", "app/Main.main([Ljava/lang/String;)V")
                : List.of(node, "app/Main.main([Ljava/lang/String;)V"));
        ClosureInfo.add("app.Native_far", ClosureInfo.Kind.NATIVE, "app/Native.far()V");
        ClosureInfo.add("app.Native_near", ClosureInfo.Kind.NATIVE, "app/Native.near()V");

        final var lines = DifferenceReport.lines(DifferenceReport.findings(
                List.of("app.Native_near", "app.Native_far"),
                List.of("app.Other_A_FIELD", "app.Other_B_FIELD", "app.Third_field")));

        assertEquals(List.of("app.Native_near", "    from app.Main.main", "      -> app.Native.near", "app.Native_far"),
                lines.subList(3, 7), lines.toString());
        assertEquals("# app.Native (2), with the callers of the first", lines.get(2));
        assertTrue(String.join("\n", lines).contains("""
                # app.Other (2)
                app.Other_A_FIELD
                app.Other_B_FIELD

                app.Third_field"""), lines.toString());
    }
}
