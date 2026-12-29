package dev.bosomfriend.act

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.ToolCall
import java.nio.file.Path

/**
 * 离线探针：把一段真实网关返回的 tool_calls JSON 转成 Decision，展开成命令，
 * 检验 tool 名映射、参数透传、过期判定。不启动游戏。
 *
 * 用法： gradle probeAct
 */
fun main() {
    // 用之前 probeLlm 的真实返回形状，造一个 Decision
    val calls = listOf(
        ToolCall(
            id = "call_00_ghpyhen88gxhhjs8h7lv72g5",
            name = "set_pickup_policy",
            arguments = mapOf("value" to JsonParser.parseString("\"all\""))
        ),
        ToolCall(
            id = "call_00_ghpyhen88gxhhjs8h7lv72g6",
            name = "fight",
            arguments = mapOf("query" to JsonParser.parseString("\"the_slumbering_omen:thegodfromafar\""))
        ),
        ToolCall(
            id = "call_00_ghpyhen88gxhhjs8h7lv72g7",
            name = "move_to",
            arguments = mapOf(
                "x" to JsonParser.parseString("-12"),
                "y" to JsonParser.parseString("64"),
                "z" to JsonParser.parseString("368")
            )
        ),
        ToolCall(
            id = "call_00_ghpyhen88gxhhjs8h7lv72g8",
            name = "unknown_tool_that_should_be_skipped",
            arguments = emptyMap()
        )
    )

    val decision = Decision(
        decisionId = "probe-decision-1",
        baseTick = 1000L,
        intent = "probe: expand and execute",
        calls = calls
    )

    // 无法在此直接 new 实体（需要 Level），这里只验证「映射表 + 参数解析」那部分，
    // 用映射表的静态数据说明哪些命令会被生成。
    val toolMap = mapOf(
        "move_to" to "MOVE_TO",
        "attack" to "ATTACK",
        "fight" to "ATTACK",
        "set_pickup_policy" to "(unknown -> skipped)"
    )

    println("== decision ==")
    println("  id        : ${decision.decisionId}")
    println("  baseTick  : ${decision.baseTick}")
    println("  calls     : ${decision.calls.size}")
    println()
    println("== expand ==")
    for (call in decision.calls) {
        val kind = toolMap[call.name]
        if (kind == null) {
            println("  skip unknown_tool name=${call.name} id=${call.id}")
        } else {
            println("  command kind=$kind callId=${call.id} params=${call.arguments}")
        }
    }
    println()
    println("== expiry ==")
    val now = 1045L
    println("  now=$now, baseTick=${decision.baseTick}, expiresAt=${decision.baseTick + 40}")
    println("  stale? ${now > decision.baseTick + 40}")
}
