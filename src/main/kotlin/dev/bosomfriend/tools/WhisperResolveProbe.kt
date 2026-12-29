package dev.bosomfriend.tools

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument

/**
 * 离线探针第二阶段：`/w` 节点同时有 `redirect` 和我们新挂的 children 时，
 * **Brigadier 实际会走哪条**？这决定 `/w 挚友名 内容` 能不能被我们接管。
 *
 * 用 `CommandDispatcher<Any>` 把 MC 的 CommandSourceStack 依赖彻底摘掉，
 * 只测 Brigadier 自身的节点匹配顺序（canUse 对 Any 恒为 true）。
 */
private const val VANILLA = 100
private const val OURS = 200

fun main() {
    val d = CommandDispatcher<Any>()

    // 模拟原版：msg(targets, message) + tell/w redirect
    val msg = d.register(
        literal<Any>("msg")
            .then(
                argument<Any, String>("targets", StringArgumentType.string())
                    .then(
                        argument<Any, String>("message", StringArgumentType.greedyString())
                            .executes { VANILLA }
                    )
            )
    )
    d.register(literal<Any>("tell").redirect(msg))
    d.register(literal<Any>("w").redirect(msg))

    // 挂我们的 target 分支
    d.register(
        literal<Any>("w")
            .then(
                argument<Any, String>("target", StringArgumentType.string())
                    .then(
                        argument<Any, String>("message", StringArgumentType.greedyString())
                            .executes { OURS }
                    )
            )
    )

    fun probe(input: String) {
        try {
            val parsed = d.parse(input, Any())
            val ctx = parsed.context.build(input)
            val result = ctx.command?.run(ctx)
            val which = when (result) {
                VANILLA -> "VANILLA(redirect -> msg)"
                OURS -> "OURS(target)"
                null -> "no-executor"
                else -> "other($result)"
            }
            val path = ctx.nodes.joinToString("/") { it.node.name }
            println("  $input -> $which  nodes=${parsed.context.nodes.size} path=[$path]")
        } catch (t: Throwable) {
            println("  $input -> " + t.javaClass.simpleName + ": " + t.message)
        }
    }

    println("== resolve: which branch wins for /w ? ==")
    probe("w Friend hello")
    probe("w Alice hello")
    probe("w @a hello")
    println()
    println("== vanilla msg/tell unaffected ==")
    probe("msg Alice hello")
    probe("tell Alice hello")
}
