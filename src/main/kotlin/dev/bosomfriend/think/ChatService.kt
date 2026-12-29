package dev.bosomfriend.think

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.bosomfriend.Log
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.core.WorldSnapshot
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 对话与决策编排（HDR 的审慎层入口）。
 *
 * 线程纪律（这是本类最重要的部分）：
 * - `onWhisper` / `onPublicChat` 在**主线程**被调用：只读世界、写收件箱、留痕；
 * - 真正联网在 `LlmClient` 的独立线程；回调里**不碰任何 MC 对象**，
 *   只做「决策入队 + 回执入队」；
 * - 回执（台词）由实体主线程 tick 里取出再发给玩家。
 *
 * 这样即便网关卡 90 秒，也不会卡住世界 tick。
 */
object ChatService {

    private val gson = Gson()
    private val turnSeq = AtomicLong(0)

    @Volatile
    private var client: LlmClient? = null

    /** 每位玩家的原始对话历史（协议原生消息，不做正则/二次解释）。 */
    private val history = ConcurrentHashMap<String, java.util.ArrayDeque<JsonObject>>()

    /** 正在处理中的玩家：同一人同时只跑一轮，避免请求堆积。 */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** 待主线程发出的回执。 */
    private val outbox = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<Reply>>()

    data class Reply(val player: String, val text: String, val turnId: Long)

    // ------------------------------------------------------------------ 客户端

    private fun ensureClient(): LlmClient? {
        client?.let { return it }
        val key = ThinkConfig.apiKey().trim()
        if (key.isEmpty()) {
            Log.action("think: apiKey empty -> no network calls (offline mode)")
            return null
        }
        val c = LlmClient(ThinkConfig.apiUrl(), key, ThinkConfig.model())
        client = c
        Log.action("think: client created url=${ThinkConfig.apiUrl()} model=${ThinkConfig.model()}")
        return c
    }

    fun resetClient() {
        client?.shutdown()
        client = null
    }

    // ------------------------------------------------------------------ 入口

    /**
     * 私聊入口（`/w <名字> <内容>`）。主线程调用。
     * [friend] 必须是当前已加载的实体，否则没有快照可发。
     */
    fun onWhisper(friend: FriendEntity, sender: ServerPlayer, text: String) {
        val name = sender.gameProfile.name
        Log.action("think: whisper from $name -> ${friend.identityName} (${text.length} chars)")
        startTurn(friend, sender, text, private = true)
    }

    /** 公屏聊天入口。只有提到挚友名字才触发（可配）。主线程调用。 */
    fun onPublicChat(friend: FriendEntity, sender: ServerPlayer, text: String) {
        val name = sender.gameProfile.name
        val required = ThinkConfig.requireMention()
        val mentioned = text.contains(friend.identityName, ignoreCase = true)
        Log.action(
            "think: public chat from $name (${text.length} chars) " +
                    "mentioned=$mentioned requireMention=$required"
        )
        if (required && !mentioned) {
            Log.debug("think: ignore public chat (not mentioned)")
            return
        }
        startTurn(friend, sender, text, private = false)
    }

    // ------------------------------------------------------------------ 一轮

    private fun startTurn(
        friend: FriendEntity,
        sender: ServerPlayer,
        text: String,
        private: Boolean
    ) {
        val playerName = sender.gameProfile.name
        // 不丢弃任何消息：同一玩家已有一轮在跑时，本条排进该玩家的队列，
        // 等上一轮结束后按到达顺序继续（用户明确要求「攒起来」）。
        val pending = queueFor(playerName)
        if (pending.isNotEmpty() || inFlight.contains(playerName)) {
            // 入队时就在主线程抓快照：排队轮次执行时在 LLM 线程，
            // 那里不能读世界，早先版本因此只能给 "{}"，模型从第二句起完全失明。
            val snapshotJson = runCatching {
                val snap = dev.bosomfriend.sense.SnapshotBuilder.buildForTurn(friend)
                val compact = compactSnapshot(snap)
                Log.action("think: queued message snapshot captured (${compact.length} chars)")
                compact
            }.getOrElse {
                Log.action("think: queued snapshot failed ${it.javaClass.simpleName}: ${it.message}")
                null
            }
            pending.add(
                QueuedMessage(
                    text, private, friend.uuid.toString(), friend.identityName,
                    snapshotJson, friend.identityName
                )
            )
            Log.action(
                "think: queued message from $playerName (queue=${pending.size + 1}) " +
                        "waiting for previous turn"
            )
            return
        }
        runTurn(friend, sender, text, private)
    }

    /** 一次排队中的玩家消息。 */
    private data class QueuedMessage(
        val text: String,
        val private: Boolean,
        val friendUuid: String,
        val friendName: String,
        /** 入队时抓的快照（已裁剪）；null 表示抓取失败。 */
        val snapshotJson: String? = null,
        val nameAtQueue: String = friendName
    )

    private val playerQueues = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<QueuedMessage>>()

    private fun queueFor(playerName: String) =
        playerQueues.computeIfAbsent(playerName) { java.util.concurrent.ConcurrentLinkedQueue() }

    /** 一轮结束后，接着处理该玩家排队的下一条。必须在 LLM 线程调用。 */
    private fun drainNextQueued(playerName: String) {
        val q = playerQueues[playerName] ?: return
        val next = q.poll() ?: run {
            playerQueues.remove(playerName, q)
            return
        }
        val remaining = q.size
        Log.action("think: dequeued message from $playerName (remaining=$remaining)")
        // 这里没有 ServerPlayer 引用（LLM 线程不能碰世界对象），
        // 只把文本重新投递成一轮「后台处理」；玩家名已在前面记录。
        submitQueuedTurn(playerName, next)
    }

    /** 排队消息的后台执行：不读世界快照，只复用已有身份与历史。 */
    private fun submitQueuedTurn(playerName: String, msg: QueuedMessage) {
        val c = ensureClient() ?: run {
            Log.action("think: queued turn dropped, no client")
            return
        }
        val turn = turnSeq.incrementAndGet()
        turnOwners[turn] = msg.friendUuid
        lastTriggerPlayer[msg.friendUuid] = playerName
        if (!inFlight.add(playerName)) {
            Log.action("think#$turn: requeue, $playerName busy")
            queueFor(playerName).add(msg)
            return
        }
        val trigger = if (msg.private) {
            "The player $playerName whispered to you privately: ${msg.text}"
        } else {
            "The player $playerName said in public chat: ${msg.text}"
        }
        val system = SystemPrompt.build(msg.friendName)
        val tools = ToolSchemas.all()
        val maxTokens = ThinkConfig.maxTokens()
        val temperature = ThinkConfig.temperature()
        Log.action("think#$turn: start queued player=$playerName private=${msg.private}")

        c.askAsyncPrepare {
            try {
                val snap = msg.snapshotJson
                if (snap == null) {
                    Log.action("think#$turn: queued turn has no snapshot (capture failed at queue time)")
                }
                val user = SystemPrompt.userMessage(trigger, snap ?: "{}")
                val messages = buildMessages(playerName, system, user)
                val req = LlmClient.Request(
                    system = system,
                    user = user,
                    tools = tools,
                    messages = messages,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    tag = "think#$turn"
                )
                val reply = c.ask(req)
                handleReply(reply, playerName, msg.friendUuid, msg.friendName, 0L, turn, user)
            } catch (t: Throwable) {
                Log.action("think#$turn: queued turn failed ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                inFlight.remove(playerName)
                drainNextQueued(playerName)
            }
        }
    }

    /** 真正执行一轮（主线程入口调用，且该玩家当前空闲）。 */
    private fun runTurn(
        friend: FriendEntity,
        sender: ServerPlayer,
        text: String,
        private: Boolean
    ) {
        val turn = turnSeq.incrementAndGet()
        val playerName = sender.gameProfile.name
        turnOwners[turn] = friend.uuid.toString()
        // 记录触发者，reply 工具据此确定收件人
        lastTriggerPlayer[friend.uuid.toString()] = playerName
        val c = ensureClient()
        if (c == null) {
            Log.action("think#$turn: skipped, no client (offline mode)")
            drainNextQueued(playerName)
            return
        }
        if (!inFlight.add(playerName)) {
            // 极小概率的竞态：重新排队而不是丢弃
            queueFor(playerName).add(
                QueuedMessage(text, private, friend.uuid.toString(), friend.identityName)
            )
            Log.action("think#$turn: race, requeued for $playerName")
            return
        }

        // 主线程读快照：这是**唯一**允许读世界对象的地方。
        // 序列化/压缩是 CPU 工作，挪到后台线程做，避免每轮对话都在主线程跑 Gson。
        val snapshot = dev.bosomfriend.sense.SnapshotBuilder.buildForTurn(friend)
        val baseTick = snapshot.worldTick
        val trigger = if (private) {
            "The player $playerName whispered to you privately: $text"
        } else {
            "The player $playerName said in public chat: $text"
        }
        val system = SystemPrompt.build(friend.identityName)
        val tools = ToolSchemas.all()
        val friendUuid = friend.uuid.toString()
        val friendName = friend.identityName
        val maxTokens = ThinkConfig.maxTokens()
        val temperature = ThinkConfig.temperature()
        Log.action(
            "think#$turn: start player=$playerName private=$private baseTick=$baseTick"
        )

        // 离开主线程：从这里开始不再接触任何 MC 对象
        c.askAsyncPrepare {
            // 在 LLM 线程里做快照裁剪 + 历史拼装（纯数据结构操作，无线程安全问题）
            val compact = compactSnapshot(snapshot)
            val user = SystemPrompt.userMessage(trigger, compact)
            val messages = buildMessages(playerName, system, user)
            Log.action("think#$turn: snapshotChars=${compact.length}")
            val req = LlmClient.Request(
                system = system,
                user = user,
                tools = tools,
                messages = messages,
                maxTokens = maxTokens,
                temperature = temperature,
                tag = "think#$turn"
            )
            val reply = c.ask(req)
            try {
                handleReply(reply, playerName, friendUuid, friendName, baseTick, turn, user)
            } finally {
                inFlight.remove(playerName)
                // 本轮结束，接着处理该玩家排队的下一条（不丢消息）
                drainNextQueued(playerName)
            }
        }
    }

    /** LLM 线程回调：只做数据结构工作，绝不碰 MC 世界对象。 */
    private fun handleReply(
        reply: LlmClient.Reply?,
        playerName: String,
        friendUuid: String,
        friendName: String,
        baseTick: Long,
        turn: Long,
        userMessage: String
    ) {
        if (reply == null) {
            Log.action("think#$turn: no reply from gateway (player=$playerName, see request log)")
            return
        }
        if (cancelled.contains(turn)) {
            reportDropped(
                Decision("think-$turn", baseTick, reply.content, reply.calls, isRemoved = true),
                "entity_removed",
                playerName
            )
            return
        }
        // 原始消息进历史（协议原生，不拼字符串伪造）
        appendHistory(playerName, "user", userMessage)
        appendHistoryRaw(playerName, reply.rawMessage)
        Log.action(
            "think#$turn: history for $playerName = ${history[playerName]?.size ?: 0} messages"
        )

        // 决策入队：带快照版本，过期由 CommandQueue 丢弃
        val decision = Decision(
            decisionId = "think-$turn",
            baseTick = baseTick,
            intent = reply.content,
            calls = reply.calls
        )
        val queue = pendingDecisions.computeIfAbsent(friendUuid) {
            java.util.concurrent.ConcurrentLinkedQueue()
        }
        queue.add(decision)
        Log.action(
            "think#$turn: decision queued for $friendName uuid=$friendUuid " +
                    "calls=${reply.calls.size} baseTick=$baseTick"
        )

        // content 就是台词。若模型已经用 reply/say 工具说话，就不再重复发一遍。
        val text = reply.content?.trim().orEmpty()
        val spokeViaTool = reply.calls.any { it.name == "say" || it.name == "reply" }
        if (text.isNotEmpty() && !spokeViaTool) {
            enqueueReply(playerName, text, turn)
        } else if (text.isEmpty()) {
            Log.action("think#$turn: empty content (no prose from model)")
        } else {
            Log.action("think#$turn: content suppressed (model used say/reply tool)")
        }
    }

    /** 实体已移除的轮次：后台收到回复时不再投递。 */
    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** 实体被移除时由主线程调用，标记该实体在途轮次作废。 */
    fun cancelTurnsFor(friendUuid: String) {
        turnOwners.forEach { (turn, owner) ->
            if (owner == friendUuid) cancelled.add(turn)
        }
    }

    /** 轮次 → 实体 UUID，供实体移除时作废在途请求。 */
    private val turnOwners = ConcurrentHashMap<Long, String>()

    /** 后台上游已经产出回复，但不能交给实体消费时的记录与玩家反馈。 */
    private fun reportDropped(decision: Decision, reason: String, playerName: String) {
        Log.action(
            "delivery dropped id=${decision.decisionId} player=$playerName reason=$reason " +
                    "baseTick=${decision.baseTick} now=${TickClock.now} " +
                    "delay=${TickClock.now - decision.baseTick} calls=${decision.calls.size}"
        )
        if (reason != "entity_removed") return
        outstandingNotice.compute(playerName) { _, pending ->
            if (pending == null) 1L else pending + 1L
        }
    }

    /** 每位玩家的未送达次数，供实体 tick 用原版系统提示样式告知一次。 */
    private val outstandingNotice = ConcurrentHashMap<String, Long>()

    /** 主线程取走并清空未送达计数；返回是否需要提示玩家。 */
    fun takeOutstandingNotice(playerName: String): Boolean =
        outstandingNotice.remove(playerName) != null

    private val pendingDecisions =
        ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<Decision>>()

    /** 实体主线程 tick 调用：取走后台已完成的决策。 */
    fun drainDecisions(friendUuid: String): List<Decision> {
        val q = pendingDecisions[friendUuid] ?: return emptyList()
        val out = ArrayList<Decision>()
        while (true) {
            val d = q.poll() ?: break
            out.add(d)
        }
        return out
    }

    // ------------------------------------------------------------------ 回执

    private fun enqueueReply(playerName: String, text: String, turn: Long) {
        val q = outbox.computeIfAbsent(playerName) {
            java.util.concurrent.ConcurrentLinkedQueue()
        }
        q.add(Reply(playerName, text, turn))
        Log.action("think#$turn: reply queued to $playerName (${text.length} chars)")
    }

    /** 回执显示用的发送者名（挚友名）。由实体 tick 里设置，避免回查世界对象。 */
    @Volatile
    var currentFriendName: String = dev.bosomfriend.identity.IdentityResolver.FALLBACK_NAME

    /** 主线程把回执发给玩家。玩家离线则丢弃并留痕。 */
    fun deliverReplies(level: ServerLevel) {
        // 空队列直接返回：这是每 tick 调用，绝大多数 tick 没有回执要发
        if (outbox.isEmpty()) return
        // 有回执才遍历；遍历时先移除已空的队列，避免长期累积空桶
        val server = level.server
        val iterator = outbox.entries.iterator()
        while (iterator.hasNext()) {
            val (playerName, q) = iterator.next()
            if (q.isEmpty()) {
                iterator.remove()
                continue
            }
            val player = server.playerList.getPlayerByName(playerName)
            while (true) {
                val r = q.poll() ?: break
                if (player == null) {
                    Log.action("think#${r.turnId}: player $playerName offline, reply dropped")
                    continue
                }
                player.sendSystemMessage(
                    Component.translatable(
                        "commands.message.display.incoming",
                        Component.literal(currentFriendName),
                        Component.literal(r.text)
                    )
                )
                Log.action("think#${r.turnId}: reply delivered to $playerName")
            }
            if (q.isEmpty()) iterator.remove()
        }
    }

    // ------------------------------------------------------------------ 发言

    /**
     * 执行层调用：把模型通过工具说的话**真正发出去**（主线程）。
     * - `say`：公屏，格式与实体说话一致；
     * - `reply`：只发给本轮触发者（最近一个触发私聊的玩家）。
     *
     * 返回 false 表示没有接收者（例如触发者已离线），执行层会记 `no_recipient`。
     */
    fun sendSpeech(friend: FriendEntity, text: String, tool: String): Boolean {
        val level = friend.level as? ServerLevel ?: return false
        if (tool == "say") {
            val message = Component.literal("<${friend.identityName}> $text")
            level.server.playerList.broadcastSystemMessage(message, false)
            Log.action("speech[say] ${friend.identityName}: $text")
            return true
        }
        // reply：发给最近触发者
        val target = lastTriggerPlayer[friend.uuid.toString()] ?: return false
        val player = level.server.playerList.getPlayerByName(target)
        if (player == null) {
            Log.action("speech[reply] target $target offline")
            return false
        }
        player.sendSystemMessage(
            Component.translatable(
                "commands.message.display.incoming",
                Component.literal(friend.identityName),
                Component.literal(text)
            )
        )
        Log.action("speech[reply] ${friend.identityName} -> $target: $text")
        return true
    }

    /** 记录「本轮是谁触发的」，供 reply 工具确定收件人。 */
    private val lastTriggerPlayer = ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------------ 历史

    private fun buildMessages(playerName: String, system: String, user: String): JsonArray {
        val arr = JsonArray()
        arr.add(JsonObject().apply {
            addProperty("role", "system")
            addProperty("content", system)
        })
        val h = history[playerName]
        if (h != null) {
            synchronized(h) {
                h.forEach { arr.add(it.deepCopy()) }
            }
        }
        // 当前这条不进历史，避免重复
        arr.add(JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", user)
        })
        Log.debug("think: messages for $playerName = ${arr.size()} (incl system + current)")
        return arr
    }

    private fun appendHistory(playerName: String, role: String, content: String) {
        val h = history.computeIfAbsent(playerName) { java.util.ArrayDeque() }
        synchronized(h) {
            h.addLast(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", content)
            })
            trimHistory(h)
        }
    }

    private fun appendHistoryRaw(playerName: String, message: JsonObject) {
        val h = history.computeIfAbsent(playerName) { java.util.ArrayDeque() }
        synchronized(h) {
            h.addLast(message.deepCopy())
            trimHistory(h)
        }
    }

    private fun trimHistory(h: java.util.ArrayDeque<JsonObject>) {
        val max = ThinkConfig.maxHistory()
        while (max > 0 && h.size > max * 2) {
            h.removeFirst()
        }
    }

    // ------------------------------------------------------------------ 快照裁剪

    /**
     * 快照可能很大（半径 6 的方块采样有上千条）。全部塞给模型既浪费 token
     * 又稀释注意力。这里只做**机械裁剪**，不加任何语义判断：
     * - 方块按类型聚合计数（"63× minecraft:stone"），不保留逐坐标；
     * - 附近实体保留最近 8 个；
     * - 自身状态、装备、效果、玩家完整保留。
     */
    fun compactSnapshot(snapshot: WorldSnapshot): String {
        val root = snapshot.toPromptJson().asJsonObject
        val blocks = root.getAsJsonArray("blocks")
        if (blocks != null) {
            val counts = LinkedHashMap<String, Int>()
            for (el in blocks) {
                if (!el.isJsonObject) continue
                // 序列化层把方块 id 放在 "block" 字段（见 WorldSnapshotJson.block），
                // 之前读 "blockId" 会全部落到 unknown，导致模型只能看到 unknown 计数。
                val obj = el.asJsonObject
                val id = obj.get("block")?.asString
                    ?: obj.get("blockId")?.asString
                    ?: "unknown"
                counts[id] = (counts[id] ?: 0) + 1
            }
            val summary = JsonObject()
            counts.entries.sortedByDescending { it.value }.forEach { (id, n) ->
                summary.addProperty(id, n)
            }
            root.add("blocksSummary", summary)
            root.remove("blocks")
        }
        val nearby = root.getAsJsonArray("nearby")
        if (nearby != null && nearby.size() > 8) {
            val trimmed = JsonArray()
            for (i in 0 until 8) trimmed.add(nearby[i])
            root.add("nearby", trimmed)
        }
        return gson.toJson(root)
    }
}
