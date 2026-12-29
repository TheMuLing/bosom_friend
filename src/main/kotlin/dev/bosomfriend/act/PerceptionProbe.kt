package dev.bosomfriend.act

import com.google.gson.JsonPrimitive
import dev.bosomfriend.core.Command
import dev.bosomfriend.core.CommandKind
import dev.bosomfriend.core.EventBus
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.core.WorldEvent

/**
 * 感知层与新增命令的离线验证（不启动游戏）。
 *
 * 覆盖：
 * - EventBus 环形缓冲：写入、取走清空、容量淘汰
 * - WorldEvent → JSON 结构
 * - pickup / CommandKind 映射
 * - 名字解析的英文回退（readableEn）
 *
 * 运行：gradle probePerception
 */
object PerceptionProbe {

    private var pass = 0
    private var fail = 0

    private fun check(name: String, ok: Boolean, detail: String = "") {
        if (ok) pass++ else fail++
        println("  [${if (ok) "PASS" else "FAIL"}] $name ${if (detail.isEmpty()) "" else "($detail)"}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        println("== perception probe ==")
        println()

        println("[1] EventBus ring buffer")
        EventBus.clear()
        for (i in 1..5) {
            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.DAMAGED,
                    i.toLong(),
                    linkedMapOf("amount" to "3.0", "by" to "zombie")
                )
            )
        }
        val drained = EventBus.drain()
        check("drain returns all 5", drained.size == 5, "got ${drained.size}")
        check("drain clears buffer", EventBus.drain().isEmpty())
        check("order preserved", drained.map { it.tick } == listOf(1L, 2L, 3L, 4L, 5L))

        // 容量淘汰：写超过容量，只保留最近 256 条
        EventBus.clear()
        for (i in 1..300) {
            EventBus.post(WorldEvent(WorldEvent.Kind.PUBLIC_CHAT, i.toLong(), emptyMap()))
        }
        val big = EventBus.drain()
        check("capacity capped at 256", big.size == 256, "got ${big.size}")
        check("oldest evicted", big.first().tick == 45L, "first=${big.first().tick}")

        println()
        println("[2] Event kinds serialize with stable lowercase names")
        val kinds = WorldEvent.Kind.values().map { it.name.lowercase() }
        check("damaged present", "damaged" in kinds)
        check("item_dropped present", "item_dropped" in kinds)
        check("xp_orb_appeared present", "xp_orb_appeared" in kinds)
        check("player_advancement present", "player_advancement" in kinds)
        check("public_chat present", "public_chat" in kinds)
        val ev = WorldEvent(
            WorldEvent.Kind.ITEM_DROPPED, 42L,
            linkedMapOf("item" to "铁锭", "id" to "minecraft:iron_ingot", "count" to "2")
        )
        val map = ev.toJsonMap()
        check("toJsonMap has kind", map["kind"] == "item_dropped")
        check("toJsonMap has tick", map["tick"] == 42L)
        check("toJsonMap carries data", map["item"] == "铁锭" && map["count"] == "2")

        println()
        println("[3] command mapping for pickup")
        val params = mutableMapOf<String, com.google.gson.JsonElement>(
            "query" to JsonPrimitive("iron_ingot")
        )
        val cmd = Command(
            decisionId = "d1", callId = "c1", baseTick = TickClock.now,
            kind = CommandKind.PICKUP, params = params, expiresAtTick = 100L
        )
        check("PICKUP kind exists", cmd.kind == CommandKind.PICKUP)
        check("params preserved", cmd.params["query"]?.asString == "iron_ingot")

        println()
        println("[4] readable English fallback")
        val names = dev.bosomfriend.sense.NameResolver
        check("underscores to spaces", names.readableEn("glow_squid") == "glow squid")
        check("simple id unchanged", names.readableEn("zombie") == "zombie")
        check("multiple underscores", names.readableEn("stripped_spruce_wood") == "stripped spruce wood")
        // 无客户端环境的语言判断必须安全返回 false，不能抛异常
        val zh = runCatching { names.prefersChinese() }
        check("prefersChinese safe outside client", zh.isSuccess, zh.exceptionOrNull()?.message ?: "")

        println()
        println("RESULT: pass=$pass fail=$fail")
        if (fail > 0) {
            throw IllegalStateException("$fail check(s) failed")
        }
    }
}
