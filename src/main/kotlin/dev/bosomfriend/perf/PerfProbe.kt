package dev.bosomfriend.perf

import dev.bosomfriend.Log
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.ToolCall
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.entity.FriendInventory
import dev.bosomfriend.core.WorldSnapshot
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.Vec3
import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.act.TargetResolver
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime

/**
 * 性能基准探针：把真实热路径在离线环境跑一遍，量化每帧成本。
 *
 * 这是用户要求的「性能处理」的**先取证后改**。
 *
 * 测三个场景：
 * 1. **Log 写入**：每 tick 多条 Log.action（现在每行 flush 到磁盘）；
 * 2. **SnapshotBuilder.build**：每次 845 方块采样 + 16 实体扫描；
 * 3. **FriendInventory.add/find**：背包操作成本。
 *
 * 输出：每个场景的 ns/op 和估计的每秒成本（按 20 tick/s 计算）。
 */
fun main() {
    println("== performance baseline probe ==")
    try {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    } catch (_: Throwable) {}

    val logPath = Path.of("build", "bosom_friend", "perf-test.log")
    Log.init(logPath)

    // ------------------------------------------------------------------ 1. Log 成本（拆开测）
    println("\n[1] Log breakdown: console vs file vs message construction")
    // 1a. 纯控制台（不改行为，仅测量）
    val consoleTimes = LongArray(100)
    for (i in 0 until 100) {
        val t = measureNanoTime {
            dev.bosomfriend.BosomFriend.LOGGER.info("[perf] console only line $i")
        }
        consoleTimes[i] = t
    }
    println("  console only     avg=${"%.0f".format(consoleTimes.average())} ns")

    // 1b. Log.action（含控制台 + 异步文件）
    val logTimes = LongArray(100)
    for (i in 0 until 100) {
        val t = measureNanoTime {
            Log.action("perf test line $i with some payload ${System.currentTimeMillis()}")
        }
        logTimes[i] = t
    }
    val logAvg = logTimes.average()
    println("  Log.action total avg=${"%.0f".format(logAvg)} ns")
    println("  estimated file+format = ${"%.0f".format(logAvg - consoleTimes.average())} ns")

    // 1c. 纯消息构造（字符串模板）
    val formatTimes = LongArray(100)
    for (i in 0 until 100) {
        val t = measureNanoTime {
            val s = "perf test line $i with some payload ${System.currentTimeMillis()}"
            if (s.isEmpty()) println("")
        }
        formatTimes[i] = t
    }
    println("  message format   avg=${"%.0f".format(formatTimes.average())} ns")

    // ------------------------------------------------------------------ 2. 快照成本（模拟）
    println("\n[2] Snapshot build cost (845 blocks + 16 entities)")
    val snapshotTimes = LongArray(20)
    val dummyEntity = EntityState(
        uuid = "test-uuid", type = "minecraft:zombie", name = "Test",
        pos = Vec3(0.0, 64.0, 0.0), velocity = Vec3(0.0, 0.0, 0.0),
        health = 20f, maxHealth = 20f, armorValue = 0,
        effects = emptyList(), mainHand = null, offHand = null,
        armorItems = emptyMap(),
        flags = EntityFlags(true, true, false, false, false, false, false, false, false, null, "STANDING"),
        distance = 0.0
    )
    val blocks = (0 until 845).map {
        BlockSample(Vec3(it.toDouble(), 64.0, 0.0), "minecraft:stone", emptyMap())
    }
    for (i in 0 until 20) {
        val t = measureNanoTime {
            // 模拟真实快照的序列化成本
            val snapshot = WorldSnapshot(
                worldTick = 1000L,
                dim = "minecraft:overworld",
                self = dummyEntity,
                inventory = emptyList(),
                effects = emptyList(),
                nearby = (0 until 16).map { dummyEntity },
                owner = dummyEntity,
                blocksAround = blocks,
                environment = EnvironmentState(6000L, false, false, "NORMAL", "minecraft:overworld", false, true)
            )
            dev.bosomfriend.think.ChatService.compactSnapshot(snapshot)
        }
        snapshotTimes[i] = t
    }
    val snapshotAvg = snapshotTimes.average()
    val snapshotP95 = snapshotTimes.sorted()[18]
    println("  avg=${"%.0f".format(snapshotAvg)} ns  p95=${snapshotP95} ns")
    println("  at 2 snapshots/s = ${"%.0f".format(snapshotAvg * 2)} ns/s = ${"%.1f".format(snapshotAvg * 2 / 1_000_000)} ms/s")

    // ------------------------------------------------------------------ 3. 背包成本
    println("\n[3] FriendInventory add/find cost")
    val inv = FriendInventory()
    for (i in 0 until 36) {
        inv.set(i, ItemStack(Items.BREAD, 1))
    }
    val invTimes = LongArray(1000)
    for (i in 0 until 1000) {
        val t = measureNanoTime {
            inv.find("minecraft:bread")
            inv.find("bread")
            inv.find("nonexistent")
        }
        invTimes[i] = t
    }
    val invAvg = invTimes.average()
    println("  avg=${"%.0f".format(invAvg)} ns (3 finds)")
    println("  at 20t/s × 3 finds = ${"%.0f".format(invAvg * 20)} ns/s = ${"%.1f".format(invAvg * 20 / 1_000_000)} ms/s")

    // ------------------------------------------------------------------ 4. 日志文件大小
    println("\n[4] Log file size after 100 lines")
    val size = Files.size(logPath)
    println("  ${size} bytes = ${"%.1f".format(size / 1024.0)} KB")
    println("  at 100 lines/s for 1 hour = ${"%.1f".format(size * 3600 / 1024.0 / 1024.0)} MB/h")

    println("\n== summary ==")
    println("  Log: ${"%.1f".format(logAvg * 5 * 20 / 1_000_000)} ms/s (flush-per-line)")
    println("  Snapshot: ${"%.1f".format(snapshotAvg * 2 / 1_000_000)} ms/s")
    println("  Inventory: ${"%.1f".format(invAvg * 20 / 1_000_000)} ms/s")
    println("  Log file: ${"%.1f".format(size * 3600 / 1024.0 / 1024.0)} MB/h at 100 lines/s")

    Log.close()
}
