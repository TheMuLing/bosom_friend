package dev.bosomfriend.think

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.bosomfriend.Log
import dev.bosomfriend.core.ToolCall
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * OpenAI 兼容网关客户端：协议层 tool calling。
 *
 * 契约（与旧露娜的根本区别）：
 * - **请求里带 `tools`**，模型只负责「选哪个工具 + 传什么参数」
 * - **返回里读 `message.tool_calls`**，结构化调用，不再解析 content 里的 JSON
 * - **content 就是台词**，原样输出，不剥离任何东西
 *
 * 日志要求（用户明确）：每一步都留痕。因此这里对请求、耗时、HTTP 状态、
 * choices 数、finish_reason、content 长度、tool_calls 逐条参数、异常栈都做记录。
 * 任何失败都有明确原因可查，绝不静默返回 null。
 *
 * 凭据安全：`apiKey` 只用于 Authorization 头，**绝不落日志**。
 */
class LlmClient(
    private val apiUrl: String,
    private val apiKey: String,
    private val model: String,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .build()
) {
    private val gson = Gson()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bosom_friend-llm").apply { isDaemon = true }
    }

    /** 请求序号，便于把请求/响应/执行串起来。 */
    private val requestSeq = AtomicLong(0)

    /** 一次请求的返回：结构化内容，不做任何语义解释。 */
    data class Reply(
        val content: String?,
        val calls: List<ToolCall>,
        val finishReason: String?,
        val rawMessage: JsonObject,
        /** 本轮请求的日志 id，方便回灌时引用。 */
        val requestId: Long = 0L,
        /** 网关返回的 usage（原样透传，没有则 null）。 */
        val usage: JsonObject? = null
    )

    data class Request(
        val system: String,
        val user: String,
        val tools: JsonArray,
        val toolChoice: String = "auto",
        val maxTokens: Int = 1200,
        val temperature: Double = 0.8,
        /** 原生多轮消息。非空时直接使用，忽略 system/user 的自动拼装。 */
        val messages: JsonArray? = null,
        /** 调试标签：区分 whisper / chat / idle 等触发源。 */
        val tag: String = "llm"
    )

    /** 异步执行：不阻塞调用线程。 */
    fun askAsync(req: Request, callback: (Reply?) -> Unit) {
        executor.submit {
            val reply = runCatching { ask(req) }
                .onFailure {
                    Log.action(
                        "[${req.tag}] askAsync failure ${it.javaClass.simpleName}: ${it.message}"
                    )
                }
                .getOrNull()
            callback(reply)
        }
    }

    /**
     * 把一段「准备工作 + 请求 + 处理」整体放到 LLM 线程执行。
     *
     * 用途：快照裁剪、历史拼装、Gson 序列化这些 CPU 工作不该在主线程做，
     * 但它们又必须在请求前完成。调用方在主线程只读世界，然后到这里做剩下的。
     */
    fun askAsyncPrepare(work: () -> Unit) {
        executor.submit {
            try {
                work()
            } catch (t: Throwable) {
                Log.action("[llm] async work failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** 同步执行，只在独立线程里调用。 */
    fun ask(req: Request): Reply? {
        val id = requestSeq.incrementAndGet()
        val messages = req.messages ?: JsonArray().apply {
            add(message("system", req.system))
            add(message("user", req.user))
        }

        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", req.temperature)
            addProperty("max_tokens", req.maxTokens)
            add("tools", req.tools)
            addProperty("tool_choice", req.toolChoice)
            add("messages", messages)
        }
        val payload = gson.toJson(body)
        Log.action(
            "[${req.tag}#$id] request url=$apiUrl model=$model msgs=${messages.size()} " +
                    "tools=${req.tools.size()} maxTokens=${req.maxTokens} temp=${req.temperature} " +
                    "payloadChars=${payload.length}"
        )
        // 提示词原文落 debug，便于复现「模型到底看到了什么」
        if (dev.bosomfriend.BosomFriend.DEBUG) {
            Log.debug("[${req.tag}#$id] messages=$messages")
        }

        val httpReq = HttpRequest.newBuilder(URI.create(apiUrl))
            .timeout(Duration.ofSeconds(90))
            // 必须显式声明 UTF-8：玩家中文 / 挚友保底名「弗兰德」都是非 ASCII，
            // 省略 charset 时部分网关按 ISO-8859-1 解码，会把中文变成问号。
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $apiKey")
            .POST(
                HttpRequest.BodyPublishers.ofByteArray(
                    payload.toByteArray(Charsets.UTF_8)
                )
            )
            .build()

        val started = System.nanoTime()
        val resp = try {
            http.send(httpReq, HttpResponse.BodyHandlers.ofString())
        } catch (t: Throwable) {
            Log.action(
                "[${req.tag}#$id] transport failed ${t.javaClass.simpleName}: ${t.message}"
            )
            return null
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val raw = resp.body() ?: ""
        Log.action(
            "[${req.tag}#$id] http ${resp.statusCode()} tookMs=$elapsedMs bodyChars=${raw.length}"
        )
        if (resp.statusCode() != 200) {
            Log.action("[${req.tag}#$id] http error body=${raw.take(600)}")
            return null
        }

        val root = try {
            JsonParser.parseString(raw).asJsonObject
        } catch (t: Throwable) {
            Log.action(
                "[${req.tag}#$id] body is not JSON (${t.javaClass.simpleName}): ${raw.take(400)}"
            )
            return null
        }

        val choices = root.getAsJsonArray("choices")
        if (choices == null || choices.size() == 0) {
            Log.action("[${req.tag}#$id] no choices: ${raw.take(400)}")
            return null
        }
        val choice = choices[0].asJsonObject
        val message = choice.getAsJsonObject("message")
        if (message == null) {
            Log.action("[${req.tag}#$id] choice has no message: ${choice.toString().take(400)}")
            return null
        }
        val finishReason = choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString

        // 协议层 tool_calls：数组元素形如
        // { "id": "chatcmpl-tool-...", "type": "function",
        //   "function": { "name": "pickup", "arguments": "{\"value\":\"all\"}" } }
        val calls = mutableListOf<ToolCall>()
        val toolCalls = message.getAsJsonArray("tool_calls")
        if (toolCalls != null) {
            for (el in toolCalls) {
                if (!el.isJsonObject) continue
                val tc = el.asJsonObject
                val fn = tc.getAsJsonObject("function") ?: continue
                val name = fn.get("name")?.asString ?: continue
                val callId = tc.get("id")?.asString ?: ""
                val argsJson = fn.get("arguments")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val args = runCatching {
                    JsonParser.parseString(argsJson).asJsonObject
                }.getOrNull()
                if (args == null) {
                    // 关键：参数不是合法 JSON 也必须留痕，不能静默丢弃
                    Log.action(
                        "[${req.tag}#$id] tool_call args unparsable name=$name id=$callId " +
                                "raw=${argsJson.take(300)}"
                    )
                    continue
                }
                val argsMap = mutableMapOf<String, JsonElement>()
                for ((k, v) in args.entrySet()) argsMap[k] = v
                calls.add(ToolCall(callId, name, argsMap))
                Log.action("[${req.tag}#$id] tool_call id=$callId name=$name args=$args")
            }
        }

        val content = if (message.has("content") && !message.get("content").isJsonNull) {
            message.get("content").asString
        } else null

        val usage = root.getAsJsonObject("usage")
        Log.action(
            "[${req.tag}#$id] reply finish=$finishReason contentChars=${content?.length ?: 0} " +
                    "calls=${calls.size} usage=${usage ?: "-"}"
        )
        if (content != null) {
            Log.action("[${req.tag}#$id] content=$content")
        }

        return Reply(content, calls, finishReason, message, id, usage)
    }

    fun message(role: String, text: String): JsonObject =
        JsonObject().apply {
            addProperty("role", role)
            addProperty("content", text)
        }

    fun shutdown() {
        executor.shutdown()
        Log.action("llm client shutdown")
    }
}
