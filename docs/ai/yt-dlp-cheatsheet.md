# yt-dlp Cheatsheet for AI Agents

> **Purpose**: Compact reference for AI agents working on yt-dlp integration in this project.
> For the full documentation see https://github.com/yt-dlp/yt-dlp

---

## Format Selection

### `-f` / `--format`

The most important option. Selects which video/audio stream to download.

```bash
# Best video + best audio, merged
yt-dlp -f "bestvideo+bestaudio" <url>

# Best video up to 1080p + best audio
yt-dlp -f "bestvideo[height<=1080]+bestaudio/best" <url>

# Specific format ID (get IDs via yt-dlp -F <url>)
yt-dlp -f "303+251" <url>

# Single best combined format (no muxing needed)
yt-dlp -f "best" <url>
```

### `-S` / `--format-sort`

Prioritizes formats by criteria. Applied AFTER `-f` filtering.

```bash
# Prefer highest resolution, then bitrate, then fps
yt-dlp -S "res,tbr,fps" <url>

# Prefer resolution up to 1080p
yt-dlp -S "res:1080,tbr,fps" <url>

# Prefer vp9 codec
yt-dlp -S "vcodec:vp9,res,tbr" <url>
```

### `--check-formats`

Verifies that selected formats are actually downloadable. Useful but can fail on some sites or slow connections — disable with `--no-check-formats` if downloads get stuck.

### Diagnosing format issues

```bash
# List all available formats for a URL
yt-dlp -F <url>

# Simulate download (no actual download)
yt-dlp --simulate -f "bestvideo+bestaudio" <url>
```

---

## Cookies

Required for age-restricted, members-only, or logged-in content.

### `--cookies-from-browser`

Reads cookies directly from an installed browser. Only works when yt-dlp runs on the same machine as the browser.

```bash
yt-dlp --cookies-from-browser chrome <url>
yt-dlp --cookies-from-browser firefox <url>
yt-dlp --cookies-from-browser safari <url>
yt-dlp --cookies-from-browser brave <url>
```

### `--cookies`

Uses a Netscape-format cookies.txt file.

```bash
yt-dlp --cookies /path/to/cookies.txt <url>
```

**Netscape format** (first line must be `# Netscape HTTP Cookie File`):
```
# Netscape HTTP Cookie File
.youtube.com	TRUE	/	TRUE	1700000000	CONSENT	YES+
.youtube.com	TRUE	/	FALSE	1700000000	LOGIN_INFO	<value>
```

### How to export cookies from browser

1. Install "Get cookies.txt LOCALLY" extension:
   - Chrome: https://chrome.google.com/webstore/detail/get-cookiestxt-locally/cclelndahbckbenkjhflpdbgdldlbecc
   - Firefox: https://addons.mozilla.org/en-US/firefox/addon/cookies-txt/
2. Open a private window and log in (for YouTube, then open `youtube.com/robots.txt` in the same tab)
3. Click the extension icon → Export → Netscape format
4. Close the private window and never reopen that session, or YouTube rotates the cookies
5. Use the file with `--cookies`

---

## Quality & Container

### `--merge-output-format`

When video and audio are downloaded separately and merged via ffmpeg:

```bash
yt-dlp --merge-output-format mkv <url>   # recommended: supports all codecs
yt-dlp --merge-output-format mp4 <url>   # widely compatible
yt-dlp --merge-output-format webm <url>
```

---

## Network & Rate Limiting

```bash
# Limit download speed (avoid bans)
yt-dlp --rate-limit 5M <url>
yt-dlp --rate-limit 500K <url>

# Add random sleep between requests
yt-dlp --sleep-interval 2 --max-sleep-interval 5 <url>

# Custom User-Agent
yt-dlp --user-agent "Mozilla/5.0 ..." <url>

# Socket timeout
yt-dlp --socket-timeout 30 <url>

# Parallel fragment downloads (for DASH/HLS)
yt-dlp --concurrent-fragments 5 <url>
```

---

## Retries & Resilience

```bash
yt-dlp --retries 5 <url>
yt-dlp --fragment-retries 30 <url>
yt-dlp --extractor-retries 5 <url>
yt-dlp --retry-sleep fragment:exp=1:5:30 <url>
yt-dlp --retry-sleep http:exp=1:2:30 <url>
```

---

## SSL Workarounds

Some Russian sites (RuTube, VK) have non-standard SSL:

```bash
# RuTube: fixes UNEXPECTED_EOF_WHILE_READING
yt-dlp --legacy-server-connect <url>

# Disable certificate check entirely (unsafe)
yt-dlp --no-check-certificate <url>
```

---

## Subtitles

```bash
# Download subtitles
yt-dlp --write-subs --sub-langs ru,en <url>

# Download auto-generated subtitles (YouTube)
yt-dlp --write-auto-subs --sub-langs ru <url>

# Embed subtitles into file (requires ffmpeg)
yt-dlp --write-subs --embed-subs <url>
```

---

## Extractor Args (Site-specific)

Pass extra parameters to specific extractors:

```bash
# YouTube: use web client (bypass some restrictions)
yt-dlp --extractor-args "youtube:player_client=web" <url>

# YouTube: use iOS client (different format availability)
yt-dlp --extractor-args "youtube:player_client=ios" <url>

# VK: skip certificate check for VK specifically
yt-dlp --extractor-args "vk:nocheckcertificate=1" <url>

# Multiple extractors
yt-dlp --extractor-args "youtube:player_client=web;vk:nocheckcertificate=1" <url>
```

---

## SponsorBlock (YouTube)

Automatically cut sponsored segments and other annoyances:

```bash
# Remove sponsor segments
yt-dlp --sponsorblock-remove sponsor <url>

# Remove multiple categories
yt-dlp --sponsorblock-remove sponsor,selfpromo,interaction <url>

# Available categories: sponsor, intro, outro, selfpromo, preview,
#   filler, poi_highlight, chapter, interaction, music_offtopic
```

---

## Proxy

```bash
# HTTP proxy
yt-dlp --proxy http://127.0.0.1:8080 <url>

# SOCKS5 proxy
yt-dlp --proxy socks5://127.0.0.1:1080 <url>

# With auth
yt-dlp --proxy socks5://user:pass@127.0.0.1:1080 <url>
```

---

## Common Troubleshooting

| Problem                                                           | Solution                                                                                                                                                               |
|-------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **"No supported JavaScript runtime"**                             | Set **YouTube Player Client** = `ios` or `android` (Settings → Advanced). No deno needed. Or install deno: `curl -fsSL https://deno.land/install.sh \| sh`            |
| **"SABR-only streaming experiment"** (android_vr formats missing) | Use `ios` or `web` player client (Settings → Advanced → YouTube Player Client).                                                                                       |
| Only 360p downloaded                                              | Check `yt-dlp -F <url>` — are higher formats available? If yes, try `-f bestvideo+bestaudio` without `--check-formats`                                                |
| Age-restricted content                                            | Set `--cookies` or `--cookies-from-browser`                                                                                                                           |
| SSL errors on RuTube                                              | Add `--legacy-server-connect`                                                                                                                                         |
| Download stuck on format check                                    | Disable with `--no-check-formats` (uncheck "Check formats" in Settings)                                                                                               |
| Rate limited / 429                                                | Add `--sleep-interval 2 --max-sleep-interval 8 --rate-limit 2M`                                                                                                       |
| `ERROR: Unable to download video subtitles ...: HTTP Error 429`   | Regular + auto subs for the same language are two back-to-back requests to YouTube's caption endpoint. Add `--sleep-subtitles <seconds>` (`sleepSubtitles` in Settings). The app also treats an otherwise-successful download that only fails on subtitles as a soft success — it keeps the video and just skips subtitles. |
| YouTube "Sign in to confirm age"                                  | Export cookies from browser, use `--cookies`                                                                                                                          |
| "This video is only available to Music Premium members"           | Need YouTube Music cookies                                                                                                                                            |
| VK video not downloading                                          | Try `--extractor-args "vk:nocheckcertificate=1"` (Settings → Advanced → Extractor args)                                                                               |

### YouTube player_client reference

YouTube needs a JavaScript runtime (deno — the server image ships it) for full extraction
([EJS](https://github.com/yt-dlp/yt-dlp/wiki/EJS)). Prefer yt-dlp's default clients (empty
`youtubePlayerClient`); force a client only as a fallback. Current list and PO-token needs:
[README → youtube](https://github.com/yt-dlp/yt-dlp#youtube),
[PO Token Guide](https://github.com/yt-dlp/yt-dlp/wiki/PO-Token-Guide).

| Client       | PO token          | Notes                                                    |
|--------------|-------------------|----------------------------------------------------------|
| *(default)*  | —                 | yt-dlp picks clients itself and keeps them current       |
| `mweb`       | GVS (bgutil)      | The PO Token Guide's recommended fallback                |
| `web_safari` | GVS (bgutil)      | HLS formats                                              |
| `tv`         | No                | DRM'd formats unless cookies are passed                  |
| `android_vr` | No                | No "made for kids" videos                                |
| `ios`        | GVS or player     | No account cookies                                       |
| `web`        | GVS + subs        | SABR formats only                                        |

`tv_embedded` was removed from yt-dlp: it is skipped with "Skipping unsupported client".

---

## Project-specific: How settings map to yt-dlp args

| `YtDlpConfig` field       | yt-dlp argument                              |
|---------------------------|----------------------------------------------|
| `cookiesFromBrowser`      | `--cookies-from-browser <value>`             |
| `cookiesContent`          | Jar in `/app/data/yt-dlp-cookies`, a copy per run → `--cookies <copy>` |
| `cookiesFile`             | `--cookies <value>`                          |
| `legacyServerConnect`     | `--legacy-server-connect`                    |
| `noCheckCertificate`      | `--no-check-certificate`                     |
| `preferredFormats`        | `-f <value>` (overrides auto-selection)      |
| `formatSort`              | `-S <value>`                                 |
| `checkFormats`            | `--check-formats` (when `true`)              |
| `preferredAudioLanguages` | Resolves optional language formats to IDs and adds them to `-f` |
| `maxAdditionalAudioTracks`| Limits optional audio streams; original audio is not counted; `0` = original only |
| `originalAudioLanguage`   | Pins which language counts as "original" in `AudioTrackSelector`, overriding yt-dlp's `is_original`/default-audio detection |
| `rateLimit`               | `--rate-limit <value>`                       |
| `sleepInterval`           | `--sleep-interval <value>`                   |
| `maxSleepInterval`        | `--max-sleep-interval <value>`               |
| `writeSubs`               | `--write-subs`                               |
| `writeAutoSubs`           | `--write-auto-subs`                          |
| `preferredSubtitleLanguages` | `--sub-langs <comma-separated values>` + `--ignore-errors` (subtitle failures become warnings) |
| `embedSubs`               | `--embed-subs`                               |
| `sleepSubtitles`          | `--sleep-subtitles <value>` (only when `writeSubs` and `writeAutoSubs` are both on) |
| `concurrentFragments`     | `--concurrent-fragments <value>`             |
| `socketTimeout`           | `--socket-timeout <value>`                   |
| `extractorArgs`           | `--extractor-args <value>`                   |
| `sponsorBlockRemove`      | `--sponsorblock-remove <value>`              |
| `userAgent`               | `--user-agent <value>`                       |
| `extractorOverrides[key]` | Per-URL overrides for SSL/proxy              |

Automatic selection places the source-original/default audio ID first. When
optional language tracks are available, the command enables
`--audio-multistreams`. `--merge-output-format` always follows the extension of
the chosen Output format for that rule/output — there is no separate global or
per-rule container setting, so use `.mkv` for a given output when source-codec
compatibility (e.g. multiple audio tracks) requires it. A raw `preferredFormats`
value remains an expert override and bypasses this language-aware selection.

yt-dlp's own "original"/"default audio" signal for YouTube (`is_original`,
`language_preference`) can be wrong — YouTube may report a dubbed track as
default depending on the requester's account/locale, which silently downloads
a translation instead of the source audio. Set `originalAudioLanguage` (e.g.
`"ru"`) to pin the known original language for a channel; a matching track is
then always treated as original regardless of what yt-dlp reports. Set
`maxAdditionalAudioTracks` to `0` to skip translated tracks entirely.

Rule `downloadPolicy.audioLanguages` / `subtitleLanguages` / `downloadSubtitles`
and channel `trackPreferences` override these globals (channel > rule > global).

When subtitles are requested, `--ignore-errors` is added: in yt-dlp a failing
subtitle track (`Unable to download video subtitles ...`, e.g. an auto-translated
caption hitting HTTP 429) otherwise aborts the whole video. With the flag it is a
warning, while real download/merge errors still exit with code 1.
