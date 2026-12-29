package dev.bosomfriend.net

import dev.bosomfriend.BosomFriend
import dev.bosomfriend.client.SkinLoader
import dev.bosomfriend.identity.IdentitySavedData
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.network.NetworkEvent
import net.minecraftforge.network.NetworkRegistry
import net.minecraftforge.network.PacketDistributor
import java.util.function.Supplier

/**
 * 身份同步：服务端 → 客户端。只传最小字段（名字 + 皮肤 URL）。
 * 客户端收到后触发 `SkinLoader.loadAsync()`，由渲染层使用。
 */
object IdentitySync {

    private const val PROTOCOL_VERSION = "1"

    private lateinit var channel: net.minecraftforge.network.simple.SimpleChannel

    fun register() {
        if (::channel.isInitialized) return
        channel = NetworkRegistry.ChannelBuilder
            .named(ResourceLocation(BosomFriend.MOD_ID, "identity"))
            .networkProtocolVersion { PROTOCOL_VERSION }
            .clientAcceptedVersions { it == PROTOCOL_VERSION }
            .serverAcceptedVersions { it == PROTOCOL_VERSION }
            .simpleChannel()

        channel.registerMessage(
            0,
            IdentityPacket::class.java,
            IdentityPacket::encode,
            IdentityPacket::decode,
            IdentityPacket::handle
        )
        BosomFriend.LOGGER.info("[bosom_friend] identity channel registered")
    }

    /** 发给指定玩家（新登录或身份刚解析完）。 */
    fun sendTo(player: ServerPlayer, data: IdentitySavedData) {
        if (!::channel.isInitialized) {
            BosomFriend.LOGGER.warn("[bosom_friend] identity channel not initialized, skip sync")
            return
        }
        channel.send(
            PacketDistributor.PLAYER.with { player },
            IdentityPacket(data.name, data.skinUrl, data.fallback)
        )
        BosomFriend.LOGGER.info(
            "[bosom_friend] identity sync -> ${player.gameProfile.name}: ${data.name} fallback=${data.fallback}"
        )
    }

    /** 广播给所有在线玩家。 */
    fun broadcast(server: net.minecraft.server.MinecraftServer, data: IdentitySavedData) {
        for (p in server.playerList.players) {
            sendTo(p, data)
        }
    }

    data class IdentityPacket(
        val name: String,
        val skinUrl: String?,
        val fallback: Boolean
    ) {
        companion object {
            fun encode(packet: IdentityPacket, buf: FriendlyByteBuf) {
                buf.writeUtf(packet.name)
                buf.writeNullable(packet.skinUrl) { b, v -> b.writeUtf(v) }
                buf.writeBoolean(packet.fallback)
            }

            fun decode(buf: FriendlyByteBuf): IdentityPacket {
                val name = buf.readUtf()
                val skin = buf.readNullable { it.readUtf() }
                val fallback = buf.readBoolean()
                return IdentityPacket(name, skin, fallback)
            }

            fun handle(packet: IdentityPacket, ctx: Supplier<NetworkEvent.Context>) {
                ctx.get().enqueueWork {
                    BosomFriend.LOGGER.info(
                        "[bosom_friend] identity received: ${packet.name} fallback=${packet.fallback}"
                    )
                    // 触发皮肤下载；失败会回退到内置 fried.png
                    SkinLoader.loadAsync(packet.name, packet.skinUrl)
                }
                ctx.get().packetHandled = true
            }
        }
    }
}
