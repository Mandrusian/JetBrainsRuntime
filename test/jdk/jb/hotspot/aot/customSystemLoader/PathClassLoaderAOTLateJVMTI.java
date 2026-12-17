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
 * @summary JBR-10798: a JVMTI agent attached after the binding enables ClassFileLoadHook; then a class of the
 *          SYSTEM set is requested. Ordinary loading posts the hook (and defines the transformed class); the
 *          lazy installation posts the hook with the
 *          class's bytes before the attempt: an observing agent gets the archived class, a transforming one a class
 *          defined from its bytes, archived subtypes move to ordinary loading, a PENDING class (an earlier attempt
 *          failed) is hooked at its next attempt and, if transformed, removed from the class loader data;
 *          reentry from the hook and a concurrent request give the ordinary outcomes.
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTLateJVMTI
 */

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jdk.test.lib.Platform;
import jdk.test.lib.compiler.CompilerUtils;
import jdk.test.lib.helpers.ClassFileInstaller;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.util.JarUtils;
import jtreg.SkippedException;

// Requires the real PathClassLoader JAR as PathClassLoaderAOTLinking (-Dpathclassloader.jar=<path>).
public class PathClassLoaderAOTLateJVMTI {
    static String classPath;
    static String childJar;
    static String cache;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        String agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                           .toAbsolutePath().toString();
        List<String> lazy = new ArrayList<>();
        Path pclJar = Path.of(jar).toAbsolutePath();
        Path src = Path.of(System.getProperty("test.src"), "lazy-app");
        Path appClasses = Path.of("lazy-classes");
        if (!CompilerUtils.compile(src.resolve("src"), appClasses, "-cp",
                                   pclJar + File.pathSeparator + System.getProperty("test.class.path"))) {
            throw new RuntimeException("Compilation of the application failed");
        }
        Path appJar = Path.of("lazy-app.jar").toAbsolutePath();
        JarUtils.createJarFile(appJar, appClasses);
        if (!CompilerUtils.compile(src.resolve("child"), Path.of("child-classes"), "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the child classes failed");
        }
        childJar = Path.of("lazy-child.jar").toAbsolutePath().toString();
        JarUtils.createJarFile(Path.of(childJar), Path.of("child-classes"));
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("late-jvmti.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=late.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=late.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        System.out.println("CASE: ordinary loading, the hook of Leaf requests Leaf again on the same thread (reference behaviour)");
        lazy.addAll(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache));
        long leafBytes = Files.size(Path.of("lazy-classes", "poc", "lazy", "Leaf.class"));
        for (List<String> mode : List.of(List.of("-XX:AOTMode=off"), lazy)) {
            OutputAnalyzer reenter = cflh(mode, agent, "reenter")
                .shouldHaveExitValue(0)
                .shouldContain("REENTER class")
                .shouldContain("REENTER returned to the outer hook")
                .shouldMatch("CFLH_REQUEST java.lang.LinkageError: loader com.intellij.util.lang.PathClassLoader @[0-9a-f]+ "
                             + "attempted duplicate class definition for poc.lazy.Leaf");
            expectCount(reenter, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);          // outer and inner hook
            System.out.println("REENTRANCY (" + mode.get(0) + "): "
                               + reenter.getStdout().lines().filter(l -> l.startsWith("REENTER ") || l.startsWith("CFLH poc/lazy/Leaf")
                                                                         || l.startsWith("CFLH_REQUEST")).toList());
        }

        System.out.println("CASE: dependencies of a linked class: the class named by LazyApp's verification constraint "
                           + "is loaded by its link, with ordinary loading and with the prelinked lazy LazyApp");
        java(List.of("-XX:AOTMode=off", "poc.lazy.LazyApp", "vdeps"))
            .shouldHaveExitValue(0).shouldContain("VDEPS ChildFirst alive=1");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                     "-Xlog:aot+link=debug", "poc.lazy.LazyApp", "vdeps"))
            .shouldHaveExitValue(0)
            .shouldMatch("custom poc.lazy.LazyApp linked: verification constraints checked now \\([0-9]+\\), bytecodes verified during assembly")
            .shouldContain("VDEPS ChildFirst alive=1 state=0x201");

        for (String option : List.of("observe", "modify")) {
            System.out.println("CASE: ordinary loading, agent " + option + ": the hook sees the class, the request succeeds");
            cflh(List.of("-XX:AOTMode=off"), agent, option)
                .shouldHaveExitValue(0)
                .shouldContain("CFLH poc/lazy/Leaf")
                .shouldContain("CFLH_REQUEST class class poc.lazy.Leaf")
                .shouldContain("LAZY_APP_COMPLETED cflh");
            System.out.println("CASE: lazy installation, agent " + option + ": one hook with the class's bytes, no crash");
            OutputAnalyzer o = cflh(lazy, agent, option)
                .shouldHaveExitValue(0)
                .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
                .shouldContain("CFLH_REQUEST class class poc.lazy.Leaf")
                .shouldContain("CFLH_USE poc.lazy.Leaf")
                .shouldContain("LAZY_APP_COMPLETED cflh");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 1);
            if (option.equals("observe")) {
                o.shouldContain("CFLH_STATE alive=1 state=0x201")                           // the archived class, READY
                 .shouldNotContain("Withdrawn AOT-linked class");
            } else {
                o.shouldContain("CFLH_STATE alive=1 state=0x400")                           // WITHDRAWN, a class from bytes
                 .shouldContain("Withdrawn AOT-linked class poc.lazy.Leaf of the custom system class loader: replaced by a ClassFileLoadHook");
            }
        }

        System.out.println("CASE: a transformed supertype (Base): Sub moves to ordinary loading (its own hook)");
        cflh(lazy, agent, "modify", "poc.lazy.Sub")
            .shouldHaveExitValue(0)
            .shouldContain("CFLH poc/lazy/Base").shouldContain("CFLH poc/lazy/Sub")
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Base of the custom system class loader: replaced by a ClassFileLoadHook")
            .shouldContain("Withdrawn AOT-linked class poc.lazy.Sub of the custom system class loader: a supertype was withdrawn")
            .shouldContain("CFLH_REQUEST class class poc.lazy.Sub")
            .shouldContain("CFLH_STATE alive=1 state=0x400")
            .shouldContain("CFLH_USE sub:base");
        cflh(List.of("-XX:AOTMode=off"), agent, "modify", "poc.lazy.Sub")
            .shouldHaveExitValue(0).shouldContain("CFLH poc/lazy/Base").shouldContain("CFLH poc/lazy/Sub")
            .shouldContain("CFLH_USE sub:base");

        System.out.println("CASE: a PENDING class (its install failed in addClass before the agent) is hooked at its next "
                           + "attempt: observed -> archived class; transformed -> class from bytes, the restored archived "
                           + "class off the class loader data");
        List<String> verifyGC = Platform.isDebugBuild() ? List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC") : List.of();
        for (String option : List.of("observe", "modify")) {
            List<String> options = new ArrayList<>(lazy);
            options.addAll(verifyGC);
            options.add("-Djdk.test.aot.injectRestoreFailure=poc.lazy.Leaf:addclass");
            OutputAnalyzer o = app(options, "cflhpending", agent, option)
                .shouldContain("FIRST java.lang.StackOverflowError")
                .shouldContain("PENDING alive=1 state=0x300 cldList=true mirror=true loaded=false dictionary=false hierarchy=false progress=3")
                .shouldContain("RETRY class class poc.lazy.Leaf")
                .shouldContain("USE poc.lazy.Leaf same=true");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 1);
            if (option.equals("observe")) {
                o.shouldContain("AFTER alive=1 state=0x201 cldList=true mirror=true loaded=true dictionary=true hierarchy=true progress=4")
                 .shouldContain("AFTER_GC alive=1 state=0x201");
            } else {
                // the class from bytes is alive; the archived one is off the CLD list, its mirror orphaned
                o.shouldContain("AFTER alive=1 state=0x400 cldList=false mirror=false loaded=false dictionary=false hierarchy=false")
                 .shouldContain("AFTER_GC alive=1 state=0x400 cldList=false mirror=false")
                 .shouldContain("(restored by an earlier attempt: removed from the class loader data)");
            }
        }
        List<String> offPending = new ArrayList<>(List.of("-XX:AOTMode=off", "-Djdk.test.aot.injectRestoreFailure=poc.lazy.Leaf:addclass"));
        app(offPending, "cflhpending", agent, "modify")
            .shouldContain("FIRST java.lang.StackOverflowError")
            .shouldContain("RETRY class class poc.lazy.Leaf")
            .shouldContain("USE poc.lazy.Leaf same=true");

        System.out.println("CASE: the define of the transformed bytes fails; the archived class is withdrawn all the same, "
                           + "the waiters wake, the next request goes the ordinary way (hook again); never the archived class");
        Path junk = Path.of("junk.class").toAbsolutePath();
        Files.write(junk, "not a class file".getBytes());
        Path noSuper = Path.of("leaf-nosuper-classes");
        if (!CompilerUtils.compile(Path.of(System.getProperty("test.src"), "lazy-app", "leaf-nosuper"), noSuper)) {
            throw new RuntimeException("Compilation of leaf-nosuper failed");
        }
        String noSuperLeaf = noSuper.resolve("poc/lazy/Leaf.class").toAbsolutePath().toString();
        // agent option, injection (or none), first outcome, second outcome
        String[][] failures = {
            {"replace:poc/lazy/Leaf:" + junk, "none", "java.lang.ClassFormatError", "java.lang.ClassFormatError"},
            {"replace:poc/lazy/Leaf:" + noSuperLeaf, "none", "java.lang.NoClassDefFoundError: poc/lazy/Gone",
             "java.lang.NoClassDefFoundError: poc/lazy/Gone"},
            {"modify", "poc.lazy.Leaf:addclass", "java.lang.StackOverflowError", "class class poc.lazy.Leaf"},
            {"modify", "poc.lazy.Leaf:addclass-after", "java.lang.OutOfMemoryError", "class class poc.lazy.Leaf"},
        };
        for (String[] f : failures) {
            for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
                List<String> options = new ArrayList<>(mode);
                options.addAll(verifyGC);
                options.add("-Djdk.test.aot.injectRestoreFailure=" + f[1]);
                OutputAnalyzer o = app(options, "cflhfail", agent, f[0])
                    .shouldContain("FIRST " + f[2])
                    .shouldContain("SECOND " + f[3]);
                expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);              // one hook per attempt
                if (mode == lazy) {
                    o.shouldContain("Withdrawn AOT-linked class poc.lazy.Leaf of the custom system class loader: replaced by a ClassFileLoadHook")
                     .shouldContain("STATE1 alive=").shouldMatch("STATE1 alive=[0-9]+ state=0x400")
                     .shouldMatch("STATE2 alive=[0-9]+ state=0x400 cldList=false mirror=false loaded=false dictionary=false")
                     .shouldNotMatch("STATE[12] alive=[0-9]+ state=0x2");                        // never the archived class
                }
                if (f[3].startsWith("class")) {
                    o.shouldContain("USE poc.lazy.Leaf");
                }
            }
        }
        System.out.println("CASE: the hook leaves a pending exception: the request gets it, the class stays claimable "
                           + "(lazy: PENDING), the next request completes (lazy: the archived class)");
        for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
            List<String> options = new ArrayList<>(mode);
            options.addAll(verifyGC);
            OutputAnalyzer o = app(options, "cflhfail", agent, "throw:poc/lazy/Leaf")
                .shouldContain("CFLH threw for poc/lazy/Leaf")
                .shouldContain("FIRST java.lang.IllegalStateException: thrown by the hook of poc/lazy/Leaf")
                .shouldContain("SECOND class class poc.lazy.Leaf")
                .shouldContain("USE poc.lazy.Leaf");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);                  // one hook per attempt
            if (mode == lazy) {
                o.shouldContain("STATE1 alive=0 state=0x300")
                 .shouldContain("STATE2 alive=1 state=0x201")
                 .shouldNotContain("Withdrawn AOT-linked class poc.lazy.Leaf");
            }
        }

        System.out.println("CASE: the hook requests the class (a nested attempt installs it), then leaves a pending "
                           + "exception: the outer request gets it, the result of the nested attempt stays");
        for (List<String> mode : List.of(lazy, List.of("-XX:AOTMode=off"))) {
            List<String> options = new ArrayList<>(mode);
            options.addAll(verifyGC);
            OutputAnalyzer o = app(options, "cflhfail", agent, "reenterthrow:poc/lazy/Leaf")
                .shouldContain("REENTER class")
                .shouldContain("FIRST java.lang.IllegalStateException: thrown by the hook of poc/lazy/Leaf")
                .shouldContain("SECOND class class poc.lazy.Leaf")
                .shouldContain("USE poc.lazy.Leaf");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);                  // outer and nested
            if (mode == lazy) {
                o.shouldContain("STATE1 alive=1 state=0x201")
                 .shouldContain("STATE2 alive=1 state=0x201")
                 .shouldNotContain("Withdrawn AOT-linked class poc.lazy.Leaf");
            }
        }

        System.out.println("CASE: a PENDING class (restored, its addClass failed) whose transformed define then fails");
        List<String> pendingJunk = new ArrayList<>(lazy);
        pendingJunk.addAll(verifyGC);
        pendingJunk.add("-Djdk.test.aot.injectRestoreFailure=poc.lazy.Leaf:addclass");
        OutputAnalyzer pj = app(pendingJunk, "cflhpending", agent, "replace:poc/lazy/Leaf:" + junk)
            .shouldContain("FIRST java.lang.StackOverflowError")
            .shouldContain("PENDING alive=1 state=0x300 cldList=true mirror=true")
            .shouldContain("RETRY java.lang.ClassFormatError")
            .shouldContain("RETRY2 java.lang.ClassFormatError")
            .shouldContain("(restored by an earlier attempt: removed from the class loader data)")
            .shouldContain("AFTER2 alive=0 state=0x400 cldList=false mirror=false loaded=false dictionary=false");
        expectCount(pj, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 2);

        System.out.println("CASE: a second request while the first one is in the hook waits and gets the same class");
        for (List<String> mode : List.of(lazy)) {
            OutputAnalyzer o = app(mode, "cflhconcurrent", agent, "slow")
                .shouldContain("CONCURRENT class class poc.lazy.Leaf / class class poc.lazy.Leaf same=true alive=1 state=0x201");
            expectCount(o, "CFLH poc/lazy/Leaf " + leafBytes + " bytes", 1);
        }
    }

    static void expectCount(OutputAnalyzer out, String line, int expected) {
        long n = out.getStdout().lines().filter(l -> l.equals(line)).count();
        if (n != expected) {
            throw new RuntimeException("expected " + expected + " x '" + line + "', got " + n);
        }
    }

    static OutputAnalyzer app(List<String> mode, String appMode, String agent, String option) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", appMode, childJar, agent, option));
        return java(options).shouldHaveExitValue(0)
                            .shouldContain("AGENT_ATTACHED " + (option.startsWith("replace:") ? "replace"
                                                                : option.startsWith("throw:") ? "throw"
                                                                : option.startsWith("reenterthrow:") ? "reenterthrow" : option))
                            .shouldContain("LAZY_APP_COMPLETED " + appMode);
    }

    static OutputAnalyzer cflh(List<String> mode, String agent, String option, String cls) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "cflh", childJar, agent, option, cls));
        return java(options).shouldContain("AGENT_ATTACHED " + option);
    }

    static OutputAnalyzer cflh(List<String> mode, String agent, String option) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                               "poc.lazy.LazyApp", "cflh", childJar, agent, option));
        return java(options).shouldContain("AGENT_ATTACHED " + option);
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
