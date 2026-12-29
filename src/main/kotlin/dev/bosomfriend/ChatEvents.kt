package dev.bosomfriend

import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.think.ChatService
import dev.bosomfriend.think.ThinkConfig
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.ServerChatEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod

/**
 * 公屏聊天入口。**聊天入口仅限聊天框**：这里只监听原版聊天事件，
 * 不提供右键实体、GUI 或物品触发的对话。
 *
 * 私聊走 `/w`（见 `command/WhisperCommand`），本类只处理公屏发言。
 */
@Mod.EventBusSubscriber(modid = BosomFriend.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
object ChatEvents {

    @JvmStatic
    @SubscribeEvent
    fun onServerChat(event: ServerChatEvent) {
        val player: ServerPlayer = event.player
        val text = event.message.string
        Log.action("chat: ${player.gameProfile.name}: $text")

        val radius = ThinkConfig.chatRadius()
        val friend = findNearestFriend(player, radius.toDouble())
        if (friend == null) {
            Log.debug("chat: no friend within $radius blocks")
            return
        }
        Log.action(
            "chat: friend ${friend.identityName} in range " +
                    "(distance=${"%.1f".format(player.distanceTo(friend))})"
        )
        ChatService.onPublicChat(friend, player, text)
    }

    /** 距离内最近的挚友实体。世界只有一只，但仍按最近选取以防重复残留。 */
    private fun findNearestFriend(player: ServerPlayer, radius: Double): FriendEntity? {
        // 只有 ServerLevel 才暴露 allEntities；玩家所在的一定是服务端世界。
        val level = player.level as? net.minecraft.server.level.ServerLevel ?: return null
        var best: FriendEntity? = null
        var bestDist = Double.MAX_VALUE
        for (entity in level.allEntities) {
            if (entity !is FriendEntity || !entity.isAlive) continue
            val d = player.distanceToSqr(entity as net.minecraft.world.entity.Entity)
            if (d <= radius * radius && d < bestDist) {
                best = entity
                bestDist = d
            }
        }
        return best
    }
}
