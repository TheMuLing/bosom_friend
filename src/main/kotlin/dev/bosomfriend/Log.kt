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

    /**
     * 默认输出位置：Forge 的 config 目录 `config/bosom_friend/actions.log`。
     * 惰性初始化，避免类加载时触发 Forge 路径解析。
     * 离线探针里 Forge 路径不可用，则退回 `build/bosom_friend/actions.log`，不抛异常。
     */
    @Synchronized
    private fun ensureInit() {
        if (writer != null) return
        val target: Path = try {
            net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get()
                .resolve("bosom_friend")
                .resolve("actions.log")
        } catch (t: Throwable) {
            Path.of("build", "bosom_friend", "actions.log")
        }
        init(target)
    }

    /** 显式指定输出文件（默认 `config/bosom_friend/actions.log`）。 */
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
                StandardOpenOption.APPEND
            )
            filePath = path
        }.onFailure {
            // 日志写不了绝不能影响游戏逻辑，但要在控制台留一句原因
            BosomFriend.LOGGER.warn(
                "[bosom_friend] log file unavailable: ${it.javaClass.simpleName} ${it.message}"
            )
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

    /** 当前日志文件路径（便于排查时告知用户去哪看）。 */
    @Synchronized
    fun currentPath(): Path? = filePath

    private fun write(message: String) {
        val line = "[${LocalTime.now().format(TIME)}] $message"
        // 控制台始终打，文件按配置写
        BosomFriend.LOGGER.info(line)
        ensureInit()
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.newLine()
            w.flush()
        }
    }
}
