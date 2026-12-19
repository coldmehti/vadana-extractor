package ir.vadana.extractor.ui

import android.app.Application
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import ir.vadana.extractor.core.AndroidFfmpegRunner
import ir.vadana.extractor.core.ConnectClient
import ir.vadana.extractor.core.ExtractionCompletionReport
import ir.vadana.extractor.core.FileSafety
import ir.vadana.extractor.core.OutputMode
import ir.vadana.extractor.core.RecordingParser
import ir.vadana.extractor.core.SlidesExtractor
import ir.vadana.extractor.core.SmartDownloadSummary
import ir.vadana.extractor.core.SmartItemState
import ir.vadana.extractor.core.TimelineAndAudio
import ir.vadana.extractor.core.VideoEngine
import ir.vadana.extractor.core.VideoQuality
import ir.vadana.extractor.core.WhiteboardEngine
import ir.vadana.extractor.core.WhiteboardParser
import ir.vadana.extractor.service.ExtractionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

data class UiState(
    val url: String = "",
    val customName: String = "",
    val showNameSheet: Boolean = false,
    val mode: OutputMode = OutputMode.SMART_ALL,
    val selectedModes: Set<OutputMode> = emptySet(),
    val smartIncludeSeparateAudio: Boolean = false,
    val quality: VideoQuality = VideoQuality.HD_720,
    val isRunning: Boolean = false,
    val statusText: String = "لینک ضبط‌شده وادانا را وارد کنید",
    val progress: Int = 0,
    val error: String? = null,
    val smartSummary: SmartDownloadSummary? = null,
    val completionReport: ExtractionCompletionReport? = null,
    val savedCourses: List<String> = emptyList(),
    val logs: List<String> = emptyList(),
    val outputFiles: List<File> = emptyList()
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("vadana_prefs", android.content.Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(savedCourses = loadSavedCourses()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile
    private var activeClient: ConnectClient? = null
    private val cancelRequested = AtomicBoolean(false)
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    private val outputRoot: File
        get() {
            val downloads = getApplication<Application>().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: getApplication<Application>().filesDir
            return File(downloads, "VadanaExtractor").apply { mkdirs() }
        }

    init {
        refreshOutputFiles()
    }

    private fun loadSavedCourses(): List<String> {
        val raw = prefs.getString("saved_courses", "").orEmpty()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }

    private fun persistSavedCourses(list: List<String>) {
        val cleaned = list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
        prefs.edit().putString("saved_courses", cleaned.joinToString("\n")).apply()
        _state.update { it.copy(savedCourses = cleaned) }
    }

    fun rememberCourseName(rawName: String) {
        val prefix = WhiteboardParser.extractCoursePrefix(rawName)
        if (prefix.isEmpty()) return
        val next = listOf(prefix) + _state.value.savedCourses.filterNot { it.equals(prefix, ignoreCase = true) }
        persistSavedCourses(next)
    }

    fun removeSavedCourse(course: String) {
        persistSavedCourses(_state.value.savedCourses.filterNot { it == course })
    }

    fun log(msg: String) {
        val ts = timeFmt.format(java.util.Date())
        val line = "[$ts] $msg"
        _state.update { s ->
            val next = (s.logs + line).takeLast(200)
            s.copy(logs = next)
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun onUrlChange(newUrl: String, autoOpenSheet: Boolean = false) {
        val trimmed = newUrl.trim()
        var shouldOpen = false
        if (autoOpenSheet && trimmed.isNotEmpty() && !_state.value.isRunning) {
            val parsed = runCatching { RecordingParser.parseRecordingUrl(trimmed) }.getOrNull()
            if (parsed != null && RecordingParser.isValidRecording(parsed)) {
                shouldOpen = true
            }
        }
        _state.update {
            it.copy(
                url = newUrl,
                error = null,
                showNameSheet = if (shouldOpen) true else it.showNameSheet
            )
        }
    }

    fun onCustomNameChange(name: String) {
        _state.update { it.copy(customName = name) }
    }

    fun openNameSheetIfValid() {
        if (_state.value.isRunning) return
        val rawUrl = _state.value.url.trim()
        if (rawUrl.isEmpty()) {
            _state.update { it.copy(error = "لطفاً ابتدا لینک کلاس را وارد کنید.") }
            return
        }
        val parsed = try {
            RecordingParser.parseRecordingUrl(rawUrl)
        } catch (_: Exception) {
            _state.update { it.copy(error = "فرمت لینک معتبر نیست.") }
            return
        }
        if (!RecordingParser.isValidRecording(parsed)) {
            _state.update { it.copy(error = "لینک HTTPS معتبر وادانا یا Adobe Connect وارد کنید.") }
            return
        }
        _state.update { it.copy(error = null, showNameSheet = true) }
    }

    fun dismissNameSheet() {
        _state.update { it.copy(showNameSheet = false) }
    }

    fun dismissCompletionDialog() {
        _state.update { it.copy(completionReport = null) }
    }

    fun onModeChange(mode: OutputMode) {
        if (mode == OutputMode.SMART_ALL) {
            _state.update { it.copy(mode = OutputMode.SMART_ALL, selectedModes = emptySet()) }
        } else {
            _state.update { st ->
                val base = if (st.mode == OutputMode.SMART_ALL) emptySet() else st.selectedModes
                val next = if (mode in base) base - mode else base + mode
                if (next.isEmpty()) {
                    st.copy(mode = OutputMode.SMART_ALL, selectedModes = emptySet())
                } else {
                    st.copy(mode = next.first(), selectedModes = next)
                }
            }
        }
    }

    fun onSmartSeparateAudioChange(enabled: Boolean) {
        _state.update { it.copy(smartIncludeSeparateAudio = enabled) }
    }

    fun onQualityChange(quality: VideoQuality) {
        _state.update { it.copy(quality = quality) }
    }

    fun deleteOutputFile(file: File) {
        runCatching { file.delete() }
        refreshOutputFiles()
    }

    fun refreshOutputFiles() {
        val files = outputRoot.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in setOf("mp4", "pdf", "m4a", "mp3", "pptx", "docx") }
            .sortedByDescending { it.lastModified() }
            .toList()
        _state.update { it.copy(outputFiles = files) }
    }

    fun sanitizeFileName(raw: String, fallback: String): String =
        WhiteboardParser.sanitizeFileName(raw, fallback)

    private fun checkCancelled() {
        if (cancelRequested.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Cancelled by user")
        }
    }

    fun startExtraction(customFileName: String? = null) {
        if (_state.value.isRunning) return
        val rawUrl = _state.value.url.trim()
        if (rawUrl.isEmpty()) {
            _state.update { it.copy(error = "لطفاً لینک کلاس را وارد کنید.") }
            return
        }
        val parsed = try {
            RecordingParser.parseRecordingUrl(rawUrl)
        } catch (_: Exception) {
            _state.update { it.copy(error = "فرمت لینک معتبر نیست.") }
            return
        }
        if (!RecordingParser.isValidRecording(parsed)) {
            _state.update { it.copy(error = "لینک HTTPS معتبر وادانا یا Adobe Connect وارد کنید.") }
            return
        }

        val ctx = getApplication<Application>()
        val mode = _state.value.mode
        val selectedModes = _state.value.selectedModes
        val quality = _state.value.quality
        val includeSepAudio = _state.value.smartIncludeSeparateAudio
        val chosenName = customFileName ?: _state.value.customName
        if (chosenName.isNotBlank()) {
            rememberCourseName(chosenName)
        }

        cancelRequested.set(false)
        _state.update {
            it.copy(
                showNameSheet = false,
                isRunning = true,
                error = null,
                smartSummary = null,
                completionReport = null,
                logs = emptyList(),
                progress = 2,
                statusText = "بررسی لینک کلاس..."
            )
        }

        ExtractionService.launchInService(
            context = ctx,
            initialText = "شروع دانلود از وادانا...",
            onCancel = {
                cancelRequested.set(true)
                activeClient?.cancel()
                AndroidFfmpegRunner.cancelAll()
            }
        ) {
            log("START mode=${mode.name} quality=${quality.name} strictTls=true")
            log("URL host=${parsed.host} recId=${parsed.recId} hasToken=${parsed.token.isNotEmpty()}")

            val workDir = File(ctx.cacheDir, "work_${parsed.recId}_${System.currentTimeMillis()}").apply { mkdirs() }
            val inProgressOutputs = mutableListOf<File>()

            try {
                FileSafety.ensureFreeSpace(outputRoot) { log("WARNING: $it") }
                FileSafety.ensureFreeSpace(workDir) { log("WARNING: $it") }

                var rec = parsed
                val client = ConnectClient(rec.host, rec.token)
                activeClient = client

                val zipFile = File(workDir, "${rec.recId}.zip")
                val resumeDir = File(ctx.cacheDir, "dl_resume").apply { mkdirs() }
                updateProgress("در حال دانلود پکیج کلاس...", 5)
                var dlStartMs = System.currentTimeMillis()
                var initialGot = -1L
                var lastLogMs = 0L
                val dlProgress: (Long, Long) -> Unit = { got, total ->
                    val now = System.currentTimeMillis()
                    if (initialGot < 0L) {
                        initialGot = got
                        dlStartMs = now
                    }
                    val elapsedSec = ((now - dlStartMs).coerceAtLeast(1L)) / 1000.0
                    val deltaBytes = (got - initialGot).coerceAtLeast(0L)
                    val speedKbs = (deltaBytes / 1024.0) / elapsedSec
                    val speedStr = if (speedKbs >= 1024) String.format(java.util.Locale.US, "%.1f MB/s", speedKbs / 1024.0)
                    else String.format(java.util.Locale.US, "%.0f KB/s", speedKbs)
                    val mbGot = String.format(java.util.Locale.US, "%.1f", got / (1024.0 * 1024.0))
                    val mbTotal = if (total > 0) String.format(java.util.Locale.US, "/%.1f MB", total / (1024.0 * 1024.0)) else " MB"
                    val pct = if (total > 0) (5 + (got * 15 / total).toInt()).coerceIn(5, 20) else 10
                    updateProgress("دانلود پکیج: $mbGot$mbTotal ($speedStr)", pct)
                    if (now - lastLogMs >= 2500L) {
                        lastLogMs = now
                        log("DL ZIP: $mbGot$mbTotal @ $speedStr")
                    }
                }
                try {
                    client.downloadPackage(rec.recId, zipFile, resumeDir = resumeDir, onProgress = dlProgress)
                } catch (e: Exception) {
                    checkCancelled()
                    if (e.message?.contains("SSL") == true) throw e
                    log("Direct ZIP failed: ${e.message}. Trying room resolve...")
                    val resolved = RecordingParser.resolveRoomRecording(rec)
                    if (resolved != null && resolved != rec.recId) {
                        log("Resolved room -> recId=$resolved")
                        rec = rec.copy(recId = resolved)
                        dlStartMs = System.currentTimeMillis()
                        initialGot = -1L
                        client.downloadPackage(rec.recId, zipFile, resumeDir = resumeDir, onProgress = dlProgress)
                    } else {
                        throw e
                    }
                }
                checkCancelled()
                log("ZIP downloaded: ${String.format(java.util.Locale.US, "%.2f", zipFile.length() / (1024.0 * 1024.0))} MB")

                val baseName = sanitizeFileName(chosenName, rec.recId)
                val sessionOutDir = File(outputRoot, baseName).apply { mkdirs() }

                ZipFile(zipFile).use { zf ->
                    FileSafety.validateZip(zf)
                    val entryNames = zf.entries().asSequence().map { it.name }.toList()
                    val flvCount = entryNames.count { it.endsWith(".flv", true) }
                    val ftCount = entryNames.count { it.startsWith("ftcontent", true) && it.endsWith(".xml", true) }
                    log("ZIP validated: entries=${entryNames.size}, flv=$flvCount, ftcontent=$ftCount, hasIdx=${"indexstream.xml" in entryNames}")

                    if (mode != OutputMode.SMART_ALL && selectedModes.size > 1) {
                        val wantSlides = OutputMode.SLIDES in selectedModes
                        val wantWb = OutputMode.WHITEBOARD_PDF in selectedModes
                        val wantVideo = OutputMode.VIDEO in selectedModes
                        val wantAudio = OutputMode.AUDIO in selectedModes

                        val bgPdfDir = if (wantSlides) sessionOutDir else File(workDir, "bg_slides").apply { mkdirs() }
                        var rawSlides = emptyList<File>()
                        if (wantSlides || wantWb || wantVideo) {
                            checkCancelled()
                            updateProgress("بررسی و دریافت فایل‌های PDF و اسلایدها...", 24)
                            rawSlides = runCatching {
                                SlidesExtractor.downloadSlides(
                                    client,
                                    zf,
                                    bgPdfDir,
                                    exts = if (wantSlides) setOf(".pdf", ".ppt", ".pptx", ".doc", ".docx") else setOf(".pdf")
                                ) { d, tot ->
                                    log("Multi Slide $d/$tot")
                                    updateProgress("دریافت فایل $d از $tot...", 25 + (5 * d / tot.coerceAtLeast(1)))
                                }
                            }.onFailure { log("Multi Slides note: ${it.message}") }.getOrDefault(emptyList())
                            if (wantSlides) {
                                rawSlides.forEach { exportToPublicDownloads(it) }
                            }
                        }
                        val pdfPaths = rawSlides.filter { it.extension.equals("pdf", true) }

                        var wbFile: File? = null
                        if (wantWb) {
                            checkCancelled()
                            updateProgress("ساخت PDF دست‌نویس وایت‌بورد...", 32)
                            val wbOut = FileSafety.uniqueFile(sessionOutDir, "${baseName}_whiteboard.pdf")
                            inProgressOutputs += wbOut
                            wbFile = try {
                                WhiteboardEngine.makePdf(zf, wbOut, pdfPaths = pdfPaths)?.also {
                                    inProgressOutputs.remove(wbOut)
                                    exportToPublicDownloads(it)
                                }
                            } catch (e: Exception) {
                                wbOut.delete()
                                checkCancelled()
                                log("Multi WB note: ${e.message}")
                                null
                            }
                        }

                        var videoFile: File? = null
                        if (wantVideo) {
                            checkCancelled()
                            updateProgress("ساخت ویدیوی کامل کلاس...", 42)
                            val mp4Out = FileSafety.uniqueFile(sessionOutDir, "${baseName}_video.mp4")
                            inProgressOutputs += mp4Out
                            videoFile = try {
                                VideoEngine.makeFullVideo(
                                    zf = zf,
                                    workDir = File(workDir, "multi_video"),
                                    outFile = mp4Out,
                                    pdfPaths = pdfPaths,
                                    quality = quality
                                ) { stage, rawPct ->
                                    val mapped = (42 + ((rawPct - 25).coerceAtLeast(0) * 50 / 75)).coerceIn(42, 92)
                                    log("[$mapped%] $stage")
                                    updateProgress(stage, mapped)
                                }?.also {
                                    inProgressOutputs.remove(mp4Out)
                                    exportToPublicDownloads(it)
                                }
                            } catch (e: Exception) {
                                mp4Out.delete()
                                checkCancelled()
                                log("Multi Video note: ${e.message}")
                                null
                            }
                        }

                        var audioFile: File? = null
                        if (wantAudio) {
                            checkCancelled()
                            updateProgress("استخراج فایل صوتی مستقل (M4A)...", 94)
                            val audioOut = FileSafety.uniqueFile(sessionOutDir, "${baseName}_audio.m4a")
                            inProgressOutputs += audioOut
                            audioFile = try {
                                TimelineAndAudio.extractAudio(zf, File(workDir, "multi_audio"), audioOut)?.also {
                                    inProgressOutputs.remove(audioOut)
                                    exportToPublicDownloads(it)
                                }
                            } catch (e: Exception) {
                                audioOut.delete()
                                checkCancelled()
                                log("Multi Audio note: ${e.message}")
                                null
                            }
                        }

                        val savedList = buildList {
                            videoFile?.let { add(it) }
                            wbFile?.let { add(it) }
                            if (wantSlides) addAll(rawSlides)
                            audioFile?.let { add(it) }
                        }
                        if (savedList.isEmpty()) {
                            throw RuntimeException("هیچ‌کدام از موارد انتخابی در این کلاس یافت نشد.")
                        }
                        val headline = "${savedList.size} فایل انتخابی با موفقیت استخراج شد."
                        val report = ExtractionCompletionReport(
                            mode = mode,
                            headline = headline,
                            savedFiles = savedList,
                            saveLocationLabel = "Downloads/VadanaExtractor",
                            saveLocationSubtext = "فایل‌های انتخابی شما در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شدند."
                        )
                        _state.update { it.copy(completionReport = report) }
                        updateProgress(headline, 100)
                    } else when (mode) {
                        OutputMode.SMART_ALL -> {
                            checkCancelled()
                            updateProgress("دانلود هوشمند (۱/۳): بررسی فایل‌های PDF خام...", 22)
                            val rawSlides = runCatching {
                                SlidesExtractor.downloadSlides(client, zf, sessionOutDir) { d, tot ->
                                    log("Smart Raw Slide $d/$tot")
                                    updateProgress("دانلود هوشمند (۱/۳): فایل خام $d از $tot...", 23 + (5 * d / tot.coerceAtLeast(1)))
                                }
                            }.onFailure { log("Smart Raw Slides note: ${it.message}") }.getOrDefault(emptyList())
                            rawSlides.forEach { exportToPublicDownloads(it) }
                            val pdfPaths = rawSlides.filter { it.extension.equals("pdf", true) }

                            checkCancelled()
                            updateProgress("دانلود هوشمند (۲/۳): ساخت PDF دست‌نویس وایت‌بورد...", 30)
                            var wbErr: String? = null
                            val wbOut = FileSafety.uniqueFile(sessionOutDir, "${baseName}_whiteboard.pdf")
                            inProgressOutputs += wbOut
                            val wbFile = try {
                                WhiteboardEngine.makePdf(zf, wbOut, pdfPaths = pdfPaths)?.also {
                                    inProgressOutputs.remove(wbOut)
                                    exportToPublicDownloads(it)
                                }
                            } catch (e: Exception) {
                                wbOut.delete()
                                checkCancelled()
                                wbErr = e.message
                                log("Smart WB error: ${e.message}")
                                null
                            }

                            checkCancelled()
                            updateProgress("دانلود هوشمند (۳/۳): ساخت فیلم کامل کلاس...", 38)
                            var videoErr: String? = null
                            val mp4Out = FileSafety.uniqueFile(sessionOutDir, "${baseName}_video.mp4")
                            inProgressOutputs += mp4Out
                            val videoFile = try {
                                VideoEngine.makeFullVideo(
                                    zf = zf,
                                    workDir = File(workDir, "smart_video"),
                                    outFile = mp4Out,
                                    pdfPaths = pdfPaths,
                                    quality = quality
                                ) { stage, rawPct ->
                                    val mapped = (38 + ((rawPct - 25).coerceAtLeast(0) * 56 / 75)).coerceIn(38, 94)
                                    log("[$mapped%] $stage")
                                    updateProgress("دانلود هوشمند (۳/۳): $stage", mapped)
                                }?.also {
                                    inProgressOutputs.remove(mp4Out)
                                    exportToPublicDownloads(it)
                                }
                            } catch (e: Exception) {
                                mp4Out.delete()
                                checkCancelled()
                                videoErr = e.message
                                log("Smart Video error: ${e.message}")
                                null
                            }

                            checkCancelled()
                            var audioErr: String? = null
                            var audioFile: File? = null
                            val hasAudioStream = TimelineAndAudio.mainAudioSegments(zf, minBytes = 50_000L).isNotEmpty()
                            val audioIncludedInVideo = (videoFile != null && !includeSepAudio && hasAudioStream)

                            if (videoFile == null || includeSepAudio) {
                                updateProgress("استخراج فایل صوتی مستقل (M4A)...", 95)
                                val audioOut = FileSafety.uniqueFile(sessionOutDir, "${baseName}_audio.m4a")
                                inProgressOutputs += audioOut
                                audioFile = try {
                                    TimelineAndAudio.extractAudio(zf, File(workDir, "smart_audio"), audioOut)?.also {
                                        inProgressOutputs.remove(audioOut)
                                        exportToPublicDownloads(it)
                                    }
                                } catch (e: Exception) {
                                    audioOut.delete()
                                    checkCancelled()
                                    audioErr = e.message
                                    log("Smart Audio error: ${e.message}")
                                    null
                                }
                            }

                            val summary = SmartDownloadSummary.build(
                                videoFile = videoFile,
                                videoError = videoErr,
                                rawSlideFiles = rawSlides,
                                whiteboardPdfFile = wbFile,
                                whiteboardError = wbErr,
                                audioFile = audioFile,
                                audioError = audioErr,
                                audioIncludedInVideo = audioIncludedInVideo
                            )
                            if (summary.items.none { it.state == SmartItemState.SAVED }) {
                                _state.update { it.copy(smartSummary = summary) }
                                throw RuntimeException(summary.headline)
                            }
                            val savedList = buildList {
                                videoFile?.let { add(it) }
                                wbFile?.let { add(it) }
                                addAll(rawSlides)
                                audioFile?.let { add(it) }
                            }
                            val report = ExtractionCompletionReport(
                                mode = OutputMode.SMART_ALL,
                                headline = summary.headline,
                                savedFiles = savedList,
                                saveLocationLabel = "Downloads/VadanaExtractor",
                                saveLocationSubtext = "فایل‌ها در پوشه Downloads گوشی (بخش VadanaExtractor) و لیست فایل‌های پایین برنامه ذخیره شدند.",
                                smartSummary = summary
                            )
                            _state.update { it.copy(smartSummary = summary, completionReport = report) }
                            updateProgress(summary.headline, 100)
                        }

                        OutputMode.SLIDES -> {
                            updateProgress("در حال دانلود اسلایدها و فایل‌ها...", 35)
                            val saved = SlidesExtractor.downloadSlides(client, zf, sessionOutDir) { done, total ->
                                val pct = 35 + (60 * done / total.coerceAtLeast(1))
                                log("Slide $done/$total done")
                                updateProgress("دانلود فایل $done از $total...", pct)
                            }
                            if (saved.isEmpty()) {
                                throw RuntimeException("هیچ فایل یا اسلاید اشتراک‌گذاری‌شده‌ای در این کلاس پیدا نشد.")
                            }
                            saved.forEach { exportToPublicDownloads(it) }
                            log("Saved ${saved.size} slides to Downloads/VadanaExtractor/")
                            val report = ExtractionCompletionReport(
                                mode = OutputMode.SLIDES,
                                headline = "${saved.size} فایل اسلاید و جزوه با موفقیت دانلود شد.",
                                savedFiles = saved,
                                saveLocationLabel = "Downloads/VadanaExtractor",
                                saveLocationSubtext = "فایل‌ها در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شدند."
                            )
                            _state.update { it.copy(completionReport = report) }
                            updateProgress("ذخیره شد در Downloads/VadanaExtractor (${saved.size} فایل)", 100)
                        }

                        OutputMode.WHITEBOARD_PDF -> {
                            updateProgress("دانلود اسلایدهای پس‌زمینه (در صورت وجود)...", 25)
                            val slidesDir = File(workDir, "slides")
                            val pdfs = try {
                                SlidesExtractor.downloadSlides(client, zf, slidesDir, exts = setOf(".pdf")) { d, t ->
                                    log("BG slide $d/$t")
                                }
                            } catch (e: Exception) {
                                log("BG slides skipped: ${e.message}")
                                emptyList()
                            }
                            checkCancelled()
                            updateProgress("در حال ساخت PDF وایت‌بورد...", 55)
                            val pdfFileName = if (chosenName.isNotBlank()) "$baseName.pdf" else "${rec.recId}_whiteboard.pdf"
                            val outPdf = FileSafety.uniqueFile(sessionOutDir, pdfFileName)
                            inProgressOutputs += outPdf
                            val res = WhiteboardEngine.makePdf(zf, outPdf, pdfPaths = pdfs)
                                ?: throw RuntimeException("محتوای وایت‌بوردی در این کلاس یافت نشد.")
                            inProgressOutputs.remove(outPdf)
                            exportToPublicDownloads(res)
                            log("Whiteboard PDF ready: Downloads/VadanaExtractor/${res.name}")
                            val report = ExtractionCompletionReport(
                                mode = OutputMode.WHITEBOARD_PDF,
                                headline = "PDF دست‌نویس وایت‌بورد کلاس با موفقیت ساخته شد.",
                                savedFiles = listOf(res),
                                saveLocationLabel = "Downloads/VadanaExtractor",
                                saveLocationSubtext = "فایل در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شد."
                            )
                            _state.update { it.copy(completionReport = report) }
                            updateProgress("ذخیره شد در Downloads/VadanaExtractor/${res.name}", 100)
                        }

                        OutputMode.AUDIO -> {
                            updateProgress("در حال استخراج صدای کلاس...", 35)
                            val audioFileName = if (chosenName.isNotBlank()) "$baseName.m4a" else "${rec.recId}_audio.m4a"
                            val outAudio = FileSafety.uniqueFile(sessionOutDir, audioFileName)
                            inProgressOutputs += outAudio
                            val res = TimelineAndAudio.extractAudio(zf, workDir, outAudio) { fr ->
                                updateProgress("استخراج صدا...", 35 + (fr * 60).toInt())
                            } ?: throw RuntimeException("فایل صوتی در این کلاس یافت نشد.")
                            inProgressOutputs.remove(outAudio)
                            exportToPublicDownloads(res)
                            log("Audio ready: Downloads/VadanaExtractor/${res.name}")
                            val report = ExtractionCompletionReport(
                                mode = OutputMode.AUDIO,
                                headline = "فایل صوتی کامل کلاس با موفقیت استخراج شد.",
                                savedFiles = listOf(res),
                                saveLocationLabel = "Downloads/VadanaExtractor",
                                saveLocationSubtext = "فایل صوتی در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شد."
                            )
                            _state.update { it.copy(completionReport = report) }
                            updateProgress("ذخیره شد در Downloads/VadanaExtractor/${res.name}", 100)
                        }

                        OutputMode.VIDEO -> {
                            updateProgress("بررسی اسلایدهای پس‌زمینه...", 21)
                            val slidesDir = File(workDir, "slides")
                            val pdfs = try {
                                SlidesExtractor.downloadSlides(client, zf, slidesDir, exts = setOf(".pdf")) { done, total ->
                                    val pct = 21 + (4 * done / total.coerceAtLeast(1))
                                    log("BG slide $done/$total")
                                    updateProgress("دانلود اسلاید پس‌زمینه ($done/$total)...", pct)
                                }
                            } catch (e: Exception) {
                                log("BG slides error: ${e.message}")
                                emptyList()
                            }
                            checkCancelled()
                            log("BG PDFs downloaded: ${pdfs.size}")
                            val mp4FileName = if (chosenName.isNotBlank()) "$baseName.mp4" else "${rec.recId}_${quality.name.lowercase()}.mp4"
                            val outMp4 = FileSafety.uniqueFile(sessionOutDir, mp4FileName)
                            inProgressOutputs += outMp4
                            val res = VideoEngine.makeFullVideo(
                                zf = zf,
                                workDir = workDir,
                                outFile = outMp4,
                                pdfPaths = pdfs,
                                quality = quality
                            ) { stage, pct ->
                                log("[$pct%] $stage")
                                updateProgress(stage, pct)
                            }
                            if (res == null) {
                                outMp4.delete()
                                inProgressOutputs.remove(outMp4)
                                log("No video content; falling back to audio...")
                                updateProgress("ویدیو نداشت؛ در حال استخراج صدا...", 60)
                                val fallbackName = if (chosenName.isNotBlank()) "$baseName.m4a" else "${rec.recId}_audio.m4a"
                                val fallbackAudio = FileSafety.uniqueFile(sessionOutDir, fallbackName)
                                inProgressOutputs += fallbackAudio
                                TimelineAndAudio.extractAudio(zf, workDir, fallbackAudio)
                                    ?: throw RuntimeException("محتوای ویدیویی یا صوتی قابل استخراج در این کلاس یافت نشد.")
                                inProgressOutputs.remove(fallbackAudio)
                                exportToPublicDownloads(fallbackAudio)
                                log("Fallback audio saved: Downloads/VadanaExtractor/${fallbackAudio.name}")
                                val report = ExtractionCompletionReport(
                                    mode = OutputMode.AUDIO,
                                    headline = "این کلاس محتوای ویدیویی نداشت؛ فایل صوتی کامل استخراج شد.",
                                    savedFiles = listOf(fallbackAudio),
                                    saveLocationLabel = "Downloads/VadanaExtractor",
                                    saveLocationSubtext = "فایل صوتی در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شد."
                                )
                                _state.update { it.copy(completionReport = report) }
                                updateProgress("ذخیره شد در Downloads/VadanaExtractor/${fallbackAudio.name}", 100)
                            } else {
                                inProgressOutputs.remove(outMp4)
                                exportToPublicDownloads(res)
                                log("MP4 ready: Downloads/VadanaExtractor/${res.name} (${res.length() / (1024 * 1024)} MB)")
                                val report = ExtractionCompletionReport(
                                    mode = OutputMode.VIDEO,
                                    headline = "ویدیوی کامل کلاس همراه با صدای سینک‌شده آماده شد.",
                                    savedFiles = listOf(res),
                                    saveLocationLabel = "Downloads/VadanaExtractor",
                                    saveLocationSubtext = "ویدیو در پوشه Downloads گوشی (بخش VadanaExtractor) ذخیره شد."
                                )
                                _state.update { it.copy(completionReport = report) }
                                updateProgress("ذخیره شد در Downloads/VadanaExtractor/${res.name}", 100)
                            }
                        }
                    }
                }
                refreshOutputFiles()
                _state.update { it.copy(isRunning = false, customName = "") }
            } catch (e: CancellationException) {
                inProgressOutputs.forEach { if (it.exists()) it.delete() }
                refreshOutputFiles()
                _state.update { it.copy(isRunning = false, statusText = "لغو شد", progress = 0) }
            } catch (e: Exception) {
                inProgressOutputs.forEach { if (it.exists()) it.delete() }
                if (cancelRequested.get()) {
                    refreshOutputFiles()
                    _state.update { it.copy(isRunning = false, statusText = "لغو شد", progress = 0) }
                    return@launchInService
                }
                log("ERROR: ${e.javaClass.simpleName}: ${e.message}")
                _state.update {
                    it.copy(
                        isRunning = false,
                        error = e.message ?: "خطای ناشناخته رخ داد.",
                        statusText = "عملیات متوقف شد"
                    )
                }
                refreshOutputFiles()
            } finally {
                activeClient = null
                workDir.deleteRecursively()
            }
        }
    }

    private fun exportToPublicDownloads(file: File) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = getApplication<Application>().contentResolver
                val mime = when (file.extension.lowercase()) {
                    "mp4" -> "video/mp4"
                    "pdf" -> "application/pdf"
                    "m4a" -> "audio/mp4"
                    "mp3" -> "audio/mpeg"
                    else -> "application/octet-stream"
                }
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/VadanaExtractor")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { it.copyTo(out, 65536) }
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            }
        } catch (e: Exception) {
            log("MediaStore export note: ${e.message}")
        }
    }

    fun cancelExtraction() {
        cancelRequested.set(true)
        activeClient?.cancel()
        AndroidFfmpegRunner.cancelAll()
        ExtractionService.cancelActive(getApplication())
        _state.update { it.copy(isRunning = false, statusText = "لغو شد", progress = 0) }
    }

    private fun updateProgress(text: String, pct: Int) {
        _state.update { it.copy(statusText = text, progress = pct) }
        ExtractionService.update(getApplication(), text, pct)
    }
}
