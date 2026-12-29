package dev.bosomfriend.core

import java.util.ArrayDeque

/**
 * 后台决策在主线程的有界交付队列。
 *
 * 过期由生产方在**收到 LLM 回复时**判断，不能在这里再次用
 * 「请求发出的 baseTick」拒绝：同一次 LLM 往返必然跨过几十 tick，
 * 在这里按同一个 baseTick 检查等于丢掉几乎全部回复。
 * 实体 tick 随后消费交付的当前决策；世界修改型命令另有世界版本保护。
 */
class CommandQueue(
    private val capacity: Int = 8,
    private val onRejected: (Decision, String) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private val pending = ArrayDeque<Decision>()

    var lastAcceptedTick: Long = Long.MIN_VALUE
        private set

    fun offer(decision: Decision) {
        val dropped: Decision? = synchronized(lock) {
            var evicted: Decision? = null
            if (pending.size >= capacity) evicted = pending.pollFirst()
            pending.addLast(decision)
            evicted
        }
        dropped?.let { onRejected(it, "queue_overflow") }
    }

    /**
     * 取出一条可执行决策。[currentTick] 是世界当前 tick。
     * 过期的会连续丢弃，直到找到可用的或队列空。
     */
    fun poll(currentTick: Long): Decision? {
        while (true) {
            val next = synchronized(lock) { pending.pollFirst() } ?: return null
            if (!next.isRemoved) {
                lastAcceptedTick = currentTick
                return next
            }
            onRejected(next, "entity_removed")
        }
    }

    fun size(): Int = synchronized(lock) { pending.size }

    fun clear() = synchronized(lock) { pending.clear() }
}
