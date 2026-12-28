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
}
