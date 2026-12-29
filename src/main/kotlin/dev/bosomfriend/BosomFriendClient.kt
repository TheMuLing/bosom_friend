package dev.bosomfriend

import dev.bosomfriend.client.ClientSetup
import net.minecraftforge.eventbus.api.IEventBus
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import net.minecraftforge.fml.loading.FMLEnvironment

/** 客户端专用入口：只在物理客户端加载，服务端不会引用任何 client 类。 */
@Mod.EventBusSubscriber(
    modid = BosomFriend.MOD_ID,
    bus = Mod.EventBusSubscriber.Bus.MOD,
    value = [net.minecraftforge.api.distmarker.Dist.CLIENT]
)
object BosomFriendClient {

    @JvmStatic
    fun registerClient(bus: IEventBus) {
        if (FMLEnvironment.dist.isClient) {
            ClientSetup.register(bus)
        }
    }
}
