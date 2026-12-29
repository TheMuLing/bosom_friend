package dev.bosomfriend

import com.mojang.logging.LogUtils
import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.registry.ModEntities
import net.minecraftforge.event.entity.EntityAttributeCreationEvent
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import org.slf4j.Logger

/**
 * 挚友 · bosom_friend
 *
 * 阶段 1：实体注册 + 属性 + HDR 骨架。
 */
@Mod(BosomFriend.MOD_ID)
class BosomFriend {

    init {
        LOGGER.info("[bosom_friend] loaded")
        val bus = FMLJavaModLoadingContext.get().modEventBus
        ModEntities.ENTITIES.register(bus)
        bus.addListener<EntityAttributeCreationEvent> { event ->
            event.put(ModEntities.FRIEND.get(), FriendEntity.createAttributes().build())
        }
    }

    companion object {
        const val MOD_ID = "bosom_friend"
        val LOGGER: Logger = LogUtils.getLogger()

        /** 高频调试日志开关（快照采样、队列状态）。生产环境默认关。 */
        const val DEBUG: Boolean = true
    }
}
