package dev.bosomfriend.render

import com.mojang.blaze3d.vertex.PoseStack
import dev.bosomfriend.BosomFriend
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.client.model.PlayerModel
import net.minecraft.client.model.geom.ModelLayers
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.entity.EntityRendererProvider
import net.minecraft.client.renderer.entity.HumanoidMobRenderer
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer
import net.minecraft.resources.ResourceLocation
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 挚友渲染：玩家式人形模型 + 可切换皮肤。
 *
 * 皮肤来源优先级（见 docs/00-architecture.md §2）：
 *   1. 运行时下载的官方皮肤（按名字缓存，UUID → ResourceLocation）
 *   2. 内置 `assets/bosom_friend/textures/entity/fried.png`（保底角色）
 *
 * 每帧只做一次 map 查找，不在这里做网络或磁盘 IO。
 */
class FriendRenderer(context: EntityRendererProvider.Context) :
    HumanoidMobRenderer<FriendEntity, PlayerModel<FriendEntity>>(
        context,
        PlayerModel(context.bakeLayer(ModelLayers.PLAYER), false),
        0.5f
    ) {

    init {
        // 护甲层：1.19.2 的 HumanoidArmorLayer 需要两个 HumanoidModel 实例（内层/外层）
        addLayer(
            HumanoidArmorLayer(
                this,
                net.minecraft.client.model.HumanoidModel(
                    context.bakeLayer(ModelLayers.PLAYER_INNER_ARMOR)
                ),
                net.minecraft.client.model.HumanoidModel(
                    context.bakeLayer(ModelLayers.PLAYER_OUTER_ARMOR)
                )
            )
        )
    }

    override fun getTextureLocation(entity: FriendEntity): ResourceLocation {
        val name = entity.identityName
        dynamicSkins[name]?.let {
            BosomFriend.LOGGER.debug("[bosom_friend] render skin name=$name texture=$it")
            return it
        }
        if (name != dev.bosomfriend.identity.IdentityResolver.FALLBACK_NAME) {
            BosomFriend.LOGGER.debug(
                "[bosom_friend] render fallback skin name=$name (no dynamic texture registered yet)"
            )
        }
        return FALLBACK_TEXTURE
    }

    /** 用实体 UUID 判断是不是玩家式 slim 手臂；这里默认 classic（宽手臂）。 */
    override fun scale(entity: FriendEntity, poseStack: PoseStack, partialTicks: Float) {
        // 玩家模型基准 1.8，人形渲染器默认 0.9375；这里保持和玩家一致
        poseStack.scale(0.9375f, 0.9375f, 0.9375f)
    }

    override fun render(
        entity: FriendEntity,
        entityYaw: Float,
        partialTicks: Float,
        poseStack: PoseStack,
        buffer: MultiBufferSource,
        packedLight: Int
    ) {
        super.render(entity, entityYaw, partialTicks, poseStack, buffer, packedLight)
    }

    companion object {
        val FALLBACK_TEXTURE: ResourceLocation =
            ResourceLocation(BosomFriend.MOD_ID, "textures/entity/fried.png")

        /** 运行时注册的动态皮肤：名字 → 纹理。由身份层解析成功后填入。 */
        private val dynamicSkins = ConcurrentHashMap<String, ResourceLocation>()

        fun registerDynamicSkin(name: String, texture: ResourceLocation) {
            dynamicSkins[name] = texture
            BosomFriend.LOGGER.info("[bosom_friend] dynamic skin registered: $name -> $texture")
        }

        fun hasDynamicSkin(name: String): Boolean = dynamicSkins.containsKey(name)

        fun clearDynamicSkins() {
            dynamicSkins.clear()
        }
    }
}
