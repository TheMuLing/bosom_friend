package dev.bosomfriend.client

import dev.bosomfriend.BosomFriend
import dev.bosomfriend.render.FriendRenderer
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.HttpTexture
import net.minecraft.resources.ResourceLocation

/**
 * 动态身份皮肤：使用**原版 HttpTexture**下载、转换与上传。
 *
 * 实测 Mojang 会返回 64x32 旧版皮肤；先前只收 64x64 把有效皮肤拒绝了。
 * HttpTexture(processLegacySkin=true) 同时支持两种原版格式，含透明度规则。
 */
object SkinLoader {
    private val attempted = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val textures = java.util.concurrent.ConcurrentHashMap<String, ResourceLocation>()

    /** 必须在网络包 enqueueWork 的客户端线程调用。 */
    fun loadAsync(name: String, skinUrl: String?) {
        if (skinUrl.isNullOrBlank()) {
            BosomFriend.LOGGER.info("[bosom_friend] skin skip name=$name (no url)")
            return
        }
        if (attempted.putIfAbsent(name, true) != null) return

        val location = ResourceLocation(
            BosomFriend.MOD_ID,
            "skin_${name.lowercase()}"
        )
        val fallback = ResourceLocation(BosomFriend.MOD_ID, "textures/entity/fried.png")
        val texture = HttpTexture(null, skinUrl, fallback, true) {
            // HttpTexture 的回调在下载线程；渲染器缓存必须在客户端主线程更新。
            Minecraft.getInstance().execute {
                textures[name] = location
                FriendRenderer.registerDynamicSkin(name, location)
                BosomFriend.LOGGER.info(
                    "[bosom_friend] skin registered name=$name loc=$location " +
                            "renderer=${FriendRenderer.registeredDynamicSkins()} " +
                            "(vanilla legacy conversion enabled)"
                )
            }
        }
        Minecraft.getInstance().textureManager.register(location, texture)
        BosomFriend.LOGGER.info("[bosom_friend] skin downloading name=$name url=$skinUrl")
    }

    fun textureOf(name: String): ResourceLocation? = textures[name]
}
