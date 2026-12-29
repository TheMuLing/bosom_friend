package dev.bosomfriend.act

import dev.bosomfriend.entity.FriendInventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

/**
 * 背包算法离线验证。**不构造实体、不启动游戏**，只跑 `FriendInventory` 的纯逻辑。
 *
 * 需要验证的场景（都是旧露娜踩过的坑）：
 * 1. 空格入包 → 全部装入；
 * 2. 同类合并 → 不超过 maxStackSize，剩余继续找空格；
 * 3. 背包满 → **返回剩余**，绝不返回 EMPTY 假装成功（旧版「捡到空气」的根因）；
 * 4. 按 id / 短名 / 显示名查找；
 * 5. remove 后格子变空。
 *
 * 若 MC 注册表未初始化导致 Items 为空，探针会明确报出，而不是伪造通过。
 */
fun main() {
    println("== inventory algorithm probe ==")

    // 先 bootstrap 原版注册表，否则 Items.* 为空、ItemStack 构造抛异常。
    // 这是 MC 官方在数据生成/单元测试里用的同一条路径，不是模组自定义初始化。
    try {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        println("  vanilla registries bootstrapped")
    } catch (t: Throwable) {
        println("  bootstrap failed: ${t.javaClass.simpleName} ${t.message}")
    }

    // 确认注册表可用：ItemStack 需要 Item 已注册
    val probe = try {
        ItemStack(Items.BREAD, 1)
    } catch (t: Throwable) {
        println("  cannot construct ItemStack: ${t.javaClass.simpleName} ${t.message}")
        println("  MC registries are not bootstrapped in this offline probe.")
        println("  RESULT: SKIPPED (needs a game bootstrap, not a code defect)")
        return
    }
    if (probe.isEmpty) {
        println("  Items.BREAD is empty -> registries not initialised")
        println("  RESULT: SKIPPED")
        return
    }
    println("  ItemStack constructible: ${FriendInventory.describe(probe)}")

    val inv = FriendInventory()
    var pass = 0
    var fail = 0

    fun check(name: String, ok: Boolean, detail: String = "") {
        if (ok) pass++ else fail++
        println("  [${if (ok) "PASS" else "FAIL"}] $name ${if (detail.isNotEmpty()) "($detail)" else ""}")
    }

    // 1) 空格入包
    val leftover1 = inv.add(ItemStack(Items.BREAD, 5))
    check("add to empty inventory", leftover1.isEmpty && inv.usedSlots() == 1,
        "leftover=${leftover1.count} used=${inv.usedSlots()}")

    // 2) 同类合并
    inv.add(ItemStack(Items.BREAD, 3))
    val first = inv.get(0)
    check("merge same item", inv.usedSlots() == 1 && first.count == 8,
        "count=${first.count} used=${inv.usedSlots()}")

    // 3) 不同物品另起一格
    inv.add(ItemStack(Items.DIAMOND_SWORD, 1))
    check("different item new slot", inv.usedSlots() == 2, "used=${inv.usedSlots()}")

    // 4) 查找：完整 id / 短名
    check("find by full id", inv.find("minecraft:diamond_sword") == 1,
        "index=${inv.find("minecraft:diamond_sword")}")
    check("find by short name", inv.find("diamond_sword") == 1,
        "index=${inv.find("diamond_sword")}")
    check("find missing item", inv.find("minecraft:netherite_sword") == -1)

    // 5) 满包：填满 36 格后再加
    val full = FriendInventory()
    for (i in 0 until FriendInventory.SIZE) {
        // 每格放不同耐久/不同物品，避免被合并
        full.set(i, ItemStack(Items.DIAMOND_SWORD, 1))
    }
    val leftoverFull = full.add(ItemStack(Items.BREAD, 4))
    check("full inventory returns leftover", leftoverFull.count == 4,
        "leftover=${leftoverFull.count} (must NOT be empty)")

    // 6) remove 清空
    inv.remove(0)
    check("remove empties slot", inv.get(0).isEmpty, "used=${inv.usedSlots()}")

    println()
    println("RESULT: pass=$pass fail=$fail")
}
