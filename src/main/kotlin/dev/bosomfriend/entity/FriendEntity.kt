package dev.bosomfriend.entity

import dev.bosomfriend.core.CommandQueue
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.core.WorldSnapshot
import dev.bosomfriend.identity.IdentityResolver
import dev.bosomfriend.sense.SnapshotBuilder
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.PathfinderMob
import net.minecraft.world.entity.ai.attributes.AttributeSupplier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.level.Level

/**
 * 挚友实体骨架（Sense / Act 的宿主）。
 *
 * tick 顺序：
 *   1. super.tick()（原版移动/碰撞）
 *   2. 主线程命令队列取一条合法 Decision
 *   3. 每隔 SNAPSHOT_INTERVAL 构建快照
 *
 * **tick 内不做 LLM 调用**，也不做语义判断。快照只读、命令只执行。
 */
class FriendEntity(type: EntityType<FriendEntity>, level: Level) : PathfinderMob(type, level) {

    /** 该实体当前的身份（名字）。服务端构建快照时填充，不持久化皮肤（皮肤走缓存）。 */
    var identityName: String = IdentityResolver.FALLBACK_NAME
        private set

    /** 是否已经解析过身份：同一世界只解析一次。 */
    private var identityResolved: Boolean = false

    /** 有界决策交付队列：已收到回复的决策交给主线程。 */
    val commandQueue: CommandQueue = CommandQueue(
        capacity = 8,
        onRejected = ::onDecisionRejected
    )

    /** 最近一次构建的快照，仅供 Sense 使用。 */
    var lastSnapshot: WorldSnapshot? = null
        private set

    /** 背包：36 格，独立于 Mob 原生装备槽。装备 = 把背包物品放到装备槽。 */
    val inventory: FriendInventory = FriendInventory()

    private var ticksSinceSnapshot = 0

    /**
     * 玩家私聊收件箱。聊天入口**只有聊天框**（含 `/w`），不提供右键/GUI。
     * 主线程只负责入队与留痕；真正的理解由后台 LLM 层消费，不阻塞 tick。
     */
    private val whisperInbox = java.util.concurrent.ConcurrentLinkedQueue<Whisper>()

    data class Whisper(val sender: String, val text: String, val atTick: Long)

    /** 由命令层调用：玩家通过聊天框（`/w <名字> <内容>`）发给挚友。 */
    fun receiveWhisper(sender: String, text: String) {
        whisperInbox.add(Whisper(sender, text, TickClock.now))
        dev.bosomfriend.Log.action(
            "whisper in <- $sender: $text  (inbox=${whisperInbox.size})"
        )
    }

    /** 取走待处理的私聊（后台层消费；主线程不解释语义）。 */
    fun drainWhispers(): List<Whisper> {
        val out = ArrayList<Whisper>(whisperInbox.size)
        while (true) {
            val w = whisperInbox.poll() ?: break
            out.add(w)
        }
        return out
    }

    /** 决策 → 命令展开 + 主线程执行。 */
    val executor: dev.bosomfriend.act.CommandExecutor by lazy {
        dev.bosomfriend.act.CommandExecutor(this)
    }

    override fun tick() {
        super.tick()
        if (level.isClientSide) return

        // 全局时钟由 ServerEvents 在 ServerTickEvent 推进，实体不重复自增
        val worldTick = TickClock.now
        val tickStartNs = System.nanoTime()

        // 0. 移动动画：原版实体走路靠 limbSwing 递增 + yBodyRot 跟随速度方向，
        //    只调 navigation 不改这些量，客户端就只会看到「平移」（无腿/手臂摆动）。
        updateMovementAnimation()

        // 1. 接收后台 LLM 已完成的决策（线程安全队列），并交给主线程消费队列
        val arrived = try {
            dev.bosomfriend.think.ChatService.drainDecisions(uuid.toString())
        } catch (t: Throwable) {
            dev.bosomfriend.Log.action("tick: drainDecisions failed ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
        if (arrived.isNotEmpty()) {
            dev.bosomfriend.Log.action("tick: drained ${arrived.size} decision(s) from think layer")
            for (d in arrived) commandQueue.offer(d)
        }

        // 2. 私聊收件箱：把玩家消息转交给审慎层（联网在后台，不阻塞 tick）
        val whispers = drainWhispers()
        if (whispers.isNotEmpty()) {
            dev.bosomfriend.Log.action("tick: ${whispers.size} whisper(s) to process")
            val serverLevel = level as? ServerLevel
            for (w in whispers) {
                val player = serverLevel?.server?.playerList?.getPlayerByName(w.sender)
                if (player == null) {
                    dev.bosomfriend.Log.action("tick: whisper from offline player ${w.sender}, dropped")
                    continue
                }
                try {
                    dev.bosomfriend.think.ChatService.onWhisper(this, player, w.text)
                } catch (t: Throwable) {
                    // LLM 调用失败（类加载异常、网络错误等）不应导致实体被移除。
                    // 记录原因，让实体继续存活并响应其他命令。
                    dev.bosomfriend.Log.action(
                        "tick: whisper to LLM failed ${t.javaClass.simpleName}: ${t.message}"
                    )
                }
            }
        }

        // 3. 消费一条可执行决策（只在这里验证版本，不再校验内容）
        val next = commandQueue.poll(worldTick)
        if (next != null) {
            executeDecision(next)
        }

        // 3b. 反应层：战斗追击与挥击（LLM 只决定打谁，怎么打到由这里处理）
        dev.bosomfriend.act.CombatTasks.tick(this, worldTick)

        // 4. 回执发送（台词在主线程发出，避免后台线程碰聊天组件）
        try {
            dev.bosomfriend.think.ChatService.currentFriendName = identityName
            (level as? ServerLevel)?.let {
                dev.bosomfriend.think.ChatService.deliverReplies(it)
            }
        } catch (t: Throwable) {
            dev.bosomfriend.Log.action("tick: deliverReplies failed ${t.javaClass.simpleName}: ${t.message}")
        }

        // 5. 按间隔读世界，生成快照（没有语义加工）
        if (++ticksSinceSnapshot >= SNAPSHOT_INTERVAL) {
            ticksSinceSnapshot = 0
            val snapStartNs = System.nanoTime()
            lastSnapshot = SnapshotBuilder.build(this)
            snapshotCostNs = System.nanoTime() - snapStartNs
            val structures = lastSnapshot?.environment?.structures ?: emptyList()
            dev.bosomfriend.Log.debug(
                "snapshot tick=$worldTick nearby=${lastSnapshot?.nearby?.size ?: 0} " +
                        "blocks=${SnapshotBuilder.blockSampleCount}/${SnapshotBuilder.blockReadCount} " +
                        "sectionMiss=${SnapshotBuilder.blockSectionMissCount} " +
                        "structs=${structures.size} " +
                        "costUs=${snapshotCostNs / 1000}"
            )
            // 结构信息很关键（决定模型是否认为自己在村庄），所以用 action 级别留痕一次
            if (structures.isNotEmpty()) {
                val v = structures.firstOrNull { it.isVillage }
                dev.bosomfriend.Log.action(
                    "snapshot: structures=${structures.map { it.id }} " +
                            "village=" + (v?.let { "${it.id} inside=${it.inside} edge=${it.distanceToEdge}" }
                        ?: "none")
                )
            }
        }

        // 6. 性能自检：记录本 tick 总耗时，供游戏内排查
        tickCostNs = System.nanoTime() - tickStartNs
        if (tickCostNs > 2_000_000L) { // >2ms 就值得留痕
            dev.bosomfriend.Log.action(
                "perf: tick cost ${tickCostNs / 1000}us (snapshot ${snapshotCostNs / 1000}us)"
            )
        }
    }

    /**
     * 移动动画：让客户端看到「走路」而不是「平移」。
     *
     * 原版 `LivingEntity` 的行走动画依赖三个量，切到寻路后必须自己维护：
     * - `walkAnimation`（limbSwing）：按水平位移量推进，驱动腿/手臂摆动幅度；
     * - `yBodyRot`：身体朝向，应跟随移动方向而不是永远朝玩家；
     * - `yHeadRot`：头部朝向，本类让头看向最近的玩家（与玩家对视）。
     *
     * 这些只在服务端主线程算，客户端渲染读同步下来的字段。
     */
    private var lastX: Double = 0.0
    private var lastZ: Double = 0.0
    private var lastYRot: Float = 0f

    private fun updateMovementAnimation() {
        // 1.19.2 的行走动画：animationSpeedOld 保存上一 tick 的速度，
        // animationSpeed 是当前速度；模型用两者插值出腿/手臂摆动。
        animationSpeedOld = animationSpeed

        val dx = x - lastX
        val dz = z - lastZ
        val moved = kotlin.math.sqrt(dx * dx + dz * dz)
        val current = moved.toFloat() * 4.0f   // 位移 → 步频，4.0 与原版 walk 量级一致
        animationSpeed += (current - animationSpeed) * 0.4f
        if (animationSpeed < 0.05f) animationSpeed = 0f
        lastX = x
        lastZ = z

        // 有实际位移时，身体朝向转向移动方向；静止时保持当前朝向。
        if (moved > 0.01) {
            val targetYaw = (kotlin.math.atan2(dz, dx) * 180.0 / Math.PI - 90.0).toFloat()
            yBodyRotO = yBodyRot
            yBodyRot = smoothAngle(yBodyRot, targetYaw, 0.35f)
            yRot = yBodyRot
        } else {
            yBodyRotO = yBodyRot
        }
        lastYRot = yRot

        // 头部看向最近的可视玩家（对话时更自然）
        yHeadRotO = yHeadRot
        val nearest = level.players()
            .filter { !it.isSpectator && !it.isInvisible }
            .minByOrNull { it.distanceToSqr(this) }
            ?.takeIf { it.distanceToSqr(this) <= 64.0 }
        if (nearest != null) {
            val headYaw = (kotlin.math.atan2(nearest.z - z, nearest.x - x) * 180.0 / Math.PI - 90.0).toFloat()
            yHeadRot = smoothAngle(yHeadRot, headYaw, 0.45f)
        } else {
            yHeadRot = yBodyRot
        }
        // 攻击时挥手：原版 doHurtTarget 已调用 swing()，这里不重复触发。
    }

    /** 角度插值，处理 ±180 环绕。 */
    private fun smoothAngle(current: Float, target: Float, factor: Float): Float {
        var diff = target - current
        while (diff > 180f) diff -= 360f
        while (diff < -180f) diff += 360f
        return current + diff * factor
    }

    /** 最近一次 tick 耗时（纳秒），供性能排查。 */
    @Volatile
    var tickCostNs: Long = 0L
        private set

    /** 最近一次快照构建耗时（纳秒）。 */
    @Volatile
    var snapshotCostNs: Long = 0L
        private set

    private fun executeDecision(decision: Decision) {
        dev.bosomfriend.Log.action(
            "accept decision ${decision.decisionId} at tick ${TickClock.now} " +
                    "(baseTick=${decision.baseTick}, calls=${decision.calls.size})"
        )
        val commands = executor.expand(decision)
        for (command in commands) {
            executor.execute(command)
        }
    }

    private fun onDecisionRejected(decision: Decision, reason: String) {
        dev.bosomfriend.Log.action(
            "reject decision ${decision.decisionId} reason=$reason " +
                    "(baseTick=${decision.baseTick}, now=${TickClock.now})"
        )
    }

    // ------------------------------------------------------------------ NBT

    override fun die(source: net.minecraft.world.damagesource.DamageSource) {
        dev.bosomfriend.Log.action("entity lifecycle: die called uuid=$uuid alive=$isAlive source=${source.msgId}")
        super.die(source)
    }

    override fun addAdditionalSaveData(tag: CompoundTag) {
        super.addAdditionalSaveData(tag)
        tag.putString("BFIdentityName", identityName)
        tag.putBoolean("BFIdentityResolved", identityResolved)
        inventory.save(tag)
    }

    override fun readAdditionalSaveData(tag: CompoundTag) {
        super.readAdditionalSaveData(tag)
        if (tag.contains("BFIdentityName")) identityName = tag.getString("BFIdentityName")
        if (tag.contains("BFIdentityResolved")) identityResolved = tag.getBoolean("BFIdentityResolved")
        inventory.load(tag)
        refreshDisplayName()
    }

    fun assignIdentity(name: String) {
        identityName = name
        identityResolved = true
        refreshDisplayName()
    }

    private fun refreshDisplayName() {
        customName = Component.literal(identityName)
        isCustomNameVisible = true
    }

    companion object {
        const val SNAPSHOT_INTERVAL = 10

        @JvmStatic
        fun of(type: EntityType<FriendEntity>, level: Level): FriendEntity {
            return FriendEntity(type, level)
        }

        fun createAttributes(): AttributeSupplier.Builder {
            return net.minecraft.world.entity.Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 20.0)
                .add(Attributes.MOVEMENT_SPEED, 0.23)
                .add(Attributes.FOLLOW_RANGE, 48.0)
                .add(Attributes.ATTACK_DAMAGE, 3.0)
        }
    }
}
