package dev.bosomfriend.act

import dev.bosomfriend.Log
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.registries.ForgeRegistries

/**
 * 目标解析：把模型给的 `query` 解析成世界里的一个实体。
 *
 * 旧露娜的教训：**不能靠字符串包含去猜**，也不能丢参数后静默挑一个最近的僵尸。
 * 这里的匹配顺序是确定的、可解释的：
 * 1. `@friend` → 挚友自己；
 * 2. 完整 UUID；
 * 3. 精确实体注册名（含命名空间，如 `the_slumbering_omen:thegodfromafar`）；
 * 4. 精确显示名 / 玩家名（不区分大小写）；
 * 5. 不带命名空间的注册名精确匹配；
 * 6. 以上都不命中 → **返回 null**，由执行层回灌 `target_not_found`。
 *
 * 范围：同维度 48 格内的生物；不会跨维度乱选。
 */
object TargetResolver {

    private const val RANGE = 48.0

    fun resolve(self: FriendEntity, query: String): LivingEntity? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val level = self.level as? ServerLevel ?: return null

        // 1) @friend 指向挚友自己
        if (q.equals("@friend", ignoreCase = true)) {
            Log.action("target: query='$q' -> self")
            return self
        }

        val candidates = level.getEntitiesOfClass(
            LivingEntity::class.java,
            self.boundingBox.inflate(RANGE)
        )
        Log.action("target: query='$q' candidates=${candidates.size} range=$RANGE")

        // 2) UUID 精确匹配
        val asUuid = runCatching { java.util.UUID.fromString(q) }.getOrNull()
        if (asUuid != null) {
            val hit = candidates.firstOrNull { it.uuid == asUuid }
            Log.action("target: uuid match -> ${hit?.name?.string ?: "none"}")
            return hit
        }

        // 3) 实体注册名精确匹配（带命名空间）
        if (q.contains(':')) {
            val rl = ResourceLocation.tryParse(q)
            if (rl != null) {
                val type = ForgeRegistries.ENTITY_TYPES.getValue(rl)
                if (type != null) {
                    val hit = candidates
                        .filter { it.type == type }
                        .minByOrNull { it.distanceToSqr(self) }
                    Log.action(
                        "target: type=$rl -> ${hit?.name?.string ?: "none"}"
                    )
                    return hit
                }
            }
        }

        // 4) 显示名 / 玩家名精确匹配（不区分大小写）
        candidates.firstOrNull {
            it.name.string.equals(q, ignoreCase = true)
        }?.let {
            Log.action("target: display name exact -> ${it.name.string}")
            return it
        }
        candidates.filterIsInstance<Player>().firstOrNull {
            it.gameProfile.name.equals(q, ignoreCase = true)
        }?.let {
            Log.action("target: player name exact -> ${it.gameProfile.name}")
            return it
        }

        // 5) 不带命名空间的注册名精确匹配
        val shortMatches = candidates.filter {
            val id = ForgeRegistries.ENTITY_TYPES.getKey(it.type)?.path ?: return@filter false
            id.equals(q, ignoreCase = true)
        }
        if (shortMatches.isNotEmpty()) {
            val hit = shortMatches.minByOrNull { it.distanceToSqr(self) }
            Log.action(
                "target: short id '$q' matched ${shortMatches.size}, nearest=${hit?.name?.string}"
            )
            return hit
        }

        // 6) 不猜。没有精确命中就是没找到。
        Log.action("target: no match for '$q' (no fuzzy fallback)")
        return null
    }

    /** 便捷：实体 id（调试用）。 */
    fun describe(entity: Entity): String {
        val id = ForgeRegistries.ENTITY_TYPES.getKey(entity.type)
        return "${id ?: "?"} '${entity.name.string}'"
    }
}
