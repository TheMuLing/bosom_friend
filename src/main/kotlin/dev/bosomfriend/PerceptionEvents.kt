package dev.bosomfriend

import dev.bosomfriend.core.EventBus
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.core.WorldEvent
import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.sense.NameResolver
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraftforge.event.entity.living.LivingDamageEvent
import net.minecraftforge.event.entity.living.LivingDeathEvent
import net.minecraftforge.event.entity.player.AdvancementEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraft.world.item.ItemStack
import thedarkcolour.kotlinforforge.forge.FORGE_BUS

/**
 * 把「发生过的事」写进 [EventBus]。
 *
 * 全部监听在主线程回调，只做字段读取 + 入环形缓冲，不做任何判断或阻塞。
 * 事件不带解释，模型自己决定是否反应（判断归模型，执行归本能层）。
 */
object PerceptionEvents {

    /** 掉落物/经验球只关心挚友附近的，避免全球事件灌爆缓冲。 */
    private const val NEARBY_RADIUS = 24.0

    /** 记录最近一次指向挚友的伤害来源，供 DAMAGED 事件携带攻击者。 */
    @Volatile
    var lastAttackerName: String? = null
        private set

    init {
        // 受击：记录伤害来源与数值，模型不再需要从血量推断
        FORGE_BUS.addListener<LivingDamageEvent> { event ->
            val friend = event.entity as? FriendEntity ?: return@addListener
            val source = event.source
            val attacker = source.entity
            val attackerName = attacker?.let { entityLabel(it) }
                ?: source.msgId
            lastAttackerName = attackerName

            // 被动反击：本能层立即反应，不等 LLM。
            // 判断归模型（可在下一轮改变立场），执行归本能。
            (attacker as? LivingEntity)?.let { dev.bosomfriend.act.CombatTasks.retaliate(friend, it) }

            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.DAMAGED,
                    TickClock.now,
                    linkedMapOf(
                        "amount" to "%.1f".format(event.amount),
                        "by" to attackerName,
                        "cause" to source.msgId,
                        "hpBefore" to "%.1f".format(friend.health),
                        "attackerUuid" to (attacker?.uuid?.toString() ?: ""),
                        "attackerType" to (attacker?.let {
                            net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES
                                .getKey(it.type)?.toString()
                        } ?: "")
                    )
                )
            )
        }

        // 死亡：模型要知道自己死了、被谁杀的
        FORGE_BUS.addListener<LivingDeathEvent> { event ->
            val friend = event.entity as? FriendEntity ?: return@addListener
            val source = event.source
            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.DIED,
                    TickClock.now,
                    linkedMapOf(
                        "cause" to source.msgId,
                        "by" to (source.entity?.let { entityLabel(it) } ?: ""),
                        "deathMessage" to friend.combatTracker.deathMessage.string,
                        "pos" to formatPos(friend)
                    )
                )
            )
        }

        // 掉落物：只记挚友附近的，避免全世界物品刷屏
        FORGE_BUS.addListener<net.minecraftforge.event.entity.EntityJoinLevelEvent> { event ->
            if (event.level.isClientSide) return@addListener
            val level = event.level as? ServerLevel ?: return@addListener
            val friend = nearestFriend(level, event.entity) ?: return@addListener

            when (val e = event.entity) {
                is ItemEntity -> {
                    val stack: ItemStack = e.item
                    if (stack.isEmpty) return@addListener
                    val names = NameResolver.itemNames(stack)
                    EventBus.post(
                        WorldEvent(
                            WorldEvent.Kind.ITEM_DROPPED,
                            TickClock.now,
                            linkedMapOf(
                                "item" to names.primary(),
                                "id" to names.id,
                                "count" to stack.count.toString(),
                                "pos" to "(${e.blockX}, ${e.blockY}, ${e.blockZ})",
                                "distance" to "%.1f".format(e.distanceTo(friend))
                            )
                        )
                    )
                }
                is ExperienceOrb -> {
                    EventBus.post(
                        WorldEvent(
                            WorldEvent.Kind.XP_ORB_APPEARED,
                            TickClock.now,
                            linkedMapOf(
                                "value" to e.value.toString(),
                                "pos" to "(${e.blockX}, ${e.blockY}, ${e.blockZ})",
                                "distance" to "%.1f".format(e.distanceTo(friend))
                            )
                        )
                    )
                }
            }
        }

        // 玩家获得成就：公屏会显示，模型也该知道
        FORGE_BUS.addListener<AdvancementEvent.AdvancementEarnEvent> { event ->
            val player = event.entity as? ServerPlayer ?: return@addListener
            val server = player.server ?: return@addListener
            val friend = nearestFriendAnywhere(server, player) ?: return@addListener
            val title = runCatching { event.advancement.display?.title?.string }.getOrNull() ?: ""
            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.PLAYER_ADVANCEMENT,
                    TickClock.now,
                    linkedMapOf(
                        "player" to player.gameProfile.name,
                        "advancement" to event.advancement.id.toString(),
                        "title" to title,
                        "distance" to "%.1f".format(player.distanceTo(friend))
                    )
                )
            )
        }

        // 玩家上下线
        FORGE_BUS.addListener<PlayerEvent.PlayerLoggedInEvent> { event ->
            val player = event.entity as? ServerPlayer ?: return@addListener
            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.PLAYER_JOINED,
                    TickClock.now,
                    linkedMapOf("player" to player.gameProfile.name)
                )
            )
        }
        FORGE_BUS.addListener<PlayerEvent.PlayerLoggedOutEvent> { event ->
            val player = event.entity as? ServerPlayer ?: return@addListener
            EventBus.post(
                WorldEvent(
                    WorldEvent.Kind.PLAYER_LEFT,
                    TickClock.now,
                    linkedMapOf("player" to player.gameProfile.name)
                )
            )
        }

        BosomFriend.LOGGER.info("[bosom_friend] perception events registered on FORGE_BUS")
    }

    /** 同一维度内距离事件最近的挚友（超出感知半径返回 null）。 */
    private fun nearestFriend(level: ServerLevel, entity: net.minecraft.world.entity.Entity): FriendEntity? {
        var best: FriendEntity? = null
        var bestDist = NEARBY_RADIUS * NEARBY_RADIUS
        for (e in level.allEntities) {
            if (e !is FriendEntity || !e.isAlive) continue
            val d = e.distanceToSqr(entity)
            if (d <= bestDist) {
                bestDist = d
                best = e
            }
        }
        return best
    }

    private fun nearestFriendAnywhere(server: MinecraftServer, player: ServerPlayer): FriendEntity? {
        val level = player.level as? ServerLevel ?: return null
        return nearestFriend(level, player)
    }

    /** 实体标签：优先玩家名，其次三档名字的首选。 */
    private fun entityLabel(entity: net.minecraft.world.entity.Entity): String = when (entity) {
        is ServerPlayer -> entity.gameProfile.name
        else -> {
            val names = NameResolver.entityNames(entity.type)
            entity.customName?.string?.takeIf { it.isNotBlank() } ?: names.primary()
        }
    }

    private fun formatPos(e: net.minecraft.world.entity.Entity): String =
        "(${e.blockX}, ${e.blockY}, ${e.blockZ})"
}
