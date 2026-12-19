package ir.vadana.extractor.core

import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreUnitTests {

    /**
     * Test-only OkHttpClient that maps synthetic HTTPS public origins onto local HttpServer
     * sockets so ConnectClient and RedirectPolicy execute 100% unmodified production security checks.
     */
    private fun localRoutingClient(portMap: Map<Int, Int>): OkHttpClient {
        val rawTransport = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val origReq = chain.request()
                val localPort = portMap[origReq.url.port]
                    ?: error("Unmapped test port: ${origReq.url.port}")
                val localUrl = origReq.url.newBuilder()
                    .scheme("http")
                    .host("127.0.0.1")
                    .port(localPort)
                    .build()
                val forwarded: Request = origReq.newBuilder().url(localUrl).build()
                val innerCall = rawTransport.newCall(forwarded)
                // Propagate outer cancellation immediately to the inner TCP socket call
                val cancelWatcher = thread(isDaemon = true) {
                    while (!innerCall.isCanceled() && !innerCall.isExecuted()) {
                        if (chain.call().isCanceled()) {
                            innerCall.cancel()
                            break
                        }
                        Thread.sleep(10)
                    }
                    while (!innerCall.isCanceled()) {
                        if (chain.call().isCanceled()) {
                            innerCall.cancel()
                            break
                        }
                        try {
                            Thread.sleep(15)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                try {
                    innerCall.execute()
                } finally {
                    cancelWatcher.interrupt()
                }
            }
            .build()
    }

    @Test
    fun parseAndValidateRecordingUrlsEnforcesHttpsAndPublicHosts() {
        val valid = RecordingParser.parseRecordingUrl("https://vadavc13.ec.iau.ir/plygkbgc91zwe/?session=breez12345")
        assertEquals("https://vadavc13.ec.iau.ir", valid.host)
        assertEquals("plygkbgc91zwe", valid.recId)
        assertEquals("breez12345", valid.token)
        assertTrue(RecordingParser.isValidRecording(valid))

        // Plain HTTP initial URL must be rejected so Session tokens cannot travel unencrypted
        val plainHttp = RecordingParser.parseRecordingUrl("http://vadavc13.ec.iau.ir/plygkbgc91zwe/?session=breez12345")
        assertFalse(RecordingParser.isValidRecording(plainHttp))
        assertFailsWith<SecurityException> {
            ConnectClient("http://vadavc13.ec.iau.ir", "breez12345")
        }

        // Localhost, private IPs, and IPv6 literals must be rejected
        assertFalse(RecordingParser.isValidRecording(RecordingParser.parseRecordingUrl("https://localhost/p123/")))
        assertFalse(RecordingParser.isValidRecording(RecordingParser.parseRecordingUrl("https://192.168.1.5/p123/")))
        assertFalse(RecordingParser.isValidRecording(RecordingParser.parseRecordingUrl("https://127.0.0.1/p123/")))
        assertFalse(RecordingParser.isValidRecording(RecordingParser.parseRecordingUrl("https://[::1]/p123/")))
    }

    @Test
    fun redirectPolicyBlocksHttpsToHttpDowngrade() {
        val origin = "https://vadavc13.ec.iau.ir".toHttpUrl()
        val current = "https://vadavc13.ec.iau.ir/p123/output/p123.zip?session=abc".toHttpUrl()
        assertFailsWith<SecurityException> {
            RedirectPolicy.evaluate(origin, current, "http://vadavc13.ec.iau.ir/p123/file.zip")
        }
    }

    @Test
    fun redirectPolicySeparatelyChecksSchemeHostAndPort() {
        val origin = "https://vadavc13.ec.iau.ir".toHttpUrl()
        val current = "https://vadavc13.ec.iau.ir/p123/?session=secret123".toHttpUrl()

        // 1. Same Scheme + Host + Port -> keeps origin trust
        val same = RedirectPolicy.evaluate(origin, current, "https://vadavc13.ec.iau.ir/next?session=secret123")
        assertTrue(same.sameOrigin)
        assertEquals("secret123", same.nextUrl.queryParameter("session"))

        // 2. Different Host -> cross-origin, strips session query param
        val diffHost = RedirectPolicy.evaluate(origin, current, "https://cdn.example.com/file?session=secret123&dl=1")
        assertFalse(diffHost.sameOrigin)
        assertNull(diffHost.nextUrl.queryParameter("session"))
        assertEquals("1", diffHost.nextUrl.queryParameter("dl"))

        // 3. Different Port on same Host -> cross-origin, strips session query param
        val diffPort = RedirectPolicy.evaluate(origin, current, "https://vadavc13.ec.iau.ir:8443/file?session=secret123")
        assertFalse(diffPort.sameOrigin)
        assertNull(diffPort.nextUrl.queryParameter("session"))

        // 4. Redirect to loopback / private host -> blocked
        assertFailsWith<SecurityException> {
            RedirectPolicy.evaluate(origin, current, "https://127.0.0.1/secret")
        }
        assertFailsWith<SecurityException> {
            RedirectPolicy.evaluate(origin, current, "https://192.168.1.10/secret")
        }
    }

    @Test
    fun connectClientStripsCookieAndSessionOnCrossPortRedirectOverRealHttp() {
        val targetCookie = AtomicReference<String?>(null)
        val targetQuery = AtomicReference<String?>(null)
        val originCookie = AtomicReference<String?>(null)

        val serverB = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        serverB.createContext("/final") { ex ->
            targetCookie.set(ex.requestHeaders.getFirst("Cookie"))
            targetQuery.set(ex.requestURI.rawQuery)
            val bytes = "OK".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        serverB.start()

        val serverA = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        serverA.createContext("/start") { ex ->
            originCookie.set(ex.requestHeaders.getFirst("Cookie"))
            // Redirect to same host on a DIFFERENT HTTPS port (443 -> 8443)
            ex.responseHeaders.add("Location", "https://vadavc13.ec.iau.ir:8443/final?session=topsecret&keep=yes")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        serverA.start()

        try {
            val http = localRoutingClient(mapOf(443 to serverA.address.port, 8443 to serverB.address.port))
            val client = ConnectClient(
                host = "https://vadavc13.ec.iau.ir",
                token = "topsecret",
                http = http
            )
            val body = client.getText("/start")
            assertEquals("OK", body)
            assertEquals("BREEZESESSION=topsecret", originCookie.get())
            assertNull(targetCookie.get(), "Cookie must be stripped on cross-port redirect")
            assertEquals("keep=yes", targetQuery.get(), "session query param must be stripped on cross-port redirect")
        } finally {
            serverA.stop(0)
            serverB.stop(0)
        }
    }

    @Test
    fun connectClientRealHttpDownloadCancellationCleansUpFiles() {
        val startedLatch = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/slow") { ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, 10_000_000L)
            startedLatch.countDown()
            runCatching {
                ex.responseBody.use { out ->
                    val chunk = ByteArray(4096) { 0x41 }
                    repeat(500) {
                        out.write(chunk)
                        out.flush()
                        Thread.sleep(50)
                    }
                }
            }
        }
        server.start()

        val tmpDir = Files.createTempDirectory("vadana_http_cancel").toFile()
        try {
            val dest = File(tmpDir, "partial.bin")
            val http = localRoutingClient(mapOf(443 to server.address.port))
            val client = ConnectClient(
                host = "https://vadavc13.ec.iau.ir",
                token = "",
                http = http
            )
            val errRef = AtomicReference<Throwable?>(null)
            val doneLatch = CountDownLatch(1)
            val worker = thread {
                try {
                    client.downloadToFile("/slow", dest)
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    doneLatch.countDown()
                }
            }
            assertTrue(startedLatch.await(5, TimeUnit.SECONDS))
            Thread.sleep(100)
            client.cancel()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS), "HTTP download should terminate promptly after cancel()")
            worker.join(2000)
            assertTrue(errRef.get() != null, "Cancelled download must throw")
            assertFalse(dest.exists(), "Incomplete target file must not exist after cancel")
            assertFalse(File(tmpDir, "partial.bin.part").exists(), "Temporary .part file must be deleted after cancel")
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }

    private fun staticDns(addresses: List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = addresses
    }

    @Test
    fun safePublicDnsRejectsAllNonPublicRangesAndMixedResponses() {
        val blockedIps = listOf(
            "127.0.0.1",
            "10.0.0.5",
            "172.16.0.1",
            "192.168.1.50",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "::1",
            "fc00::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1"
        )
        for (ip in blockedIps) {
            val safeDns = SafePublicDns(staticDns(listOf(InetAddress.getByName(ip))))
            assertFailsWith<SecurityException>("Expected SafePublicDns to block $ip") {
                safeDns.lookup("looks-public.example.com")
            }
        }

        // Mixed DNS response (1 public + 1 private) must also be rejected completely
        val mixedDns = SafePublicDns(
            staticDns(listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("192.168.1.1")))
        )
        assertFailsWith<SecurityException> {
            mixedDns.lookup("rebind.example.com")
        }

        // Pure public IP response succeeds and returns the exact resolved InetAddress list
        val pubAddr = InetAddress.getByName("93.184.216.34")
        val okDns = SafePublicDns(staticDns(listOf(pubAddr)))
        assertEquals(listOf(pubAddr), okDns.lookup("vadavc13.ec.iau.ir"))
    }

    @Test
    fun connectClientBlocksDomainResolvingToPrivateIpBeforeAnyConnection() {
        val connectionsReceived = AtomicInteger(0)
        val listener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val acceptThread = thread(isDaemon = true) {
            runCatching {
                while (!listener.isClosed) {
                    val s = listener.accept()
                    connectionsReceived.incrementAndGet()
                    s.close()
                }
            }
        }

        try {
            // Public-looking domain that resolves via DNS to 127.0.0.1 (simulating DNS rebinding / internal SSRF)
            val evilDns = SafePublicDns(staticDns(listOf(InetAddress.getByName("127.0.0.1"))))
            val http = ConnectClient.buildStandardClient(dns = evilDns)
            val client = ConnectClient(
                host = "https://looks-public.example.com:${listener.localPort}",
                token = "superSecretSessionToken",
                http = http
            )
            assertFailsWith<SecurityException> {
                client.getText("/p123/output/p123.zip")
            }
            assertEquals(0, connectionsReceived.get(), "No TCP socket or Session data may be sent to private resolved IP")
        } finally {
            listener.close()
            acceptThread.interrupt()
        }
    }

    @Test
    fun freeSpaceCheckWarnsOnZeroAndThrowsWhenLow() {
        var warned = false
        FileSafety.checkFreeSpaceBytes(0L, minBytes = 250L * 1024 * 1024) { warned = true }
        assertTrue(warned, "usableSpace == 0 should log a warning instead of throwing")

        assertFailsWith<RuntimeException> {
            FileSafety.checkFreeSpaceBytes(50L * 1024 * 1024, minBytes = 250L * 1024 * 1024)
        }

        var okWarned = false
        FileSafety.checkFreeSpaceBytes(1024L * 1024 * 1024, minBytes = 250L * 1024 * 1024) { okWarned = true }
        assertFalse(okWarned)
    }

    @Test
    fun zipSafetyRejectsPathTraversalAndEntryLimit() {
        val tmpDir = Files.createTempDirectory("vadana_zip_test").toFile()
        try {
            val badZip = File(tmpDir, "bad.zip")
            ZipOutputStream(FileOutputStream(badZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
            ZipFile(badZip).use { zf ->
                assertFailsWith<SecurityException> { FileSafety.validateZip(zf) }
            }

            val manyZip = File(tmpDir, "many.zip")
            ZipOutputStream(FileOutputStream(manyZip)).use { zos ->
                repeat(5) { i ->
                    zos.putNextEntry(ZipEntry("f$i.txt"))
                    zos.write("ok".toByteArray())
                    zos.closeEntry()
                }
            }
            ZipFile(manyZip).use { zf ->
                assertFailsWith<SecurityException> { FileSafety.validateZip(zf, maxEntries = 3) }
                FileSafety.validateZip(zf, maxEntries = 10)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun uniqueFileAvoidsOverwritingExistingFile() {
        val tmpDir = Files.createTempDirectory("vadana_unique_test").toFile()
        try {
            val first = FileSafety.uniqueFile(tmpDir, "lesson_video.mp4")
            assertEquals("lesson_video.mp4", first.name)
            first.writeText("v1")

            val second = FileSafety.uniqueFile(tmpDir, "lesson_video.mp4")
            assertEquals("lesson_video_2.mp4", second.name)
            second.writeText("v2")

            val third = FileSafety.uniqueFile(tmpDir, "lesson_video.mp4")
            assertEquals("lesson_video_3.mp4", third.name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun whiteboardParserSeparatesPdfOverlayFromStandaloneWhiteboard() {
        val tmpDir = Files.createTempDirectory("vadana_wb_test").toFile()
        try {
            val zip = File(tmpDir, "rec.zip")
            val ftXml = """
                <root>
                <Message time="100"><Array><String><![CDATA[setContentSo]]></String><name><![CDATA[ctID]]></name><newValue><![CDATA[5]]></newValue></Array></Message>
                <Message time="150"><Array><String><![CDATA[setPdfContentSo]]></String><String><![CDATA[tPgNum-0]]></String></Array></Message>
                <Message time="200"><Array><String><![CDATA[set_WB_So_0]]></String><code><![CDATA[change]]></code><name><![CDATA[1]]></name><newValue><type><![CDATA[pencil]]></type><x><![CDATA[10]]></x><y><![CDATA[10]]></y><width><![CDATA[100]]></width><height><![CDATA[100]]></height><depth><![CDATA[1]]></depth><pts><x><![CDATA[0]]></x><y><![CDATA[0]]></y><x><![CDATA[1]]></x><y><![CDATA[1]]></y></pts></newValue></Array></Message>
                <Message time="500"><Array><String><![CDATA[setContentSo]]></String><name><![CDATA[ctID]]></name><newValue><![CDATA[7]]></newValue></Array></Message>
                <Message time="600"><Array><String><![CDATA[set_WB_So_0]]></String><code><![CDATA[change]]></code><name><![CDATA[2]]></name><newValue><type><![CDATA[pencil]]></type><x><![CDATA[20]]></x><y><![CDATA[20]]></y><width><![CDATA[50]]></width><height><![CDATA[50]]></height><depth><![CDATA[1]]></depth><pts><x><![CDATA[0]]></x><y><![CDATA[0]]></y><x><![CDATA[1]]></x><y><![CDATA[1]]></y></pts></newValue></Array></Message>
                </root>
            """.trimIndent()
            ZipOutputStream(FileOutputStream(zip)).use { zos ->
                zos.putNextEntry(ZipEntry("ftcontent1.xml"))
                zos.write(ftXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            ZipFile(zip).use { zf ->
                val wb = WhiteboardParser.loadFromPackage(zf)
                assertTrue(wb.hasExplicitContentSwitching)
                assertEquals(2, wb.pages.size)
                assertTrue(wb.pages.any { it.boardId == "pdf:5" && it.isPdfOverlay })
                assertTrue(wb.pages.any { it.boardId == "wb:7" && !it.isPdfOverlay })
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun timelineCoreAndSmartSummaryCoverVideoAndAudioOnlyCases() {
        val xml = """
            <Message><startTime><![CDATA[1200]]></startTime><streamId><![CDATA[1]]></streamId><streamName><![CDATA[/cameraVoip_0_1]]></streamName><streamPublisherID><![CDATA[p1]]></streamPublisherID><streamType><![CDATA[cameraVoip]]></streamType></Message>
            <Message><startTime><![CDATA[5000]]></startTime><streamId><![CDATA[2]]></streamId><streamName><![CDATA[/screenshare_1_2]]></streamName><streamPublisherID><![CDATA[p1]]></streamPublisherID><streamType><![CDATA[screenshare]]></streamType></Message>
        """.trimIndent()
        val streams = TimelineCore.parseStreams(xml)
        assertEquals(2, streams.size)
        assertEquals("cameraVoip_0_1", streams[0].name)
        assertEquals(1200L, streams[0].startMs)
        assertEquals("screenshare", streams[1].type)

        val tmpDir = Files.createTempDirectory("vadana_smart_test").toFile()
        try {
            val mp4 = File(tmpDir, "class_video.mp4").apply { writeBytes(ByteArray(2048)) }
            val videoSummary = SmartDownloadSummary.build(
                videoFile = mp4,
                rawSlideFiles = emptyList(),
                whiteboardPdfFile = null,
                audioFile = null,
                audioIncludedInVideo = true
            )
            assertEquals(SmartItemState.SAVED, videoSummary.items[0].state)
            assertEquals(SmartItemState.NOT_AVAILABLE, videoSummary.items[1].state)
            assertEquals(SmartItemState.INCLUDED_IN_VIDEO, videoSummary.items[3].state)

            val m4a = File(tmpDir, "class_audio.m4a").apply { writeBytes(ByteArray(1024)) }
            val audioOnlySummary = SmartDownloadSummary.build(
                videoFile = null,
                rawSlideFiles = emptyList(),
                whiteboardPdfFile = null,
                audioFile = m4a,
                audioIncludedInVideo = false
            )
            assertEquals(SmartItemState.NOT_AVAILABLE, audioOnlySummary.items[0].state)
            assertEquals(SmartItemState.SAVED, audioOnlySummary.items[3].state)
            assertTrue(audioOnlySummary.headline.contains("فقط صوت"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun coursePrefixExtractionStripsSessionSuffixes() {
        assertEquals("هوش مصنوعی", WhiteboardParser.extractCoursePrefix("هوش مصنوعی - جلسه ۳"))
        assertEquals("هوش مصنوعی", WhiteboardParser.extractCoursePrefix("هوش مصنوعی - فصل ۲"))
        assertEquals("نظریه زبان‌ها", WhiteboardParser.extractCoursePrefix("نظریه زبان‌ها - مرور امتحان"))
        assertEquals("نظریه زبان‌ها", WhiteboardParser.extractCoursePrefix("نظریه زبان‌ها - حل تمرین"))
        assertEquals("ساختمان داده", WhiteboardParser.extractCoursePrefix("ساختمان داده"))
        assertEquals("", WhiteboardParser.extractCoursePrefix("جلسه ۱"))
        assertEquals("", WhiteboardParser.extractCoursePrefix("فصل ۲"))
        assertEquals("", WhiteboardParser.extractCoursePrefix("   "))
    }

    @Test
    fun parallelRangeDownloadAndResumeWorkEndToEnd() {
        val tmpDir = Files.createTempDirectory("vadana_parallel_dl").toFile()
        val sourceZip = File(tmpDir, "source.zip")
        // Build a valid ~1.6 MB uncompressed ZIP (STORE) so totalLength > MIN_PARALLEL_BYTES (1 MB)
        ZipOutputStream(FileOutputStream(sourceZip)).use { zos ->
            val payload = ByteArray(1_600_000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
            val entry = ZipEntry("lesson.bin").apply {
                method = ZipEntry.STORED
                size = payload.size.toLong()
                compressedSize = payload.size.toLong()
                crc = java.util.zip.CRC32().apply { update(payload) }.value
            }
            zos.putNextEntry(entry)
            zos.write(payload)
            zos.closeEntry()
        }
        val zipBytes = sourceZip.readBytes()
        assertTrue(zipBytes.size > ConnectClient.MIN_PARALLEL_BYTES.toInt())

        val rangeRequests = AtomicInteger(0)
        val slowMode = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/rec123/output/rec123.zip") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"vadana-test-etag-1\"")
            if (range != null && range.startsWith("bytes=")) {
                rangeRequests.incrementAndGet()
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toLong()
                val end = parts[1].toLong().coerceAtMost(zipBytes.size - 1L)
                val len = (end - start + 1L).toInt()
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${zipBytes.size}")
                ex.sendResponseHeaders(206, len.toLong())
                ex.responseBody.use { out ->
                    if (!slowMode.get() || len <= 2) {
                        out.write(zipBytes, start.toInt(), len)
                    } else {
                        var offset = start.toInt()
                        var left = len
                        while (left > 0) {
                            val step = minOf(32768, left)
                            out.write(zipBytes, offset, step)
                            out.flush()
                            offset += step
                            left -= step
                            Thread.sleep(15)
                        }
                    }
                }
            } else {
                ex.sendResponseHeaders(200, zipBytes.size.toLong())
                ex.responseBody.use { it.write(zipBytes) }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val http = localRoutingClient(mapOf(port to port))

            // 1) Full parallel download with 4 connections
            val out1 = File(tmpDir, "out1.zip")
            val resumeDir = File(tmpDir, "resume").apply { mkdirs() }
            val client1 = ConnectClient("https://vadavc13.ec.iau.ir:$port", "tok123", http)
            client1.downloadPackage("rec123", out1, connections = 4, resumeDir = resumeDir)
            assertTrue(rangeRequests.get() >= 4, "Expected at least 4 Range requests, got ${rangeRequests.get()}")
            assertTrue(out1.readBytes().contentEquals(zipBytes), "Parallel downloaded ZIP must match source byte-for-byte")
            assertFalse(File(resumeDir, "rec123.zip.state").exists(), "State file must be cleaned up after completion")

            // 2) Cancel mid-download, then resume cleanly from preserved .part + .state
            slowMode.set(true)
            val out2 = File(tmpDir, "out2.zip")
            val client2 = ConnectClient("https://vadavc13.ec.iau.ir:$port", "tok123", http)
            val halfLatch = CountDownLatch(1)
            val dlThread = thread {
                runCatching {
                    client2.downloadPackage("rec123", out2, connections = 4, resumeDir = resumeDir) { got, _ ->
                        if (got >= 300_000L) halfLatch.countDown()
                    }
                }
            }
            assertTrue(halfLatch.await(10, TimeUnit.SECONDS), "Download should reach 300KB before cancel")
            client2.cancel()
            dlThread.join(5000)
            assertFalse(out2.exists(), "Incomplete ZIP must not exist after cancel")
            assertTrue(File(resumeDir, "rec123.zip.part").exists(), "Partial file must be kept in resumeDir")
            assertTrue(File(resumeDir, "rec123.zip.state").exists(), "Resume state must be kept in resumeDir")

            // Resume now in fast mode
            slowMode.set(false)
            val firstResumeGot = java.util.concurrent.atomic.AtomicLong(-1L)
            val client3 = ConnectClient("https://vadavc13.ec.iau.ir:$port", "tok123", http)
            client3.downloadPackage("rec123", out2, connections = 4, resumeDir = resumeDir) { got, _ ->
                firstResumeGot.compareAndSet(-1L, got)
            }
            assertTrue(firstResumeGot.get() > 0L, "Resume should start from saved bytes (>0), got ${firstResumeGot.get()}")
            assertTrue(out2.readBytes().contentEquals(zipBytes), "Resumed ZIP must match source byte-for-byte")
            assertFalse(File(resumeDir, "rec123.zip.state").exists(), "State file must be deleted after resumed completion")
            assertFalse(File(resumeDir, "rec123.zip.part").exists(), "Part file must be moved after resumed completion")
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }
}

