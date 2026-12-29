package dev.bosomfriend.act

import com.google.gson.JsonElement
import dev.bosomfriend.Log
import dev.bosomfriend.core.Command
import dev.bosomfriend.core.CommandKind
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.ToolCall
import dev.bosomfriend.core.ToolResult
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.entity.FriendEntity

/**
 * 决策 → 命令展开（离线可测）+ 主线程执行入口。
 *
 * 设计约束：
 * - **tool 名 → CommandKind 的映射是显式表**，未知工具名直接报 `unknown_tool`；
 * - **参数原样保留**，不做“模型可能写错了所以帮我猜一下”的修补；
 * - 执行失败返回结构化 `ToolResult`，**不写中文台词**。
 */
class CommandExecutor(private val self: FriendEntity) {

    /** 工具名 → 命令类型。显式注册，避免靠字符串包含猜测。 */
    private val toolMap: Map<String, CommandKind> = mapOf(
        "move_to" to CommandKind.MOVE_TO,
        "goto" to CommandKind.MOVE_TO,
        "attack" to CommandKind.ATTACK,
        "fight" to CommandKind.ATTACK,
        "interact" to CommandKind.INTERACT,
        "use_item" to CommandKind.USE_ITEM,
        "consume" to CommandKind.USE_ITEM,
        "equip" to CommandKind.EQUIP,
        "store" to CommandKind.STORE,
        "chest" to CommandKind.STORE,
        "mine" to CommandKind.MINE,
        "path" to CommandKind.PATH,
        "travel" to CommandKind.PATH,
        "say" to CommandKind.SPEAK,
        "reply" to CommandKind.SPEAK,
        "idle" to CommandKind.IDLE
    )

    /** 把一个 Decision 展开成命令列表；不会调用实体，因此可以离线单测。 */
    fun expand(decision: Decision): List<Command> {
        val out = mutableListOf<Command>()
        Log.action(
            "expand decision ${decision.decisionId} baseTick=${decision.baseTick} " +
                    "calls=${decision.calls.size} intent=${decision.intent?.take(80) ?: "-"}"
        )
        for (call in decision.calls) {
            val kind = toolMap[call.name]
            if (kind == null) {
                Log.action("  skip unknown_tool name=${call.name} id=${call.id}")
                continue
            }
            // 执行层需要知道原始工具名（'say' 与 'reply' 映射到同一 CommandKind，
            // 但发送范围不同），这里以保留字段透传，不改变模型给的参数语义。
            val params = if (call.name == "say" || call.name == "reply") {
                call.arguments + ("__tool" to com.google.gson.JsonPrimitive(call.name))
            } else call.arguments
            val cmd = Command(
                decisionId = decision.decisionId,
                callId = call.id,
                baseTick = decision.baseTick,
                kind = kind,
                params = params,
                expiresAtTick = decision.baseTick + 40
            )
            out.add(cmd)
            Log.action("  command kind=$kind callId=${call.id} params=${call.arguments}")
        }
        Log.action("expand done: ${out.size}/${decision.calls.size} commands")
        return out
    }

    /** 主线程执行：只负责分派，不阻塞。每个动作都有结构化结果。 */
    fun execute(command: Command): ToolResult {
        val start = System.nanoTime()
        Log.action(
            "exec kind=${command.kind} callId=${command.callId} " +
                    "decision=${command.decisionId} baseTick=${command.baseTick} " +
                    "now=${TickClock.now} params=${command.params}"
        )

        if (TickClock.now > command.expiresAtTick) {
            Log.action("  rejected stale: expiresAt=${command.expiresAtTick} now=${TickClock.now}")
            return ToolResult.err(command.callId, "stale_command", "now" to TickClock.now)
        }

        return try {
            when (command.kind) {
                CommandKind.MOVE_TO -> doMoveTo(command)
                CommandKind.ATTACK -> doAttack(command)
                CommandKind.INTERACT -> doInteract(command)
                CommandKind.USE_ITEM -> doUseItem(command)
                CommandKind.EQUIP -> doEquip(command)
                CommandKind.STORE -> doStore(command)
                CommandKind.MINE -> doMine(command)
                CommandKind.PATH -> doPath(command)
                CommandKind.SPEAK -> doSpeak(command)
                CommandKind.IDLE -> doIdle(command)
            }.also {
                val elapsedMs = (System.nanoTime() - start) / 1_000_000
                Log.action(
                    "  result ok=${it.ok} error=${it.error ?: "-"} " +
                            "fields=${it.fields} tookMs=$elapsedMs"
                )
            }
        } catch (t: Throwable) {
            Log.action("  exception ${t.javaClass.simpleName}: ${t.message}")
            ToolResult.err(command.callId, "exception", "detail" to (t.message ?: t.javaClass.name))
        }
    }

    // ------------------------------------------------------------------ 各命令

    private fun doMoveTo(c: Command): ToolResult {
        val target = readVec3(c.params) ?: return ToolResult.err(c.callId, "missing_param", "param" to "x/y/z")
        val distance = self.distanceToSqr(target.x, target.y, target.z)
        Log.action("  move_to target=$target distanceSqr=${"%.2f".format(distance)}")
        // 真正的寻路在 act/path 层接入后实现；这里先确认命令可达
        return ToolResult.ok(c.callId, json("target", target.toString(), "distanceSqr", distance))
    }

    private fun doAttack(c: Command): ToolResult {
        val query = c.params["query"]?.asStringOrNull()
            ?: c.params["target"]?.asStringOrNull()
        Log.action("  attack query=${query ?: "-"}")
        return if (query.isNullOrBlank()) {
            ToolResult.err(c.callId, "missing_param", "param" to "query")
        } else {
            ToolResult.ok(c.callId, json("query", query))
        }
    }

    private fun doInteract(c: Command): ToolResult {
        Log.action("  interact params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "interact"))
    }

    private fun doUseItem(c: Command): ToolResult {
        val query = c.params["query"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "query")
        Log.action("  use_item query=$query")
        return ToolResult.ok(c.callId, json("query", query))
    }

    private fun doEquip(c: Command): ToolResult {
        val slot = c.params["slot"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "slot")
        val query = c.params["query"]?.asStringOrNull()
        Log.action("  equip slot=$slot query=${query ?: "-"}")
        return ToolResult.ok(c.callId, json("slot", slot, "query", query ?: ""))
    }

    private fun doStore(c: Command): ToolResult {
        Log.action("  store params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "store"))
    }

    private fun doMine(c: Command): ToolResult {
        Log.action("  mine params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "mine"))
    }

    private fun doPath(c: Command): ToolResult {
        Log.action("  path params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "path"))
    }

    private fun doSpeak(c: Command): ToolResult {
        val text = c.params["text"]?.asStringOrNull()
            ?: c.params["say"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "text")
        // 'reply' 与 'say' 的区别只在于发送范围；两者都必须真的发出去。
        val tool = c.params["__tool"]?.asStringOrNull() ?: "say"
        Log.action("  speak tool=$tool text=$text")
        val sent = dev.bosomfriend.think.ChatService.sendSpeech(self, text, tool)
        return if (sent) {
            ToolResult.ok(c.callId, json("text", text, "scope", tool))
        } else {
            ToolResult.err(c.callId, "no_recipient", "scope" to tool)
        }
    }

    private fun doIdle(c: Command): ToolResult {
        Log.action("  idle")
        return ToolResult.ok(c.callId, json("kind", "idle"))
    }

    // ------------------------------------------------------------------ 参数工具

    private fun readVec3(params: Map<String, JsonElement>): dev.bosomfriend.core.Vec3? {
        val x = params["x"]?.asDoubleOrNull() ?: return null
        val y = params["y"]?.asDoubleOrNull() ?: return null
        val z = params["z"]?.asDoubleOrNull() ?: return null
        return dev.bosomfriend.core.Vec3(x, y, z)
    }

    private fun json(vararg kv: Any): com.google.gson.JsonObject {
        val o = com.google.gson.JsonObject()
        for (i in 0 until kv.size - 1 step 2) {
            val k = kv[i].toString()
            when (val v = kv[i + 1]) {
                is Number -> o.addProperty(k, v)
                is String -> o.addProperty(k, v)
                is Boolean -> o.addProperty(k, v)
                else -> o.addProperty(k, v.toString())
            }
        }
        return o
    }
}

/** JsonElement 的安全取值：类型不对返回 null，不抛异常，不打断主线程。 */
fun JsonElement.asStringOrNull(): String? = try {
    if (isJsonPrimitive && asJsonPrimitive.isString) asString else null
} catch (_: Exception) {
    null
}

fun JsonElement.asDoubleOrNull(): Double? = try {
    if (isJsonPrimitive && asJsonPrimitive.isNumber) asDouble else null
} catch (_: Exception) {
    null
}
