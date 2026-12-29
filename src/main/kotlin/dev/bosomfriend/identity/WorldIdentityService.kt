package dev.bosomfriend.identity

import dev.bosomfriend.BosomFriend
import net.minecraft.server.MinecraftServer
import java.nio.file.Path
import java.util.concurrent.Executors


/**
 * 身份解析调度：在世界创建/加载时触发一次，把结果写回 `SavedData`。
 *
 * 约束：
 * - **解析放独立线程**，不在世界加载线程里联网；
 * - `resolved == true` 的世界不再触发；
 * - 结果写回后由网络层同步给所有在线玩家（后续接入）。
 */
object WorldIdentityService {

    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bosom_friend-identity").apply { isDaemon = true }
    }

    private val pending = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun maybeResolve(server: MinecraftServer) {
        val data = IdentitySavedData.get(server)
        if (data.resolved) {
            BosomFriend.LOGGER.debug(
                "[bosom_friend] identity already resolved: ${data.name} fallback=${data.fallback}"
            )
            return
        }
        val key = server.getAllLevels().first().dimension().location().toString()
        if (pending.putIfAbsent(key, true) != null) {
            BosomFriend.LOGGER.debug("[bosom_friend] identity resolve already in flight")
            return
        }
        BosomFriend.LOGGER.info("[bosom_friend] identity resolve scheduled for world $key")
        pool.submit {
            try {
                val resolver = IdentityResolver(cacheFileFor(server))
                when (val outcome = resolver.resolve()) {
                    is IdentityResolver.Outcome.Resolved -> {
                        data.name = outcome.name
                        data.uuid = outcome.identity.uuid
                        data.skinUrl = outcome.identity.skinUrl
                        data.fallback = false
                        data.resolved = true
                        data.setDirty()
                        BosomFriend.LOGGER.info(
                            "[bosom_friend] identity resolved: ${outcome.name} uuid=${outcome.identity.uuid}"
                        )
                    }
                    is IdentityResolver.Outcome.Fallback -> {
                        data.name = IdentityResolver.FALLBACK_NAME
                        data.uuid = ""
                        data.skinUrl = null
                        data.fallback = true
                        data.resolved = true
                        data.setDirty()
                        BosomFriend.LOGGER.info(
                            "[bosom_friend] identity fallback: ${outcome.reason} -> ${IdentityResolver.FALLBACK_NAME}"
                        )
                    }
                }
            } catch (t: Throwable) {
                BosomFriend.LOGGER.warn(
                    "[bosom_friend] identity resolve failed: ${t.javaClass.simpleName} ${t.message}"
                )
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun cacheFileFor(server: MinecraftServer): Path =
        server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
            .resolve("bosom_friend")
            .resolve("identity-cache.json")
}
