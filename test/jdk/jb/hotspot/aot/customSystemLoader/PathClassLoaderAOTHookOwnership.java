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
 * @summary JBR-10798: ownership of a lazy install across a ClassFileLoadHook with reentry. The hook of an attempt for
 *          Base (agent attached after the binding, Base requested through loadClass) requests Base again on the same
 *          thread; that attempt fails (test-only injection at the mirror) and leaves Base PENDING. Meanwhile a lookup
 *          under the class-loading lock of Base blocks on that lock (no second installer), and a lookup without the
 *          lock finds nothing and waits for nothing. When the hook returns, the first attempt continues the install;
 *          both requests get the archived Base. The permission to reenter belongs to the attempt whose hook runs:
 *          a request from inside the define of the nested attempt (a breakpoint in ClassLoader.addClass, before the
 *          dictionary insert), with the outer hook of the same class still on the stack, gets a LinkageError instead
 *          of a third attempt over the unfinished one. (Ordinary loading has no reference outcome here: its third
 *          define of the class waits for the define placeholder of its own thread, a self-wait.)
 * @requires vm.jvmti
 * @requires vm.cds.supports.aot.class.linking
 * @requires vm.cds.write.archived.java.heap
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller -jar WhiteBox.jar jdk.test.whitebox.WhiteBox
 * @run main/othervm/native/timeout=600 PathClassLoaderAOTHookOwnership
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
public class PathClassLoaderAOTHookOwnership {
    static String classPath;

    public static void main(String[] args) throws Exception {
        String jar = System.getProperty("pathclassloader.jar");
        if (jar == null || !Files.isRegularFile(Path.of(jar))) {
            throw new SkippedException("-Dpathclassloader.jar=<real PathClassLoader JAR> is required");
        }
        String agent = Path.of(System.getProperty("test.nativepath"), System.mapLibraryName("LateClassFileLoadHook"))
                           .toAbsolutePath().toString();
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
        String cache = Path.of("hook-ownership.aot").toAbsolutePath().toString();
        java(List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=hook.aotconfig", "poc.lazy.LazyApp", "training"))
            .shouldHaveExitValue(0).shouldContain("LAZY_APP_COMPLETED training");
        java(List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=hook.aotconfig", "-XX:AOTCache=" + cache))
            .shouldHaveExitValue(0);

        System.out.println("CASE: reentry from the hook of Base fails; lookups under and without the lock; the hook returns");
        java(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache,
                     "-Djdk.test.aot.injectRestoreFailure=poc.lazy.Base:mirror",
                     "-XX:+EnableDynamicAgentLoading", "-XX:-CreateCoredumpOnCrash", "-Xlog:aot=info",
                     "poc.lazy.LazyApp", "hookowner", "none", agent, "reentergate:poc/lazy/Base"))
            .shouldHaveExitValue(0)
            .shouldContain("REENTER exception java.lang.OutOfMemoryError")       // the attempt from inside the hook
            .shouldContain("HOOKOWNER C class null alive=1 state=0x300 waiters=0") // PENDING, not claimed, no waiter
            .shouldContain("HOOK_GATE opened")
            .shouldContain("HOOKOWNER A class class poc.lazy.Base B class class poc.lazy.Base same=true Base alive=1 state=0x201")
            .shouldNotContain("claimed elsewhere")
            .shouldNotContain("DEADLOCK_SUSPECTED")
            .shouldContain("LAZY_APP_COMPLETED hookowner");

        String duplicate = "java.lang.LinkageError: loader com.intellij.util.lang.PathClassLoader @[0-9a-f]+ attempted duplicate "
                           + "class definition for poc.lazy.Base\\.";
        System.out.println("CASE: a request from the nested define of Base (breakpoint in ClassLoader.addClass) while the "
                           + "outer hook of Base is on the stack");
        List<String> options = new ArrayList<>(List.of("-XX:AOTMode=on", "-XX:AOTCache=" + cache));
        // a startup agent: the breakpoint capability is available only at OnLoad (the hook is enabled in VMInit)
        options.addAll(List.of("-agentpath:" + agent + "=vminit-reenterbp:poc/lazy/Base", "-XX:-CreateCoredumpOnCrash",
                               "-Xlog:aot=info", "poc.lazy.LazyApp", "request", "poc.lazy.Base"));
        java(options).shouldHaveExitValue(0)
            .shouldContain("AGENT_BREAKPOINT ClassLoader.addClass 0")
            .shouldContain("BPREQ exception java.lang.LinkageError: recursive request for class poc.lazy.Base while this "
                           + "thread installs it")
            .shouldContain("REENTER class")                                       // the nested attempt completes
            .shouldMatch("REQUEST " + duplicate + ".* alive=1 state=0x201")        // the outer request: the ordinary outcome
            .shouldContain("LAZY_APP_COMPLETED request");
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
