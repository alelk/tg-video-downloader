package io.github.alelk.tgvd.server.infra.process

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private val logger = KotlinLogging.logger {}

/** The volume of the server image when it is there, otherwise the system temp directory (local runs). */
internal fun defaultDataDirectory(): File = File("/app/data").takeIf { it.isDirectory && it.canWrite() }
    ?: File(System.getProperty("java.io.tmpdir"), "tgvd")

/**
 * The cookie jar made from the cookies pasted in the settings.
 *
 * yt-dlp writes the cookies the site rotated back into the file it was given, so the jar is rewritten
 * from the settings only when the pasted text changes. Every run works on its own copy; the copy becomes
 * the jar unless the jar has changed meanwhile (another run finished first, or new text was saved).
 */
internal class ManagedCookies(private val directory: File) {
    private val jar = File(directory, "cookies.txt")
    private val sourceHash = File(directory, "cookies.source-sha256")

    inner class Session(val file: File, private val base: ByteArray) : AutoCloseable {
        override fun close() = keep(file, base)
    }

    @Synchronized
    fun open(content: String): Session {
        Files.createDirectories(directory.toPath())
        val hash = MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).toHexString()
        if (!jar.exists() || !sourceHash.exists() || sourceHash.readText() != hash) {
            replaceJar(newCopy(content.toByteArray()))
            sourceHash.writeText(hash)
        }
        val base = jar.readBytes()
        return Session(newCopy(base), base)
    }

    @Synchronized
    private fun keep(copy: File, base: ByteArray) {
        try {
            if (copy.length() > 0 && jar.readBytes().contentEquals(base)) replaceJar(copy)
        } catch (e: IOException) {
            logger.warn(e) { "Failed to keep the cookies yt-dlp wrote back" }
        } finally {
            copy.delete()
        }
    }

    /** A temp file is readable by its owner only, which suits a session secret. */
    private fun newCopy(bytes: ByteArray): File =
        Files.createTempFile(directory.toPath(), "run-", ".txt").toFile().apply { writeBytes(bytes) }

    private fun replaceJar(source: File) {
        Files.move(source.toPath(), jar.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
}
