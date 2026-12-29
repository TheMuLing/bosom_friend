package dev.bosomfriend.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 世界 tick 时钟。服务端主线程每 tick 调一次 [tick]，其余线程只读 [now]。
 * 这是快照与决策的唯一版本基准。
 */
object TickClock {
    private val counter = AtomicLong(0L)

    val now: Long get() = counter.get()

    /** 仅主线程调用。 */
    fun tick() {
        counter.incrementAndGet()
    }

    fun isStale(baseTick: Long, maxAgeTicks: Long = 40L): Boolean =
        counter.get() - baseTick > maxAgeTicks
}
