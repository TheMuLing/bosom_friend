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

    /** 命令队列：决策超过 40 tick（2 秒）即过期。 */
    val commandQueue: CommandQueue = CommandQueue(
        maxAgeTicks = 40L,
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

        // 1. 接收后台 LLM 已完成的决策（线程安全队列），并交给主线程消费队列
        val arrived = dev.bosomfriend.think.ChatService.drainDecisions(uuid.toString())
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
                dev.bosomfriend.think.ChatService.onWhisper(this, player, w.text)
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
        dev.bosomfriend.think.ChatService.currentFriendName = identityName
        (level as? ServerLevel)?.let {
            dev.bosomfriend.think.ChatService.deliverReplies(it)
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
