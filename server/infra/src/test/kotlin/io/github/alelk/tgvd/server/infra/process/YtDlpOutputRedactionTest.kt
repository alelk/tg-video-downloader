package io.github.alelk.tgvd.server.infra.process

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class YtDlpOutputRedactionTest :
    FunSpec({

        test("proxy credentials are removed from yt-dlp debug output") {
            redactUrlCredentials("[debug] Proxy map: {'all': 'http://user:p4ss-w@rd@xray:804'}") shouldBe
                "[debug] Proxy map: {'all': 'http://<redacted>@xray:804'}"
            redactUrlCredentials("'--proxy', 'socks5://user:pass@host:1080', 'https://youtu.be/abc'") shouldBe
                "'--proxy', 'socks5://<redacted>@host:1080', 'https://youtu.be/abc'"
        }

        test("URLs without credentials stay as they are") {
            val line = "[youtube] Extracting URL: https://www.youtube.com/@channel?mail=a@b.c"
            redactUrlCredentials(line) shouldBe line
        }
    })
