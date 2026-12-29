package dev.bosomfriend.think

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 离线探针：中文往返。验证玩家中文和保底名「弗兰德」不会在传输中变成乱码。
 *
 * 用法：gradle probeChinese
 * 判据：
 * 1. 网关返回 200；
 * 2. 模型确实读懂了中文请求（返回中文台词或中文 reply 工具参数）；
 * 3. 返回文本里没有 Unicode 替换字符（U+FFFD）。
 */
fun main(args: Array<String>) {
    val url = args.getOrElse(0) { "http://127.0.0.1:3425/v1/chat/completions" }
    val key = args.getOrElse(1) { "magpie" }
    val model = args.getOrElse(2) { "wps-comate/deepseek-v4.1-flash" }

    val client = LlmClient(url, key, model)
    val system = SystemPrompt.build("弗兰德")
    val user = SystemPrompt.userMessage(
        "The player Steve whispered to you privately: 你好，你是谁？请用中文回答。",
        "{\"worldTick\":1000,\"dim\":\"minecraft:overworld\"}"
    )
    val messages = JsonArray().apply {
        add(client.message("system", system))
        add(client.message("user", user))
    }

    val reply = client.ask(
        LlmClient.Request(
            system = system,
            user = user,
            tools = ToolSchemas.all(),
            messages = messages,
            tag = "chinese"
        )
    )

    println("== chinese round-trip ==")
    if (reply == null) {
        println("  null — see log above for the exact reason")
        return
    }
    println("  finishReason : ${reply.finishReason}")
    println("  content      : ${reply.content}")
    for (call in reply.calls) {
        println("  - ${call.name} args=${call.arguments}")
    }

    val allText = buildString {
        append(reply.content ?: "")
        for (call in reply.calls) append(call.arguments.toString())
    }
    val hasCjk = allText.any { it.code in 0x4E00..0x9FFF }
    val hasReplacement = allText.contains('�')
    println("  contains CJK chars     : $hasCjk")
    println("  contains U+FFFD        : $hasReplacement")
    println("  verdict                : " + if (hasCjk && !hasReplacement) "PASS" else "CHECK LOG")
}
