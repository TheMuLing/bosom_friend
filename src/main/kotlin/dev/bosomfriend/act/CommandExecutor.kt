package dev.bosomfriend.act

import com.google.gson.JsonElement
import dev.bosomfriend.Log
import dev.bosomfriend.core.Command
import dev.bosomfriend.core.CommandKind
import dev.bosomfriend.core.Decision
import dev.bosomfriend.core.ToolCall
import dev.bosomfriend.core.ToolResult
import dev.bosomfriend.core.TickClock
import dev.bosomfriend.entity.FriendEntity

/**
 * 决策 → 命令展开（离线可测）+ 主线程执行入口。
 *
 * 设计约束：
 * - **tool 名 → CommandKind 的映射是显式表**，未知工具名直接报 `unknown_tool`；
 * - **参数原样保留**，不做“模型可能写错了所以帮我猜一下”的修补；
 * - 执行失败返回结构化 `ToolResult`，**不写中文台词**。
 */
class CommandExecutor(private val self: FriendEntity) {

    /** 工具名 → 命令类型。显式注册，避免靠字符串包含猜测。 */
    private val toolMap: Map<String, CommandKind> = mapOf(
        "move_to" to CommandKind.MOVE_TO,
        "goto" to CommandKind.MOVE_TO,
        "attack" to CommandKind.ATTACK,
        "fight" to CommandKind.ATTACK,
        "interact" to CommandKind.INTERACT,
        "use_item" to CommandKind.USE_ITEM,
        "consume" to CommandKind.USE_ITEM,
        "equip" to CommandKind.EQUIP,
        "store" to CommandKind.STORE,
        "chest" to CommandKind.STORE,
        "mine" to CommandKind.MINE,
        "path" to CommandKind.PATH,
        "travel" to CommandKind.PATH,
        "say" to CommandKind.SPEAK,
        "reply" to CommandKind.SPEAK,
        "pickup" to CommandKind.PICKUP,
        "pick_up" to CommandKind.PICKUP,
        "idle" to CommandKind.IDLE
    )

    /** 把一个 Decision 展开成命令列表；不会调用实体，因此可以离线单测。 */
    fun expand(decision: Decision): List<Command> {
        val out = mutableListOf<Command>()
        Log.action(
            "expand decision ${decision.decisionId} baseTick=${decision.baseTick} " +
                    "calls=${decision.calls.size} intent=${decision.intent?.take(80) ?: "-"}"
        )
        for (call in decision.calls) {
            val kind = toolMap[call.name]
            if (kind == null) {
                Log.action("  skip unknown_tool name=${call.name} id=${call.id}")
                continue
            }
            // 执行层需要知道原始工具名（'say' 与 'reply' 映射到同一 CommandKind，
            // 但发送范围不同），这里以保留字段透传，不改变模型给的参数语义。
            val params = if (call.name == "say" || call.name == "reply") {
                call.arguments + ("__tool" to com.google.gson.JsonPrimitive(call.name))
            } else call.arguments
            // 交付期间不因 baseTick 过期；世界动作在 execute 时读当前位置/目标，
            // 再由导航/目标有效性判定。speak 是收到回复后的表达，不应因延迟静默丢失。
            val expiresAtTick = if (kind == CommandKind.SPEAK) {
                Long.MAX_VALUE
            } else {
                TickClock.now + 20
            }
            val cmd = Command(
                decisionId = decision.decisionId,
                callId = call.id,
                baseTick = TickClock.now,
                kind = kind,
                params = params,
                expiresAtTick = expiresAtTick
            )
            out.add(cmd)
            Log.action("  command kind=$kind callId=${call.id} params=${call.arguments}")
        }
        Log.action("expand done: ${out.size}/${decision.calls.size} commands")
        return out
    }

    /** 主线程执行：只负责分派，不阻塞。每个动作都有结构化结果。 */
    fun execute(command: Command): ToolResult {
        val start = System.nanoTime()
        Log.action(
            "exec kind=${command.kind} callId=${command.callId} " +
                    "decision=${command.decisionId} baseTick=${command.baseTick} " +
                    "now=${TickClock.now} params=${command.params}"
        )

        if (TickClock.now > command.expiresAtTick) {
            Log.action("  rejected stale: expiresAt=${command.expiresAtTick} now=${TickClock.now}")
            return ToolResult.err(command.callId, "stale_command", "now" to TickClock.now)
        }

        return try {
            when (command.kind) {
                CommandKind.MOVE_TO -> doMoveTo(command)
                CommandKind.ATTACK -> doAttack(command)
                CommandKind.INTERACT -> doInteract(command)
                CommandKind.USE_ITEM -> doUseItem(command)
                CommandKind.EQUIP -> doEquip(command)
                CommandKind.STORE -> doStore(command)
                CommandKind.MINE -> doMine(command)
                CommandKind.PATH -> doPath(command)
                CommandKind.SPEAK -> doSpeak(command)
                CommandKind.PICKUP -> doPickup(command)
                CommandKind.IDLE -> doIdle(command)
            }.also {
                val elapsedMs = (System.nanoTime() - start) / 1_000_000
                Log.action(
                    "  result ok=${it.ok} error=${it.error ?: "-"} " +
                            "fields=${it.fields} tookMs=$elapsedMs"
                )
            }
        } catch (t: Throwable) {
            Log.action("  exception ${t.javaClass.simpleName}: ${t.message}")
            ToolResult.err(command.callId, "exception", "detail" to (t.message ?: t.javaClass.name))
        }
    }

    // ------------------------------------------------------------------ 各命令

    private fun doMoveTo(c: Command): ToolResult {
        val target = readVec3(c.params)
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "x/y/z")
        val distanceSqr = self.distanceToSqr(target.x, target.y, target.z)
        val speed = c.params["speed"]?.asDoubleOrNull() ?: 1.0
        Log.action(
            "  move_to target=$target distance=${"%.2f".format(kotlin.math.sqrt(distanceSqr))} speed=$speed"
        )

        // 已经在目标附近就不用走，避免每 tick 重设路径
        if (distanceSqr <= 4.0) {
            self.navigation.stop()
            Log.action("  move_to: already within 2 blocks")
            return ToolResult.ok(c.callId, json("arrived", true))
        }

        // 走 Mob 原生 PathNavigation：这是原版寻路，不自造轮子
        val accepted = self.navigation.moveTo(target.x, target.y, target.z, speed)
        Log.action(
            "  move_to: navigation accepted=$accepted pathNodes=" +
                    (self.navigation.path?.nodeCount ?: 0)
        )
        return if (accepted) {
            ToolResult.ok(
                c.callId,
                json("accepted", true, "nodes", (self.navigation.path?.nodeCount ?: 0))
            )
        } else {
            // 找不到路径是**事实**，必须如实回灌，不能假装开始移动
            ToolResult.err(
                c.callId, "no_path",
                "x" to target.x, "y" to target.y, "z" to target.z
            )
        }
    }

    private fun doAttack(c: Command): ToolResult {
        val query = c.params["query"]?.asStringOrNull()
            ?: c.params["target"]?.asStringOrNull()
        val force = c.params["force"]?.asBooleanOrNull() ?: false
        if (query.isNullOrBlank()) {
            return ToolResult.err(c.callId, "missing_param", "param" to "query")
        }
        Log.action("  attack query=$query force=$force")

        val target = TargetResolver.resolve(self, query)
        if (target == null) {
            Log.action("  attack: no target matched '$query'")
            return ToolResult.err(c.callId, "target_not_found", "query" to query)
        }

        // 友方保护：默认不攻击玩家；force 是模型显式决策时才允许
        val isPlayer = target is net.minecraft.world.entity.player.Player
        if (isPlayer && !force) {
            Log.action("  attack: refused, target is player and force=false")
            return ToolResult.err(
                c.callId, "refused_friendly",
                "target" to target.name.string, "reason" to "player_requires_force"
            )
        }

        self.target = target
        self.isAggressive = true
        // 让导航跟上目标；真正的挥击由 act/CombatTask 在 tick 内按距离触发
        self.navigation.moveTo(target, 1.0)
        dev.bosomfriend.act.CombatTasks.engage(self, target, force)
        Log.action(
            "  attack: engaged ${target.name.string} type=" +
                    (net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES.getKey(target.type))
        )
        return ToolResult.ok(
            c.callId,
            json("target", target.name.string, "force", force)
        )
    }

    private fun doInteract(c: Command): ToolResult {
        Log.action("  interact params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "interact"))
    }

    private fun doUseItem(c: Command): ToolResult {
        val query = c.params["query"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "query")
        Log.action("  use_item query=$query")

        // 优先用手上已有的物品，其次从背包找
        val mainHand = self.mainHandItem
        val index = self.inventory.find(query)
        val stack = when {
            !mainHand.isEmpty && matches(mainHand, query) -> mainHand
            index >= 0 -> self.inventory.get(index)
            else -> null
        }
        if (stack == null) {
            Log.action("  use_item: '$query' not held and not in inventory")
            return ToolResult.err(c.callId, "item_not_available", "query" to query)
        }

        // 食物：走原版 finishUsingItem，饥饿/效果/容器返还都由原版处理
        if (stack.isEdible) {
            val before = stack.count
            val result = stack.finishUsingItem(self.level, self)
            // 吃完后同步回背包/手部，避免「只消耗不结算」
            if (index >= 0) {
                self.inventory.set(index, if (result.isEmpty) net.minecraft.world.item.ItemStack.EMPTY else result)
            }
            Log.action(
                "  use_item: ate ${dev.bosomfriend.entity.FriendInventory.describe(stack)} " +
                        "count $before -> ${result.count}"
            )
            return ToolResult.ok(
                c.callId,
                json("consumed", true, "remaining", result.count)
            )
        }

        // 非食物（工具、武器等）：真正拿起来使用一次，走原版 startUsingItem
        if (index >= 0) {
            // 先把物品放到主手，确保渲染与后续使用一致
            self.inventory.equipTo(self, net.minecraft.world.entity.EquipmentSlot.MAINHAND, index)
        }
        self.startUsingItem(net.minecraft.world.InteractionHand.MAIN_HAND)
        Log.action("  use_item: started using ${dev.bosomfriend.entity.FriendInventory.describe(stack)}")
        return ToolResult.ok(
            c.callId,
            json("using", true, "item", dev.bosomfriend.entity.FriendInventory.describe(stack))
        )
    }

    private fun matches(stack: net.minecraft.world.item.ItemStack, query: String): Boolean {
        val id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.item)?.toString() ?: return false
        return id.equals(query, ignoreCase = true) ||
                id.substringAfter(':').equals(query, ignoreCase = true) ||
                stack.hoverName.string.contains(query, ignoreCase = true)
    }

    private fun doEquip(c: Command): ToolResult {
        val slotName = c.params["slot"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "slot")
        val query = c.params["query"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "query")
        Log.action("  equip slot=$slotName query=$query")

        val slot = when (slotName.lowercase()) {
            "mainhand" -> net.minecraft.world.entity.EquipmentSlot.MAINHAND
            "offhand" -> net.minecraft.world.entity.EquipmentSlot.OFFHAND
            "head" -> net.minecraft.world.entity.EquipmentSlot.HEAD
            "chest" -> net.minecraft.world.entity.EquipmentSlot.CHEST
            "legs" -> net.minecraft.world.entity.EquipmentSlot.LEGS
            "feet" -> net.minecraft.world.entity.EquipmentSlot.FEET
            else -> return ToolResult.err(
                c.callId, "invalid_slot", "slot" to slotName
            )
        }

        // 先找背包；找不到再允许「把身上别的槽挪过来」？——不，保持简单：只从背包装备。
        val index = self.inventory.find(query)
        if (index < 0) {
            val held = self.getItemBySlot(slot)
            Log.action(
                "  equip: '$query' not in inventory (used=${self.inventory.usedSlots()}) " +
                        "current=${dev.bosomfriend.entity.FriendInventory.describe(held)}"
            )
            return ToolResult.err(
                c.callId, "item_not_in_inventory",
                "query" to query, "usedSlots" to self.inventory.usedSlots()
            )
        }

        val stack = self.inventory.get(index)
        Log.action(
            "  equip: found at slot $index -> ${dev.bosomfriend.entity.FriendInventory.describe(stack)}"
        )
        val leftover = self.inventory.equipTo(self, slot, index)
        if (!leftover.isEmpty) {
            // 换下的旧装备背包放不下 → 落地，不假称成功
            self.spawnAtLocation(leftover)
            Log.action("  equip: previous equipment dropped ${leftover.count}")
        }
        val nowHeld = self.getItemBySlot(slot)
        Log.action(
            "  equip: now in $slotName = ${dev.bosomfriend.entity.FriendInventory.describe(nowHeld)}"
        )
        return ToolResult.ok(
            c.callId,
            json(
                "slot", slotName,
                "equipped", dev.bosomfriend.entity.FriendInventory.describe(nowHeld)
            )
        )
    }

    private fun doStore(c: Command): ToolResult {
        Log.action("  store params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "store"))
    }

    private fun doMine(c: Command): ToolResult {
        Log.action("  mine params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "mine"))
    }

    private fun doPath(c: Command): ToolResult {
        Log.action("  path params=${c.params}")
        return ToolResult.ok(c.callId, json("kind", "path"))
    }

    private fun doSpeak(c: Command): ToolResult {
        val text = c.params["text"]?.asStringOrNull()
            ?: c.params["say"]?.asStringOrNull()
            ?: return ToolResult.err(c.callId, "missing_param", "param" to "text")
        // 'reply' 与 'say' 的区别只在于发送范围；两者都必须真的发出去。
        val tool = c.params["__tool"]?.asStringOrNull() ?: "say"
        Log.action("  speak tool=$tool text=$text")
        val sent = dev.bosomfriend.think.ChatService.sendSpeech(self, text, tool)
        return if (sent) {
            ToolResult.ok(c.callId, json("text", text, "scope", tool))
        } else {
            ToolResult.err(c.callId, "no_recipient", "scope" to tool)
        }
    }

    /**
     * 拾取掉落物。
     *
     * 原版实体的拾取是实体自己 tick 里对 `ItemEntity` 做碰撞检测
     * （`Mob.aiStep` → `pickUpItem`）。挚友在玩家附近时通常已能自动捡起，
     * 但掉落物在远处或需要主动去拿时，模型得能表达这个意图。
     *
     * 这里做两件事：
     * 1. 若附近有目标物品，走向它（交给原版寻路，靠近后由原版拾取逻辑完成）；
     * 2. 若已在触及范围内，直接走原版 `take()`。
     */
    private fun doPickup(c: Command): ToolResult {
        val level = self.level as? net.minecraft.server.level.ServerLevel
            ?: return ToolResult.err(c.callId, "not_server_level")
        val query = c.params["query"]?.asStringOrNull()

        val radius = 16.0
        val candidates = level.getEntitiesOfClass(
            net.minecraft.world.entity.item.ItemEntity::class.java,
            self.boundingBox.inflate(radius)
        ).filter { it.isAlive && !it.item.isEmpty }
            .filter { item ->
                query.isNullOrBlank() || runCatching {
                    val names = dev.bosomfriend.sense.NameResolver.itemNames(item.item)
                    names.primary().contains(query, ignoreCase = true) ||
                            names.id.contains(query, ignoreCase = true)
                }.getOrDefault(false)
            }
            .sortedBy { it.distanceToSqr(self) }

        if (candidates.isEmpty()) {
            Log.action("  pickup: no matching item within $radius blocks (query=${query ?: "-"})")
            return ToolResult.err(
                c.callId, "no_item_found",
                "query" to (query ?: "-"), "radius" to radius
            )
        }

        val target = candidates.first()
        val names = dev.bosomfriend.sense.NameResolver.itemNames(target.item)
        val distance = kotlin.math.sqrt(target.distanceToSqr(self))
        Log.action(
            "  pickup: target=${names.primary()} (${names.id}) count=${target.item.count} " +
                    "distance=${"%.1f".format(distance)}"
        )

        // 足够近：直接原版拾取
        if (distance <= 1.5) {
            val stack = target.item.copy()
            val leftover = self.inventory.add(stack)
            if (leftover.isEmpty) {
                target.discard()
                Log.action("  pickup: took ${names.primary()} x${stack.count} into inventory")
                dev.bosomfriend.core.EventBus.post(
                    dev.bosomfriend.core.WorldEvent(
                        dev.bosomfriend.core.WorldEvent.Kind.ITEM_PICKED_UP,
                        dev.bosomfriend.core.TickClock.now,
                        linkedMapOf(
                            "item" to names.primary(),
                            "id" to names.id,
                            "count" to stack.count.toString()
                        )
                    )
                )
                return ToolResult.ok(
                    c.callId,
                    json("item", names.primary(), "id", names.id, "count", stack.count)
                )
            }
            Log.action("  pickup: inventory full, ${leftover.count} left on ground")
            return ToolResult.err(
                c.callId, "inventory_full",
                "item" to names.primary(), "leftover" to leftover.count
            )
        }

        // 还远：走过去，靠近后由原版拾取逻辑收尾
        val accepted = self.navigation.moveTo(target, 1.0)
        Log.action("  pickup: walking to item, navigation accepted=$accepted")
        return if (accepted) {
            ToolResult.ok(
                c.callId,
                json("walking", true, "item", names.primary(), "distance", "%.1f".format(distance))
            )
        } else {
            ToolResult.err(c.callId, "no_path", "item" to names.primary())
        }
    }

    private fun doIdle(c: Command): ToolResult {
        Log.action("  idle")
        return ToolResult.ok(c.callId, json("kind", "idle"))
    }

    // ------------------------------------------------------------------ 参数工具

    private fun readVec3(params: Map<String, JsonElement>): dev.bosomfriend.core.Vec3? {
        val x = params["x"]?.asDoubleOrNull() ?: return null
        val y = params["y"]?.asDoubleOrNull() ?: return null
        val z = params["z"]?.asDoubleOrNull() ?: return null
        return dev.bosomfriend.core.Vec3(x, y, z)
    }

    private fun json(vararg kv: Any): com.google.gson.JsonObject {
        val o = com.google.gson.JsonObject()
        for (i in 0 until kv.size - 1 step 2) {
            val k = kv[i].toString()
            when (val v = kv[i + 1]) {
                is Number -> o.addProperty(k, v)
                is String -> o.addProperty(k, v)
                is Boolean -> o.addProperty(k, v)
                else -> o.addProperty(k, v.toString())
            }
        }
        return o
    }
}

/** JsonElement 的安全取值：类型不对返回 null，不抛异常，不打断主线程。 */
fun JsonElement.asStringOrNull(): String? = try {
    if (isJsonPrimitive && asJsonPrimitive.isString) asString else null
} catch (_: Exception) {
    null
}

fun JsonElement.asDoubleOrNull(): Double? = try {
    if (isJsonPrimitive && asJsonPrimitive.isNumber) asDouble else null
} catch (_: Exception) {
    null
}

fun JsonElement.asBooleanOrNull(): Boolean? = try {
    if (isJsonPrimitive && asJsonPrimitive.isBoolean) asBoolean else null
} catch (_: Exception) {
    null
}
