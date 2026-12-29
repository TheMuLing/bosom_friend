package dev.bosomfriend

import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.think.ChatService
import dev.bosomfriend.think.ThinkConfig
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.ServerChatEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS

/**
 * 公屏聊天入口。**聊天入口仅限聊天框**：这里只监听原版聊天事件，
 * 不提供右键实体、GUI 或物品触发的对话。
 *
 * 私聊走 `/w`（见 `command/WhisperCommand`），本类只处理公屏发言。
 *
 * **KFF 事件注册**：显式 FORGE_BUS.addListener，不依赖注解扫描。
 */
object ChatEvents {

    init {
        FORGE_BUS.addListener<ServerChatEvent> { event ->
            val player: ServerPlayer = event.player
            val text = event.message.string
            Log.action("chat: ${player.gameProfile.name}: $text")

            // 公屏内容对模型而言是「发生过的事」，不只在本轮触发时可见。
            // 先入事件通道：即使不在触发半径内、或没提到挚友，模型也能知道公屏上说了什么。
            dev.bosomfriend.core.EventBus.post(
                dev.bosomfriend.core.WorldEvent(
                    dev.bosomfriend.core.WorldEvent.Kind.PUBLIC_CHAT,
                    dev.bosomfriend.core.TickClock.now,
                    linkedMapOf(
                        "player" to player.gameProfile.name,
                        "text" to text,
                        "distance" to runCatching {
                            val friend = findNearestFriend(player, Double.MAX_VALUE)
                            friend?.let { "%.1f".format(player.distanceTo(it)) } ?: "far"
                        }.getOrDefault("?")
                    )
                )
            )

            val radius = ThinkConfig.chatRadius()
            val friend = findNearestFriend(player, radius.toDouble())
            if (friend == null) {
                Log.debug("chat: no friend within $radius blocks")
                return@addListener
            }
            Log.action(
                "chat: friend ${friend.identityName} in range " +
                        "(distance=${"%.1f".format(player.distanceTo(friend))})"
            )
            ChatService.onPublicChat(friend, player, text)
        }
        BosomFriend.LOGGER.info("[bosom_friend] chat events registered on FORGE_BUS")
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
