package dev.bosomfriend

import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.identity.IdentitySavedData
import dev.bosomfriend.registry.ModEntities
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.server.ServerStartedEvent
import thedarkcolour.kotlinforforge.forge.FORGE_BUS

/**
 * 生成策略（用户决策）：
 * - **仅世界创建时自动生成**，不提供任何 summon 命令；
 * - **模组是后来加入的**：检测到世界还没有挚友实体时，**自动补一次生成**；
 * - **每个世界只允许存在一个挚友实体**：跨维度去重，重复的直接移除。
 *
 * 放置方式与原版玩家出入世界一致：落点由
 * `PlayerRespawnLogic.getSpawnPosInChunk` 在世界出生区块内求出，
 * 再做一次 `addFreshEntity`。不做半径随机搜索，不跟随玩家。
 */
object SpawnService {

    init {
        FORGE_BUS.addListener<net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent> { event ->
            val player = event.entity as? ServerPlayer ?: return@addListener
            val server = player.server ?: return@addListener
            BosomFriend.LOGGER.info("[bosom_friend] player login ${player.gameProfile.name} -> ensure friend spawn")
            ensureSpawn(server)
        }
        FORGE_BUS.addListener<ServerStartedEvent> { event ->
            BosomFriend.LOGGER.info("[bosom_friend] server started -> ensure friend spawn")
            ensureSpawn(event.server)
        }
        // 死亡：用 Forge 标准事件，不轮询 tick
        FORGE_BUS.addListener<net.minecraftforge.event.entity.living.LivingDeathEvent> { event ->
            val friend = event.entity as? dev.bosomfriend.entity.FriendEntity
                ?: return@addListener
            val server = friend.server
            if (server != null) {
                handleDeath(server, friend, event.source)
            }
        }
        // 召唤拦截：世界只允许一只挚友。
        // 用户实测 /summon bosom_friend:friend 能造出多只，而 ensureSpawn 的去重
        // 只在登录/启动时跑，挡不住手动召唤。这里在实体加入世界时就拒绝。
        FORGE_BUS.addListener<net.minecraftforge.event.entity.EntityJoinLevelEvent> { event ->
            if (event.level.isClientSide) return@addListener
            val entity = event.entity as? dev.bosomfriend.entity.FriendEntity ?: return@addListener
            val level = event.level as? ServerLevel ?: return@addListener
            val server = level.server
            // 统计除自己以外的存活挚友
            val others = server.allLevels.flatMap { lv ->
                lv.allEntities.filterIsInstance<dev.bosomfriend.entity.FriendEntity>()
                    .filter { it !== entity && it.isAlive }
            }
            if (others.isNotEmpty()) {
                Log.action(
                    "spawn: rejected extra friend ${entity.uuid} " +
                            "(existing=${others.size}, one per world)"
                )
                entity.discard()
                event.isCanceled = true
                return@addListener
            }
            // 唯一的一只：确保它是持久实体，不会被原版 despawn
            entity.setPersistenceRequired()
            Log.action("spawn: accepted friend ${entity.uuid} at ${entity.blockPosition()}")
        }

        // 身份解析完成后，再触发一次生成检查（避免生成时身份还没解析完）
        dev.bosomfriend.identity.WorldIdentityService.onResolved { server ->
            BosomFriend.LOGGER.info("[bosom_friend] identity resolved -> re-check spawn")
            ensureSpawn(server)
        }
        BosomFriend.LOGGER.info("[bosom_friend] spawn service registered on FORGE_BUS")
    }

    /**
     * 世界创建/加载后调用：
     * 1. 已有实体 → 只同步身份，不重复生成；
     * 2. 没有实体 → 在最近的在线玩家附近生成一只（没有玩家就用世界出生点）。
     */
    fun ensureSpawn(server: MinecraftServer) {
        val overworld = server.overworld()
        if (overworld == null) {
            Log.action("spawn check: overworld not ready, skipped")
            return
        }

        cleanupDead(server)
        val existing = countAll(server)
        Log.action("spawn check: existing=$existing")

        if (existing > 0) {
            // 已有实体：如果身份刚解析完且名字变了，更新名字（不重新生成）
            val identity = IdentitySavedData.get(server)
            if (identity.resolved && identity.name != dev.bosomfriend.identity.IdentityResolver.FALLBACK_NAME) {
                Log.action("spawn: identity resolved late, updating name to ${identity.name}")
                for (level in server.allLevels) {
                    for (entity in level.allEntities) {
                        if (entity is FriendEntity) {
                            entity.assignIdentity(identity.name)
                        }
                    }
                }
                for (p in server.playerList.players) {
                    dev.bosomfriend.net.IdentitySync.sendTo(p, identity)
                }
            }
            dedupe(server)
            // 身份可能在玩家已进服后才解析完成：加入提示只能在这里发一次，
            // 而不是随每次 ensureSpawn 重播。
            // 与原版 PlayerList.placeNewPlayer 完全一致：translatable + withStyle(YELLOW)
            if (joinAnnounced.add(identity.name)) {
                server.playerList.broadcastSystemMessage(
                    Component.translatable("multiplayer.player.joined", identity.name)
                        .withStyle(net.minecraft.ChatFormatting.YELLOW),
                    false
                )
            }
            syncIdentityToExisting(server)
            return
        }

        // 与原版玩家一致：出生/重生都在世界出生点，不在玩家脚下随机取点。
        val anchor = vanillaRespawnPos(overworld) ?: overworld.sharedSpawnPos
        val dimType = overworld.dimensionType()
        Log.action(
            "spawn anchor=world spawn $anchor " +
                    "in ${overworld.dimension().location()} " +
                    "(type=${dimType.toString().take(50)} minY=${overworld.minBuildHeight} maxY=${overworld.maxBuildHeight})"
        )

        val entity = spawnAt(overworld, anchor)
        if (entity == null) {
            Log.action("spawn failed at $anchor")
            return
        }

        entity.setPersistenceRequired()
        val identity = IdentitySavedData.get(server)
        entity.assignIdentity(identity.name)
        Log.action(
            "spawn ok: name=${identity.name} uuid=${entity.uuid} pos=${entity.blockPosition()} " +
                    "fallback=${identity.fallback} skin=${identity.skinUrl ?: "-"}"
        )

        // 使用原版玩家入世界的翻译键与样式（translatable + YELLOW），不手工拼颜色。
        if (joinAnnounced.add(identity.name)) {
            server.playerList.broadcastSystemMessage(
                Component.translatable("multiplayer.player.joined", identity.name)
                    .withStyle(net.minecraft.ChatFormatting.YELLOW),
                false
            )
        }
        for (p in server.playerList.players) dev.bosomfriend.net.IdentitySync.sendTo(p, identity)
    }

    /**
     * 重生位置：与玩家同一套原版逻辑。
     *
     * 玩家重生的字节码路径（`PlayerList.respawn`）是：
     *   1. `Player.findRespawnPositionAndUseSpawnBlock(level, respawnPos, angle, forced, consume)`
     *      —— 有床/重生锚就用它，被挡住或被消耗则返回 empty；
     *   2. 返回 empty 时回退到**主世界世界出生点**。
     *
     * 挚友没有床，所以它的行为等价于「从未睡过床的玩家」：永远回世界出生点。
     * 落点用 `PlayerRespawnLogic.getSpawnPosInChunk` 在出生区块内求安全格，
     * 这是原版自己用来安置重生的算法，保证有解，不需要重试循环。
     */
    private fun vanillaRespawnPos(overworld: ServerLevel): BlockPos? {
        val spawn = overworld.sharedSpawnPos
        val chunkPos = net.minecraft.world.level.ChunkPos(spawn)
        runCatching {
            // 强制加载出生区块，否则读不到方块
            overworld.getChunk(chunkPos.x, chunkPos.z)
        }
        val pos = runCatching {
            net.minecraft.server.level.PlayerRespawnLogic.getSpawnPosInChunk(overworld, chunkPos)
        }.getOrNull()
        if (pos != null) {
            Log.action("respawn pos: vanilla getSpawnPosInChunk -> $pos (world spawn=$spawn)")
            return pos
        }
        Log.action("respawn pos: getSpawnPosInChunk returned null, falling back to world spawn $spawn")
        return spawn
    }

    /** 在指定坐标生成一只挚友实体（原版 addFreshEntity，不做半径搜索）。 */
    private fun spawnAt(level: ServerLevel, pos: BlockPos): FriendEntity? {
        return try {
            val entity = ModEntities.FRIEND.get().create(level) ?: run {
                Log.action("spawn: entity type create returned null")
                return null
            }
            entity.moveTo(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, 0f, 0f)
            if (!level.noCollision(entity)) {
                Log.action("spawn: position $pos has collision, using as-is (vanilla also places here)")
            }
            if (!level.addFreshEntity(entity)) {
                Log.action("spawn: addFreshEntity refused at $pos")
                return null
            }
            Log.action("spawn: placed ${entity.uuid} at ${entity.blockPosition()}")
            entity
        } catch (t: Throwable) {
            Log.action("spawn exception: ${t.javaClass.simpleName} ${t.message}")
            null
        }
    }

    private const val RESPAWN_DELAY_TICKS = 1

    /** 同一个 UUID 的重复死亡事件只投递一次重生。 */
    private val respawning = java.util.concurrent.ConcurrentHashMap.newKeySet<java.util.UUID>()

    /** 身份解析后的名字只发一次入世界提示。 */
    private val joinAnnounced = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 由 LivingDeathEvent 感知死亡，再交给原版 TickTask 跨帧。
     * 不取消死亡、不枚举武器、不轮询实体。
     *
     * 实测模组武器可在一次击杀中多次触发同一 UUID 的死亡事件。
     * 这里按 UUID 保证只投递一个任务，执行时再检查世界是否已有存活挚友。
     */
    private fun handleDeath(
        server: MinecraftServer,
        friend: dev.bosomfriend.entity.FriendEntity,
        source: net.minecraft.world.damagesource.DamageSource
    ) {
        val deadId = friend.uuid
        val cause = source.msgId
        val identity = IdentitySavedData.get(server)
        val name = friend.identityName
        if (!respawning.add(deadId)) {
            Log.action("death: duplicate event ignored uuid=$deadId cause=$cause alive=${friend.isAlive}")
            return
        }
        Log.action(
            "death: accepted uuid=$deadId name=$name cause=$cause " +
                    "attacker=${source.entity?.name?.string ?: "-"} tick=${server.tickCount}"
        )
        // 玩家死亡消息的原文直接来自 CombatTracker；不能手工拼「死了（generic）」，
        // 也不能用 §e 把它染黄。模组伤害类型由其原版翻译键决定。
        server.playerList.broadcastSystemMessage(friend.combatTracker.deathMessage, false)

        val due = server.tickCount + RESPAWN_DELAY_TICKS
        server.tell(net.minecraft.server.TickTask(due) {
            Log.action("respawn: task fired uuid=$deadId (due=$due now=${server.tickCount})")
            doRespawn(server, identity, deadId)
        })
        Log.action("respawn: scheduled uuid=$deadId due=$due for ${identity.name}")
    }

    /** 在主线程 TickTask 回调中重生；重复任务只能做去重/同步，不能再生成。 */
    private fun doRespawn(
        server: MinecraftServer,
        identity: IdentitySavedData,
        deadId: java.util.UUID
    ) {
        val overworld = server.overworld()
        if (overworld == null) {
            Log.action("respawn failed: overworld not ready")
            return
        }
        // 原版 TickTask 可能在同一 tick 先跑，旧实体尚未移除。不能把它
        // 误认作存活的新挚友而取消重生，也不能为别的存活实体再生成。
        val survivors = server.allLevels.flatMap { level ->
            level.allEntities.filterIsInstance<FriendEntity>()
                .filter { it.isAlive && it.uuid != deadId }
        }
        if (survivors.isNotEmpty()) {
            Log.action("respawn: existing=${survivors.size}, skip new entity")
            dedupe(server)
            return
        }
        // 落点与原版玩家重生一致：世界出生点（挚友没有床，等价于从未睡过床的玩家）。
        val anchor = vanillaRespawnPos(overworld) ?: overworld.sharedSpawnPos
        val entity = spawnAt(overworld, anchor)
        if (entity == null) {
            Log.action("respawn failed at $anchor (will retry on next death event)")
            return
        }
        entity.setPersistenceRequired()
        entity.assignIdentity(identity.name)
        Log.action("respawn ok: ${identity.name} at ${entity.blockPosition()}")
        // 原版玩家重进世界没有「重生了」广播，此处只同步身份。
        for (p in server.playerList.players) {
            dev.bosomfriend.net.IdentitySync.sendTo(p, identity)
        }
    }

    /** 跨维度计数（只算活着的）。 */
    fun countAll(server: MinecraftServer): Int {
        var n = 0
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity && entity.isAlive) n++
            }
        }
        return n
    }

    /** 清理已死亡但仍在世界里的挚友，避免计数虚高。 */
    private fun cleanupDead(server: MinecraftServer) {
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity && !entity.isAlive) {
                    entity.discard()
                }
            }
        }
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
        Log.action("dedupe: keep ${keep.uuid} (tickCount=${keep.tickCount}), removing ${all.size - 1}")
        for (entity in all.drop(1)) {
            Log.action("  remove duplicate uuid=${entity.uuid} tickCount=${entity.tickCount}")
            entity.discard()
        }
    }

    /** 已有实体：同步身份名 + 皮肤信息给所有在线玩家。 */
    private fun syncIdentityToExisting(server: MinecraftServer) {
        val identity = IdentitySavedData.get(server)
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity) entity.assignIdentity(identity.name)
            }
        }
        for (player in server.playerList.players) {
            dev.bosomfriend.net.IdentitySync.sendTo(player, identity)
        }
    }
}
