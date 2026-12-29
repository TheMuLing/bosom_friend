package dev.bosomfriend.act

import dev.bosomfriend.Log
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.LivingEntity

/**
 * 反应层：战斗执行。LLM 只决定「打谁」，**怎么打到**由这里按 tick 处理。
 *
 * 这就是 HDR 的分工：
 * - 审慎层（LLM）：`attack(query=..., force=...)`，一次性意图；
 * - 反应层（本类）：每个 tick 判断距离、冷却、视线，决定何时真的挥击。
 *
 * 全部走 Mob 原生能力：
 * - `navigation.moveTo(target, speed)` —— 追击（原版寻路，不自造）；
 * - `self.doHurtTarget(target)` —— **真实伤害结算**，会走装备属性与模组 `Item.hurtEnemy()`；
 * - `self.swing(MAIN_HAND)` —— 真实挥手动画。
 *
 * 因此模组武器（如砧板神剑）的特效由它们自己的代码触发，不需要本模组模仿。
 */
public object CombatTasks {

    private data class Task(
        val targetUuid: java.util.UUID,
        val force: Boolean,
        var lastSwingTick: Long = 0L,
        /** 是否由受击自动触发（被动反击）。 */
        val passive: Boolean = false
    )

    private val active = HashMap<java.util.UUID, Task>()

    /**
     * 被动反击：受击时立即把攻击者登记为目标。
     *
     * 这是**本能层**，不是策略：原始事实是「它刚才打了我」，
     * 立刻回击不需要模型判断，也不该等一轮 LLM。
     * 模型仍可通过 `attack` 覆盖目标，或 `idle` 主动放弃。
     *
     * 只在攻击者是活物、且不是自己时生效。
     */
    fun retaliate(self: FriendEntity, attacker: LivingEntity) {
        if (attacker === self || !attacker.isAlive) return
        val existing = active[self.uuid]
        // 已有主动下达的攻击目标时不打断（模型的判断优先）
        if (existing != null && !existing.passive) {
            Log.action("combat: retaliate skipped, active explicit target")
            return
        }
        active[self.uuid] = Task(attacker.uuid, force = true, passive = true)
        self.target = attacker
        self.isAggressive = true
        Log.action(
            "combat: retaliate against ${TargetResolver.describe(attacker)} " +
                    "(passive, targetHp=${"%.1f".format(attacker.health)})"
        )
    }

    /** 由执行层调用：登记一个攻击意图。 */
    fun engage(self: FriendEntity, target: LivingEntity, force: Boolean) {
        active[self.uuid] = Task(target.uuid, force)
        Log.action("combat: engage ${TargetResolver.describe(target)} force=$force")
    }

    /** 停止战斗（目标死亡、距离过远、被新命令取消）。 */
    fun disengage(self: FriendEntity, reason: String) {
        val removed = active.remove(self.uuid)
        if (removed != null) {
            self.target = null
            self.isAggressive = false
            Log.action("combat: disengage reason=$reason")
        }
    }

    fun isEngaged(self: FriendEntity): Boolean = active.containsKey(self.uuid)

    /**
     * 实体主线程 tick 调用。只做距离/冷却/挥击，不做语义判断。
     *
     * @param now 当前世界 tick（用于冷却）
     */
    fun tick(self: FriendEntity, now: Long) {
        val task = active[self.uuid] ?: return
        val level = self.level as? net.minecraft.server.level.ServerLevel ?: return

        // 目标已不存在或已死亡 → 结束
        val target = level.getEntity(task.targetUuid) as? LivingEntity
        if (target == null || !target.isAlive) {
            Log.action("combat: target gone or dead")
            disengage(self, "target_dead")
            return
        }

        val distanceSqr = self.distanceToSqr(target)
        val distance = kotlin.math.sqrt(distanceSqr)
        // 超出追击范围太远就放弃（避免满地图追）
        if (distance > 64.0) {
            Log.action("combat: target too far (${"%.1f".format(distance)})")
            disengage(self, "target_too_far")
            return
        }

        // 攻击距离：沿用原版近战判定（自身宽度 + 目标宽度 + 余量）
        val reach = 2.0 + self.bbWidth + target.bbWidth
        if (distance > reach) {
            // 追上去。每 20 tick 重算一次路径，避免每 tick 重设导致卡顿
            if (now % 20L == 0L || self.navigation.isDone) {
                self.navigation.moveTo(target, 1.0)
                Log.debug("combat: chase distance=${"%.1f".format(distance)}")
            }
            return
        }

        // 在攻击距离内：停下并挥击（冷却按 tick，攻速后续可由属性决定）
        self.navigation.stop()
        if (now - task.lastSwingTick < ATTACK_COOLDOWN_TICKS) return
        task.lastSwingTick = now

        // 真实伤害结算：走装备属性、暴击、模组 Item.hurtEnemy() 等原版链路
        self.swing(InteractionHand.MAIN_HAND)
        val dealt = self.doHurtTarget(target)
        Log.action(
            "combat: swing target=${target.name.string} dealt=$dealt " +
                    "distance=${"%.2f".format(distance)} " +
                    "targetHp=${"%.1f".format(target.health)}/${"%.1f".format(target.maxHealth)}"
        )
        if (!dealt) {
            // 打不中也是事实（无敌、同队、保护插件等），必须留痕而不是假装命中
            Log.action("combat: doHurtTarget returned false (invulnerable / blocked)")
        }

        // 回灌给模型：攻击是否真的造成伤害。
        // 有些模组实体在 hurt() 里直接 return false（实测
        // the_slumbering_omen:thegodfromafar 屏蔽玩家/箭/药水等来源），
        // 之前 attack 工具无论命中与否都报成功，模型无法得知「打了但没用」。
        dev.bosomfriend.core.EventBus.post(
            dev.bosomfriend.core.WorldEvent(
                dev.bosomfriend.core.WorldEvent.Kind.ATTACKED,
                now,
                linkedMapOf(
                    "target" to target.name.string,
                    "targetType" to (net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES
                        .getKey(target.type)?.toString() ?: "unknown"),
                    "dealt" to dealt.toString(),
                    "distance" to "%.1f".format(distance),
                    "targetHp" to "%.1f".format(target.health),
                    "targetMaxHp" to "%.1f".format(target.maxHealth)
                )
            )
        )
    }

    private const val ATTACK_COOLDOWN_TICKS = 20L
}
