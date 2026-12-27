// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 统一 FFmpeg 参数及进程生命周期，避免播放中断后遗留后台转码。 */
internal class Ffmpeg(
    private val executable: String,
    capabilities: Probe? = null,
    private val clock: () -> Long = System::nanoTime,
    private val imageTimeoutMs: Long = 8_000L,
) : Closeable {
    data class Probe(val version: String, val avc: Boolean, val hevc: Boolean, val vvc: Boolean,
                     val x264: Boolean, val aac: Boolean) {
        val available get() = version.isNotBlank() && x264 && aac
        fun supports(codec: String) = available && when (codec) {
            "avc" -> avc
            "hevc" -> hevc
            "vvc" -> vvc
            else -> false
        }
    }

    private val jobs = mutableSetOf<Job>()
    private val imageProcesses = mutableSetOf<Process>()
    private val imageSemaphore = Semaphore(4)
    private var closed = false
    private val threadCount = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)).toString()
    internal val configuredThreads: Int get() = threadCount.toInt()
    private val watchdog = timer("ffmpeg-watchdog").apply {
        scheduleWithFixedDelay({
            synchronized(this@Ffmpeg) { jobs.toList() }.forEach { job -> runCatching { job.checkTimeout() } }
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun terminateProcessTree(process: Process) {
        val handle = process.toHandle()
        runCatching { handle.descendants().forEach { runCatching { it.destroyForcibly() } } }
        if (process.isAlive) runCatching { handle.destroyForcibly() }
        runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
    }

    // 管道必须边运行边排空，避免较长的编解码器列表堵住子进程。
    private fun inspect(option: String): String = try {
        start(listOf("-hide_banner", option), pipeOutput = true, probing = true).use { job ->
            val result = job.process.inputStream.readNBytes(512 * 1024)
            if (job.process.waitFor(1, TimeUnit.SECONDS) && job.process.exitValue() == 0)
                String(result, Charsets.UTF_8) else ""
        }
    } catch (_: IOException) { "" }

    val probe: Probe by lazy {
        capabilities ?: run {
            val version = inspect("-version").lineSequence().firstOrNull()?.take(160).orEmpty()
            fun names(option: String) = if (version.isEmpty()) emptySet() else
                inspect(option).lineSequence().mapNotNull { it.trim().split(Regex("\\s+"), limit = 3).getOrNull(1) }.toSet()
            val decoders = names("-decoders")
            val encoders = names("-encoders")
            Probe(version, "h264" in decoders, "hevc" in decoders, "vvc" in decoders,
                "libx264" in encoders, "aac" in encoders)
        }
    }

    /** 使用独立并发许可将 HEIC/HEIF 封面快速转为 JPEG；必要时自动回退临时文件模式以兼容需 seek 的样本。 */
    fun heicToJpeg(inputBytes: ByteArray): ByteArray {
        if (inputBytes.isEmpty() || inputBytes.size > 8 * 1024 * 1024) {
            throw IOException("封面图片尺寸无效")
        }
        if (closed) throw IOException("转码服务已关闭")
        if (!imageSemaphore.tryAcquire(8, TimeUnit.SECONDS)) {
            throw IOException("图片转码繁忙，请稍后重试")
        }
        try {
            if (closed) throw IOException("转码服务已关闭")
            runCatching { convertImageViaPipe(inputBytes) }
                .getOrNull()
                ?.takeIf(::isJpegBytes)
                ?.let { return it }

            val temp = Files.createTempFile("hg-cover-", ".heic")
            try {
                Files.write(temp, inputBytes)
                val out = convertImageFromPath(temp)
                if (!isJpegBytes(out)) throw IOException("封面转换未生成有效 JPEG")
                return out
            } finally {
                runCatching { Files.deleteIfExists(temp) }
            }
        } finally {
            imageSemaphore.release()
        }
    }

    private fun isJpegBytes(bytes: ByteArray): Boolean =
        bytes.size >= 4 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xD8

    private fun convertImageViaPipe(inputBytes: ByteArray): ByteArray {
        val process = ProcessBuilder(
            executable, "-hide_banner", "-loglevel", "error", "-nostdin",
            "-i", "pipe:0", "-frames:v", "1", "-q:v", "4",
            "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        return runImageProcess(process, inputBytes)
    }

    private fun convertImageFromPath(path: Path): ByteArray {
        val process = ProcessBuilder(
            executable, "-hide_banner", "-loglevel", "error", "-nostdin",
            "-i", path.toAbsolutePath().toString(), "-frames:v", "1", "-q:v", "4",
            "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        return runImageProcess(process, null)
    }

    private fun runImageProcess(process: Process, stdinBytes: ByteArray?): ByteArray {
        synchronized(this) {
            if (closed) {
                terminateProcessTree(process)
                throw IOException("转码服务已关闭")
            }
            imageProcesses.add(process)
        }
        val timedOut = AtomicBoolean(false)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(imageTimeoutMs)
        val timeoutTask = watchdog.schedule({
            timedOut.set(true)
            terminateProcessTree(process)
            runCatching { process.inputStream.close() }
        }, imageTimeoutMs, TimeUnit.MILLISECONDS)
        val writer = stdinBytes?.let { payload ->
            thread(isDaemon = true, name = "ffmpeg-cover-in") {
                runCatching {
                    process.outputStream.use { it.write(payload) }
                }
            }
        } ?: run {
            runCatching { process.outputStream.close() }
            null
        }
        return try {
            val out = process.inputStream.use { it.readNBytes(4 * 1024 * 1024 + 1) }
            if (timedOut.get()) throw IOException("图片转码超时")
            if (out.size > 4 * 1024 * 1024) throw IOException("转换后封面过大")
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()).coerceAtLeast(1L)
            if (!process.waitFor(remainingMs, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                throw IOException(if (timedOut.get()) "图片转码超时" else "图片解码失败")
            }
            out
        } finally {
            timeoutTask.cancel(false)
            synchronized(this) { imageProcesses.remove(process) }
            if (process.isAlive || timedOut.get()) terminateProcessTree(process)
            runCatching { process.inputStream.close() }
            runCatching { process.outputStream.close() }
            runCatching { process.errorStream.close() }
            writer?.join(500)
        }
    }

    fun mp4(input: String, offset: Double = 0.0): Job = start(
        inputArgs(input, offset) + codecs + listOf(
            "-avoid_negative_ts", "make_zero",
            "-movflags", "frag_keyframe+empty_moov+default_base_moof",
            "-flush_packets", "1", "-f", "mp4", "pipe:1",
        ),
        pipeOutput = true,
    )

    internal fun buildHlsArgs(input: String, directory: Path, offset: Double, firstSegment: Long): List<String> =
        inputArgs(input, offset, live = true) + codecs + listOf(
            "-f", "hls", "-hls_time", "2", "-hls_list_size", "90", "-hls_delete_threshold", "6",
            "-hls_flags", if (firstSegment == 0L) "independent_segments+temp_file+delete_segments"
                else "independent_segments+temp_file+delete_segments+discont_start",
            "-start_number", firstSegment.toString(),
            "-hls_segment_filename", hlsSegmentPattern(directory),
            directory.resolve("index.m3u8").toString(),
        )

    fun hls(input: String, directory: Path, offset: Double, firstSegment: Long): Job =
        start(buildHlsArgs(input, directory, offset, firstSegment))

    private fun inputArgs(input: String, offset: Double, live: Boolean = false): List<String> = buildList {
        addAll(listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-threads", threadCount))
        addAll(listOf("-xerror", "-nostats", "-progress", "pipe:2"))
        // 缩短本地回环 MP4 探测开销，显著降低切集与 Seek 首帧等待。
        addAll(listOf("-probesize", "1000000", "-analyzeduration", "1000000"))
        // HLS 按播放速度生成，防止短时间滚掉电视尚未读取的开头。
        if (live) add("-re")
        if (offset > 0) addAll(listOf("-ss", offset.toString()))
        // 声明容器与协议，避免来自远端的数据被识别成可引用任意外部路径的播放清单。
        addAll(listOf("-protocol_whitelist", "http,tcp", "-rw_timeout", "20000000", "-f", "mov", "-i", input))
    }

    private val codecs = listOf(
        "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn",
        "-c:v", "libx264", "-preset", "superfast", "-crf", "22", "-tune", "zerolatency", "-threads:v", threadCount,
        "-pix_fmt", "yuv420p", "-force_key_frames", "expr:gte(t,n_forced*2)", "-sc_threshold", "0",
        "-af", "aresample=async=1:first_pts=0",
        "-c:a", "aac", "-b:a", "128k",
    )

    @Synchronized
    private fun start(arguments: List<String>, pipeOutput: Boolean = false, probing: Boolean = false): Job {
        if (closed) throw IOException("转码服务已关闭")
        if (jobs.size >= 8) throw HttpFailure(503, "转码任务繁忙", "TRANSCODE_BUSY")
        val process = try {
            ProcessBuilder(listOf(executable) + arguments)
                .apply { if (!pipeOutput) redirectOutput(ProcessBuilder.Redirect.DISCARD) }.start()
        } catch (e: IOException) {
            if (probing) throw e
            throw HttpFailure(503, "无法启动 FFmpeg，请检查安装文件", "FFMPEG_START")
        }
        val job = Job(process, probing, pipeOutput)
        jobs.add(job)
        process.onExit().thenRun { synchronized(this@Ffmpeg) { jobs.remove(job) } }
        runCatching { process.outputStream.close() }
        return job
    }

    inner class Job(val process: Process, private val probing: Boolean, private val pipeOutput: Boolean) : Closeable {
        @Volatile private var lastData = clock()
        @Volatile private var started = false
        @Volatile private var clientWriting = false
        @Volatile private var timedOut = false
        @Volatile private var cancelled = false
        @Volatile private var reason: String? = null
        @Volatile private var encodedMs = -1L
        @Volatile private var frames = 0L
        private val monitor = thread(isDaemon = true, name = "ffmpeg-progress") {
            // 只保留有界行内的错误分类和数字进度，日志中的 URL、令牌均不保留。
            runCatching {
                process.errorStream.buffered().use { stream ->
                    val line = StringBuilder()
                    while (true) {
                        val ch = stream.read()
                        if (ch == -1 || ch == 10 || ch == 13) {
                            parse(line.toString().lowercase())
                            line.setLength(0)
                            if (ch == -1) break
                        } else if (line.length < 1024) line.append(ch.toChar())
                    }
                }
            }
        }

        private fun parse(line: String) {
            when {
                line.startsWith("frame=") -> frames = line.substringAfter('=').trim().toLongOrNull() ?: frames
                line.startsWith("out_time_us=") -> {
                    val value = (line.substringAfter('=').toLongOrNull() ?: return) / 1000
                    if (!pipeOutput && value > encodedMs && frames > 0) activity()
                    encodedMs = value
                }
                "bitrate" in line && !line.startsWith("bitrate=") || "bit rate" in line -> reason = "BITRATE"
                "decod" in line || "invalid data" in line -> reason = "DECODE"
                "encoder" in line && reason == null -> reason = "ENCODE"
            }
        }

        fun activity() {
            lastData = clock()
            started = true
        }

        /** 标记是否阻塞在向播放器写入响应体（例如用户按空格暂停视频导致浏览器停止拉流）。 */
        fun setClientWriting(waiting: Boolean) {
            if (!waiting && started) lastData = clock()
            clientWriting = waiting
        }

        fun checkTimeout() {
            if (!process.isAlive) return
            // 先读 clientWriting 再读 lastData，与 setClientWriting(false) 先刷新 lastData 再置 false 配对，避免解除暂停瞬间误杀健康进程。
            val writing = clientWriting
            val last = lastData
            val seconds = when {
                probing -> 3L
                !started -> 15L
                writing -> 1800L
                else -> 45L
            }
            if (cancelled || clock() - last > TimeUnit.SECONDS.toNanos(seconds)) {
                if (!cancelled) timedOut = true
                terminateProcessTree(process)
            }
        }

        fun result(expectedMs: Long = 0): HttpFailure? {
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                checkTimeout()
                return HttpFailure(504, "转码进程未及时退出", "FFMPEG_TIMEOUT")
            }
            monitor.join(500)
            val exit = process.exitValue()
            return when {
                timedOut -> HttpFailure(504, "转码启动或读取超时", "FFMPEG_TIMEOUT", exit)
                cancelled -> HttpFailure(409, "转码已取消", "CANCELLED", exit)
                exit != 0 -> when (reason) {
                    "BITRATE" -> HttpFailure(422, "码率参数异常，请切换画质", "FFMPEG_BITRATE", exit)
                    "DECODE" -> HttpFailure(422, "视频解码失败，请切换片源", "FFMPEG_DECODE", exit)
                    "ENCODE" -> HttpFailure(502, "视频编码失败", "FFMPEG_ENCODE", exit)
                    else -> HttpFailure(502, "转码异常退出，请重试", "FFMPEG_EXIT", exit)
                }
                !validTranscodeEnd(frames, encodedMs, expectedMs) ->
                    HttpFailure(502, "转码提前结束，请从原位置重试", "EARLY_EOF", exit)
                else -> null
            }
        }

        fun cancel() {
            cancelled = true
            process.toHandle().descendants().forEach { runCatching { it.destroyForcibly() } }
            if (process.isAlive) process.toHandle().destroyForcibly()
        }

        override fun close() {
            try {
                cancel()
                if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                    process.toHandle().descendants().forEach { runCatching { it.destroyForcibly() } }
                    process.toHandle().destroyForcibly()
                    process.waitFor(200, TimeUnit.MILLISECONDS)
                }
            } finally {
                synchronized(this@Ffmpeg) { jobs.remove(this) }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }
        }
    }

    override fun close() {
        val (remaining, images) = synchronized(this) {
            closed = true
            jobs.toList() to imageProcesses.toList().also { imageProcesses.clear() }
        }
        images.forEach { runCatching { terminateProcessTree(it) } }
        remaining.forEach { runCatching { it.cancel() } }
        remaining.forEach { runCatching { it.close() } }
        watchdog.shutdownNow()
    }
}

/** 片尾定位可能只输出数帧，以剩余时长判断截断，未知总时长时仍要求实际的视频输出。 */
internal fun validTranscodeEnd(frames: Long, encodedMs: Long, expectedMs: Long) =
    frames > 0 && encodedMs >= 0 && (expectedMs <= 0 || expectedMs - encodedMs <= 750)

/** 仅在完整初始化段、首个 moof 及非空媒体数据到达后才允许提交 200。 */
internal fun firstFragment(input: InputStream): ByteArray {
    val bytes = ByteArrayOutputStream()
    fun invalid(): Nothing = throw HttpFailure(502, "转码未生成有效媒体片段", "FFMPEG_FRAGMENT")
    for (type in listOf("ftyp", "moov", "moof", "mdat")) {
        val header = input.readNBytes(8)
        if (header.size != 8 || String(header, 4, 4, Charsets.US_ASCII) != type) invalid()
        val size = Integer.toUnsignedLong(ByteBuffer.wrap(header).int)
        if (size <= 8 || size > 64L * 1024 * 1024) invalid()
        val count = if (type == "mdat") minOf(4096L, size - 8).toInt() else (size - 8).toInt()
        if (bytes.size() + count > 2 * 1024 * 1024) invalid()
        val body = input.readNBytes(count)
        if (body.size != count) invalid()
        bytes.write(header)
        bytes.write(body)
    }
    return bytes.toByteArray()
}

/** HLS 每次 seek 使用自己的输出目录，切片 ID 不与旧播放清单发生冲突。 */
internal class HlsOutput(
    val directory: Path,
    private val job: Closeable,
    private val aliveCheck: () -> Boolean = { true },
) : Closeable {
    fun isAlive(): Boolean = aliveCheck()
    fun failure(): HttpFailure? = if (isAlive()) null else
        (job as? Ffmpeg.Job)?.result() ?: if (!Files.isRegularFile(directory.resolve("index.m3u8")))
            HttpFailure(502, "中继未生成播放清单", "HLS_FAILED") else null

    override fun close() {
        try {
            job.close()
        } finally {
            removeHlsDirectory(directory)
        }
    }
}

/** 转义目录路径中的 `%` 为 `%%`，避免 Windows 用户名含 `%` 破坏 FFmpeg `-hls_segment_filename` 格式化模板。 */
internal fun hlsSegmentPattern(directory: Path): String {
    val escapedDir = directory.toString().replace("%", "%%")
    val sep = directory.fileSystem.separator
    return if (escapedDir.endsWith(sep)) "${escapedDir}segment-%d.ts" else "${escapedDir}${sep}segment-%d.ts"
}

internal fun removeHlsDirectory(directory: Path) {
    runCatching {
        Files.newDirectoryStream(directory).use { entries ->
            entries.forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }
    runCatching { Files.deleteIfExists(directory) }
}
