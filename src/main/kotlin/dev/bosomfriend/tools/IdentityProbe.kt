package dev.bosomfriend.tools

import dev.bosomfriend.identity.IdentityResolver
import dev.bosomfriend.identity.WordParts
import java.nio.file.Path

/**
 * 离线探针：不开游戏，直接跑命名 → Mojang 校验 → 缓存 的全链路。
 *
 * 用法： gradle probeIdentity
 */
fun main(args: Array<String>) {
    val cacheDir = Path.of(args.getOrElse(0) { "build/probe" })
    val resolver = IdentityResolver(cacheDir.resolve("identity-cache.json"))

    println("== word parts ==")
    repeat(8) { println("  candidate: " + WordParts.generate()) }

    println("== resolve ==")
    when (val outcome = resolver.resolve()) {
        is IdentityResolver.Outcome.Resolved -> {
            println("  resolved: ${outcome.name}")
            println("  uuid    : ${outcome.identity.uuid}")
            println("  skin    : ${outcome.identity.skinUrl}")
        }
        is IdentityResolver.Outcome.Fallback -> {
            println("  fallback: ${outcome.reason} -> ${IdentityResolver.FALLBACK_NAME} / ${IdentityResolver.FALLBACK_ID}")
        }
    }
}
