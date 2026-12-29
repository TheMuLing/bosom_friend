package dev.bosomfriend

import dev.bosomfriend.identity.WorldIdentityService
import dev.bosomfriend.core.TickClock
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.server.ServerAboutToStartEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod

/**
 * 服务端事件：身份解析触发 + 全局 tick 时钟。
 */
@Mod.EventBusSubscriber(modid = BosomFriend.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
object ServerEvents {

    @JvmStatic
    @SubscribeEvent
    fun onServerAboutToStart(event: ServerAboutToStartEvent) {
        BosomFriend.LOGGER.info("[bosom_friend] server about to start; identity resolve scheduled")
        WorldIdentityService.maybeResolve(event.server)
    }

    @JvmStatic
    @SubscribeEvent
    fun onServerStarted(event: ServerStartedEvent) {
        BosomFriend.LOGGER.info("[bosom_friend] server started")
    }

    /** 命令树构建：注册/接管聊天入口命令。 */
    @JvmStatic
    @SubscribeEvent
    fun onRegisterCommands(event: net.minecraftforge.event.RegisterCommandsEvent) {
        Log.action("register commands: installing /w takeover")
        dev.bosomfriend.command.WhisperCommand.register(event)
    }

    @JvmStatic
    @SubscribeEvent
    fun onServerTick(event: TickEvent.ServerTickEvent) {
        // 全局时钟只在服务端推进，实体自己的 tick 不再自增
        if (event.phase == TickEvent.Phase.END) {
            TickClock.tick()
        }
    }
}
