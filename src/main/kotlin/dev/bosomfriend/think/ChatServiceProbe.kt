package dev.bosomfriend.think

import com.google.gson.Gson
import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.Vec3
import dev.bosomfriend.core.WorldSnapshot

/**
 * 离线端到端探针：用**真实的工具 schema + 真实的快照裁剪逻辑**打网关，
 * 验证「玩家一句话 → 结构化 tool_calls → 可展开的参数」整条链。
 *
 * 用法：gradle probeChat
 * 可选参数：apiUrl apiKey model
 *
 * 判据：
 * 1. HTTP 200，choices 非空；
 * 2. 返回的是结构化 tool_calls（不是 content 里的 JSON 字符串）；
 * 3. 至少一个调用的工具名在 `ToolSchemas.NAMES` 里（否则执行层会记 unknown_tool）；
 * 4. 参数可展开成执行层需要的字段。
 */
fun main(args: Array<String>) {
    val url = args.getOrElse(0) { "http://127.0.0.1:3425/v1/chat/completions" }
    val key = args.getOrElse(1) { "magpie" }
    val model = args.getOrElse(2) { "wps-comate/deepseek-v4.1-flash" }

    val client = LlmClient(url, key, model)

    // 构造一个最小但合法的快照（不走 MC 类，只走核心数据契约）
    val snapshot = WorldSnapshot(
        worldTick = 1000L,
        dim = "minecraft:overworld",
        self = fakeEntity("friend-uuid", "bosom_friend:friend", "弗兰德", 0.0),
        inventory = emptyList(),
        effects = emptyList(),
        nearby = listOf(fakeEntity("player-uuid", "minecraft:player", "Steve", 3.0)),
        owner = fakeEntity("player-uuid", "minecraft:player", "Steve", 3.0),
        blocksAround = listOf(
            BlockSample(Vec3(1.0, 64.0, 1.0), "minecraft:stone", emptyMap()),
            BlockSample(Vec3(1.0, 64.0, 2.0), "minecraft:stone", emptyMap()),
            BlockSample(Vec3(1.0, 64.0, 3.0), "minecraft:oak_log", emptyMap())
        ),
        environment = EnvironmentState(
            dayTime = 6000L,
            raining = false,
            thundering = false,
            difficulty = "NORMAL",
            dimension = "minecraft:overworld",
            keepInventory = false,
            mobGriefing = true,
            structures = listOf(
                dev.bosomfriend.core.StructureInfo(
                    id = "minecraft:village_plains",
                    isVillage = true,
                    minX = -120, minY = 60, minZ = -80,
                    maxX = -40, maxY = 80, maxZ = 20,
                    inside = true,
                    distanceToEdge = 35
                )
            )
        )
    )

    val compact = ChatService.compactSnapshot(snapshot)
    println("== compact snapshot ==")
    println(Gson().toJson(com.google.gson.JsonParser.parseString(compact)).take(700))
    println()

    val system = SystemPrompt.build("弗兰德")
    val user = SystemPrompt.userMessage(
        "The player Steve whispered to you privately: 请把你的主手装备成钻石剑，然后告诉我你装备了什么。",
        compact
    )
    val messages = com.google.gson.JsonArray().apply {
        add(client.message("system", system))
        add(client.message("user", user))
    }

    println("== request ==")
    println("  tools: ${ToolSchemas.NAMES}")
    println("  trigger: private whisper (equip + reply expected)")
    println()

    val reply = client.ask(
        LlmClient.Request(
            system = system,
            user = user,
            tools = ToolSchemas.all(),
            messages = messages,
            tag = "probe"
        )
    )

    println("== reply ==")
    if (reply == null) {
        println("  null — see log above for the exact HTTP/transport reason")
        return
    }
    println("  finishReason : ${reply.finishReason}")
    println("  content      : ${reply.content}")
    println("  calls        : ${reply.calls.size}")

    var knownTools = 0
    for (call in reply.calls) {
        val known = call.name in ToolSchemas.NAMES
        if (known) knownTools++
        println("  - ${call.name} known=$known id=${call.id}")
        println("    args=${call.arguments}")
    }

    println()
    println("== verdict ==")
    println("  structured tool_calls present : ${reply.calls.isNotEmpty()}")
    println("  all tools known by executor   : ${knownTools == reply.calls.size}")
    println("  content is prose (not JSON)   : ${reply.content?.trim()?.startsWith("{") == false}")
}

private fun fakeEntity(uuid: String, type: String, name: String, distance: Double): EntityState =
    EntityState(
        uuid = uuid,
        type = type,
        name = name,
        pos = Vec3(0.0, 64.0, 0.0),
        velocity = Vec3(0.0, 0.0, 0.0),
        health = 20f,
        maxHealth = 20f,
        armorValue = 0,
        effects = emptyList(),
        mainHand = null,
        offHand = null,
        armorItems = emptyMap(),
        flags = EntityFlags(
            alive = true, onGround = true, inWater = false, invisible = false,
            invulnerable = false, spectator = false, creative = false,
            sleeping = false, passenger = false, vehicle = null, pose = "STANDING"
        ),
        distance = distance
    )

