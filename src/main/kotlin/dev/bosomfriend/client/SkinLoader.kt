package dev.bosomfriend.client

import com.mojang.blaze3d.platform.NativeImage
import dev.bosomfriend.BosomFriend
import dev.bosomfriend.render.FriendRenderer
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.resources.ResourceLocation
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors

/**
 * 运行时皮肤加载：下载 64×64 PNG → 注册 DynamicTexture → 交给渲染层。
 *
 * 约束：
 * - **只在客户端**，不在服务端跑；
 * - 下载失败不影响游戏，回退到内置 `fried.png`；
 * - 同一名字只加载一次（成功缓存，失败记录，避免反复请求）。
 */
object SkinLoader {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "bosom_friend-skin").apply { isDaemon = true }
    }
    private val attempted = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val textures = java.util.concurrent.ConcurrentHashMap<String, ResourceLocation>()

    fun loadAsync(name: String, skinUrl: String?) {
        if (skinUrl.isNullOrBlank()) {
            BosomFriend.LOGGER.info("[bosom_friend] skin skip name=$name (no url)")
            return
        }
        if (attempted.putIfAbsent(name, true) != null) {
            BosomFriend.LOGGER.debug("[bosom_friend] skin skip name=$name (already attempted)")
            return
        }
        pool.submit {
            try {
                BosomFriend.LOGGER.info("[bosom_friend] skin downloading name=$name url=$skinUrl")
                val req = HttpRequest.newBuilder(URI.create(skinUrl))
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build()
                val resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
                if (resp.statusCode() != 200) {
                    BosomFriend.LOGGER.warn(
                        "[bosom_friend] skin http=${resp.statusCode()} name=$name"
                    )
                    return@submit
                }
                val bytes = resp.body()
                BosomFriend.LOGGER.info("[bosom_friend] skin bytes=${bytes.size} name=$name")
                // 纹理注册必须在客户端主线程
                Minecraft.getInstance().execute {
                    registerOnClientThread(name, bytes)
                }
            } catch (t: Throwable) {
                BosomFriend.LOGGER.warn(
                    "[bosom_friend] skin download failed name=$name: ${t.javaClass.simpleName} ${t.message}"
                )
            }
        }
    }

    private fun registerOnClientThread(name: String, bytes: ByteArray) {
        try {
            val image = NativeImage.read(bytes.inputStream() as InputStream)
            if (image.width != 64 || image.height != 64) {
                BosomFriend.LOGGER.warn(
                    "[bosom_friend] skin rejected name=$name size=${image.width}x${image.height} (need 64x64)"
                )
                image.close()
                return
            }
            val texture = DynamicTexture(image)
            val location = Minecraft.getInstance().textureManager.register(
                "bosom_friend_skin_${name.lowercase()}",
                texture
            )
            textures[name] = location
            FriendRenderer.registerDynamicSkin(name, location)
            BosomFriend.LOGGER.info(
                "[bosom_friend] skin registered name=$name loc=$location (64x64)"
            )
        } catch (t: Throwable) {
            BosomFriend.LOGGER.warn(
                "[bosom_friend] skin decode failed name=$name: ${t.javaClass.simpleName} ${t.message}"
            )
        }
    }

    fun textureOf(name: String): ResourceLocation? = textures[name]
}
