package dev.bosomfriend.core

/**
 * 挚友感知的事件通道。
 *
 * 为什么需要它：快照只在对话时抓一次，**只包含「此刻存在的状态」**。
 * 受击、死亡、成就、公屏发言、掉落物出现这些「发生过的事」不在状态里，
 * 模型因此只能从血量推断被打、完全看不到掉落物和聊天。
 *
 * 设计：
 * - **主线程写**：Forge 事件回调都在服务端主线程，直接 add，无锁；
 * - **有界环形缓冲**：只保留最近 [CAPACITY] 条，自动淘汰旧的，
 *   避免像日志那样无限增长；
 * - **后台只读拷贝**：LLM 线程取走当前全部事件后清空，永不阻塞主线程。
 *
 * 事件不带任何解释（不写「你被攻击了，快跑」），只有原始事实。
 */
object EventBus {

    /** 环形缓冲容量。20 tick 内通常只有个位数事件，256 足够覆盖一段对话。 */
    private const val CAPACITY = 256

    /** 最近事件，按时间先后排列。 */
    private val ring = ArrayDeque<WorldEvent>(CAPACITY)

    private val lock = Any()

    /** 自上次取走后写入的事件总数（用于日志与调试）。 */
    @Volatile
    var totalWritten: Long = 0L
        private set

    fun post(event: WorldEvent) {
        synchronized(lock) {
            if (ring.size >= CAPACITY) ring.removeFirst()
            ring.addLast(event)
            totalWritten++
        }
    }

    /**
     * 取走并清空当前事件。
     *
     * 只在 LLM 线程调用（或在主线程构造请求时调用），返回不可变列表。
     */
    fun drain(): List<WorldEvent> = synchronized(lock) {
        if (ring.isEmpty()) return emptyList()
        val out = ring.toList()
        ring.clear()
        out
    }

    /** 只读窥视，不清空（调试用）。 */
    fun peek(): List<WorldEvent> = synchronized(lock) { ring.toList() }

    /** 世界卸载时清空，避免跨存档串味。 */
    fun clear() = synchronized(lock) { ring.clear() }
}

/**
 * 一条原始世界事件。`kind` 是稳定字符串，`data` 是扁平字段。
 *
 * 不用密封类是因为要整体序列化成 JSON 给模型看，
 * 扁平结构比继承树更省 token。
 */
data class WorldEvent(
    val kind: Kind,
    val tick: Long,
    val data: Map<String, String>
) {
    enum class Kind {
        /** 挚友受到伤害。 */
        DAMAGED,
        /** 挚友死亡。 */
        DIED,
        /** 挚友攻击命中目标。 */
        ATTACKED,
        /** 掉落物出现在附近。 */
        ITEM_DROPPED,
        /** 经验球出现在附近。 */
        XP_ORB_APPEARED,
        /** 附近有玩家获得成就。 */
        PLAYER_ADVANCEMENT,
        /** 公屏聊天（含其他玩家的，不只是对挚友说的）。 */
        PUBLIC_CHAT,
        /** 附近有玩家进入/离开。 */
        PLAYER_JOINED,
        PLAYER_LEFT,
        /** 挚友拾取了物品。 */
        ITEM_PICKED_UP
    }

    fun toJsonMap(): Map<String, Any> = linkedMapOf<String, Any>(
        "kind" to kind.name.lowercase(),
        "tick" to tick
    ).apply { putAll(data) }
}
