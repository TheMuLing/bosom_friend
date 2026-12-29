package dev.bosomfriend.sense

import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.core.EffectState
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.ItemSlot
import dev.bosomfriend.core.Vec3
import dev.bosomfriend.core.StructureInfo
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

    /** 最近一次方块采样的产出条数（空气被跳过）。 */
    @Volatile
    var blockSampleCount: Int = 0
        private set

    /** 最近一次方块采样的读取次数（= 循环总格数）。 */
    @Volatile
    var blockReadCount: Int = 0
        private set

    /** 最近一次方块采样中，因区块未加载而跳过的 Section 数。 */
    @Volatile
    var blockSectionMissCount: Int = 0
        private set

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
                mobGriefing = level.gameRules.getBoolean(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING),
                structures = readStructures(self)
            )
        )
    }

    /**
     * 读**原版结构数据**，而不是根据方块形状猜。
     *
     * 旧问题：快照只给半径 6 格内的方块计数，模型看到干草块+木板就以为进了村庄。
     * 村庄的真实边界由 `StructureManager` 的 `BoundingBox` 决定，必须读它。
     *
     * 实现要点（1.19.2）：
     * - `ServerLevel.structureManager()` → `getAllStructuresAt(pos)`，
     *   返回该点所在的全部结构及其 `StructureStart`；
     * - `StructureTags.VILLAGE` 是原版标签，自动覆盖 plains/desert/savanna/snowy/taiga
     *   全部村庄变体，也包含模组用同一标签注册的村庄；
     * - `getBoundingBox()` 给的是结构真实范围，据此算「在里面 / 离边缘多远」。
     *
     * 成本：每个结构每 10 tick 一次哈希查找 + 一次包围盒计算，与原版 `/locate` 同源，
     * 不遍历方块、不触发区块生成。
     */
    private fun readStructures(self: FriendEntity): List<StructureInfo> {
        val level = self.level as? net.minecraft.server.level.ServerLevel ?: return emptyList()
        val pos = self.blockPosition()
        val manager = level.structureManager()

        val atPos = try {
            manager.getAllStructuresAt(pos)
        } catch (t: Throwable) {
            dev.bosomfriend.Log.action(
                "snapshot: structure lookup failed ${t.javaClass.simpleName}: ${t.message}"
            )
            return emptyList()
        }
        if (atPos.isEmpty()) return emptyList()

        val registry = level.registryAccess()
            .registryOrThrow(net.minecraft.core.Registry.STRUCTURE_REGISTRY)

        val out = ArrayList<StructureInfo>(atPos.size)
        for (structure in atPos.keys) {
            // getAllStructuresAt 只给结构引用，不给 StructureStart。
            // 用 getStructureWithPieceAt 拿带包围盒的实例（它只返回「含 piece 的这个点」）。
            val start = try {
                manager.getStructureWithPieceAt(pos, structure)
            } catch (t: Throwable) {
                null
            } ?: continue
            if (!start.isValid) continue

            val resourceKey = registry.getResourceKey(structure).orElse(null) ?: continue
            val id = resourceKey.location().toString()
            val holder = registry.getHolder(resourceKey).orElse(null) ?: continue
            val isVillage = holder.`is`(net.minecraft.tags.StructureTags.VILLAGE)

            val box = start.boundingBox
            val inside = pos.x in box.minX()..box.maxX() &&
                    pos.y in box.minY()..box.maxY() &&
                    pos.z in box.minZ()..box.maxZ()
            val edgeDistance = if (inside) {
                minOf(
                    pos.x - box.minX(), box.maxX() - pos.x,
                    pos.z - box.minZ(), box.maxZ() - pos.z,
                    pos.y - box.minY(), box.maxY() - pos.y
                )
            } else {
                val dx = maxOf(box.minX() - pos.x, 0, pos.x - box.maxX())
                val dy = maxOf(box.minY() - pos.y, 0, pos.y - box.maxY())
                val dz = maxOf(box.minZ() - pos.z, 0, pos.z - box.maxZ())
                maxOf(dx, dy, dz)
            }
            out.add(
                StructureInfo(
                    id = id,
                    isVillage = isVillage,
                    minX = box.minX(), minY = box.minY(), minZ = box.minZ(),
                    maxX = box.maxX(), maxY = box.maxY(), maxZ = box.maxZ(),
                    inside = inside,
                    distanceToEdge = edgeDistance
                )
            )
        }
        out.sortByDescending { if (it.inside) Int.MAX_VALUE - it.distanceToEdge else -it.distanceToEdge }
        return out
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
        // 插桩：这一层是主线程热路径，代价必须可测（见 perf/PerfProbe 的方块采样基准）
        blockSampleCount = 0
        var reads = 0
        var sectionMisses = 0
        var lastSection: Long = Long.MIN_VALUE
        var lastSectionValid = false
        for (dx in -BLOCK_RADIUS..BLOCK_RADIUS) {
            for (dy in -2..3) {
                for (dz in -BLOCK_RADIUS..BLOCK_RADIUS) {
                    val pos = center.offset(dx, dy, dz)
                    // 优化：同一 Section（16³）内的重复查询很常见。
                    // 只在跨 Section 时确认一次区块已加载，避免每格都走一次区块查找。
                    val sectionKey = net.minecraft.core.SectionPos.asLong(pos)
                    if (sectionKey != lastSection) {
                        lastSection = sectionKey
                        lastSectionValid = level.hasChunkAt(pos)
                        if (!lastSectionValid) sectionMisses++
                    }
                    reads++
                    if (!lastSectionValid) continue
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
        blockSampleCount = out.size
        blockReadCount = reads
        blockSectionMissCount = sectionMisses
        return out
    }
}
