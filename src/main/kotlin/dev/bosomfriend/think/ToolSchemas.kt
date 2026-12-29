package dev.bosomfriend.think

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 工具 schema 注册表。工具名与 `act/CommandExecutor.toolMap` 必须一一对应，
 * 否则模型会调用一个执行层不认识的名字（执行层会记 `unknown_tool`）。
 *
 * 原则：
 * - **不替模型写战术**，只描述「这个工具做什么、参数是什么格式」；
 * - 参数 description 说清「含义 + 单位 + 缺省行为」，不写「在危险时使用」这类策略；
 * - **严格 JSON Schema**（`enum` 必须是数组，不能是字符串；这曾是探针踩过的坑）。
 */
object ToolSchemas {

    /** 当前暴露给模型的全部工具。 */
    private val ALL: JsonArray = JsonArray().apply {
        add(say())
        add(reply())
        add(moveTo())
        add(attack())
        add(equip())
        add(useItem())
        add(interact())
        add(mine())
        add(pickup())
        add(idle())
    }

    /**
     * 工具 schema 是静态的，**每轮请求都重建纯属浪费**（9 个 JsonObject 树）。
     * 这里返回缓存实例；调用方只读、不会修改。
     */
    fun all(): JsonArray = ALL

    private fun fn(
        name: String,
        description: String,
        properties: JsonObject,
        required: List<String>
    ): JsonObject {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
            add("required", JsonArray().apply { required.forEach { add(it) } })
            addProperty("additionalProperties", false)
        }
        return JsonObject().apply {
            addProperty("type", "function")
            add("function", JsonObject().apply {
                addProperty("name", name)
                addProperty("description", description)
                add("parameters", params)
            })
        }
    }

    private fun str(description: String): JsonObject =
        JsonObject().apply {
            addProperty("type", "string")
            addProperty("description", description)
        }

    private fun num(description: String): JsonObject =
        JsonObject().apply {
            addProperty("type", "number")
            addProperty("description", description)
        }

    private fun bool(description: String): JsonObject =
        JsonObject().apply {
            addProperty("type", "boolean")
            addProperty("description", description)
        }

    private fun enumOf(description: String, values: List<String>): JsonObject =
        JsonObject().apply {
            addProperty("type", "string")
            addProperty("description", description)
            add("enum", JsonArray().apply { values.forEach { add(it) } })
        }

    // ------------------------------------------------------------------ 各工具

    /** 公屏发言：所有玩家可见。 */
    private fun say(): JsonObject = fn(
        name = "say",
        description = "Say something in the public chat that every player can read. " +
                "Use for general remarks; for answering one player privately, prefer 'reply'.",
        properties = JsonObject().apply {
            add("text", str("The exact message to send. Any language is allowed."))
        },
        required = listOf("text")
    )

    /** 私聊回复：只对触发这一轮的玩家可见。 */
    private fun reply(): JsonObject = fn(
        name = "reply",
        description = "Send a private message visible only to the player who triggered this turn. " +
                "Use this to answer questions or to talk to that player.",
        properties = JsonObject().apply {
            add("text", str("The exact message to send to that player."))
        },
        required = listOf("text")
    )

    private fun moveTo(): JsonObject = fn(
        name = "move_to",
        description = "Move towards an absolute block position in the current dimension.",
        properties = JsonObject().apply {
            add("x", num("Target X coordinate (block coordinates)."))
            add("y", num("Target Y coordinate (feet level)."))
            add("z", num("Target Z coordinate (block coordinates)."))
        },
        required = listOf("x", "y", "z")
    )

    private fun attack(): JsonObject = fn(
        name = "attack",
        description = "Attack a target entity. The target is resolved from a name, an entity id, " +
                "or a selector-like query.",
        properties = JsonObject().apply {
            add("query", str("Target name, entity id (e.g. 'minecraft:zombie'), or selector."))
            add("force", bool("Set true to attack even if the target is not normally hostile. " +
                    "Only meaningful for deliberately chosen targets."))
        },
        required = listOf("query")
    )

    private fun equip(): JsonObject = fn(
        name = "equip",
        description = "Equip an item from the inventory into a specific slot.",
        properties = JsonObject().apply {
            add("slot", enumOf("Equipment slot to fill.",
                listOf("mainhand", "offhand", "head", "chest", "legs", "feet")))
            add("query", str("Item name or item id to equip (e.g. 'shield', 'minecraft:diamond_sword')."))
        },
        required = listOf("slot", "query")
    )

    private fun useItem(): JsonObject = fn(
        name = "use_item",
        description = "Use or consume an item (eat food, drink, use a tool on a block, etc.).",
        properties = JsonObject().apply {
            add("query", str("Item name or item id to use (e.g. 'bread', 'minecraft:cooked_beef')."))
        },
        required = listOf("query")
    )

    private fun interact(): JsonObject = fn(
        name = "interact",
        description = "Interact with a nearby entity or block (open a container, talk, mount, etc.).",
        properties = JsonObject().apply {
            add("query", str("Name or id of the entity or block to interact with."))
        },
        required = listOf("query")
    )

    private fun mine(): JsonObject = fn(
        name = "mine",
        description = "Mine a block at a position, or a nearby block matching a query.",
        properties = JsonObject().apply {
            add("query", str("Block name or id to mine (e.g. 'coal_ore'). Optional if x/y/z given."))
            add("x", num("Block X coordinate."))
            add("y", num("Block Y coordinate."))
            add("z", num("Block Z coordinate."))
        },
        required = emptyList()
    )

    private fun pickup(): JsonObject = fn(
        name = "pickup",
        description = "Pick up a dropped item. Walks to it if needed, then takes it into the inventory. " +
                "If the inventory is full the item stays on the ground and the result says so.",
        properties = JsonObject().apply {
            add("query", str("Item name or item id to pick up, e.g. 'bread', 'minecraft:iron_ingot'. " +
                    "Optional: omit to pick up the nearest dropped item."))
        },
        required = emptyList()
    )

    private fun idle(): JsonObject = fn(
        name = "idle",
        description = "Do nothing this turn. Use when no action is appropriate.",
        properties = JsonObject(),
        required = emptyList()
    )

    /** 工具名集合，供校验「模型用了执行层不认识的名字」时输出。 */
    val NAMES: Set<String> = setOf(
        "say", "reply", "move_to", "attack", "equip", "use_item", "interact", "mine", "pickup", "idle"
    )
}
