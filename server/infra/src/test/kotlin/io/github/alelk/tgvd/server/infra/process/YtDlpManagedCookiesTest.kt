package io.github.alelk.tgvd.server.infra.process

import io.github.alelk.tgvd.server.infra.config.ProxyConfig
import io.github.alelk.tgvd.server.infra.config.YtDlpConfig
import io.github.alelk.tgvd.server.infra.service.SystemSettingsHolder
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.nio.file.Files

/** Cookies pasted in the settings are a mutable jar: what yt-dlp writes back must reach the next run. */
class YtDlpManagedCookiesTest :
    FunSpec({
        val workDir = Files.createTempDirectory("tgvd-cookies").toFile()
        val seen = File(workDir, "seen")
        val paths = File(workDir, "paths")
        val url = "https://youtu.be/x"

        /** A stand-in yt-dlp: records the jar it was given, then appends a "rotated" cookie to it. */
        val script = File(workDir, "yt-dlp").apply {
            writeText(
                """
                |#!/bin/sh
                |while [ "$1" != "--cookies" ]; do shift; done
                |echo "$2" >> '${paths.absolutePath}'
                |{ cat "$2"; echo ----; } >> '${seen.absolutePath}'
                |printf '.youtube.com\trotated\n' >> "$2"
                |sleep 0.3
                |exit 1
                """.trimMargin() + "\n",
            )
            setExecutable(true)
        }

        var content = ""
        val settings = mockk<SystemSettingsHolder> {
            every { ytDlpConfig } answers { YtDlpConfig(path = script.absolutePath, cookiesContent = content) }
            every { proxyConfig } returns ProxyConfig()
        }
        val jarDir = File(workDir, "data")
        fun runner() = YtDlpRunner(settings, poTokenProviderUrl = null, dataDirectory = jarDir)
        fun runs() = seen.readText().split("----\n").dropLast(1)

        beforeTest {
            seen.delete()
            paths.delete()
            jarDir.deleteRecursively()
        }
        afterSpec { workDir.deleteRecursively() }

        test("cookies written back by yt-dlp are used by the next run, also after a restart") {
            content = ".youtube.com\toriginal\n"

            runner().extract(url)
            runner().extract(url)

            runs()[0] shouldNotContain "rotated"
            runs()[1] shouldContain "rotated"
        }

        test("newly saved cookies replace the jar") {
            content = ".youtube.com\told\n"
            val runner = runner()
            runner.extract(url)

            content = ".youtube.com\tnew\n"
            runner.extract(url)

            runs()[1] shouldBe content
        }

        test("parallel runs get their own copy and leave one consistent jar behind") {
            content = ".youtube.com\toriginal\n"
            val runner = runner()

            coroutineScope { List(2) { async { runner.extract(url) } }.awaitAll() }
            paths.readLines().distinct().size shouldBe 2
            runner.extract(url)

            runs().last() shouldBe ".youtube.com\toriginal\n.youtube.com\trotated\n"
            paths.readLines().none { File(it).exists() } shouldBe true
        }
    })
