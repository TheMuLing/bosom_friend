package dev.bosomfriend.think

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.bosomfriend.core.ToolCall
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors

/**
 * OpenAI 兼容网关客户端：协议层 tool calling。
 *
 * 契约（与旧露娜的根本区别）：
 * - **请求里带 `tools`**，模型只负责「选哪个工具 + 传什么参数」
 * - **返回里读 `message.tool_calls`**，结构化调用，不再解析 content 里的 JSON
 * - **content 就是台词**，原样输出，不剥离任何东西
 *
 * 网关已实测：Magpie 127.0.0.1:3425 的 `supported_parameters` 包含 `tools`/`tool_choice`，
 * `message.tool_calls[].function.arguments` 是**字符串形式的 JSON**（OpenAI 规范）。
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

    /** 一次请求的返回：结构化内容，不做任何语义解释。 */
    data class Reply(
        val content: String?,
        val calls: List<ToolCall>,
        val finishReason: String?,
        val rawMessage: JsonObject
    )

    data class Request(
        val system: String,
        val user: String,
        val tools: JsonArray,
        val toolChoice: String = "auto",
        val maxTokens: Int = 1200,
        val temperature: Double = 0.8
    )

    /** 异步执行：不阻塞调用线程。 */
    fun askAsync(req: Request, callback: (Reply?) -> Unit) {
        executor.submit {
            val reply = runCatching { ask(req) }.getOrNull()
            callback(reply)
        }
    }

    /** 同步执行，只在独立线程里调用。 */
    fun ask(req: Request): Reply? {
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", req.temperature)
            addProperty("max_tokens", req.maxTokens)
            add("tools", req.tools)
            addProperty("tool_choice", req.toolChoice)
            add("messages", JsonArray().apply {
                add(message("system", req.system))
                add(message("user", req.user))
            })
        }

        val httpReq = HttpRequest.newBuilder(URI.create(apiUrl))
            .timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $apiKey")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
            .build()

        val resp = http.send(httpReq, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() != 200) {
            dev.bosomfriend.BosomFriend.LOGGER.warn(
                "[bosom_friend] llm http ${resp.statusCode()}: ${resp.body().take(300)}"
            )
            return null
        }

        val root = JsonParser.parseString(resp.body()).asJsonObject
        val choices = root.getAsJsonArray("choices") ?: return null
        if (choices.size() == 0) return null
        val choice = choices[0].asJsonObject
        val message = choice.getAsJsonObject("message") ?: return null
        val finishReason = choice.get("finish_reason")?.asString

        // 协议层 tool_calls：数组元素形如
        // { "id": "chatcmpl-tool-...", "type": "function",
        //   "function": { "name": "pickup", "arguments": "{\"value\":\"all\"}" } }
        val calls = mutableListOf<ToolCall>()
        val toolCalls = message.getAsJsonArray("tool_calls")
        if (toolCalls != null) {
            for (el in toolCalls) {
                val tc = el.asJsonObject
                val fn = tc.getAsJsonObject("function") ?: continue
                val name = fn.get("name")?.asString ?: continue
                val argsJson = fn.get("arguments")?.asString ?: continue
                val args = runCatching {
                    JsonParser.parseString(argsJson).asJsonObject
                }.getOrNull() ?: continue
                val argsMap = mutableMapOf<String, JsonElement>()
                for ((k, v) in args.entrySet()) argsMap[k] = v
                calls.add(ToolCall(tc.get("id")?.asString ?: "", name, argsMap))
            }
        }

        val content = if (message.has("content") && !message.get("content").isJsonNull) {
            message.get("content").asString
        } else null

        return Reply(content, calls, finishReason, message)
    }

    private fun message(role: String, text: String): JsonObject =
        JsonObject().apply {
            addProperty("role", role)
            addProperty("content", text)
        }

    fun shutdown() {
        executor.shutdown()
    }
}
