package dev.bosomfriend.tools

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument
import com.mojang.brigadier.tree.CommandNode

/**
 * 离线探针第三阶段（结论导向）：
 * `/w` 在原版是 `literal("w").redirect(msg)`。Brigadier 的 redirect 分支会**直接跳过 children**
 * （字节码 205–216：`if (reader.canRead(node.getRedirect() != null ? 1 : 2))`，然后 226 才判断有没有 redirect），
 * 所以往 `w` 上挂 child 是无效的。唯一可行的路径是**先移除原版 `w` 节点**再注册自己的。
 *
 * 本探针验证三件事：
 * 1. `RootCommandNode.getChildren()` 返回的集合能否 `removeAll`（不是不可变视图）；
 * 2. 移除后重新注册 `w`，`/w X Y` 能否命中我们的执行器；
 * 3. 原版 `msg` 是否完好。
 */
private const val VANILLA = 100
private const val OURS = 200

fun main() {
    val d = CommandDispatcher<Any>()

    val msg = d.register(
        literal<Any>("msg").then(
            argument<Any, String>("targets", StringArgumentType.string()).then(
                argument<Any, String>("message", StringArgumentType.greedyString())
                    .executes { VANILLA }
            )
        )
    )
    d.register(literal<Any>("tell").redirect(msg))
    d.register(literal<Any>("w").redirect(msg))

    fun probe(label: String, input: String) {
        try {
            val parsed = d.parse(input, Any())
            val ctx = parsed.context.build(input)
            val r = ctx.command?.run(ctx)
            val which = when (r) {
                VANILLA -> "VANILLA"
                OURS -> "OURS"
                null -> "NO-EXEC"
                else -> "other($r)"
            }
            println("  [$label] $input -> $which nodes=${ctx.nodes.size} " +
                    "path=" + ctx.nodes.joinToString("/") { it.node.name })
        } catch (t: Throwable) {
            println("  [$label] $input -> " + t.javaClass.simpleName + ": " + t.message)
        }
    }

    println("== before removal ==")
    probe("pre", "w Friend hello")
    probe("pre", "msg Alice hello")

    println()
    println("== remove vanilla 'w' node ==")
    val children = d.root.children
    println("  children class = " + children.javaClass.name)
    val removed = try {
        @Suppress("UNCHECKED_CAST")
        val mutable = children as MutableCollection<CommandNode<Any>>
        mutable.removeAll { it.name == "w" }
    } catch (t: Throwable) {
        println("  removeAll THREW " + t.javaClass.simpleName + ": " + t.message)
        false
    }
    println("  removed=$removed  root children now = " + d.root.children.map { it.name })

    println()
    println("== register our own /w ==")
    val ok = try {
        d.register(
            literal<Any>("w").then(
                argument<Any, String>("target", StringArgumentType.string()).then(
                    argument<Any, String>("message", StringArgumentType.greedyString())
                        .executes { OURS }
                )
            )
        )
        true
    } catch (t: Throwable) {
        println("  register THREW " + t.javaClass.simpleName + ": " + t.message)
        false
    }
    println("  registered=$ok")

    println()
    println("== after removal + re-register ==")
    probe("post", "w Friend hello")
    probe("post", "w Alice hello")
    probe("post", "msg Alice hello")
    probe("post", "tell Alice hello")

    println()
    val pass = removed && ok && d.root.children.any { it.name == "w" }

    println("== target argument: can it read the Chinese fallback name? ==")
    val arg = dev.bosomfriend.command.WhisperTargetArgument()
    for (input in listOf("弗兰德 你好世界", "Notch hi", "\"带 空格\" hi", "@a hi")) {
        try {
            val r = com.mojang.brigadier.StringReader(input)
            val v = arg.parse(r)
            println("  [$input] -> target='$v' remaining='${r.remaining}'")
        } catch (t: Throwable) {
            println("  [$input] -> " + t.javaClass.simpleName + ": " + t.message)
        }
    }
    try {
        val r = com.mojang.brigadier.StringReader("")
        arg.parse(r)
        println("  [empty] -> parsed (unexpected)")
    } catch (t: Throwable) {
        println("  [empty] -> " + t.javaClass.simpleName + " (expected failure)")
    }

    println()
    println("RESULT: " + if (pass) "REMOVE-AND-REGISTER-OK" else "FAILED")
}
