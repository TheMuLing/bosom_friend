package dev.bosomfriend

import dev.bosomfriend.identity.WorldIdentityService
import dev.bosomfriend.core.TickClock
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.server.ServerAboutToStartEvent
import net.minecraftforge.event.server.ServerStartedEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS

/** 服务端事件：身份解析、命令注册、全局 tick。只显式注册一次。 */
object ServerEvents {
    init {
        FORGE_BUS.addListener<ServerAboutToStartEvent> { event ->
            BosomFriend.LOGGER.info("[bosom_friend] server about to start; identity resolve scheduled")
            WorldIdentityService.maybeResolve(event.server)
        }
        FORGE_BUS.addListener<ServerStartedEvent> { event ->
            BosomFriend.LOGGER.info("[bosom_friend] server started; identity resolve scheduled")
            // 切换到该存档自己的日志目录：config/bosom_friend/logs/<存档名>/<时间戳>.log
            runCatching {
                val levelId = dev.bosomfriend.identity.WorldIdentityService.levelIdOf(event.server)
                Log.useWorld(levelId)
            }.onFailure {
                BosomFriend.LOGGER.warn("[bosom_friend] action log world switch failed: ${it.message}")
            }
            WorldIdentityService.maybeResolve(event.server)
        }
        FORGE_BUS.addListener<net.minecraftforge.event.RegisterCommandsEvent> { event ->
            Log.action("register commands: installing /w takeover")
            dev.bosomfriend.command.WhisperCommand.register(event)
        }
        FORGE_BUS.addListener<TickEvent.ServerTickEvent> { event ->
            if (event.phase == TickEvent.Phase.END) {
                TickClock.tick()
                deliverOutstandingNotices(event.server)
            }
        }
        BosomFriend.LOGGER.info("[bosom_friend] server events registered on FORGE_BUS")
    }

    /**
     * 展示层反馈：仅当云端已给出回复、但对应实体在回复到达前已被移除时发送。
     * 使用原版系统消息样式（默认颜色、无前缀），不暴露内部原因。
     */
    private fun deliverOutstandingNotices(server: net.minecraft.server.MinecraftServer) {
        for (player in server.playerList.players) {
            if (!dev.bosomfriend.think.ChatService.takeOutstandingNotice(player.gameProfile.name)) continue
            player.sendSystemMessage(
                net.minecraft.network.chat.Component.literal(
                    "${dev.bosomfriend.identity.IdentitySavedData.get(server).name}没有回复。"
                )
            )
        }
    }
}
