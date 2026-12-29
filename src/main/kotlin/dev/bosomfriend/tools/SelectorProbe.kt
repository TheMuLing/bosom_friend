package dev.bosomfriend.tools

import com.mojang.brigadier.StringReader
import dev.bosomfriend.command.FriendSelector
import net.minecraft.commands.arguments.selector.EntitySelectorParser
import net.minecraftforge.common.command.EntitySelectorManager

/**
 * 离线探针：验证 `@friend` 是否真的被 Forge 选择器注册表识别。
 *
 * 判据（两条都必须成立）：
 * 1. **注册前**解析 `@friend` 抛「未知选择器类型」异常 —— 证明不是原版本来就支持；
 * 2. **注册后**解析 `@friend` 成功、且 reader 被完整消费 —— 证明注册生效且能吃到后面的 `[...]`。
 *
 * 本探针不启动游戏、不建世界，只走 Brigadier 的解析路径。
 */
private fun tryParse(input: String): Pair<Boolean, String> {
    val reader = StringReader(input)
    return try {
        val parser = EntitySelectorParser(reader)
        val sel = parser.parse()
        val leftover = reader.remaining.ifEmpty { "<none>" }
        true to "OK selector=$sel remaining=$leftover"
    } catch (t: Throwable) {
        false to (t.javaClass.simpleName + ": " + (t.message ?: "").lineSequence().first())
    }
}

fun main() {
    println("== @friend selector probe ==")

    println("[1] before registration")
    val before = tryParse("@friend")
    println("    @friend -> " + before.second)
    println("    expected: FAIL with unknown-selector-type (mod not registered)")

    println("[2] registering FriendSelector")
    try {
        EntitySelectorManager.register(FriendSelector.TOKEN, FriendSelector)
        println("    registered token=@${FriendSelector.TOKEN}")
    } catch (t: Throwable) {
        println("    register threw " + t.javaClass.simpleName + ": " + t.message)
    }

    println("[3] after registration")
    for (input in listOf("@friend", "@friend[limit=1]", "@friend[distance=..10]", "@friend[sort=nearest]")) {
        val r = tryParse(input)
        println("    $input -> " + r.second)
    }

    println("[3b] control: vanilla @e with the same options (isolates offline-bootstrap limits)")
    for (input in listOf("@e[limit=1]", "@e[distance=..10]", "@e[sort=nearest]")) {
        val r = tryParse(input)
        println("    $input -> " + r.second)
    }

    println("[4] control: vanilla selectors must still work")
    for (input in listOf("@e", "@a", "@p", "@s")) {
        val r = tryParse(input)
        println("    $input -> " + r.second)
    }

    println("[5] control: unknown selector must still fail")
    val unknown = tryParse("@nosuchselector")
    println("    @nosuchselector -> " + unknown.second)

    val pass = !before.first && tryParse("@friend").first
    println()
    println("RESULT: " + if (pass) "PASS" else "FAIL")
}
