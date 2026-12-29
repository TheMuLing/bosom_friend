package dev.bosomfriend

import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.identity.IdentitySavedData
import dev.bosomfriend.registry.ModEntities
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.MobSpawnType
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod

/**
 * 生成策略（用户决策）：
 * - **仅世界创建时自动生成**，不提供任何 summon 命令；
 * - **模组是后来加入的**：检测到世界还没有挚友实体时，**自动补一次生成**；
 * - **每个世界只允许存在一个挚友实体**：跨维度去重，重复的直接移除。
 *
 * 触发点：`ServerStartedEvent`（服务器就绪）+ 首个玩家进入（备用，解决单机世界加载时机）。
 */
@Mod.EventBusSubscriber(modid = BosomFriend.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
object SpawnService {

    /** 首个玩家进入时检查一次（单机世界启动晚于 ServerStartedEvent 的场景）。 */
    @JvmStatic
    @SubscribeEvent
    fun onPlayerLogin(event: net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        val server = player.server ?: return
        Log.action("player login ${player.gameProfile.name} -> ensure friend spawn")
        ensureSpawn(server)
    }

    @JvmStatic
    @SubscribeEvent
    fun onServerStarted(event: ServerStartedEvent) {
        Log.action("server started -> ensure friend spawn")
        ensureSpawn(event.server)
    }

    /**
     * 世界创建/加载后调用：
     * 1. 已有实体 → 只同步身份，不重复生成；
     * 2. 没有实体 → 在最近的在线玩家附近（或世界出生点）生成一只。
     */
    fun ensureSpawn(server: MinecraftServer) {
        val overworld = server.overworld()
        val existing = countAll(server)
        Log.action("spawn check: existing=$existing")

        if (existing > 0) {
            // 重复实体去重：只保留第一个
            dedupe(server)
            syncIdentityToExisting(server)
            return
        }

        val spawnPos = chooseSpawnPos(server)
        Log.action("spawn new friend at $spawnPos in ${overworld.dimension().location()}")
        try {
            val entity = ModEntities.FRIEND.get().create(overworld)
            if (entity == null) {
                Log.action("spawn failed: entity create returned null")
                return
            }
            entity.moveTo(
                spawnPos.x + 0.5, spawnPos.y.toDouble(), spawnPos.z + 0.5,
                0.0f, 0.0f
            )
            entity.setPersistenceRequired()
            // 世界生成方式：标记为 EVENT，不是自然刷怪
            overworld.addFreshEntity(entity)

            val identity = IdentitySavedData.get(server)
            entity.assignIdentity(identity.name)
            Log.action(
                "spawn ok: name=${identity.name} uuid=${entity.uuid} " +
                        "fallback=${identity.fallback} skin=${identity.skinUrl ?: "-"}"
            )
            // 通知所有在线玩家：挚友已生成
            for (player in server.playerList.players) {
                player.sendSystemMessage(
                    Component.literal("§d${identity.name}§r 加入了这个世界。")
                )
                // 同步身份（名字 + 皮肤 URL），客户端据此下载皮肤
                dev.bosomfriend.net.IdentitySync.sendTo(player, identity)
            }
        } catch (t: Throwable) {
            Log.action("spawn exception: ${t.javaClass.simpleName} ${t.message}")
            t.printStackTrace()
        }
    }

    /** 最近玩家周围 5–7 格；没有玩家就用世界出生点。 */
    private fun chooseSpawnPos(server: MinecraftServer): BlockPos {
        val overworld = server.overworld()
        val player = server.playerList.players.firstOrNull()
        if (player != null && player.level == overworld) {
            val base = player.blockPosition()
            val angle = Math.random() * Math.PI * 2
            val dist = 5 + Math.random() * 2
            val x = base.x + (Math.cos(angle) * dist).toInt()
            val z = base.z + (Math.sin(angle) * dist).toInt()
            val y = overworld.getHeightmapPos(
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                BlockPos(x, base.y, z)
            ).y
            Log.action("spawn pos near player ${player.gameProfile.name}: $x,$y,$z")
            return BlockPos(x, y, z)
        }
        val spawn = overworld.sharedSpawnPos
        Log.action("spawn pos = world spawn $spawn")
        return spawn
    }

    /** 跨维度计数。 */
    fun countAll(server: MinecraftServer): Int {
        var n = 0
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity && entity.isAlive) n++
            }
        }
        return n
    }

    /** 超过一只就移除多余的（保留最早生成的那只）。 */
    private fun dedupe(server: MinecraftServer) {
        val all = mutableListOf<FriendEntity>()
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity && entity.isAlive) all.add(entity)
            }
        }
        if (all.size <= 1) return
        all.sortBy { it.tickCount }
        val keep = all.first()
        Log.action("dedupe: keep ${keep.uuid}, removing ${all.size - 1} duplicates")
        for (entity in all.drop(1)) {
            Log.action("  remove duplicate uuid=${entity.uuid}")
            entity.discard()
        }
    }

    /** 已有实体：同步身份名 + 皮肤信息给所有在线玩家。 */
    private fun syncIdentityToExisting(server: MinecraftServer) {
        val identity = IdentitySavedData.get(server)
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity) {
                    entity.assignIdentity(identity.name)
                }
            }
        }
        for (player in server.playerList.players) {
            dev.bosomfriend.net.IdentitySync.sendTo(player, identity)
        }
    }
}
