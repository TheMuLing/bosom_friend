package dev.bosomfriend.client

import dev.bosomfriend.BosomFriend
import dev.bosomfriend.registry.ModEntities
import dev.bosomfriend.render.FriendRenderer
import net.minecraftforge.client.event.EntityRenderersEvent
import net.minecraftforge.eventbus.api.IEventBus

/** 客户端注册：渲染器 + 模型层。只在物理客户端执行。 */
object ClientSetup {

    fun register(bus: IEventBus) {
        BosomFriend.LOGGER.info("[bosom_friend] client setup registered")
        bus.addListener<EntityRenderersEvent.RegisterRenderers> { event ->
            event.registerEntityRenderer(ModEntities.FRIEND.get()) { ctx -> FriendRenderer(ctx) }
            BosomFriend.LOGGER.info("[bosom_friend] friend renderer registered")
        }
    }
}
