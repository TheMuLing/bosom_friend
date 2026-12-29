package dev.bosomfriend.think

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 离线探针：直接打网关，验证 tool calling 全链路（不启动游戏）。
 *
 * 用法：gradle probeLlm
 */
fun main(args: Array<String>) {
    val url = args.getOrElse(0) { "http://127.0.0.1:3425/v1/chat/completions" }
    val key = args.getOrElse(1) { "magpie" }
    val model = args.getOrElse(2) { "wps-comate/deepseek-v4.1-flash" }

    val client = LlmClient(url, key, model)

    // 一个最小的工具：把拾取策略设为 all/none
    val tools = JsonArray().apply {
        add(JsonObject().apply {
            addProperty("type", "function")
            add("function", JsonObject().apply {
                addProperty("name", "set_pickup_policy")
                addProperty("description", "Set the loot pickup policy")
                add("parameters", JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("value", JsonObject().apply {
                            addProperty("type", "string")
                            add("enum", JsonArray().apply {
                                add("all")
                                add("none")
                            })
                        })
                    })
                    add("required", JsonArray().apply { add("value") })
                })
            })
        })
    }

    println("== request ==")
    println("  url   : $url")
    println("  model : $model")
    println("  tools : set_pickup_policy")

    val reply = client.ask(
        LlmClient.Request(
            system = "You are an autonomous Minecraft companion entity. Use tools when appropriate.",
            user = "Set the pickup policy to all.",
            tools = tools
        )
    )

    println("== reply ==")
    if (reply == null) {
        println("  null (network error / non-200)")
        return
    }
    println("  content      : ${reply.content}")
    println("  finishReason : ${reply.finishReason}")
    println("  calls        : ${reply.calls.size}")
    for (call in reply.calls) {
        println("    - ${call.name} id=${call.id} args=${call.arguments}")
    }
}
