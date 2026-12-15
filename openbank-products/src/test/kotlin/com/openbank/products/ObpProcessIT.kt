// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products

import com.openbank.products.cli.Obp
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The `obp` CLI as a REAL process: a fresh JVM launched on the test runtime classpath, reading the
 * committed artefacts from a working directory on disk, communicating through real stdout/stderr
 * streams and `exitProcess` codes. [ObpCliTest] drives [Obp.run] in-process and so cannot see the
 * application entrypoint, the process exit path, or a working directory that is not the module
 * root — this IT closes that gap and is the closest thing the module has to the services'
 * RestAssured-over-real-HTTP integration shape.
 *
 * Runs from the module dir (`tasks.test` workingDir = projectDir); the committed IR tree is
 * copied into a temp dir so the check runs against real files without touching them.
 */
class ObpProcessIT {

    private val moduleDir: Path = Path.of(System.getProperty("user.dir"))
    private val javaBinary: Path = Path.of(System.getProperty("java.home"), "bin", "java")

    private data class Outcome(val exit: Int, val stdout: String, val stderr: String)

    private fun obp(dir: Path, vararg args: String): Outcome {
        val process = ProcessBuilder(
            javaBinary.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            "com.openbank.products.cli.Obp",
            *args,
        ).directory(dir.toFile()).start()
        val stdout = process.inputStream.readBytes().decodeToString()
        val stderr = process.errorStream.readBytes().decodeToString()
        assertThat(process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            .describedAs("obp %s terminated", args.joinToString(" "))
            .isTrue()
        return Outcome(process.exitValue(), stdout, stderr)
    }

    private fun copyCommittedIr(target: Path) {
        val committed = moduleDir.resolve("ir")
        assertThat(committed).describedAs("committed IR directory (user.dir=%s)", moduleDir).isDirectory()
        val copied = Files.walk(committed).use { walk ->
            walk.filter { Files.isRegularFile(it) }.map { file ->
                val dest = target.resolve("ir").resolve(committed.relativize(file).toString())
                Files.createDirectories(dest.parent)
                Files.copy(file, dest)
                dest
            }.toList()
        }
        assertThat(copied).describedAs("IR files copied from %s", committed).isNotEmpty()
    }

    @Test
    fun `compile all --check passes against a pristine copy of the committed IR in a real process`(@TempDir tmp: Path) {
        copyCommittedIr(tmp)

        val outcome = obp(tmp, "compile", "all", "--check")
        assertThat(outcome.exit)
            .describedAs("obp stdout:%n%s%nobp stderr:%n%s", outcome.stdout, outcome.stderr)
            .isEqualTo(Obp.EXIT_OK)
        assertThat(outcome.stdout).contains("\"ok\":true")
        assertThat(outcome.stdout)
            .doesNotContain("\"status\":\"drift\"")
            .doesNotContain("\"status\":\"missing\"")
        assertThat(outcome.stderr).isEmpty()
    }

    @Test
    fun `the golden scenario suite passes end to end in a real process`(@TempDir tmp: Path) {
        val outcome = obp(tmp, "test")
        assertThat(outcome.exit).isEqualTo(Obp.EXIT_OK)
        assertThat(outcome.stdout).contains("\"ok\":true", "\"failed\":0")
    }

    @Test
    fun `a tampered committed IR fails the check with exit 1 and a missing portfolio is exit 65`(@TempDir tmp: Path) {
        copyCommittedIr(tmp)
        val tampered = tmp.resolve("ir/savings-fixed.json")
        Files.writeString(tampered, Files.readString(tampered).replace("0.0250", "0.0350"))

        val drift = obp(tmp, "compile", "all", "--check")
        assertThat(drift.exit).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(drift.stdout).contains("\"status\":\"drift\"")
        assertThat(drift.stderr).contains("differ from the DSL")

        val missing = obp(tmp, "simulate", "savings-fixed", "--portfolio", "absent.json")
        assertThat(missing.exit).isEqualTo(Obp.EXIT_INPUT)
        assertThat(missing.stdout).isEmpty()
        assertThat(missing.stderr).contains("\"inputError\"")
    }

    private companion object {
        const val PROCESS_TIMEOUT_SECONDS = 60L
    }
}
