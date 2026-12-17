/*
 * Copyright (c) 2026, JetBrains s.r.o. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 *
 */

/*
 * @test
 * @summary JBR-10943: -XX:[+-]AOTLazyCustomSystemLoaderClasses and -XX:[+-]AOTRestrictCustomSystemLoaderCPEntries are
 *          obsolete: accepted with a warning and ignored. They no longer select a mode: the SYSTEM set is assembled with
 *          restricted CP entries and installed on request whatever form is given at the assembly or the run.
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=600 PathClassLoaderAOTObsoleteFlags
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTObsoleteFlags {
    static final List<String> FLAGS = List.of("AOTLazyCustomSystemLoaderClasses", "AOTRestrictCustomSystemLoaderCPEntries");
    static String classPath;

    public static void main(String[] args) throws Exception {
        for (String flag : FLAGS) {
            for (String form : List.of("-XX:+" + flag, "-XX:-" + flag)) {
                for (boolean unlock : new boolean[] {true, false}) {
                    System.out.println("CASE: " + form + (unlock ? " with" : " without") + " -XX:+UnlockExperimentalVMOptions");
                    List<String> options = new ArrayList<>(unlock ? List.of("-XX:+UnlockExperimentalVMOptions") : List.of());
                    options.addAll(List.of(form, "-version"));
                    ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                        .shouldHaveExitValue(0)
                        .shouldContain("Ignoring option " + flag + "; support was removed in");
                }
            }
        }

        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("lazy-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        classPath = pclJar + File.pathSeparator + appJar;
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=obsolete.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        for (String assembly : List.of("-XX:+AOTRestrictCustomSystemLoaderCPEntries", "-XX:-AOTRestrictCustomSystemLoaderCPEntries")) {
            String cache = (assembly.contains("+") ? "plus" : "minus") + ".aot";
            System.out.println("CASE: assembly with " + assembly);
            java(List.of(assembly, "-XX:AOTMode=create", "-XX:AOTConfiguration=obsolete.aotconfig", "-XX:AOTCache=" + cache))
                .shouldHaveExitValue(0).shouldContain("Ignoring option AOTRestrictCustomSystemLoaderCPEntries");
            for (String run : List.of("-XX:+AOTLazyCustomSystemLoaderClasses", "-XX:-AOTLazyCustomSystemLoaderClasses")) {
                System.out.println("CASE: run of the cache of " + assembly + " with " + run);
                java(List.of(run, "-XX:AOTMode=on", "-XX:AOTCache=" + cache, "-Xlog:aot=info", "poc.lazy.LazyApp", "basic"))
                    .shouldHaveExitValue(0)
                    .shouldContain("Ignoring option AOTLazyCustomSystemLoaderClasses")
                    .shouldContain("Binding 10 AOT-linked class(es) in the custom system class loader, installed on request")
                    .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                    .shouldContain("BASIC id=sub:base shared=true/true")
                    .shouldContain("ALIVE Base=1 Sub=1 Leaf=0");   // installed on request: Leaf was not requested
            }
        }
    }

    static OutputAnalyzer java(List<String> extra) throws Exception {
        List<String> options = new ArrayList<>(List.of(
            "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
            "-Xbootclasspath/a:" + ClassFileInstaller.getJarPath("WhiteBox.jar"),
            "-XX:+AOTAllowCustomSystemClassLoader", "-XX:+AOTLinkCustomSystemLoaderClasses",
            "-Djava.system.class.loader=com.intellij.util.lang.PathClassLoader",
            "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-cp", classPath));
        options.addAll(extra);
        return ProcessTools.executeProcess(ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new)))
                           .shouldNotContain("A fatal error has been detected");
    }
}
