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

    /** 解析完成后的回调（由生成服务注册，确保解析完成后再生成）。 */
    private val onResolved = java.util.concurrent.ConcurrentLinkedQueue<(MinecraftServer) -> Unit>()

    /** 存档级 id（用于日志目录名）。世界未就绪时返回 unknown。 */
    fun levelIdOf(server: MinecraftServer): String {
        val level = server.getAllLevels().firstOrNull() ?: return "unknown"
        // LevelResource.ROOT 的 fileName 是 "."（ROOT 本身就是存档目录），
        // 直接取会得到 "."，导致日志落到 logs/ 根目录。必须先 normalize，
        // 再取父路径的最后一段，或者退回用世界名。
        val dirName = runCatching {
            server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .toAbsolutePath()
                .normalize()
                .fileName
                ?.toString()
        }.getOrNull()

        val id = if (dirName.isNullOrBlank() || dirName == "." || dirName == "..") {
            // 退路一：原版存档名（saves/<folder>/level.dat 里的 LevelName）
            runCatching {
                server.getWorldData().levelName
            }.getOrNull()
        } else {
            dirName
        }
        return id?.takeIf { it.isNotBlank() } ?: level.dimension().location().path
    }

    /** 解析世界身份；世界未就绪时推迟到 ServerStartedEvent。 */
    fun maybeResolve(server: MinecraftServer) {
        // ServerAboutToStartEvent 阶段主世界可能尚未加载，getAllLevels() 为空。
        // 这里不能用 first()；世界没准备好时直接跳过，由 ServerStartedEvent 再来一次。
        val level = server.getAllLevels().firstOrNull()
        if (level == null) {
            BosomFriend.LOGGER.info("[bosom_friend] identity resolve deferred: no level loaded yet")
            return
        }
        if (server.overworld() == null) {
            BosomFriend.LOGGER.info("[bosom_friend] identity resolve deferred: overworld not ready")
            return
        }
        val data = IdentitySavedData.get(server)
        if (data.resolved) {
            BosomFriend.LOGGER.debug(
                "[bosom_friend] identity already resolved: ${data.name} fallback=${data.fallback}"
            )
            return
        }
        val key = level.dimension().location().toString()
        if (pending.putIfAbsent(key, true) != null) {
            BosomFriend.LOGGER.debug("[bosom_friend] identity resolve already in flight")
            return
        }
        BosomFriend.LOGGER.info("[bosom_friend] identity resolve scheduled for world $key")
        pool.submit {
            val outcome = try {
                IdentityResolver(cacheFileFor(server)).resolve()
            } catch (t: Throwable) {
                BosomFriend.LOGGER.warn(
                    "[bosom_friend] identity resolve failed: ${t.javaClass.simpleName} ${t.message}"
                )
                null
            } finally {
                pending.remove(key)
            }
            // SavedData 与世界实体只能由服务端主线程读写。这里投递的结果不可变，
            // 不在身份网络线程里 assignIdentity / addFreshEntity。
            server.execute {
                when (outcome) {
                    is IdentityResolver.Outcome.Resolved -> {
                        data.name = outcome.name
                        data.uuid = outcome.identity.uuid
                        data.skinUrl = outcome.identity.skinUrl
                        data.fallback = false
                        data.resolved = true
                        data.setDirty()
                        BosomFriend.LOGGER.info(
                            "[bosom_friend] identity resolved: ${outcome.name} skin=${outcome.identity.skinUrl ?: "-"}"
                        )
                    }
                    is IdentityResolver.Outcome.Fallback -> {
                        data.name = IdentityResolver.FALLBACK_NAME
                        data.uuid = ""
                        data.skinUrl = null
                        data.fallback = true
                        data.resolved = true
                        data.setDirty()
                        BosomFriend.LOGGER.info("[bosom_friend] identity fallback: ${outcome.reason}")
                    }
                    null -> return@execute
                }
                for (callback in onResolved) {
                    try {
                        callback(server)
                    } catch (t: Throwable) {
                        BosomFriend.LOGGER.warn("[bosom_friend] onResolved failed: ${t.message}")
                    }
                }
            }
        }
    }

    /** 注册「解析完成后执行」的回调（例如生成服务）。 */
    fun onResolved(callback: (MinecraftServer) -> Unit) {
        onResolved.add(callback)
    }

    private fun cacheFileFor(server: MinecraftServer): Path =
        server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
            .resolve("bosom_friend")
            .resolve("identity-cache.json")
}
