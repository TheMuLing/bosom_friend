package dev.bosomfriend

import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 挚友专用动作日志。
 *
 * 磁盘布局（每个存档一份目录，每次启动一个新文件）：
 * ```
 * config/bosom_friend/logs/<存档名>/20261229-201507.log
 * ```
 * 存档名取自 `ServerLevel` 的 level id；世界里还没加载时先缓冲，加载后落盘。
 *
 * 性能：主线程只做「格式化 + 入队」，后台单线程批量 flush，
 * 每 200ms 或队列满 100 条时写入，单文件超过 [MAX_FILE_BYTES] 时停止写入并留尾巴，
 * 避免单文件无上限增长。
 */
object Log {

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** 单文件上限，超过后不再写入（尾部留一行说明）。 */
    private const val MAX_FILE_BYTES = 16L * 1024 * 1024

    private var writer: BufferedWriter? = null
    private var filePath: Path? = null
    private var writtenBytes: Long = 0L
    private var truncated = false

    /** 每次启动固定一个时间戳，保证同一进程只建一个文件。 */
    private val sessionStamp: String = LocalDateTime.now().format(STAMP)

    /** 待落盘的日志队列（后台线程消费）。 */
    private val queue = ConcurrentLinkedQueue<String>()

    private val flushExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bosom_friend-log-flush").apply { isDaemon = true }
    }

    @Volatile
    private var running = true

    @Volatile
    private var lastFlushMs = System.currentTimeMillis()

    /** 当前存档的日志目录（世界加载后设置）。 */
    @Volatile
    private var worldFolder: String? = null

    private const val FLUSH_THRESHOLD = 100
    private const val FLUSH_INTERVAL_MS = 200L

    init {
        startFlushLoop()
    }

    private fun startFlushLoop() {
        flushExecutor.submit {
            while (running || queue.isNotEmpty()) {
                try {
                    val batch = mutableListOf<String>()
                    while (batch.size < FLUSH_THRESHOLD) {
                        val line = queue.poll() ?: break
                        batch.add(line)
                    }
                    if (batch.isNotEmpty()) flushBatch(batch)
                    val now = System.currentTimeMillis()
                    if (now - lastFlushMs < FLUSH_INTERVAL_MS) Thread.sleep(10)
                    lastFlushMs = now
                } catch (t: Throwable) {
                    BosomFriend.LOGGER.warn("[bosom_friend] log flush error: ${t.message}")
                    Thread.sleep(100)
                }
            }
        }
    }

    private fun flushBatch(batch: List<String>) {
        ensureInit()
        val w = writer ?: return
        if (truncated) return
        runCatching {
            for (line in batch) {
                val bytes = line.toByteArray(StandardCharsets.UTF_8).size + 1L
                if (writtenBytes + bytes > MAX_FILE_BYTES) {
                    w.write("[log] size limit ${MAX_FILE_BYTES / 1024 / 1024}MB reached, further lines dropped")
                    w.newLine()
                    w.flush()
                    truncated = true
                    BosomFriend.LOGGER.warn("[bosom_friend] action log reached size limit, dropping further lines")
                    return@runCatching
                }
                w.write(line)
                w.newLine()
                writtenBytes += bytes
            }
            w.flush()
        }
    }

    /**
     * 世界加载后由主线程调用：切换到该存档的日志目录。
     * 目录名取自存档 level id，避免把所有存档混在一起。
     */
    @Synchronized
    fun useWorld(levelId: String) {
        val safe = levelId
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifEmpty { "unknown" }
        if (worldFolder == safe && writer != null) return
        worldFolder = safe
        // 强制下一次写入时重新打开文件
        runCatching { writer?.flush(); writer?.close() }
        writer = null
        filePath = null
        truncated = false

        val dir = try {
            net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get().resolve("bosom_friend").resolve("logs").resolve(safe)
        } catch (t: Throwable) {
            Path.of("build", "bosom_friend", "logs", safe)
        }
        init(dir.resolve("$sessionStamp.log"))
        BosomFriend.LOGGER.info("[bosom_friend] action log -> ${currentPath()}")
    }

    @Synchronized
    private fun ensureInit() {
        if (writer != null) return
        val folder = worldFolder
        val target: Path = if (folder != null) {
            try {
                net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get()
                    .resolve("bosom_friend").resolve("logs").resolve(folder)
                    .resolve("$sessionStamp.log")
            } catch (t: Throwable) {
                Path.of("build", "bosom_friend", "logs", folder, "$sessionStamp.log")
            }
        } else {
            // 世界尚未加载：暂存到启动级目录，世界加载后切换到存档目录
            try {
                net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get()
                    .resolve("bosom_friend").resolve("logs").resolve("_preload")
                    .resolve("$sessionStamp.log")
            } catch (t: Throwable) {
                Path.of("build", "bosom_friend", "logs", "_preload", "$sessionStamp.log")
            }
        }
        init(target)
    }

    /** 显式指定输出文件。每次启动都用新文件，不追加旧内容。 */
    @Synchronized
    fun init(path: Path) {
        if (filePath == path && writer != null) return
        runCatching {
            path.parent?.let { Files.createDirectories(it) }
            writer?.close()
            writer = Files.newBufferedWriter(
                path,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
            )
            filePath = path
            writtenBytes = 0L
            truncated = false
        }.onFailure {
            BosomFriend.LOGGER.warn(
                "[bosom_friend] log file unavailable: ${it.javaClass.simpleName} ${it.message}"
            )
        }
    }

    @Synchronized
    fun close() {
        running = false
        val deadline = System.currentTimeMillis() + 500
        while (queue.isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        flushExecutor.shutdown()
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        filePath = null
        running = true
    }

    fun action(message: String) = write(message)

    fun debug(message: String) {
        if (BosomFriend.DEBUG) write(message)
    }

    fun decision(stage: String, detail: String) = write("decision $stage $detail")

    @Synchronized
    fun currentPath(): Path? = filePath

    @Volatile
    var totalLines: Long = 0L
        private set

    @Volatile
    private var lastTickReportMs = 0L

    fun tickPerf() {
        if (!BosomFriend.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastTickReportMs < 5000) return
        lastTickReportMs = now
        if (queue.size > 50) action("log queue backlog=${queue.size}")
    }

    private fun write(message: String) {
        val line = "[${LocalTime.now().format(TIME)}] $message"
        if (BosomFriend.DEBUG) BosomFriend.LOGGER.info(line) else BosomFriend.LOGGER.debug(line)
        queue.add(line)
        totalLines++
        if (queue.size > FLUSH_THRESHOLD) lastFlushMs = 0L
    }
}
