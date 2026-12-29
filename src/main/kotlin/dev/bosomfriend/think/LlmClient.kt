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
    fun askAsyncPrepare(work: () -> Unit) = submitConversation(work)

    /**
     * 执行一次对话工作（CPU 预处理 + 网络请求）。
     *
     * 严格 FIFO：不同玩家、同一玩家的消息都按提交顺序执行。
     * 网络层是单线程，一次只跑一个 HTTP 请求，天然满足「排队而不是丢弃」。
     */
    private fun submitConversation(work: () -> Unit) {
        executor.submit {
            try {
                work()
            } catch (t: Throwable) {
                Log.action("[llm] async work failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** 首字节超时：实测最大 4.65s（34k 字符 prompt），取 4 倍余量覆盖排队。 */
    private val firstByteTimeout: Duration = Duration.ofSeconds(20)

    /** 空闲超时：两次数据之间没有新字节就判定连接已死。实测正常回合中途无停顿。 */
    private val idleTimeout: Duration = Duration.ofSeconds(20)

    /**
     * 同步执行，只在独立线程里调用。
     *
     * **流式**：逐行读 SSE，`data: [DONE]` 结束。
     * 用两个实测超时代替固定总时长：
     * - 首字节超时：连接建立后多久没有任何 data 行；
     * - 空闲超时：中途两次 data 之间最长允许的静默。
     *
     * 这样慢但持续的生成不会被误杀，而卡死的连接能在 20s 内被发现。
     * 台词仍按「整条攒完再发」处理：流式只用于保活与超时判定。
     */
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
            addProperty("stream", true)
            add("tools", req.tools)
            addProperty("tool_choice", req.toolChoice)
            add("messages", messages)
        }
        val payload = gson.toJson(body)
        Log.action(
            "[${req.tag}#$id] request url=$apiUrl model=$model msgs=${messages.size()} " +
                    "tools=${req.tools.size()} maxTokens=${req.maxTokens} temp=${req.temperature} " +
                    "payloadChars=${payload.length} stream=true"
        )
        if (dev.bosomfriend.BosomFriend.DEBUG) {
            Log.debug("[${req.tag}#$id] messages=$messages")
        }

        // 不设 HttpRequest.timeout：流式下它是总截止时间，会掐断慢但正常的生成。
        // 超时由下面的首字节/空闲判定负责。
        val httpReq = HttpRequest.newBuilder(URI.create(apiUrl))
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer $apiKey")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload.toByteArray(Charsets.UTF_8)))
            .build()

        val started = System.nanoTime()
        val resp = try {
            http.send(httpReq, HttpResponse.BodyHandlers.ofLines())
        } catch (t: Throwable) {
            Log.action("[${req.tag}#$id] transport failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        if (resp.statusCode() != 200) {
            val text = runCatching { resp.body().use { it.limit(5).toList().joinToString(" ") } }
                .getOrDefault("")
            Log.action("[${req.tag}#$id] http ${resp.statusCode()} body=${text.take(600)}")
            return null
        }

        val acc = StreamAccumulator(req.tag, id, firstByteTimeout, idleTimeout)
        val lines = resp.body()
        try {
            lines.use { st ->
                val it = st.iterator()
                while (it.hasNext()) {
                    val line = it.next()
                    if (!acc.onLine(line, started)) break   // [DONE] 或超时
                }
            }
        } catch (t: Throwable) {
            Log.action("[${req.tag}#$id] stream read failed ${t.javaClass.simpleName}: ${t.message}")
        }

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        if (acc.timedOut) {
            Log.action(
                "[${req.tag}#$id] stream timeout reason=${acc.timeoutReason} " +
                        "tookMs=$elapsedMs dataLines=${acc.dataLines} (turn will be retried by queue)"
            )
            return null
        }
        Log.action(
            "[${req.tag}#$id] stream done tookMs=$elapsedMs dataLines=${acc.dataLines} " +
                    "ttfbMs=${acc.ttfbMs} maxGapMs=${acc.maxGapMs} " +
                    "contentChars=${acc.content.length} toolCalls=${acc.calls.size} " +
                    "finish=${acc.finishReason}"
        )
        if (!acc.rawMessage().has("content") && acc.calls.isEmpty()) {
            Log.action("[${req.tag}#$id] stream produced no content and no tool_calls")
        }
        return Reply(
            content = acc.content.toString().ifEmpty { null },
            calls = acc.calls,
            finishReason = acc.finishReason,
            rawMessage = acc.rawMessage(),
            requestId = id,
            usage = acc.usage
        )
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
