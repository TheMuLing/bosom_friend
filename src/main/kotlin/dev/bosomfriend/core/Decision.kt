package dev.bosomfriend.core

import com.google.gson.JsonElement

/** 协议层已解析好的 tool_call，不再有任何字符串扫描。 */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, JsonElement>
)

/** LLM 一轮的输出：自然语言意图 + 结构化调用。 */
data class Decision(
    val decisionId: String,
    val baseTick: Long,
    val intent: String?,
    val calls: List<ToolCall>,
    /** 请求对应实体是否已被移除。后台收到结果时不能把它当存活实体决策执行。 */
    val isRemoved: Boolean = false
)

enum class CommandKind {
    MOVE_TO,
    ATTACK,
    INTERACT,
    USE_ITEM,
    EQUIP,
    STORE,
    MINE,
    PATH,
    SPEAK,
    PICKUP,
    IDLE
}

/** 主线程消费的执行单元。 */
data class Command(
    val decisionId: String,
    val callId: String,
    val baseTick: Long,
    val kind: CommandKind,
    val params: Map<String, JsonElement>,
    val expiresAtTick: Long
)

/** 工具返回：结构化，永不放中文台词。 */
data class ToolResult(
    val callId: String,
    val ok: Boolean,
    val data: JsonElement? = null,
    val error: String? = null,
    val fields: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun ok(callId: String, data: JsonElement? = null) = ToolResult(callId, true, data)
        fun err(callId: String, error: String, vararg fields: Pair<String, Any?>) =
            ToolResult(callId, false, null, error, fields.toMap())
    }
}
