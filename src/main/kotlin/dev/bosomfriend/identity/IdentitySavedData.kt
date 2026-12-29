package dev.bosomfriend.identity

import dev.bosomfriend.BosomFriend
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData

/**
 * 存档级身份数据：每个世界只解析一次（决策 1）。
 *
 * 字段（NBT 前缀 BF）：
 * - `BFName`      : 解析后的名字（Mojang 官方大小写）
 * - `BFUuid`      : 对应的 Mojang UUID
 * - `BFSkinUrl`   : 皮肤 URL（用于客户端下载）
 * - `BFResolved`  : 是否已解析过。true 表示不再联网重抽。
 * - `BFFallback`  : 是否走了保底
 */
class IdentitySavedData : SavedData() {

    var name: String = IdentityResolver.FALLBACK_NAME
    var uuid: String = ""
    var skinUrl: String? = null
    var resolved: Boolean = false
    var fallback: Boolean = false

    override fun save(tag: CompoundTag): CompoundTag {
        tag.putString("BFName", name)
        tag.putString("BFUuid", uuid)
        skinUrl?.let { tag.putString("BFSkinUrl", it) }
        tag.putBoolean("BFResolved", resolved)
        tag.putBoolean("BFFallback", fallback)
        return tag
    }

    fun loadFrom(tag: CompoundTag) {
        if (tag.contains("BFName")) name = tag.getString("BFName")
        if (tag.contains("BFUuid")) uuid = tag.getString("BFUuid")
        if (tag.contains("BFSkinUrl")) skinUrl = tag.getString("BFSkinUrl")
        resolved = tag.getBoolean("BFResolved")
        fallback = tag.getBoolean("BFFallback")
    }

    companion object {
        private const val DATA_NAME = "bosom_friend_identity"

        @JvmStatic
        fun get(server: MinecraftServer): IdentitySavedData {
            // ServerAboutToStartEvent 时主世界尚未加载，overworld() 会返回 null。
            // 用 allLevels 里第一个可用的 ServerLevel 兜底，或直接判空。
            val overworld = server.overworld()
            if (overworld == null) {
                // 世界还没加载完：返回一个临时的空对象，不持久化。
                // 真正的解析在 ServerStartedEvent 或玩家进入时再触发。
                BosomFriend.LOGGER.info("[bosom_friend] overworld not ready, deferring identity resolve")
                return IdentitySavedData()
            }
            return overworld.dataStorage.computeIfAbsent(
                { tag ->
                    IdentitySavedData().also { it.loadFrom(tag) }
                },
                { IdentitySavedData() },
                DATA_NAME
            )
        }

        @JvmStatic
        fun get(level: ServerLevel): IdentitySavedData = get(level.server)
    }
}
