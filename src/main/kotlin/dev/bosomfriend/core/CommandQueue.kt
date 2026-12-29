package dev.bosomfriend.core

import java.util.ArrayDeque

/**
 * 决策队列：后台线程投递，主线程每 tick 取一条。
 *
 * 过期规则：`worldTick - baseTick > maxAgeTicks` 的决策作废，
 * 通过 [onRejected] 回灌 `stale_decision`，不执行。
 */
class CommandQueue(
    private val maxAgeTicks: Long = 40L,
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
            if (currentTick - next.baseTick <= maxAgeTicks) {
                lastAcceptedTick = currentTick
                return next
            }
            onRejected(next, "stale_decision")
        }
    }

    fun size(): Int = synchronized(lock) { pending.size }

    fun clear() = synchronized(lock) { pending.clear() }
}
