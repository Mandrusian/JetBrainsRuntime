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
 * @summary JBR-10798: an exception after the constraint binding of a lazily installed class of the SYSTEM set
 *          (test-only failures of the mirror, the resolved references, an array class, ClassLoader.addClass before
 *          and after the call) goes to the requester; the class keeps what the attempt did and the next request
 *          continues from there: READY, once on the CLD list (with its array classes), usable. Also with a full GC
 *          between the attempts (heap verification on debug builds) and with requesters waiting for the failing
 *          attempt (each gets its own attempt while the injection lasts). Loader constraints are checked by the
 *          define at each attempt: a constraint added by another loader before it gives the outcome of
 *          -XX:AOTMode=off.
 *          A completed ClassLoader.addClass is not repeated (one entry in ClassLoader.classes).
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=900 PathClassLoaderAOTRestoreRetry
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
public class PathClassLoaderAOTRestoreRetry {
    static final String OOM = "java.lang.OutOfMemoryError: Java heap space";
    static final String SOE = "java.lang.StackOverflowError: null";
    static String classPath;
    static String childJar;
    static String cache;

    public static void main(String[] args) throws Exception {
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
        if (!CompilerUtils.compile(src.resolve("child"), Path.of("child-classes"), "-cp", appClasses.toString())) {
            throw new RuntimeException("Compilation of the child classes failed");
        }
        childJar = Path.of("lazy-child.jar").toAbsolutePath().toString();
        JarUtils.createJarFile(Path.of(childJar), Path.of("child-classes"));
        classPath = pclJar + File.pathSeparator + appJar;
        cache = Path.of("retry.aot").toAbsolutePath().toString();

        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=retry.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=retry.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        // point, exception, step, failures seen by three requesters with two injected failures (addclass-after: the
        // completed addClass is not repeated, so the second injection is never reached)
        String[][] points = {{"mirror", OOM, "restore", "2"}, {"refs", OOM, "restore", "2"},
                             {"addclass", SOE, "define", "2"}, {"addclass-after", OOM, "define", "1"}};
        for (String[] p : points) {
            String point = p[0], error = p[1], step = p[2];
            int waiterFailures = Integer.parseInt(p[3]);
            System.out.println("CASE: " + point + ", one request fails, the next one continues");
            retry("poc.lazy.Leaf", "poc.lazy.Leaf:" + point, 0, false)
                .shouldContain("FIRST " + error)
                .shouldMatch("Install of AOT-linked class poc.lazy.Leaf of the custom system class loader failed \\("
                             + step + "\\), to be continued")
                .shouldContain("STATE_BETWEEN class=0x300")                       // PENDING
                .shouldContain("RETRY class class poc.lazy.Leaf")
                .shouldContain("STATE_AFTER class=0x2 alive=1/0/0")
                .shouldContain("USE poc.lazy.Leaf [[Lpoc.lazy.Leaf; loader=true");
            System.out.println("CASE: " + point + ", a full GC between the attempts (class with supertypes and archived arrays)");
            retry("poc.lazy.Mid", "poc.lazy.Mid:" + point, 0, true)
                .shouldContain("FIRST " + error)
                .shouldContain("STATE_BETWEEN class=0x300")
                .shouldContain("GC_BETWEEN done")
                .shouldContain("RETRY class class poc.lazy.Mid")
                .shouldContain("STATE_AFTER class=0x2 alive=1/1/1")
                .shouldContain("USE sub:base [[Lpoc.lazy.Mid; loader=true");
            System.out.println("CASE: " + point + ", two requesters wait for the failing attempt; two failures injected");
            OutputAnalyzer w = retry("poc.lazy.Leaf", "poc.lazy.Leaf:" + point + ":2", 2, false,
                                     "-Djdk.test.aot.restorePause=poc.lazy.Leaf:after-claim")
                .shouldContain("RELEASING")
                .shouldContain("STATE_BETWEEN class=0x201")
                .shouldContain("STATE_AFTER class=0x2 alive=1/0/0");
            expectCount(w, "RESULT " + error, waiterFailures);
            expectCount(w, "RESULT class class poc.lazy.Leaf", 3 - waiterFailures);
        }

        System.out.println("CASE: define fails in addClass (before / after the call); before the next request the child "
                           + "loader defines its own Shared and adds a constraint: the outcome of ordinary loading; the "
                           + "PENDING class is not loaded, not in the dictionary or the hierarchy, also after a full GC");
        List<String> verifyGC = Platform.isDebugBuild() ? List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC") : List.of();
        for (String injection : List.of("addclass", "addclass-after"))
        for (List<String> mode : List.of(List.of("-XX:AOTMode=off"),
                                         List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache))) {
            List<String> options = new ArrayList<>(mode);
            options.addAll(verifyGC);
            String entries = injection.equals("addclass") ? "entries=0 distinct=0" : "entries=1 distinct=1";
            OutputAnalyzer o = app(options, "poc.lazy.Shared:" + injection, "retrybind", childJar)
                .shouldContain("RETRY3 java.lang.LinkageError: loader constraint violation")
                .shouldMatch("PENDING_INFO_AFTER_GC .*" + entries)
                .shouldContain("FIRST " + (injection.equals("addclass") ? SOE : OOM))
                .shouldContain("CALLER value api")
                .shouldContain("RETRY1 java.lang.LinkageError: loader constraint violation: loader com.intellij.util.lang.PathClassLoader")
                .shouldMatch("RETRY2 java.lang.LinkageError: loader constraint violation: .* wants to load class poc.lazy.Shared")
                .shouldContain("CALLER_AGAIN value api");
            if (mode.size() > 1) {
                String visible = "cldList=true mirror=true loaded=false dictionary=false hierarchy=false progress="
                                 + (injection.equals("addclass") ? "3" : "4");
                o.shouldContain("PENDING_INFO " + visible + " " + entries)
                 .shouldContain("PENDING_INFO_AFTER_GC " + visible + " " + entries)
                 .shouldContain("STATE_BETWEEN constraint=0")                    // the failed define recorded nothing
                 .shouldContain("STATE_AFTER_CALLER constraint=2")
                 .shouldMatch("Install of AOT-linked class poc.lazy.Shared of the custom system class loader failed "
                              + "\\(define\\), to be continued: java.lang.LinkageError: loader constraint violation");
            }
        }

        System.out.println("CASE: a constraint added while the install is restored and before its define: it wins, the "
                           + "define fails with the LinkageError, the class stays PENDING (as constraint first with AOT off)");
        app(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                    "-Djdk.test.aot.restorePause=poc.lazy.Shared:before-define"),
            "none", "visibility", childJar)
            .shouldContain("CALLER_DURING value api")
            .shouldContain("ATTEMPT java.lang.LinkageError: loader constraint violation: loader com.intellij.util.lang.PathClassLoader")
            .shouldContain("STATE_AFTER_ATTEMPT constraint=2 cldList=true mirror=true loaded=false dictionary=false "
                           + "hierarchy=false progress=3")
            .shouldContain("CALLER_AFTER value api")
            .shouldContain("RETRY java.lang.LinkageError: loader constraint violation: loader com.intellij.util.lang.PathClassLoader");

        System.out.println("CASE: asynchronous exception in ClassLoader.addClass after the append (JVMTI StopThread from "
                           + "a breakpoint, agent loaded at startup): lazy installation and ordinary loading");
        String agent = "-agentpath:" + Path.of(System.getProperty("test.nativepath"),
                                               System.mapLibraryName("AddClassAsyncException")) + "=Lpoc/lazy/Leaf;";
        app(List.of("-XX:AOTMode=off", agent), "none", "async")
            .shouldContain("ASYNC_STOP_THREAD Lpoc/lazy/Leaf; err=0")
            .shouldContain("FIRST java.lang.InternalError: asynchronous (JVMTI StopThread) entries=1 distinct=1")
            .shouldContain("RETRY class class poc.lazy.Leaf entries=2 distinct=2");
        // with the lazy set (startup agents are supported by capability): the same count of ClassLoader.classes
        // entries as ordinary loading; the archived class is defined once (one distinct mirror)
        app(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache, agent), "none", "async")
            .shouldContain("Bound 10 AOT-linked class(es) in the custom system class loader")
            .shouldContain("ASYNC_STOP_THREAD Lpoc/lazy/Leaf; err=0")
            .shouldContain("FIRST java.lang.InternalError: asynchronous (JVMTI StopThread) entries=1 distinct=1")
            .shouldContain("RETRY class class poc.lazy.Leaf entries=2 distinct=1");

        System.out.println("CASE: repeated addClass failures: entries of the class in ClassLoader.classes");
        List<String> lazy = List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache);
        app(lazy, "poc.lazy.Leaf:addclass-after:5", "addrepeat", "poc.lazy.Leaf")
            .shouldContain("ADDREPEAT class class poc.lazy.Leaf failures=1 entries=1 distinct=1 sameAsResult=1");
        app(lazy, "poc.lazy.Leaf:addclass:5", "addrepeat", "poc.lazy.Leaf")
            .shouldContain("ADDREPEAT class class poc.lazy.Leaf failures=5 entries=1 distinct=1 sameAsResult=1");
        // reference: ordinary loading keeps one class per attempt whose addClass completed
        app(List.of("-XX:AOTMode=off"), "poc.lazy.Leaf:addclass-after:5", "addrepeat", "poc.lazy.Leaf")
            .shouldContain("ADDREPEAT class class poc.lazy.Leaf failures=5 entries=6 distinct=6 sameAsResult=1");
        for (String array : List.of("[Lpoc.lazy.Mid;", "[[Lpoc.lazy.Mid;")) {
            System.out.println("CASE: mirror of the array class " + array + " (outer dimension restored before), GC between");
            retry("poc.lazy.Mid", array + ":mirror", 0, true)
                .shouldContain("Injected restore failure at mirror of " + array)
                .shouldContain("FIRST " + OOM)
                .shouldContain("RETRY class class poc.lazy.Mid")
                .shouldContain("STATE_AFTER class=0x2 alive=1/1/1")
                .shouldContain("USE sub:base [[Lpoc.lazy.Mid; loader=true");
        }
    }

    static OutputAnalyzer app(List<String> mode, String injection, String... appArgs) throws Exception {
        List<String> options = new ArrayList<>(mode);
        options.addAll(List.of("-Xlog:aot=info", "-Djdk.test.aot.injectRestoreFailure=" + injection, "poc.lazy.LazyApp"));
        options.addAll(List.of(appArgs));
        return java(options).shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED " + appArgs[0]);
    }

    static void expectCount(OutputAnalyzer out, String line, int expected) {
        long n = out.getStdout().lines().filter(l -> l.equals(line)).count();
        if (n != expected) {
            throw new RuntimeException("expected " + expected + " x '" + line + "', got " + n);
        }
    }

    static OutputAnalyzer retry(String cls, String injection, int waiters, boolean gc, String... extra) throws Exception {
        List<String> options = new ArrayList<>(List.of("-XX:AOTMode=on",
                                                       "-XX:AOTCache=" + cache, "-Xlog:aot=info",
                                                       "-Djdk.test.aot.injectRestoreFailure=" + injection));
        if (gc && Platform.isDebugBuild()) {
            options.addAll(List.of("-XX:+VerifyBeforeGC", "-XX:+VerifyAfterGC"));
        }
        options.addAll(List.of(extra));
        options.addAll(List.of("poc.lazy.LazyApp", "retry", cls, Integer.toString(waiters), gc ? "gc" : "nogc"));
        return java(options).shouldHaveExitValue(0)
                            .shouldContain("Injected restore failure at")
                            .shouldContain("LAZY_APP_COMPLETED retry")
                            .shouldNotContain("DEADLOCK_SUSPECTED");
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
