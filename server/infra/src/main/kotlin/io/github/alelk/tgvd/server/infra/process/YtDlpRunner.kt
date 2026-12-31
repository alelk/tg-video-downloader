package io.github.alelk.tgvd.server.infra.process

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.github.alelk.tgvd.domain.common.ChannelId
import io.github.alelk.tgvd.domain.common.DomainError
import io.github.alelk.tgvd.domain.common.Extractor
import io.github.alelk.tgvd.domain.common.FilePath
import io.github.alelk.tgvd.domain.common.JobId
import io.github.alelk.tgvd.domain.common.LocalDate
import io.github.alelk.tgvd.domain.common.Url
import io.github.alelk.tgvd.domain.common.VideoId
import io.github.alelk.tgvd.domain.storage.DownloadPolicy
import io.github.alelk.tgvd.domain.track.AudioTrackSelector
import io.github.alelk.tgvd.domain.track.SubtitleSelector
import io.github.alelk.tgvd.domain.video.DownloadEvent
import io.github.alelk.tgvd.domain.video.DownloadProgress
import io.github.alelk.tgvd.domain.video.MediaSelection
import io.github.alelk.tgvd.domain.video.VideoDownloader
import io.github.alelk.tgvd.domain.video.VideoInfo
import io.github.alelk.tgvd.domain.video.VideoInfoExtractor
import io.github.alelk.tgvd.server.infra.config.ProxyConfig
import io.github.alelk.tgvd.server.infra.config.YtDlpConfig
import io.github.alelk.tgvd.server.infra.config.YtDlpExtractorOverride
import io.github.alelk.tgvd.server.infra.config.toTrackSelectionSettings
import io.github.alelk.tgvd.server.infra.service.SystemSettingsHolder
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi

private val logger = KotlinLogging.logger {}

/** yt-dlp/ffmpeg `vcodec`/`acodec` prefixes WebM's muxer accepts; anything else makes it refuse the file outright. */
private val WEBM_VIDEO_CODECS = setOf("vp8", "vp9", "vp09", "av01", "av1")
private val WEBM_AUDIO_CODECS = setOf("opus", "vorbis")

/**
 * @param poTokenProviderUrl URL of the bgutil PO-token HTTP server (e.g. `http://bgutil:4416`), from
 *   the `BGUTIL_HTTP_ENDPOINT` environment variable; null/blank = the plugin's default (127.0.0.1:4416).
 * @param dataDirectory where the jar of the pasted cookies lives between runs.
 */
class YtDlpRunner(
    private val settingsHolder: SystemSettingsHolder,
    private val poTokenProviderUrl: String? = System.getenv("BGUTIL_HTTP_ENDPOINT"),
    dataDirectory: java.io.File = defaultDataDirectory(),
) : VideoInfoExtractor,
    VideoDownloader {

    private val config: YtDlpConfig get() = settingsHolder.ytDlpConfig
    private val proxyConfig: ProxyConfig get() = settingsHolder.proxyConfig

    private fun List<String>.safeCommand(): String = mapIndexed { index, argument ->
        if (index > 0 && this[index - 1] == "--proxy") "<redacted>" else argument
    }.joinToString(" ")

    /**
     * Enrich ProcessBuilder PATH with common binary locations
     * (homebrew, deno, user-local) that JVM may not inherit.
     */
    private fun ProcessBuilder.enrichPath(): ProcessBuilder = apply {
        val env = environment()
        val currentPath = env["PATH"] ?: ""
        val extraPaths = listOf(
            "/opt/homebrew/bin",
            "/usr/local/bin",
            System.getProperty("user.home") + "/.deno/bin",
        ).filter { java.io.File(it).isDirectory }
        val missing = extraPaths.filter { it !in currentPath }
        if (missing.isNotEmpty()) {
            env["PATH"] = (missing + currentPath).joinToString(":")
        }
    }

    private val managedCookies = ManagedCookies(java.io.File(dataDirectory, "yt-dlp-cookies"))

    /**
     * A private copy of the pasted cookies for one yt-dlp run, or null when another source is active.
     * Close it after the process ends, so that the cookies yt-dlp wrote back are kept.
     */
    private fun openCookies(): ManagedCookies.Session? {
        if (!config.cookiesFromBrowser.isNullOrBlank()) return null
        val content = config.cookiesContent?.takeIf { it.isNotBlank() } ?: return null
        return try {
            managedCookies.open(content)
        } catch (e: java.io.IOException) {
            logger.error(e) { "Failed to write managed cookies file" }
            null
        }
    }

    /**
     * Append cookies arguments from config (--cookies-from-browser or --cookies).
     * Priority: browser > content > file.
     */
    private fun MutableList<String>.addCookiesArgs(cookies: ManagedCookies.Session?) {
        config.cookiesFromBrowser?.takeIf { it.isNotBlank() }?.let {
            add("--cookies-from-browser")
            add(it)
            return
        }
        if (!config.cookiesContent.isNullOrBlank()) {
            cookies?.let {
                add("--cookies")
                add(it.file.absolutePath)
            }
            return
        }
        config.cookiesFile?.takeIf { it.isNotBlank() }?.let {
            add("--cookies")
            add(it)
        }
    }

    /**
     * Resolve the per-extractor override for the given URL.
     * Matches by checking whether the URL contains any key from [YtDlpConfig.extractorOverrides]
     * as a substring (case-insensitive). Returns the first match, or null if none.
     */
    private fun resolveOverride(url: String): YtDlpExtractorOverride? = config.extractorOverrides.entries
        .firstOrNull { (key, _) -> url.contains(key, ignoreCase = true) }
        ?.value

    /** Effective SSL flags for the given URL (global merged with per-extractor override). */
    private fun effectiveLegacyServerConnect(url: String): Boolean =
        resolveOverride(url)?.legacyServerConnect ?: config.legacyServerConnect

    private fun effectiveNoCheckCertificate(url: String): Boolean =
        resolveOverride(url)?.noCheckCertificate ?: config.noCheckCertificate

    /** Effective proxy URL for the given URL (respects per-extractor proxyEnabled override). */
    private fun effectiveProxyUrl(url: String): String? {
        val override = resolveOverride(url)
        return when (override?.proxyEnabled) {
            false -> null // explicitly disabled for this extractor
            true -> proxyConfig.copy(enabled = true).toUrl()
            null -> proxyConfig.toUrl() // inherit global setting
        }
    }

    /** Append SSL workaround arguments for the given URL. */
    private fun MutableList<String>.addSslArgs(url: String) {
        if (effectiveLegacyServerConnect(url)) add("--legacy-server-connect")
        if (effectiveNoCheckCertificate(url)) add("--no-check-certificate")
    }

    /**
     * Format selector for a given quality.
     *
     * Strategy:
     * 1. If [YtDlpConfig.preferredFormats] is set — use it directly as `-f` (global override, skips auto-selection).
     * 2. If [videoInfo] is provided, try to pre-select best video and audio format IDs
     *    manually from [VideoInfo.availableFormats] to ensure the highest quality is used.
     * 3. Otherwise, use `bestvideo*+bestaudio/bestvideo*` as format selector.
     * 4. `-S` (--format-sort): use [YtDlpConfig.formatSort] if set, otherwise derive from quality.
     */
    private fun MutableList<String>.addFormatArgs(
        policy: DownloadPolicy,
        videoInfo: VideoInfo? = null,
        mediaSelection: MediaSelection? = null,
        outputPath: FilePath? = null,
    ) {
        val quality = policy.maxQuality
        // Global override from settings takes highest priority
        val preferredFormats = config.preferredFormats
        if (!preferredFormats.isNullOrBlank() && mediaSelection?.audioFormatIds == null) {
            add("-f")
            add(preferredFormats)
            addFormatSortArgs(quality)
            return
        }

        val container = outputPath?.let { effectiveContainer(it) }
        val formats = videoInfo?.availableFormats?.restrictedToContainer(container)
        val selection = formats?.takeIf { it.isNotEmpty() }?.let { selectFormats(it, policy, mediaSelection) }
        val bestFormatId = selection?.formatSelector
        if (selection != null && bestFormatId != null) {
            logSelectedFormats(selection)
            add("-f")
            add(bestFormatId)
            addMultistreamArgsIfNeeded(selection)
            addFormatSortArgs(quality)
            return
        }

        // Fallback to general strategy
        add("-f")
        add("bestvideo*+bestaudio/bestvideo*")
        if (config.checkFormats) add("--check-formats")
        addFormatSortArgs(quality)
    }

    private fun MutableList<String>.addFormatSortArgs(quality: DownloadPolicy.VideoQuality) {
        val sortStr = config.formatSort?.takeIf { it.isNotBlank() } ?: qualitySortString(quality)
        add("-S")
        add(sortStr)
    }

    private fun logSelectedFormats(selection: AudioTrackSelector.Selection) {
        logger.info {
            "Selected formats: video=${selection.video?.formatId ?: selection.combined?.formatId}, " +
                "originalAudio=${selection.originalAudio?.formatId}:" +
                "${selection.originalAudio?.language ?: "unknown"}, " +
                "additionalAudio=${selection.additionalAudio.joinToString {
                    "${it.formatId}:${it.language ?: "unknown"}"
                }}"
        }
    }

    /** The original audio is deliberately the first selected audio stream. */
    private fun MutableList<String>.addMultistreamArgsIfNeeded(selection: AudioTrackSelector.Selection) {
        if (selection.audioTracks.size > 1) {
            add("--audio-multistreams")
            add("--postprocessor-args")
            add("Merger+ffmpeg_o:-disposition:a 0 -disposition:a:0 default")
        }
    }

    private fun qualitySortString(quality: DownloadPolicy.VideoQuality): String = when (quality) {
        DownloadPolicy.VideoQuality.BEST -> "res,tbr,fps"
        DownloadPolicy.VideoQuality.HD_1080 -> "res:1080,tbr,fps"
        DownloadPolicy.VideoQuality.HD_720 -> "res:720,tbr,fps"
        DownloadPolicy.VideoQuality.SD_480 -> "res:480,tbr,fps"
    }

    internal fun resolveBestFormatId(formats: List<VideoInfo.Format>, quality: DownloadPolicy.VideoQuality): String? =
        AudioTrackSelector.select(formats, quality, emptyList(), 0).formatSelector

    internal fun selectFormats(
        formats: List<VideoInfo.Format>,
        policy: DownloadPolicy,
        mediaSelection: MediaSelection? = null,
    ): AudioTrackSelector.Selection {
        val automatic = AudioTrackSelector.select(formats, policy, config.toTrackSelectionSettings())
        val selectedIds = mediaSelection?.audioFormatIds ?: return automatic
        val tracks = selectedIds.mapNotNull { id -> formats.find { it.formatId == id } }
        return automatic.copy(originalAudio = tracks.firstOrNull(), additionalAudio = tracks.drop(1))
    }

    // The user's chosen Output format (rendered into the literal output path extension) is the
    // sole source of truth for the merge container — never silently substitute a different one.
    internal fun effectiveContainer(outputPath: FilePath): String? = outputPath.extension.takeIf { it.isNotBlank() }

    /**
     * WebM's muxer accepts only VP8/VP9/AV1 video and Vorbis/Opus audio — ffmpeg refuses to even open a
     * webm output otherwise ("Could not write header (incorrect codec parameters?)"). [AudioTrackSelector]
     * has no notion of the output container, so a video whose only language-tagged audio track is AAC
     * (while an untagged Opus track also exists) would still have the AAC one picked by language match.
     * For a webm target, format candidates with an incompatible codec are dropped before selection.
     */
    internal fun List<VideoInfo.Format>.restrictedToContainer(container: String?): List<VideoInfo.Format> {
        if (container != "webm") return this
        return filter { format ->
            (format.vcodec.isAbsentOr(WEBM_VIDEO_CODECS)) && (format.acodec.isAbsentOr(WEBM_AUDIO_CODECS))
        }
    }

    private fun String?.isAbsentOr(allowedPrefixes: Set<String>): Boolean {
        val codec = this?.lowercase()
        if (codec.isNullOrBlank() || codec == "none") return true
        return allowedPrefixes.any { codec.startsWith(it) }
    }

    /**
     * Always merge into mp4, then (if the user asked for a different container) remux — still a stream
     * copy, no re-encode — to [effectiveContainer]'s result, which stays the only source of truth for
     * the final file's extension.
     *
     * Works around a real ffmpeg bug: its matroska muxer rejects some YouTube h264 streams delivered
     * via an HLS manifest (observed on itag 270) with "Can't write packet with unknown timestamp" on a
     * direct stream-copy merge — confirmed by merging the very same two source files into mp4 instead,
     * which works cleanly (`-fflags +genpts`/`+igndts` on the merge did not help). mp4's muxer tolerates
     * the stream; a later mp4 → mkv remux of the already-merged file does not hit the same bug.
     */
    private fun MutableList<String>.addMergeArgs(outputPath: FilePath) {
        val container = effectiveContainer(outputPath) ?: return
        add("--merge-output-format")
        add("mp4")
        if (container != "mp4") {
            add("--remux-video")
            add(container)
        }
    }

    /** Append retry/resilience arguments for robust downloads on slow/unstable networks. */
    private fun MutableList<String>.addResilienceArgs() {
        // Retry individual fragment downloads more aggressively
        add("--extractor-retries")
        add("5")
        // Sleep between fragment retries to avoid rate limiting and let transient issues resolve
        add("--retry-sleep")
        add("fragment:exp=1:5:30")
        // Sleep between file-level retries
        add("--retry-sleep")
        add("http:exp=1:2:30")
        // Socket timeout — use config value (default 30s)
        add("--socket-timeout")
        add(config.socketTimeout.toString())
        // Concurrent fragment downloads — speeds up DASH/HLS downloads significantly
        add("--concurrent-fragments")
        add(config.concurrentFragments.toString())
    }

    /** Append network/anti-ban arguments from config (rate limit, sleep, user-agent). */
    private fun MutableList<String>.addNetworkArgs() {
        config.rateLimit?.takeIf { it.isNotBlank() }?.let {
            add("--rate-limit")
            add(it)
        }
        config.sleepInterval?.let { sleep ->
            add("--sleep-interval")
            add(sleep.toString())
            config.maxSleepInterval?.let { max ->
                add("--max-sleep-interval")
                add(max.toString())
            }
        }
        config.userAgent?.takeIf { it.isNotBlank() }?.let {
            add("--user-agent")
            add(it)
        }
    }

    /** Append the effective global/per-rule/per-channel subtitle arguments. */
    private fun MutableList<String>.addSubtitleArgs(policy: DownloadPolicy, mediaSelection: MediaSelection? = null) {
        val subtitles = SubtitleSelector.select(
            config.toTrackSelectionSettings(),
            policy,
            mediaSelection?.subtitleLanguages,
        )
        logger.info {
            "yt-dlp subtitles: global=${config.writeSubs}/${config.writeAutoSubs}, " +
                "rule/channel=${policy.downloadSubtitles ?: "inherit"}, " +
                "selected=${mediaSelection?.subtitleLanguages}, " +
                "effective=${subtitles.enabled}, languages=${subtitles.languages}"
        }
        addAll(subtitles.arguments())
    }

    /**
     * Builds the effective `--extractor-args` value by merging [youtubePlayerClient] and [extractorArgs].
     *
     * Rules:
     * - If [extractorArgs] already contains "player_client" → use it as-is (explicit user override).
     * - If [youtubePlayerClient] is set → prepend `youtube:player_client=<value>` to [extractorArgs].
     * - Otherwise → use [extractorArgs] alone (may be null).
     */
    private fun effectiveExtractorArgs(): String? {
        val userArgs = config.extractorArgs?.takeIf { it.isNotBlank() }
        val client = config.youtubePlayerClient.takeIf { it.isNotBlank() }
        return when {
            userArgs != null && userArgs.contains("player_client") -> userArgs // user set it explicitly
            client != null && userArgs != null -> "youtube:player_client=$client;$userArgs"
            client != null -> "youtube:player_client=$client"
            else -> userArgs
        }
    }

    /**
     * Every `--extractor-args` value to pass. yt-dlp takes one `IE_KEY:ARGS` per flag — arguments
     * for a different extractor joined with `;` would be read as arguments of the first one — so the
     * bgutil PO-token provider's `base_url` goes in a flag of its own. The plugin itself does not read
     * `BGUTIL_HTTP_ENDPOINT`; without this it looks for the server on 127.0.0.1:4416.
     */
    internal fun extractorArgsValues(): List<String> = listOfNotNull(
        effectiveExtractorArgs(),
        poTokenProviderUrl?.takeIf { it.isNotBlank() }?.let { "youtubepot-bgutilhttp:base_url=${it.trimEnd('/')}" },
    )

    /** Append site-specific arguments (extractor-args, sponsorblock). */
    private fun MutableList<String>.addSiteArgs() {
        extractorArgsValues().forEach {
            add("--extractor-args")
            add(it)
        }
        config.sponsorBlockRemove?.takeIf { it.isNotBlank() }?.let {
            add("--sponsorblock-remove")
            add(it)
        }
    }

    /**
     * Run yt-dlp `--dump-json` for [url] with the provided args and return (exitCode, stdout, stderr).
     */
    private suspend fun runExtractProcess(args: List<String>): Triple<Int, String, String> = ProcessBuilder(args)
        .redirectErrorStream(false)
        .enrichPath()
        .start()
        .runCancellable { process ->
            val stdoutDeferred = async { process.inputStream.bufferedReader().use { it.readText() } }
            val stderrDeferred = async { process.errorStream.bufferedReader().use { it.readText() } }
            val stdout = stdoutDeferred.await()
            val stderr = stderrDeferred.await()
            Triple(process.awaitExit(), stdout, stderr)
        }

    private fun buildExtractArgs(url: String, cookies: ManagedCookies.Session?): List<String> = buildList {
        add(config.path)
        add("--dump-json")
        add("--no-download")
        add("--no-playlist")
        addCookiesArgs(cookies)
        addSslArgs(url)
        addSiteArgs()
        addNetworkArgs()
        add("--socket-timeout")
        add(config.socketTimeout.toString())
        effectiveProxyUrl(url)?.let {
            add("--proxy")
            add(it)
        }
        add(url)
    }

    override suspend fun extract(url: String): Either<DomainError, VideoInfo> = withContext(Dispatchers.IO) {
        try {
            val cookies = openCookies()
            val args = buildExtractArgs(url, cookies)
            val effectiveArgs = effectiveExtractorArgs()
            logger.info {
                "Extracting video info: yt-dlp --dump-json $url " +
                    "(player_client=${config.youtubePlayerClient.ifBlank { "yt-dlp default" }}, " +
                    "extractor-args=${effectiveArgs ?: "none"}, " +
                    "proxy=${if (effectiveProxyUrl(url) == null) "none" else "configured"})"
            }
            logger.debug { "yt-dlp extract full command: ${args.safeCommand()}" }

            val (exitCode, stdout, rawStderr) = cookies.use { runExtractProcess(args) }
            val stderr = redactUrlCredentials(rawStderr)

            if (exitCode != 0) {
                logger.error {
                    "yt-dlp extract failed (exit=$exitCode):\nSTDERR: $stderr\nSTDOUT (last 500): ${stdout.takeLast(
                        500,
                    )}"
                }
                logger.debug { "yt-dlp extract command was: ${args.safeCommand()}" }
                return@withContext DomainError.VideoExtractionFailed(Url(url), stderr.takeLast(2000)).left()
            }

            val json = Json { ignoreUnknownKeys = true }
            val obj = json.parseToJsonElement(stdout).jsonObject

            VideoInfo(
                videoId = VideoId(obj.getString("id")),
                extractor = Extractor(obj.getStringOrDefault("extractor_key", "generic").lowercase()),
                title = obj.getString("title"),
                channelId = ChannelId(
                    obj.getStringOrNull("channel_id")?.takeIf { it.isNotBlank() }
                        ?: obj.getStringOrNull("uploader_id")?.takeIf { it.isNotBlank() }
                        ?: "unknown",
                ),
                channelName = obj.getStringOrNull("channel")?.takeIf { it.isNotBlank() }
                    ?: obj.getStringOrNull("uploader")?.takeIf { it.isNotBlank() }
                    ?: "Unknown",
                uploadDate = obj.getStringOrNull("upload_date")?.let { parseUploadDate(it) },
                duration = (obj.getDoubleOrNull("duration") ?: 0.0).seconds,
                webpageUrl = Url(obj.getStringOrDefault("webpage_url", url)),
                thumbnails = obj["thumbnails"]?.jsonArray?.mapNotNull { thumb ->
                    val thumbObj = thumb.jsonObject
                    val thumbUrl = thumbObj.getStringOrNull("url") ?: return@mapNotNull null
                    VideoInfo.Thumbnail(
                        url = Url(thumbUrl),
                        width = thumbObj.getIntOrNull("width"),
                        height = thumbObj.getIntOrNull("height"),
                    )
                } ?: emptyList(),
                description = obj.getStringOrNull("description"),
                subtitleTracks = listOf("subtitles" to false, "automatic_captions" to true)
                    .flatMap { (key, automatic) ->
                        obj[key]?.jsonObject?.flatMap { (language, tracks) ->
                            tracks.jsonArray.map { track ->
                                VideoInfo.SubtitleTrack(
                                    language = language,
                                    automatic = automatic,
                                    name = track.jsonObject.getStringOrNull("name"),
                                )
                            }.distinctBy { it.language to it.automatic }
                        } ?: emptyList()
                    },
                viewCount = obj.getLongOrNull("view_count"),
                availableFormats = obj["formats"]?.jsonArray?.map { fmt ->
                    val fmtObj = fmt.jsonObject
                    VideoInfo.Format(
                        formatId = fmtObj.getString("format_id"),
                        extension = fmtObj.getString("ext"),
                        width = fmtObj.getIntOrNull("width"),
                        height = fmtObj.getIntOrNull("height"),
                        fps = fmtObj.getDoubleOrNull("fps"),
                        tbr = fmtObj.getDoubleOrNull("tbr"),
                        vcodec = fmtObj.getStringOrNull("vcodec"),
                        acodec = fmtObj.getStringOrNull("acodec"),
                        formatNote = fmtObj.getStringOrNull("format_note"),
                        filesize = fmtObj.getLongOrNull("filesize"),
                        filesizeApprox = fmtObj.getLongOrNull("filesize_approx"),
                        language = fmtObj.getStringOrNull("language"),
                        languagePreference = fmtObj.getIntOrNull("language_preference"),
                        audioChannels = fmtObj.getIntOrNull("audio_channels"),
                        audioTrackName = fmtObj.getStringOrNull("format_note"),
                        isOriginalAudio = fmtObj.getBooleanOrNull("is_original") == true ||
                            fmtObj.getStringOrNull("format_note")?.let {
                                it.contains("original", ignoreCase = true) ||
                                    it.contains("default", ignoreCase = true)
                            } == true ||
                            (fmtObj.getIntOrNull("language_preference") ?: 0) > 0,
                    )
                } ?: emptyList(),
            ).right()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "Failed to extract video info from $url" }
            DomainError.VideoExtractionFailed(Url(url), e.message ?: "Unknown error").left()
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun download(
        url: Url,
        outputPath: FilePath,
        policy: DownloadPolicy,
        videoInfo: VideoInfo?,
        mediaSelection: MediaSelection?,
    ): Either<DomainError, FilePath> = withContext(Dispatchers.IO) {
        try {
            val cookies = openCookies()
            val args = buildList {
                add(config.path)
                add("-o")
                add(outputPath.value)
                if (mediaSelection?.audioFormatIds != null) add("--force-overwrites")
                add("--retries")
                add(config.retries.toString())
                add("--fragment-retries")
                add(config.fragmentRetries.toString())
                add("--no-playlist")
                // Without it, yt-dlp hides ffmpeg's own stderr on a postprocessor failure (e.g. a failed
                // merge) behind a generic "Conversion failed!" — this surfaces the real cause in `output`.
                add("--verbose")
                addCookiesArgs(cookies)
                addSslArgs(url.value)
                addFormatArgs(policy, videoInfo, mediaSelection, outputPath)
                addResilienceArgs()
                addNetworkArgs()
                addSubtitleArgs(policy, mediaSelection)
                addSiteArgs()
                addMergeArgs(outputPath)
                effectiveProxyUrl(url.value)?.let {
                    add("--proxy")
                    add(it)
                }

                add(url.value)
            }

            logger.info { "yt-dlp command: ${args.safeCommand()}" }
            val (exitCode, output) = cookies.use {
                ProcessBuilder(args)
                    .redirectErrorStream(true)
                    .enrichPath()
                    .start()
                    .runCancellable { process ->
                        val output = redactUrlCredentials(process.inputStream.bufferedReader().use { it.readText() })
                        process.awaitExit() to output
                    }
            }

            if (exitCode != 0) {
                logger.error { "yt-dlp download failed (exit=$exitCode): ${output.takeLast(2000)}" }
                return@withContext DomainError.DownloadFailed(
                    JobId(kotlin.uuid.Uuid.random()),
                    output.takeLast(2000),
                ).left()
            }

            outputPath.right()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "Failed to download ${url.value}" }
            DomainError.DownloadFailed(
                JobId(kotlin.uuid.Uuid.random()),
                e.message ?: "Unknown error",
            ).left()
        }
    }

    override fun downloadWithProgress(
        url: Url,
        outputPath: FilePath,
        policy: DownloadPolicy,
        videoInfo: VideoInfo?,
        mediaSelection: MediaSelection?,
    ): Flow<DownloadEvent> = flow {
        val formats = videoInfo?.availableFormats
        val selectedFormatId = if (formats != null && formats.isNotEmpty()) {
            selectFormats(formats, policy, mediaSelection).formatSelector
        } else {
            null
        }

        val cookies = openCookies()
        val args = buildList {
            add(config.path)
            add("-o")
            add(outputPath.value)
            if (mediaSelection?.audioFormatIds != null) add("--force-overwrites")
            add("--newline")
            add("--retries")
            add(config.retries.toString())
            add("--fragment-retries")
            add(config.fragmentRetries.toString())
            add("--no-playlist")
            // Without it, yt-dlp hides ffmpeg's own stderr on a postprocessor failure (e.g. a failed
            // merge) behind a generic "Conversion failed!" — this surfaces the real cause in the logged
            // output tail below.
            add("--verbose")
            addCookiesArgs(cookies)
            addSslArgs(url.value)
            addFormatArgs(policy, videoInfo, mediaSelection, outputPath)
            addResilienceArgs()
            addNetworkArgs()
            addSubtitleArgs(policy, mediaSelection)
            addSiteArgs()
            addMergeArgs(outputPath)

            if (policy.writeThumbnail) {
                add("--write-thumbnail")
            }
            effectiveProxyUrl(url.value)?.let {
                add("--proxy")
                add(it)
            }
            add(url.value)
        }

        var downloadedFormatId: String? = null
        logger.info { "yt-dlp command: ${args.safeCommand()}" }
        val outputLines = mutableListOf<String>()
        val exitCode = cookies.use {
            val process = ProcessBuilder(args).redirectErrorStream(true).enrichPath().start()
            val progressTracker = MediaProgressTracker(selectedFormatId?.split('+')?.size ?: 1)
            // Cancelling the collector (a cancelled job, a shutdown) cancels this producer: the process tree
            // is terminated, its stdout closes and the read loop below ends.
            process.runCancellable {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (rawLine in lines) {
                        // --verbose prints the proxy URL with its password; the output reaches the log and
                        // the job error.
                        val line = redactUrlCredentials(rawLine)
                        outputLines += line
                        // Log informational lines about format selection, merging, and warnings
                        if (line.contains("[info]") ||
                            line.contains("[merger]") ||
                            line.contains("[download] Destination") ||
                            line.contains("Downloading format") ||
                            line.contains("[warning]") ||
                            line.contains("[error]")
                        ) {
                            logger.info { "yt-dlp: $line" }
                        }

                        // Try to extract downloaded format ID from log
                        // Example: [info] BaW_jenozKc: Downloading 1 format(s): 303+251
                        if (line.contains("Downloading 1 format(s):")) {
                            downloadedFormatId = line.substringAfter("Downloading 1 format(s):").trim()
                        } else if (line.contains("Downloading format")) {
                            // Example: [download] Downloading format 22
                            downloadedFormatId =
                                line.substringAfter("Downloading format").trim().split(" ").firstOrNull()
                        }

                        progressTracker.onLine(line)?.let { emit(DownloadEvent.Progress(it)) }
                    }
                }
                process.awaitExit()
            }
        }
        if (exitCode != 0) {
            val output = outputLines.takeLast(150).joinToString("\n")
            val phase = if (output.contains("Postprocessing") ||
                output.contains("[Merger]")
            ) {
                "postprocessing/merge"
            } else {
                "download"
            }
            logger.error { "yt-dlp $phase failed (exit=$exitCode):\n$output" }
            if (phase == "postprocessing/merge") {
                // The formats were already fully downloaded; only ffmpeg's merge step failed. Left in
                // place, these per-format files would be reused as-is on retry — if they are the reason
                // the merge failed (a corrupt/incomplete fragment), every retry would fail identically.
                cleanupFailedMergeArtifacts(outputPath)
            }
            throw RuntimeException("yt-dlp $phase failed (exit=$exitCode): ${output.takeLast(4000)}")
        }
        logger.info { "yt-dlp download completed successfully: ${outputPath.value}" }
        val actualFormatId = downloadedFormatId ?: selectedFormatId
        val actualFormat = if (actualFormatId != null && formats != null) {
            resolveActualFormat(actualFormatId, formats)
        } else {
            null
        }
        emit(DownloadEvent.Completed(actualFormat))
    }.flowOn(Dispatchers.IO)

    /**
     * Deletes yt-dlp's per-format intermediate files left behind by a failed merge/postprocessing step
     * (e.g. "Title.f270.mp4", "Title.f139-drc.m4a" for a "Title.mkv" target), so a retry re-downloads the
     * formats instead of re-merging the same — possibly corrupt or incomplete — files forever.
     */
    internal fun cleanupFailedMergeArtifacts(outputPath: FilePath) {
        val expected = java.io.File(outputPath.value)
        val dir = expected.parentFile ?: return
        val baseName = expected.nameWithoutExtension
        dir.listFiles()
            ?.filter { it.isFile && isMergeArtifactFileName(it.name, baseName) }
            ?.forEach { file ->
                if (file.delete()) {
                    logger.info { "Deleted stale merge artifact after failed postprocessing: ${file.name}" }
                } else {
                    logger.warn { "Failed to delete stale merge artifact: ${file.name}" }
                }
            }
    }

    private fun resolveActualFormat(formatId: String, availableFormats: List<VideoInfo.Format>): VideoInfo.Format? {
        if (!formatId.contains("+")) {
            return availableFormats.find { it.formatId == formatId }
        }
        val ids = formatId.split("+")
        val videoFormat = availableFormats.find { it.formatId == ids[0] } ?: return null
        val audioFormat = availableFormats.find { it.formatId == ids.getOrNull(1) }

        return if (audioFormat != null) {
            videoFormat.copy(
                formatId = formatId,
                acodec = audioFormat.acodec,
                tbr = (videoFormat.tbr ?: 0.0) + (audioFormat.tbr ?: 0.0),
            )
        } else {
            videoFormat
        }
    }

    private fun parseUploadDate(raw: String): LocalDate? = if (raw.length == 8) {
        try {
            LocalDate("${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)}")
        } catch (_: Exception) {
            null
        }
    } else if (raw.length == 10 && raw[4] == '-') {
        try {
            LocalDate(raw)
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
}

private val URL_CREDENTIALS = Regex("""(?<=://)[^/\s'"?#]+@""")

/** Hides `user:password@` in any URL, e.g. the proxy URL that `yt-dlp --verbose` echoes back. */
internal fun redactUrlCredentials(text: String): String = text.replace(URL_CREDENTIALS, "<redacted>@")

/**
 * True for yt-dlp's per-format intermediate file names (e.g. "Title.f270.mp4", "Title.f139-drc.m4a")
 * produced for a merge target named "Title.<ext>" ([baseName] = "Title") before its formats are merged.
 */
internal fun isMergeArtifactFileName(fileName: String, baseName: String): Boolean {
    val suffix = fileName.removePrefix("$baseName.f")
    return suffix != fileName && suffix.isNotEmpty() && suffix[0].isDigit()
}

/** yt-dlp reports 0..100 separately for each selected media stream. */
internal class MediaProgressTracker(private val streamCount: Int) {
    private var completedStreams = 0
    private var currentPercent = 0
    private var sidecar = false
    private var reportedPercent = 0

    fun onLine(line: String): DownloadProgress? {
        if (line.startsWith("[download] Destination:")) {
            val destination = line.substringAfter("Destination:").trim()
            sidecar = destination.substringAfterLast('.').lowercase() in setOf(
                "vtt", "srt", "ass", "lrc", "ttml", "json3", "webp", "jpg", "jpeg", "png",
            )
            currentPercent = 0
            return null
        }
        if (!line.startsWith("[download] ") || sidecar) return null
        val percent = Regex("^\\[download]\\s+([\\d.]+)%").find(line)
            ?.groupValues?.get(1)?.toDoubleOrNull()?.toInt()?.coerceIn(0, 100) ?: return null
        if (percent == 100 && currentPercent < 100) completedStreams++
        currentPercent = percent
        val overall = (
            ((completedStreams - if (percent == 100) 1 else 0) + percent / 100.0) /
                streamCount.coerceAtLeast(1) * 95
            ).toInt().coerceIn(reportedPercent, 95)
        reportedPercent = overall
        return DownloadProgress(overall, 0, null, null, null)
    }
}

// --- JSON helpers ---

private fun JsonObject.getString(key: String): String = this[key]?.jsonPrimitive?.content ?: error("Missing key: $key")

private fun JsonObject.getStringOrDefault(key: String, default: String): String =
    this[key]?.jsonPrimitive?.contentOrNull ?: default

private fun JsonObject.getStringOrNull(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

private fun JsonObject.getDoubleOrNull(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull

private fun JsonObject.getIntOrNull(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

private fun JsonObject.getLongOrNull(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull

private fun JsonObject.getBooleanOrNull(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull
