package dev.bosomfriend.core

import com.google.gson.JsonElement

/**
 * 世界快照的不可变数据契约。
 *
 * 规则（见 docs/00-architecture.md）：
 * - 只在服务端主线程构建；
 * - **只含原始字段**，不做任何语义解释（不写“这怪很危险”“这块能走”）；
 * - 构建后不可变，可安全跨线程传给 LLM 线程。
 */

data class Vec3(val x: Double, val y: Double, val z: Double) {
    fun distanceTo(other: Vec3): Double {
        val dx = x - other.x
        val dy = y - other.y
        val dz = z - other.z
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/** 背包/容器中的一格，原样。 */
data class ItemSlot(
    val slot: Int,
    val itemId: String?,
    val count: Int,
    val damage: Int,
    val maxDamage: Int,
    val displayName: String?,
    val nbt: String?
)

data class EffectState(
    val id: String,
    val amplifier: Int,
    val durationTicks: Int,
    val visible: Boolean,
    val ambient: Boolean
)

/** 实体的布尔/枚举状态，原样暴露，不转述。 */
data class EntityFlags(
    val alive: Boolean,
    val onGround: Boolean,
    val inWater: Boolean,
    val invisible: Boolean,
    val invulnerable: Boolean,
    val spectator: Boolean,
    val creative: Boolean,
    val sleeping: Boolean,
    val passenger: Boolean,
    val vehicle: String?,
    val pose: String
)

data class EntityState(
    val uuid: String,
    val type: String,
    val name: String,
    val pos: Vec3,
    val velocity: Vec3,
    val health: Float,
    val maxHealth: Float,
    val armorValue: Int,
    val effects: List<EffectState>,
    val mainHand: ItemSlot?,
    val offHand: ItemSlot?,
    val armorItems: Map<String, ItemSlot>,
    val flags: EntityFlags,
    /** 与查询者的直线距离，仅作为排序依据，不含判断。 */
    val distance: Double = 0.0,
    /** 注册名的可读名（中文/英文）。模型据此把常识和眼前实体对上号。 */
    val names: Map<String, Any> = emptyMap()
)

data class BlockSample(
    val pos: Vec3,
    val blockId: String,
    val stateProperties: Map<String, String>,
    /** 三档名字：中文名 / 英文名 / id。 */
    val names: Map<String, Any> = emptyMap()
)

/**
 * 远处实体摘要（超出详细感知半径、但在远距扫描范围内）。
 *
 * 为什么需要：有些模组实体会**主动拉开距离**。实测的例子是
 * `the_slumbering_omen:thegodfromafar`：它的 tick 过程里每 300 tick 执行
 * `execute at @p run tp @s ~ ~ ~40`，把自己送到玩家头顶 40 格。
 * 只做 24 格详细扫描时，这类实体永远不会出现在快照里，
 * 模型就会断言「附近没有东西」——那是假的「没有」。
 *
 * 这里只给最省的字段（类型、距离、方位），避免为远处的实体付完整状态成本。
 */
data class FarEntity(
    val type: String,
    val names: Map<String, Any>,
    val distance: Double,
    /** 方位描述，如 "above"、"east"、"above east"。 */
    val direction: String,
    val pos: Vec3
)

data class EnvironmentState(
    val dayTime: Long,
    val raining: Boolean,
    val thundering: Boolean,
    val difficulty: String,
    val dimension: String,
    val keepInventory: Boolean,
    val mobGriefing: Boolean,
    /** 所在原版结构（村庄等）。没有则为空列表。**读的是原版结构数据，不是猜方块。** */
    val structures: List<StructureInfo> = emptyList()
)

/**
 * 一个原版结构实例（来自 `StructureManager`，不是从方块形状推断）。
 *
 * 为什么要这个：旧版快照只给「半径 6 格内有哪些方块」，模型看到一段木头+干草块
 * 就可能推断成村庄。而村庄的真实边界只有原版结构数据知道。
 */
data class StructureInfo(
    /** 结构注册名，如 `minecraft:village_plains`。 */
    val id: String,
    /** 是否为原版 `#minecraft:village` 标签成员。 */
    val isVillage: Boolean,
    /** 结构整体包围盒（方块坐标，含边界）。 */
    val minX: Int,
    val minY: Int,
    val minZ: Int,
    val maxX: Int,
    val maxY: Int,
    val maxZ: Int,
    /** 自己是否真的站在这个结构的包围盒内。 */
    val inside: Boolean,
    /** 到包围盒最近边的距离（在内部为 0）。 */
    val distanceToEdge: Int
)

data class WorldSnapshot(
    /** 决策版本号：快照产生时的世界 tick。 */
    val worldTick: Long,
    val dim: String,
    val self: EntityState,
    val inventory: List<ItemSlot>,
    val effects: List<EffectState>,
    val nearby: List<EntityState>,
    val owner: EntityState?,
    val blocksAround: List<BlockSample>,
    val environment: EnvironmentState,
    /** 自上轮以来的事件（受击、死亡、掉落物、成就、公屏…）。原始事实，无解释。 */
    val events: List<WorldEvent> = emptyList(),
    /** 24~64 格的远处实体摘要。避免「模型断言附近没有」时漏掉主动拉开距离的实体。 */
    val far: List<FarEntity> = emptyList()
) {
    /** 模型侧可读的紧凑 JSON，不含任何自然语言加工。 */
    fun toPromptJson(): JsonElement = WorldSnapshotJson.encode(this)
}
