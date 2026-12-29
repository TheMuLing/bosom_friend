package dev.bosomfriend.think

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * 流式时间分布探针：只观测，不参与正式聊天链路。
 *
 * 目的：为后续「首字节超时 / 空闲超时」定阈值提供实测依据，
 * 而不是拍数字。
 *
 * 测量项：
 *   - ttfbMs     ：请求发出 → 收到第一个 SSE data 行
 *   - maxGapMs   ：相邻两个 SSE data 行之间的最大间隔（= 空闲上限的现实分布）
 *   - totalMs    ：请求发出 → [DONE]
 *   - chunks     ：收到多少个 SSE data 行
 *   - firstTextMs：第一个带内容的 delta（区分「首字节」与「首个 token」）
 *
 * 运行：gradle probeStream
 */
object StreamProbe {

    private const val ROUNDS = 3

    @JvmStatic
    fun main(args: Array<String>) {
        // 与 LlmProbe 一致：探针不依赖 Forge 配置（配置在离线环境未加载）。
        val url = args.getOrElse(0) { "http://127.0.0.1:3425/v1/chat/completions" }
        val key = args.getOrElse(1) { "" }
        val model = args.getOrElse(2) { "wps-comate/deepseek-v4.1-flash" }
        println("== stream timing probe ==")
        println("  url   : $url")
        println("  model : $model")
        if (key.isEmpty()) {
            println("  RESULT: SKIPPED (no api key argument, offline mode)")
            println("  usage : gradle probeStream --args=\"<url> <key> <model>\"")
            return
        }
        println("  cred  : [REDACTED]")
        println()

        val http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build()

        val samples = mutableListOf<Sample>()
        repeat(ROUNDS) { i ->
            val s = oneRound(http, url, key, model, round = i + 1)
            if (s != null) samples.add(s)
            println()
        }

        if (samples.isEmpty()) {
            println("RESULT: no successful sample; cannot derive thresholds")
            return
        }
        println("== summary (${samples.size} successful rounds) ==")
        summarize("ttfbMs", samples.map { it.ttfbMs })
        summarize("firstTextMs", samples.map { it.firstTextMs })
        summarize("maxGapMs", samples.map { it.maxGapMs })
        summarize("totalMs", samples.map { it.totalMs })
        println()
        val maxGap = samples.maxOf { it.maxGapMs }
        val maxTtfb = samples.maxOf { it.ttfbMs }
        println("  建议（按本次观测最大值 ×3，仅作起点，需更多样本复核）:")
        println("    首字节超时 ≈ ${align(maxTtfb * 3)} ms")
        println("    空闲超时   ≈ ${align(maxGap * 3)} ms")
    }

    private data class Sample(
        val ttfbMs: Long,
        val firstTextMs: Long,
        val maxGapMs: Long,
        val totalMs: Long,
        val chunks: Int
    )

    private fun oneRound(
        http: HttpClient,
        url: String,
        key: String,
        model: String,
        round: Int
    ): Sample? {
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("stream", true)
            addProperty("max_tokens", 200)
            addProperty("temperature", 0.8)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "用一句中文回答：你在哪里？")
                })
            })
        }
        val req = HttpRequest.newBuilder(URI.create(url))
            // 不设 request timeout：流式下它是总截止时间，会掩盖 idle 分布
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer $key")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), Charsets.UTF_8))
            .build()

        println("[round $round] request sent (stream=true)")
        val t0 = System.nanoTime()
        val resp = try {
            http.send(req, HttpResponse.BodyHandlers.ofLines())
        } catch (t: Throwable) {
            println("[round $round] transport failed ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        if (resp.statusCode() != 200) {
            val text = resp.body().use { it.limit(1).toList() }
            println("[round $round] http ${resp.statusCode()} not SSE: $text")
            return null
        }

        var ttfb = -1L
        var firstText = -1L
        var maxGap = 0L
        var lastDataAt = t0
        var chunks = 0
        var textChars = 0
        var toolCalls = 0

        val lines = resp.body()
        lines.use { st ->
            val it = st.iterator()
            loop@ while (it.hasNext()) {
                val line = it.next()
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break@loop
                val now = System.nanoTime()
                chunks++
                if (ttfb < 0) {
                    ttfb = (now - t0) / 1_000_000
                    println("[round $round] first SSE data at ${ttfb}ms")
                }
                val gap = (now - lastDataAt) / 1_000_000
                if (gap > maxGap) maxGap = gap
                lastDataAt = now

                val delta = runCatching {
                    JsonParser.parseString(payload).asJsonObject
                        .getAsJsonArray("choices")?.firstOrNull()
                        ?.asJsonObject?.getAsJsonObject("delta")
                }.getOrNull() ?: continue
                val piece = delta.get("content")?.takeIf { !it.isJsonNull }?.asString
                if (!piece.isNullOrEmpty()) {
                    if (firstText < 0) {
                        firstText = (now - t0) / 1_000_000
                        println("[round $round] first text token at ${firstText}ms")
                    }
                    textChars += piece.length
                }
                val tc = delta.getAsJsonArray("tool_calls")
                if (tc != null) toolCalls += tc.size()
            }
        }

        val total = (System.nanoTime() - t0) / 1_000_000
        println("[round $round] done chunks=$chunks textChars=$textChars toolChunks=$toolCalls " +
                "ttfb=${ttfb}ms maxGap=${maxGap}ms total=${total}ms")
        if (ttfb < 0) {
            println("[round $round] no SSE data received; provider may not stream")
            return null
        }
        return Sample(
            ttfbMs = ttfb,
            firstTextMs = if (firstText < 0) ttfb else firstText,
            maxGapMs = maxGap,
            totalMs = total,
            chunks = chunks
        )
    }

    private fun summarize(name: String, xs: List<Long>) {
        if (xs.isEmpty()) return
        val sorted = xs.sorted()
        println("  $name: min=${sorted.first()} p50=${sorted[sorted.size / 2]} " +
                "max=${sorted.last()} n=${sorted.size}")
    }

    private fun align(ms: Long): String = when {
        ms < 1000 -> "${ms}ms"
        else -> "${"%.1f".format(ms / 1000.0)}s"
    }
}
