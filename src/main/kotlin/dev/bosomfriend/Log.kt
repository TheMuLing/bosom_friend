package dev.bosomfriend

import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 挚友专用动作日志。
 *
 * 设计原则：
 * - **所有关键路径都留痕**，便于事后还原「模型说了什么 → 决策被接受/丢弃 → 实际做了什么」；
 * - 每行 `[HH:mm:ss] 内容`，纯文本 UTF-8，按世界/会话写入独立文件；
 * - 调用方只负责「给事实」，本类负责统一格式与落盘，不让日志影响主线程逻辑。
 */
object Log {

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private var writer: BufferedWriter? = null
    private var filePath: Path? = null

    /** 显式指定输出文件（默认 `config/bosom_friend/actions.log`）。 */
    @Synchronized
    fun init(path: Path) {
        if (filePath == path && writer != null) return
        runCatching {
            Files.createDirectories(path.parent)
            writer = Files.newBufferedWriter(
                path,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            )
            filePath = path
        }
    }

    /** 关闭（世界卸载时调用，避免文件句柄泄漏）。 */
    @Synchronized
    fun close() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        filePath = null
    }

    /** 标准动作日志。 */
    fun action(message: String) = write(message)

    /** 更细一级：高频但低价值的信息（每 tick 的采样、状态变化）。 */
    fun debug(message: String) {
        if (BosomFriend.DEBUG) write(message)
    }

    /** 决策生命周期专用标签，方便 grep。 */
    fun decision(stage: String, detail: String) = write("decision $stage $detail")

    private fun write(message: String) {
        val line = "[${LocalTime.now().format(TIME)}] $message"
        // 控制台始终打，文件按配置写
        BosomFriend.LOGGER.info(line)
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.newLine()
            w.flush()
        }
    }
}
