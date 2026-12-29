package dev.bosomfriend.sense

import dev.bosomfriend.core.BlockSample
import dev.bosomfriend.core.EffectState
import dev.bosomfriend.core.EntityFlags
import dev.bosomfriend.core.EntityState
import dev.bosomfriend.core.EnvironmentState
import dev.bosomfriend.core.FarEntity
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

    /**
     * 远距扫描半径。必须大于 [NEARBY_RADIUS]，因为存在会主动拉开距离的实体
     * （实测 `the_slumbering_omen:thegodfromafar` 每 15 秒把自己传送到玩家头顶 40 格）。
     * 24 格扫描会漏掉它，模型就会断言「附近没有东西」。
     */
    private const val FAR_RADIUS = 64.0

    /** 远处实体最多列出多少个（按距离取最近）。 */
    private const val FAR_LIMIT = 8

    /** 快照里保留的附近实体上限。超出时按距离截断，并在 DEBUG 下记录被丢弃的类型。 */
    private const val NEARBY_LIMIT = 16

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

        // 感知层逐步留痕：先前模型说「看不到某只生物」时，
        // 无法区分「不在半径」「被类型过滤」「被 take 截断」还是「读取时抛异常」。
        // 这里把四个环节都记下来，不靠猜。
        // 注意：查询范围用 FAR_RADIUS，再在下面按距离分成 near / far 两组。
        val inRange = try {
            level.getEntitiesOfClass(
                LivingEntity::class.java,
                self.boundingBox.inflate(FAR_RADIUS)
            ) { it !== self }
        } catch (t: Throwable) {
            dev.bosomfriend.Log.action(
                "snapshot: entity query failed ${t.javaClass.simpleName}: ${t.message}"
            )
            emptyList()
        }

        val allTypes = inRange.map { entityTypeId(it) }
        val withDistance = inRange.mapNotNull { e ->
            // 单只实体读取失败不能拖垮整次快照，但要留痕
            runCatching { e to e.distanceTo(self).toDouble() }
                .onFailure {
                    dev.bosomfriend.Log.action(
                        "snapshot: distance read failed for ${entityTypeId(e)}: " +
                                "${it.javaClass.simpleName} ${it.message}"
                    )
                }
                .getOrNull()
        }

        // near：详细状态（<= NEARBY_RADIUS）
        val nearby = withDistance
            .filter { it.second <= NEARBY_RADIUS }
            .mapNotNull { (e, d) ->
                runCatching { readEntity(e, d) }
                    .onFailure {
                        dev.bosomfriend.Log.action(
                            "snapshot: readEntity failed for ${entityTypeId(e)}: " +
                                    "${it.javaClass.simpleName} ${it.message}"
                        )
                    }
                    .getOrNull()
            }
            .sortedBy { it.distance }
            .let { all ->
                if (all.size > NEARBY_LIMIT) {
                    val dropped = all.drop(NEARBY_LIMIT).map { it.type }
                    dev.bosomfriend.Log.action(
                        "snapshot: nearby truncated ${all.size} -> $NEARBY_LIMIT dropped=$dropped"
                    )
                }
                all.take(NEARBY_LIMIT)
            }

        // far：只给类型/距离/方位（NEARBY_RADIUS < d <= FAR_RADIUS）
        val far = withDistance
            .filter { it.second > NEARBY_RADIUS }
            .sortedBy { it.second }
            .let { all ->
                if (all.size > FAR_LIMIT) {
                    dev.bosomfriend.Log.action(
                        "snapshot: far truncated ${all.size} -> $FAR_LIMIT dropped=" +
                                all.drop(FAR_LIMIT).map { entityTypeId(it.first) }
                    )
                }
                all.take(FAR_LIMIT)
            }
            .map { (e, d) ->
                val names = NameResolver.entityNames(e.type)
                FarEntity(
                    type = entityTypeId(e),
                    names = names.asJson(),
                    distance = d,
                    direction = directionFrom(self, e),
                    pos = Vec3(e.x, e.y, e.z)
                )
            }

        // 每次构建都记一行摘要：半径内数量、已收录数量、全部实体类型。
        // 这样「某只生物到底有没有进查询结果」可以直接从日志读出来。
        dev.bosomfriend.Log.debug(
            "snapshot: self=$dim " +
                    "scanRadius=$FAR_RADIUS found=${inRange.size} " +
                    "near=${nearby.size} far=${far.size} " +
                    "types=" + if (allTypes.isEmpty()) "-" else allTypes.joinToString(",")
        )
        // 远距实体单独用 action 级别留痕：这正是排查「模型说附近没有」的现场证据。
        if (far.isNotEmpty()) {
            dev.bosomfriend.Log.action(
                "snapshot: far entities " +
                        far.joinToString(", ") { "${it.type}@${"%.1f".format(it.distance)}(${it.direction})" }
            )
        }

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
            far = far,
            environment = EnvironmentState(
                dayTime = level.dayTime,
                raining = level.isRaining,
                thundering = level.isThundering,
                difficulty = level.difficulty.name,
                dimension = dim,
                keepInventory = level.gameRules.getBoolean(net.minecraft.world.level.GameRules.RULE_KEEPINVENTORY),
                mobGriefing = level.gameRules.getBoolean(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING),
                structures = readStructures(self)
            ),
            // 事件是「发生过的事」，只在构造请求取一次并清空；
            // 快照每 10 tick 也构建一次，但那时不消费事件（见 ChatService）。
            events = emptyList()
        )
    }

    /**
     * 给对话用的快照：在状态快照基础上附带并清空事件缓冲。
     *
     * 事件只应由「一轮对话」消费，所以单独一个入口，
     * 避免每 10 tick 的常规快照把事件吃掉。
     */
    fun buildForTurn(self: FriendEntity): WorldSnapshot {
        val base = build(self)
        val events = dev.bosomfriend.core.EventBus.drain()
        if (events.isNotEmpty()) {
            dev.bosomfriend.Log.action(
                "snapshot: attaching ${events.size} event(s): " +
                        events.joinToString(",") { it.kind.name.lowercase() }
            )
        }
        // 对话时把感知结果完整落一次：这是判断「模型为何看不到某物」的现场证据。
        val types = base.nearby.map { it.type }
        dev.bosomfriend.Log.action(
            "snapshot[turn]: self=${base.dim} found=${base.nearby.size} " +
                    "types=" + if (types.isEmpty()) "-" else types.joinToString(",") +
                    " blocks=${base.blocksAround.size} structs=${base.environment.structures.size}"
        )
        return base.copy(events = events)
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
            distance = distance,
            names = NameResolver.entityNames(e.type).asJson()
        )
    }

    private fun entityTypeId(e: net.minecraft.world.entity.Entity): String =
        ForgeRegistries.ENTITY_TYPES.getKey(e.type)?.toString() ?: "unknown"

    /**
     * 方位描述。模型需要知道「在头顶上方」而不是只有一串坐标，
     * 因为它的常识是"above"这种说法，不是 y 差值。
     */
    private fun directionFrom(self: FriendEntity, other: net.minecraft.world.entity.Entity): String {
        val dx = other.x - self.x
        val dy = other.y - self.y
        val dz = other.z - self.z
        val horizontal = kotlin.math.sqrt(dx * dx + dz * dz)

        val vertical = when {
            dy > 8 && horizontal < 8 -> "directly above"
            dy < -8 && horizontal < 8 -> "directly below"
            dy > 8 -> "above"
            dy < -8 -> "below"
            else -> ""
        }
        val compass = when {
            horizontal < 0.5 -> ""
            kotlin.math.abs(dx) > kotlin.math.abs(dz) -> if (dx > 0) "east" else "west"
            else -> if (dz > 0) "south" else "north"
        }
        return listOf(vertical, compass).filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "level" }
    }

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
                            stateProperties = emptyMap(),
                            names = NameResolver.blockNames(state.block).asJson()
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
