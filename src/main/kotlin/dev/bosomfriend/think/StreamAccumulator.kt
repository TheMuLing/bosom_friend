package dev.bosomfriend.think

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.bosomfriend.Log
import dev.bosomfriend.core.ToolCall
import java.time.Duration

/**
 * SSE 分片累积器。
 *
 * OpenAI 流式响应里，`tool_calls` 是**按 index 分片**到达的：
 * ```
 * {"index":0,"id":"call_...","function":{"name":"attack"}}
 * {"index":0,"function":{"arguments":"{\"query\": \""}}
 * {"index":0,"function":{"arguments":"丧尸"}}
 * {"index":0,"function":{"arguments":"\"}"}}
 * ```
 * 所以 `arguments` 必须按 index 拼接成完整字符串后再解析成 JSON。
 *
 * 同时负责两个超时判定（实测依据见 LlmClient 注释）：
 * - 首字节：第一条 `data:` 行距请求发出多久；
 * - 空闲：相邻两条 `data:` 行之间的最大间隔。
 */
class StreamAccumulator(
    private val tag: String,
    private val requestId: Long,
    private val firstByteTimeout: Duration,
    private val idleTimeout: Duration
) {
    /** 累积的台词。 */
    val content: StringBuilder = StringBuilder()

    /** index → (id, name, arguments 片段) */
    private class PartialCall(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder()
    )

    private val partials = sortedMapOf<Int, PartialCall>()

    var finishReason: String? = null
        private set
    var usage: JsonObject? = null
        private set

    var dataLines: Int = 0
        private set
    var ttfbMs: Long = -1L
        private set
    var maxGapMs: Long = 0L
        private set

    var timedOut: Boolean = false
        private set
    var timeoutReason: String? = null
        private set

    private var lastDataAt: Long = 0L

    /** 解析完成的 tool_calls（只在全部收齐后构建）。 */
    val calls: List<ToolCall>
        get() = partials.mapNotNull { (index, p) ->
            if (p.name.isEmpty()) {
                Log.action("[$tag#$requestId] tool_call index=$index has no name, skipped")
                return@mapNotNull null
            }
            val raw = p.arguments.toString()
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            if (obj == null) {
                Log.action(
                    "[$tag#$requestId] tool_call args unparsable index=$index name=${p.name} " +
                            "raw=${raw.take(300)}"
                )
                return@mapNotNull null
            }
            val argsMap = mutableMapOf<String, com.google.gson.JsonElement>()
            for ((k, v) in obj.entrySet()) argsMap[k] = v
            Log.action("[$tag#$requestId] tool_call index=$index id=${p.id} name=${p.name} args=$obj")
            ToolCall(p.id, p.name, argsMap)
        }

    /** 供 `appendHistoryRaw` 使用的等价 message 对象。 */
    fun rawMessage(): JsonObject = JsonObject().apply {
        addProperty("role", "assistant")
        if (content.isNotEmpty()) addProperty("content", content.toString())
        if (partials.isNotEmpty()) {
            add("tool_calls", JsonArray().apply {
                partials.forEach { (index, p) ->
                    add(JsonObject().apply {
                        addProperty("id", p.id)
                        addProperty("type", "function")
                        addProperty("index", index)
                        add("function", JsonObject().apply {
                            addProperty("name", p.name)
                            addProperty("arguments", p.arguments.toString())
                        })
                    })
                }
            })
        }
    }

    /**
     * 处理一行 SSE。
     * @return false 表示流已结束（收到 [DONE] 或判定超时）
     */
    fun onLine(line: String, requestStartNs: Long): Boolean {
        val now = System.nanoTime()

        // 空行是 SSE 分隔符；`: keepalive` 是注释行，用于刷新首字节计时
        if (line.startsWith(":")) {
            if (ttfbMs < 0 && elapsedMs(now, requestStartNs) > firstByteTimeout.toMillis()) {
                timedOut = true
                timeoutReason = "first_byte>${firstByteTimeout.toSeconds()}s (only comments/keepalive)"
                return false
            }
            return true
        }
        if (!line.startsWith("data:")) return true

        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") return false

        dataLines++
        if (ttfbMs < 0) {
            ttfbMs = elapsedMs(now, requestStartNs)
            if (ttfbMs > firstByteTimeout.toMillis()) {
                timedOut = true
                timeoutReason = "first_byte>${firstByteTimeout.toSeconds()}s (${ttfbMs}ms)"
                return false
            }
        } else {
            val gap = (now - lastDataAt) / 1_000_000
            if (gap > maxGapMs) maxGapMs = gap
            if (gap > idleTimeout.toMillis()) {
                timedOut = true
                timeoutReason = "idle>${idleTimeout.toSeconds()}s (${gap}ms gap)"
                return false
            }
        }
        lastDataAt = now

        val root = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
        if (root == null) {
            Log.action("[$tag#$requestId] sse line not JSON: ${payload.take(300)}")
            return true
        }
        root.getAsJsonObject("usage")?.let { usage = it }

        val choices = root.getAsJsonArray("choices") ?: return true
        if (choices.size() == 0) return true
        val choice = choices[0].asJsonObject

        choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString?.let {
            finishReason = it
        }

        val delta = choice.getAsJsonObject("delta") ?: return true

        // 台词分片累加（流式只用于保活，台词仍是整条攒完再发）
        delta.get("content")?.takeIf { !it.isJsonNull }?.asString?.let {
            if (it.isNotEmpty()) content.append(it)
        }

        // tool_calls 分片按 index 拼接
        val tcs = delta.getAsJsonArray("tool_calls")
        if (tcs != null) {
            for (el in tcs) {
                if (!el.isJsonObject) continue
                val tc = el.asJsonObject
                val index = tc.get("index")?.asInt ?: 0
                val p = partials.getOrPut(index) { PartialCall() }
                tc.get("id")?.takeIf { !it.isJsonNull }?.asString?.let {
                    if (it.isNotEmpty()) p.id = it
                }
                val fn = tc.getAsJsonObject("function") ?: continue
                fn.get("name")?.takeIf { !it.isJsonNull }?.asString?.let {
                    if (it.isNotEmpty()) p.name = it
                }
                fn.get("arguments")?.takeIf { !it.isJsonNull }?.asString?.let {
                    p.arguments.append(it)
                }
            }
        }
        return true
    }

    private fun elapsedMs(now: Long, startNs: Long) = (now - startNs) / 1_000_000
}
