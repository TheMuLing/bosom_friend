package dev.bosomfriend.sense

import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.core.EffectState
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.ItemSlot
import dev.bosomfriend.core.Vec3
import dev.bosomfriend.core.WorldSnapshot
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraftforge.registries.ForgeRegistries

/**
 * 世界 → 快照。规则：
 * - 只在服务端主线程调用；
 * - 只读原始字段，不写“这很危险”“这能吃”“这能走”之类判断；
 * - 不做任何工具语义解释，枚举/布尔原样输出。
 */
object SnapshotBuilder {

    private const val NEARBY_RADIUS = 24.0
    private const val BLOCK_RADIUS = 6

    fun build(self: FriendEntity): WorldSnapshot {
        val level = self.level
        val dim = level.dimension().location().toString()
        val selfState = readEntity(self, 0.0)

        val nearby = level.getEntitiesOfClass(
            LivingEntity::class.java,
            self.boundingBox.inflate(NEARBY_RADIUS)
        ) { it !== self }
            .map { readEntity(it, it.distanceTo(self).toDouble()) }
            .sortedBy { it.distance }
            .take(16)

        val owner = self.level.players()
            .filter { !it.isSpectator }
            .minByOrNull { it.distanceToSqr(self) }
            ?.takeIf { it.distanceToSqr(self) <= NEARBY_RADIUS * NEARBY_RADIUS }
            ?.let { readEntity(it, it.distanceTo(self).toDouble()) }

        return WorldSnapshot(
            worldTick = TickClock.now,
            dim = dim,
            self = selfState,
            inventory = readInventory(self),
            effects = readEffects(self),
            nearby = nearby,
            owner = owner,
            blocksAround = readBlocks(self),
            environment = EnvironmentState(
                dayTime = level.dayTime,
                raining = level.isRaining,
                thundering = level.isThundering,
                difficulty = level.difficulty.name,
                dimension = dim,
                keepInventory = level.gameRules.getBoolean(net.minecraft.world.level.GameRules.RULE_KEEPINVENTORY),
                mobGriefing = level.gameRules.getBoolean(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING)
            )
        )
    }

    /**
     * 读真实背包。旧版这里返回 emptyList()，导致模型根本不知道挚友有什么，
     * 只能瞎猜装备——这是「模型说装备了但实际没有」的根源之一。
     */
    private fun readInventory(self: FriendEntity): List<ItemSlot> {
        return self.inventory.snapshot().mapIndexedNotNull { index, stack ->
            if (stack.isEmpty) return@mapIndexedNotNull null
            val key = ForgeRegistries.ITEMS.getKey(stack.item)
            ItemSlot(
                slot = index,
                itemId = key?.toString(),
                count = stack.count,
                damage = stack.damageValue,
                maxDamage = stack.maxDamage,
                displayName = stack.hoverName.string,
                nbt = stack.tag?.toString()
            )
        }
    }

    private fun readEffects(e: LivingEntity): List<EffectState> =
        e.activeEffects.map {
            val key = ForgeRegistries.MOB_EFFECTS.getKey(it.effect)
            EffectState(
                id = key?.toString() ?: "unknown",
                amplifier = it.amplifier,
                durationTicks = it.duration,
                visible = it.isVisible,
                ambient = it.isAmbient
            )
        }

    private fun readEntity(e: LivingEntity, distance: Double): EntityState {
        val flags = EntityFlags(
            alive = e.isAlive,
            onGround = e.isOnGround,
            inWater = e.isInWater,
            invisible = e.isInvisible,
            invulnerable = e.isInvulnerable,
            spectator = e is Player && e.isSpectator,
            creative = e is Player && e.abilities.instabuild,
            sleeping = e.isSleeping,
            passenger = e.isPassenger,
            vehicle = e.vehicle?.let { entityTypeId(it) },
            pose = e.pose.name
        )
        return EntityState(
            uuid = e.uuid.toString(),
            type = entityTypeId(e),
            name = e.name.string,
            pos = Vec3(e.x, e.y, e.z),
            velocity = Vec3(e.deltaMovement.x, e.deltaMovement.y, e.deltaMovement.z),
            health = e.health,
            maxHealth = e.maxHealth,
            armorValue = e.armorValue,
            effects = readEffects(e),
            mainHand = itemOrNull(e.getItemBySlot(EquipmentSlot.MAINHAND), EquipmentSlot.MAINHAND),
            offHand = itemOrNull(e.getItemBySlot(EquipmentSlot.OFFHAND), EquipmentSlot.OFFHAND),
            armorItems = buildMap {
                listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                    .forEach { slot ->
                        itemOrNull(e.getItemBySlot(slot), slot)?.let { put(slot.name.lowercase(), it) }
                    }
            },
            flags = flags,
            distance = distance
        )
    }

    private fun entityTypeId(e: net.minecraft.world.entity.Entity): String =
        ForgeRegistries.ENTITY_TYPES.getKey(e.type)?.toString() ?: "unknown"

    private fun itemOrNull(stack: ItemStack, slot: EquipmentSlot): ItemSlot? {
        if (stack.isEmpty) return null
        val key = ForgeRegistries.ITEMS.getKey(stack.item)
        return ItemSlot(
            slot = slot.ordinal,
            itemId = key?.toString(),
            count = stack.count,
            damage = stack.damageValue,
            maxDamage = stack.maxDamage,
            displayName = stack.hoverName.string,
            nbt = stack.tag?.toString()
        )
    }

    private fun readBlocks(self: FriendEntity): List<BlockSample> {
        val level = self.level
        val center = self.blockPosition()
        val out = mutableListOf<BlockSample>()
        for (dx in -BLOCK_RADIUS..BLOCK_RADIUS) {
            for (dy in -2..3) {
                for (dz in -BLOCK_RADIUS..BLOCK_RADIUS) {
                    val pos = center.offset(dx, dy, dz)
                    val state = level.getBlockState(pos)
                    if (state.isAir) continue
                    val key = ForgeRegistries.BLOCKS.getKey(state.block)
                    out.add(
                        BlockSample(
                            pos = Vec3(pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble()),
                            blockId = key?.toString() ?: "unknown",
                            stateProperties = emptyMap()
                        )
                    )
                }
            }
        }
        return out
    }
}
