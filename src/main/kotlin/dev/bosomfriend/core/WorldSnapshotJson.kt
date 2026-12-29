package dev.bosomfriend.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * 快照 → JSON 的唯一出口。刻意只做字段搬运，不生成任何解释性文本。
 * 如果要给模型加“说明”，必须加在系统提示词里，不能混进快照。
 */
internal object WorldSnapshotJson {

    fun encode(s: WorldSnapshot): JsonObject {
        val root = JsonObject()
        root.addProperty("worldTick", s.worldTick)
        root.addProperty("dim", s.dim)
        root.add("self", entity(s.self))
        root.add("owner", s.owner?.let { entity(it) } ?: com.google.gson.JsonNull.INSTANCE)
        root.add("effects", array(s.effects.map { effect(it) }))
        root.add("inventory", array(s.inventory.map { slot(it) }))
        root.add("nearby", array(s.nearby.map { entity(it) }))
        // 远处实体：只有类型/距离/方位，避免为远景付完整状态成本
        root.add("far", array(s.far.map { farEntity(it) }))
        root.add("blocks", array(s.blocksAround.map { block(it) }))
        root.add("environment", environment(s.environment))
        // 事件：发生过的事（受击、死亡、掉落物、成就、公屏）。原始事实，无解释。
        root.add("events", array(s.events.map { event(it) }))
        return root
    }

    private fun event(e: WorldEvent): JsonObject = JsonObject().apply {
        addProperty("kind", e.kind.name.lowercase())
        addProperty("tick", e.tick)
        e.data.forEach { (k, v) -> addProperty(k, v) }
    }

    private fun farEntity(f: FarEntity): JsonObject = JsonObject().apply {
        addProperty("type", f.type)
        addProperty("distance", f.distance)
        addProperty("direction", f.direction)
        add("pos", vec(f.pos))
        if (f.names.isNotEmpty()) {
            add("names", JsonObject().apply {
                f.names.forEach { (k, v) -> addProperty(k, v.toString()) }
            })
        }
    }

    private fun entity(e: EntityState): JsonObject {
        val o = JsonObject()
        o.addProperty("uuid", e.uuid)
        o.addProperty("type", e.type)
        o.addProperty("name", e.name)
        o.add("pos", vec(e.pos))
        o.add("velocity", vec(e.velocity))
        o.addProperty("health", e.health)
        o.addProperty("maxHealth", e.maxHealth)
        o.addProperty("armor", e.armorValue)
        o.addProperty("distance", e.distance)
        o.add("effects", array(e.effects.map { effect(it) }))
        o.add("mainHand", e.mainHand?.let { slot(it) } ?: com.google.gson.JsonNull.INSTANCE)
        o.add("offHand", e.offHand?.let { slot(it) } ?: com.google.gson.JsonNull.INSTANCE)
        val armor = JsonObject()
        e.armorItems.forEach { (k, v) -> armor.add(k, slot(v)) }
        o.add("armorItems", armor)
        o.add("flags", flags(e.flags))
        if (e.names.isNotEmpty()) {
            o.add("names", com.google.gson.JsonObject().apply {
                e.names.forEach { (k, v) -> addProperty(k, v.toString()) }
            })
        }
        return o
    }

    private fun flags(f: EntityFlags): JsonObject = JsonObject().apply {
        addProperty("alive", f.alive)
        addProperty("onGround", f.onGround)
        addProperty("inWater", f.inWater)
        addProperty("invisible", f.invisible)
        addProperty("invulnerable", f.invulnerable)
        addProperty("spectator", f.spectator)
        addProperty("creative", f.creative)
        addProperty("sleeping", f.sleeping)
        addProperty("passenger", f.passenger)
        addProperty("vehicle", f.vehicle)
        addProperty("pose", f.pose)
    }

    private fun effect(e: EffectState): JsonObject = JsonObject().apply {
        addProperty("id", e.id)
        addProperty("amplifier", e.amplifier)
        addProperty("durationTicks", e.durationTicks)
        addProperty("visible", e.visible)
        addProperty("ambient", e.ambient)
    }

    private fun slot(s: ItemSlot): JsonObject = JsonObject().apply {
        addProperty("slot", s.slot)
        addProperty("item", s.itemId)
        addProperty("count", s.count)
        addProperty("damage", s.damage)
        addProperty("maxDamage", s.maxDamage)
        addProperty("name", s.displayName)
        addProperty("nbt", s.nbt)
    }

    private fun block(b: BlockSample): JsonObject = JsonObject().apply {
        add("pos", vec(b.pos))
        addProperty("block", b.blockId)
        val props = JsonObject()
        b.stateProperties.forEach { (k, v) -> props.addProperty(k, v) }
        add("properties", props)
        if (b.names.isNotEmpty()) {
            add("names", JsonObject().apply {
                b.names.forEach { (k, v) -> addProperty(k, v.toString()) }
            })
        }
    }

    private fun environment(e: EnvironmentState): JsonObject = JsonObject().apply {
        addProperty("dayTime", e.dayTime)
        addProperty("raining", e.raining)
        addProperty("thundering", e.thundering)
        addProperty("difficulty", e.difficulty)
        addProperty("dimension", e.dimension)
        addProperty("keepInventory", e.keepInventory)
        addProperty("mobGriefing", e.mobGriefing)
        // 原版结构数据：模型据此知道「自己是否真的在村庄里、村庄范围多大」
        add("structures", array(e.structures.map { structure(it) }))
    }

    private fun structure(s: StructureInfo): JsonObject = JsonObject().apply {
        addProperty("id", s.id)
        addProperty("isVillage", s.isVillage)
        addProperty("inside", s.inside)
        addProperty("distanceToEdge", s.distanceToEdge)
        add("bounds", JsonObject().apply {
            addProperty("minX", s.minX)
            addProperty("minY", s.minY)
            addProperty("minZ", s.minZ)
            addProperty("maxX", s.maxX)
            addProperty("maxY", s.maxY)
            addProperty("maxZ", s.maxZ)
        })
    }

    private fun vec(v: Vec3): JsonObject = JsonObject().apply {
        addProperty("x", v.x)
        addProperty("y", v.y)
        addProperty("z", v.z)
    }

    private fun array(elements: List<JsonElement>): com.google.gson.JsonArray {
        val arr = com.google.gson.JsonArray()
        elements.forEach { arr.add(it) }
        return arr
    }
}
