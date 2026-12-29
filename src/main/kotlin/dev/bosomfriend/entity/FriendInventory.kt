package dev.bosomfriend.entity

import dev.bosomfriend.Log
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack

/**
 * 挚友的物品存储。**独立于 Mob 自带的四个手部/装备槽**，
 * 这样挚友才有「背包」概念：装备只是把背包里的物品放到装备槽。
 *
 * 为什么不直接用 `Mob.handItems` / `armorItems`：
 * 那两个数组就是装备槽本身，没有「还没装备的物品」放哪里。
 * 用户明确要求「挚友自己决定主手/副手/装备放什么」，前提是它得先有一包东西。
 *
 * 存储策略：
 * - 36 格主背包（与玩家主背包数量一致），索引 0..35；
 * - 装备槽仍走 `Mob` 原生 `handItems` / `armorItems`（`getItemBySlot` / `setItemSlot`），
 *   保证渲染层、装备属性、掉落物逻辑与原版完全一致；
 * - 入包用 `ItemStack.add` 合并同类，剩余落地（不假称成功）。
 */
class FriendInventory {

    companion object {
        const val SIZE = 36

        /** 日志用的简短描述：`minecraft:diamond_sword x1`。 */
        fun describe(stack: ItemStack): String {
            if (stack.isEmpty) return "empty"
            val id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.item)
            return "${id ?: "?"} x${stack.count}"
        }
    }

    private val slots: Array<ItemStack> = Array(SIZE) { ItemStack.EMPTY }

    /** 只读快照（用于构建世界快照 / 调试）。 */
    fun snapshot(): List<ItemStack> = slots.map { it.copy() }

    fun isEmpty(): Boolean = slots.all { it.isEmpty }

    fun usedSlots(): Int = slots.count { !it.isEmpty }

    // ------------------------------------------------------------------ 入包

    /**
     * 尝试把整组物品放进背包。**返回剩余部分**（可能为空）。
     * 与旧露娜「捡到空气」的教训一致：必须检查返回值，不能假定全部装入。
     */
    fun add(stack: ItemStack): ItemStack {
        if (stack.isEmpty) return ItemStack.EMPTY
        val incoming = stack.copy()
        Log.action(
            "inventory: add ${describe(incoming)} used=${usedSlots()}/$SIZE"
        )

        // 1) 先合并到已有的同类格
        for (i in 0 until SIZE) {
            val existing = slots[i]
            if (existing.isEmpty) continue
            if (!ItemStack.isSameItemSameTags(existing, incoming)) continue
            val canMove = minOf(incoming.count, existing.maxStackSize - existing.count)
            if (canMove <= 0) continue
            existing.grow(canMove)
            incoming.shrink(canMove)
            if (incoming.isEmpty) {
                Log.action("inventory: merged fully into slot $i")
                return ItemStack.EMPTY
            }
        }

        // 2) 找空格
        for (i in 0 until SIZE) {
            if (!slots[i].isEmpty) continue
            slots[i] = incoming.copy()
            Log.action("inventory: placed ${describe(incoming)} into empty slot $i")
            return ItemStack.EMPTY
        }

        // 3) 真的放不下：返回剩余，由调用方决定（通常是落地）
        Log.action("inventory: full, leftover ${describe(incoming)}")
        return incoming
    }

    // ------------------------------------------------------------------ 查找

    /**
     * 按名称或 id 找背包里的物品。匹配顺序：
     * 1. 精确注册名（`minecraft:diamond_sword`）；
     * 2. 不带命名空间的注册名（`diamond_sword`）；
     * 3. 显示名（不区分大小写，包含匹配）。
     *
     * 只返回索引，不复制物品；调用方仍在主线程操作原对象。
     */
    fun find(query: String): Int {
        val q = query.trim()
        if (q.isEmpty()) return -1
        val lower = q.lowercase()

        for (i in 0 until SIZE) {
            val s = slots[i]
            if (s.isEmpty) continue
            val id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(s.item)?.toString() ?: continue
            if (id.equals(q, ignoreCase = true)) return i
        }
        for (i in 0 until SIZE) {
            val s = slots[i]
            if (s.isEmpty) continue
            val id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(s.item)?.toString() ?: continue
            if (id.substringAfter(':').equals(lower, ignoreCase = true)) return i
        }
        for (i in 0 until SIZE) {
            val s = slots[i]
            if (s.isEmpty) continue
            if (s.hoverName.string.lowercase().contains(lower)) return i
        }
        return -1
    }

    fun get(index: Int): ItemStack = if (index in 0 until SIZE) slots[index] else ItemStack.EMPTY

    fun set(index: Int, stack: ItemStack) {
        if (index !in 0 until SIZE) return
        slots[index] = stack
    }

    fun remove(index: Int, count: Int = Int.MAX_VALUE): ItemStack {
        if (index !in 0 until SIZE) return ItemStack.EMPTY
        val current = slots[index]
        if (current.isEmpty) return ItemStack.EMPTY
        val taken = current.split(minOf(count, current.count))
        if (current.isEmpty) slots[index] = ItemStack.EMPTY
        return taken
    }

    // ------------------------------------------------------------------ 装备

    /**
     * 把背包里的一格装备到指定槽位。**与 Mob 原生装备槽交换**（不是覆盖丢弃），
     * 换下来的旧装备回背包；背包满则落地由调用方处理。
     *
     * 返回换下的物品（可能为空）。
     */
    fun equipTo(self: FriendEntity, slot: EquipmentSlot, index: Int): ItemStack {
        val stack = get(index)
        if (stack.isEmpty) return ItemStack.EMPTY
        val previous = self.getItemBySlot(slot)
        // 从背包拿走，装上；旧装备回包
        set(index, ItemStack.EMPTY)
        self.setItemSlot(slot, stack)
        Log.action(
            "inventory: equip ${describe(stack)} -> $slot; previous=${describe(previous)}"
        )
        if (!previous.isEmpty) {
            val leftover = add(previous)
            if (!leftover.isEmpty) {
                Log.action("inventory: previous equipment does not fit, will drop ${describe(leftover)}")
                return leftover
            }
        }
        return ItemStack.EMPTY
    }

    // ------------------------------------------------------------------ 持久化

    fun save(tag: CompoundTag) {
        val list = ListTag()
        for (i in 0 until SIZE) {
            val s = slots[i]
            if (s.isEmpty) continue
            val itemTag = CompoundTag()
            itemTag.putByte("Slot", i.toByte())
            s.save(itemTag)
            list.add(itemTag)
        }
        tag.put("BFInventory", list)
    }

    fun load(tag: CompoundTag) {
        for (i in 0 until SIZE) slots[i] = ItemStack.EMPTY
        if (!tag.contains("BFInventory")) return
        val list = tag.getList("BFInventory", 10) // 10 = CompoundTag
        for (i in 0 until list.size) {
            val itemTag = list.getCompound(i)
            val slot = itemTag.getByte("Slot").toInt() and 0xFF
            if (slot !in 0 until SIZE) continue
            slots[slot] = ItemStack.of(itemTag)
        }
        // 只在真正读到物品时才记日志，避免「loaded 0 slots」在每次读档时刷屏
        if (usedSlots() > 0) {
            Log.action("inventory: loaded ${usedSlots()} slots")
        }
    }

}
