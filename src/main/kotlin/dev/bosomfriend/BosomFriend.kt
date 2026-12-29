package dev.bosomfriend

import com.mojang.logging.LogUtils
import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.registry.ModEntities
import net.minecraftforge.event.entity.EntityAttributeCreationEvent
import net.minecraftforge.fml.common.Mod
import org.slf4j.Logger
import thedarkcolour.kotlinforforge.forge.MOD_BUS

/**
 * 挚友 · bosom_friend
 *
 * 阶段 2：实体注册 + 渲染层 + HDR 骨架。
 */
@Mod(BosomFriend.MOD_ID)
class BosomFriend {

    init {
        LOGGER.info("[bosom_friend] loaded (stage 2: entity + renderer)")
        // KFF 官方示例用 MOD_BUS（KFF 提供的 mod 事件总线）。
        // 用 FMLJavaModLoadingContext.get() 会 ClassCastException（已实测）。
        val bus = MOD_BUS
        ModEntities.ENTITIES.register(bus)
        bus.addListener<EntityAttributeCreationEvent> { event ->
            event.put(ModEntities.FRIEND.get(), FriendEntity.createAttributes().build())
        }
        BosomFriendClient.registerClient(bus)
        // 自定义命令选择器 @friend —— 必须在命令树构建前注册
        dev.bosomfriend.command.FriendSelector.register()
        // /w 目标参数的网络同步（否则服务端构造命令树时抛 Unrecognized argument type）
        dev.bosomfriend.command.WhisperTargetArgumentInfo.register(bus)
        // 网络通道必须在模组加载早期（注册期）创建，晚了会被 Forge 拒绝。
        // 之前在玩家进入时才 register()，导致 Registration of impl channels is locked。
        dev.bosomfriend.net.IdentitySync.register()
        // LLM 网关配置：config/bosom_friend-common.toml
        net.minecraftforge.fml.ModLoadingContext.get().registerConfig(
            net.minecraftforge.fml.config.ModConfig.Type.COMMON,
            dev.bosomfriend.think.ThinkConfig.SPEC
        )
        // 显式触发事件服务的 init（KFF 的 object 不会自动加载）
        SpawnService
        ServerEvents
        ChatEvents
        PerceptionEvents
        LOGGER.info("[bosom_friend] think config registered")
    }

    companion object {
        const val MOD_ID = "bosom_friend"
        val LOGGER: Logger = LogUtils.getLogger()

        /**
         * 高频调试日志开关（快照采样、队列状态）。
         * **默认 false**：生产环境控制台不输出高频日志，避免 Log4j 同步 IO 阻塞。
         * 需要排查时改为 true，或在 config 里设置（后续可做成配置项）。
         */
        const val DEBUG: Boolean = false
    }
}
