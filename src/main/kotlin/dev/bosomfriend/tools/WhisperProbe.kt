package dev.bosomfriend.tools

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.tree.CommandNode
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.MessageArgument

/**
 * 离线探针：原版 `/w` 是 `literal("w").redirect(msg)`。
 * 本项目要给它加「挚友」目标，就必须在同一个 `w` 节点上再挂自己的 children。
 *
 * 本探针要回答三个「未知」，全部靠实测而不是记忆：
 * 1. 对已存在的 literal 再次 register 会不会抛 IllegalStateException？
 * 2. 如果会合并，`w` 节点是否同时保留 redirect 和新 children？
 * 3. 原版 `/msg`、`/tell` 结构是否被破坏？
 */
private fun describe(node: CommandNode<CommandSourceStack>, indent: String = "") {
    val redirect = if (node.redirect != null) " redirect->" + node.redirect!!.name else ""
    println("$indent${node.name} (${node.javaClass.simpleName})$redirect children=${node.children.map { it.name }}")
    node.children.forEach { describe(it, "$indent  ") }
}

private fun vanillaMsg(dispatcher: CommandDispatcher<CommandSourceStack>) {
    // 复刻 1.19.2 MsgCommand.register 的结构
    val msg = dispatcher.register(
        Commands.literal("msg")
            .then(
                Commands.argument("targets", EntityArgument.players())
                    .then(
                        Commands.argument("message", MessageArgument.message())
                            .executes { 100 }
                    )
            )
    )
    dispatcher.register(Commands.literal("tell").redirect(msg))
    dispatcher.register(Commands.literal("w").redirect(msg))
}

fun main() {
    val dispatcher = CommandDispatcher<CommandSourceStack>()

    println("== step 1: vanilla structure ==")
    vanillaMsg(dispatcher)
    describe(dispatcher.root)

    println()
    println("== step 2: try to add our own /w children ==")
    val ourW: LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("w")
        .then(
            Commands.argument("target", StringArgumentType.string())
                .suggests { _, b: com.mojang.brigadier.suggestion.SuggestionsBuilder ->
                    b.suggest("[friend]")
                    b.buildFuture()
                }
                .then(
                    Commands.argument("message", MessageArgument.message())
                        .executes { 200 }
                )
        )
    var threw: Throwable? = null
    try {
        dispatcher.register(ourW)
        println("  register(literal(\"w\")) -> OK (no exception)")
    } catch (t: Throwable) {
        threw = t
        println("  register(literal(\"w\")) -> THREW " + t.javaClass.simpleName + ": " + t.message)
    }

    println()
    println("== step 3: structure after attempt ==")
    describe(dispatcher.root)

    println()
    println("== step 4: does /w now expose our 'target' argument? ==")
    val w = dispatcher.root.getChild("w")
    val names = w?.children?.map { it.name } ?: emptyList<String>()
    println("  w.children = $names")
    println("  has 'target'  = " + names.contains("target"))
    println("  has redirect  = " + (w?.redirect != null))

    println()
    println("== step 5: vanilla /msg still intact? ==")
    val msg = dispatcher.root.getChild("msg")
    println("  msg.children = " + (msg?.children?.map { it.name } ?: emptyList<String>()))

    val pass = threw == null && names.contains("target")
    println()
    println("RESULT: " + if (pass) "MERGE-OK (can extend /w in place)" else "NEEDS-REPLACE (must remove old w first)")
    if (threw != null) {
        println("reason: " + threw.javaClass.name + " / " + threw.message)
    }
}
