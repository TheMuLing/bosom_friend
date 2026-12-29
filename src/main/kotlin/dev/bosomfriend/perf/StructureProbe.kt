package dev.bosomfriend.perf

import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.StructureInfo
import dev.bosomfriend.core.Vec3
import dev.bosomfriend.core.WorldSnapshot

/**
 * 结构字段序列化探针：确认 `environment.structures` 真的进了模型看到的 JSON。
 *
 * 这是「露娜认为哪都是村庄」修复的可验证判据：
 * 模型必须能从快照里读到 isVillage / inside / bounds，
 * 而不是靠方块形状去猜。
 */
private fun ent(name: String) = EntityState(
    uuid = "u-$name", type = "minecraft:player", name = name,
    pos = Vec3(0.0, 64.0, 0.0), velocity = Vec3(0.0, 0.0, 0.0),
    health = 20f, maxHealth = 20f, armorValue = 0,
    effects = emptyList(), mainHand = null, offHand = null, armorItems = emptyMap(),
    flags = EntityFlags(true, true, false, false, false, false, false, false, false, null, "STANDING"),
    distance = 1.0
)

fun main() {
    val withVillage = WorldSnapshot(
        worldTick = 1L, dim = "minecraft:overworld",
        self = ent("friend"), inventory = emptyList(), effects = emptyList(),
        nearby = listOf(ent("Steve")), owner = ent("Steve"),
        blocksAround = listOf(BlockSample(Vec3(1.0, 64.0, 1.0), "minecraft:hay_block", emptyMap())),
        environment = EnvironmentState(
            6000L, false, false, "NORMAL", "minecraft:overworld", false, true,
            structures = listOf(
                StructureInfo("minecraft:village_plains", true, -100, 60, -100, -40, 80, -40, true, 30)
            )
        )
    )

    val outside = withVillage.copy(
        environment = withVillage.environment.copy(structures = emptyList())
    )

    val insideJson = dev.bosomfriend.think.ChatService.compactSnapshot(withVillage)
    val outsideJson = dev.bosomfriend.think.ChatService.compactSnapshot(outside)

    println("== inside village ==")
    println(substringEnv(insideJson))
    println()
    println("== not in any structure ==")
    println(substringEnv(outsideJson))
    println()

    val hasVillageData = insideJson.contains("\"isVillage\":true") &&
            insideJson.contains("\"inside\":true") &&
            insideJson.contains("village_plains")
    val emptyWhenOutside = outsideJson.contains("\"structures\":[]")
    val keptHayBlock = insideJson.contains("hay_block")
    val blocksCollapsed = !insideJson.contains("\"blocks\":")

    println("checks:")
    println("  village data reaches model      : $hasVillageData")
    println("  empty structures when outside   : $emptyWhenOutside")
    println("  block summary still present     : $keptHayBlock")
    println("  raw blocks collapsed to summary : $blocksCollapsed")
    println()
    println("RESULT: " + if (hasVillageData && emptyWhenOutside) "PASS" else "FAIL")
}

private fun substringEnv(json: String): String {
    val i = json.indexOf("\"environment\"")
    return if (i >= 0) json.substring(i).take(400) else "(no environment field)"
}
