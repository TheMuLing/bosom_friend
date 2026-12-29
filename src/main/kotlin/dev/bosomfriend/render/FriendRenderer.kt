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
import java.util.concurrent.ConcurrentHashMap

/** 玩家式渲染。每帧只查内存皮肤缓存，不做网络或磁盘 IO。 */
class FriendRenderer(context: EntityRendererProvider.Context) :
    HumanoidMobRenderer<FriendEntity, PlayerModel<FriendEntity>>(
        context,
        PlayerModel(context.bakeLayer(ModelLayers.PLAYER), false),
        0.5f
    ) {
    init {
        addLayer(
            HumanoidArmorLayer(
                this,
                net.minecraft.client.model.HumanoidModel(context.bakeLayer(ModelLayers.PLAYER_INNER_ARMOR)),
                net.minecraft.client.model.HumanoidModel(context.bakeLayer(ModelLayers.PLAYER_OUTER_ARMOR))
            )
        )
    }

    override fun getTextureLocation(entity: FriendEntity): ResourceLocation {
        val name = entity.identityName
        dynamicSkins[name]?.let { return it }
        dynamicSkins.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.let {
            return it.value
        }
        if (name != dev.bosomfriend.identity.IdentityResolver.FALLBACK_NAME) {
            BosomFriend.LOGGER.debug(
                "[bosom_friend] render fallback skin name=$name (no dynamic texture registered yet)"
            )
        }
        return FALLBACK_TEXTURE
    }

    override fun scale(entity: FriendEntity, poseStack: PoseStack, partialTicks: Float) {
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

        private val dynamicSkins = ConcurrentHashMap<String, ResourceLocation>()

        @JvmStatic
        fun registerDynamicSkin(name: String, texture: ResourceLocation) {
            dynamicSkins[name] = texture
            BosomFriend.LOGGER.info("[bosom_friend] dynamic skin registered: $name -> $texture")
        }

        @JvmStatic
        fun registeredDynamicSkins(): List<String> = dynamicSkins.keys.sorted()

        fun clearDynamicSkins() = dynamicSkins.clear()
    }
}
