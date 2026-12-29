package com.v2ray.ang.root

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

class RootProcessRunnerTest {
    private fun resolvePosixShell(): String? {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val candidates = ArrayList<String>()
        candidates.add(System.getenv("HOTARU_TEST_SH").orEmpty())
        candidates.add("sh")
        if (isWindows) {
            candidates.add("C:\\Program Files\\Git\\bin\\sh.exe")
            candidates.add("C:\\Program Files\\Git\\usr\\bin\\sh.exe")
            val packages = System.getenv("LOCALAPPDATA")?.let { File(it, "Microsoft\\WinGet\\Packages") }
            packages?.listFiles()?.firstOrNull { it.name.startsWith("Git.MinGit_") }?.let { dir ->
                candidates.add(File(dir, "usr\\bin\\sh.exe").absolutePath)
                candidates.add(File(dir, "bin\\sh.exe").absolutePath)
            }
        }
        for (candidate in candidates) {
            if (candidate.isBlank()) continue
            val f = File(candidate)
            if (f.isAbsolute) {
                if (f.isFile) return f.absolutePath
            } else {
                val probe = runCatching {
                    ProcessBuilder(candidate, "-c", "exit 0").redirectErrorStream(true).start().waitFor(3, TimeUnit.SECONDS)
                }.getOrDefault(false)
                if (probe) return candidate
            }
        }
        return null
    }

    private fun requireShell(): String? {
        val sh = resolvePosixShell()
        assumeTrue(sh != null, "POSIX sh is not available on this host; skipping root process runner shell tests")
        return sh
    }

    /** Scripts use only POSIX shell builtins so they run with Git MinGit sh (no coreutils required). */
    private fun shellArgs(sh: String, script: String): List<String> = listOf(sh, "-c", script)

    @Test fun `a silent blocked command respects its deadline`() {
        val sh = requireShell() ?: return
        val start = System.nanoTime()
        val result = RootProcessRunner.run(shellArgs(sh, "while :; do :; done"), 150)
        assertEquals(-1, result.code)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1500)
    }

    @Test fun `inherited stdout cannot hold a completed command open`() {
        val sh = requireShell() ?: return
        val start = System.nanoTime()
        val result = RootProcessRunner.run(shellArgs(sh, "i=0; while [ \$i -lt 50000 ]; do i=\$((i+1)); done & echo complete"), 3000)
        assertEquals(0, result.code)
        assertTrue(result.output.contains("complete"))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1500)
    }

    @Test fun `large output is drained without unbounded retention`() {
        val sh = requireShell() ?: return
        val script = "i=0; while [ \$i -lt 30000 ]; do echo 0123456789012345678901234567890123456789; i=\$((i+1)); done"
        val result = RootProcessRunner.run(shellArgs(sh, script), 5000, 4096)
        assertEquals(0, result.code)
        assertEquals(4096, result.output.length)
    }

    @Test fun `failure status and diagnostic output survive`() {
        val sh = requireShell() ?: return
        val result = RootProcessRunner.run(shellArgs(sh, "echo lock-unavailable >&2; exit 4"), 1000)
        assertEquals(4, result.code)
        assertTrue(result.output.contains("lock-unavailable"))
    }
}

