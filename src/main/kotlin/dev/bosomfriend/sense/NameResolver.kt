package dev.bosomfriend.sense

import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack

/**
 * 注册名 / 显示名解析：给模型「能用来查资料」的名字。
 *
 * 模型知道 `minecraft:zombie` 却不知道中文叫「僵尸」；反过来也一样。
 * 只给 id 会让模型无法把自己的常识和眼前实体对上号。
 *
 * 回退规则（由用户指定）：
 * - 游戏语言是中文（简/繁/文言）时：中文名 > 英文名 > id
 * - 其它语言：英文名 > 中文名 > id
 *
 * 英文名的取得：原版注册表里的翻译键是 `entity.minecraft.zombie` /
 * `block.minecraft.stone` / `item.minecraft.diamond`。取键的后半段并转成
 * 空格分隔的可读英文（`zombie`、`glow_squid` → `glow squid`），
 * 这是原版注册名本身携带的信息，不需要额外数据表。
 */
object NameResolver {

    /** 判断当前游戏语言是否属于中文系（简、繁、文言）。 */
    fun prefersChinese(): Boolean {
        val lang = runCatching {
            net.minecraft.client.Minecraft.getInstance().options.languageCode
        }.getOrNull()
            // 客户端拿不到时（专用服务器或早期阶段）回退到服务端视角，
            // 统一按英文处理，避免误判。
            ?: return false
        return lang.startsWith("zh") || lang == "lzh"
    }

    /**
     * 把注册名转成可读英文：`glow_squid` → `glow squid`。
     * 只做格式化，不做翻译。
     */
    fun readableEn(registryPath: String): String =
        registryPath.replace('_', ' ').trim()

    /** 实体：中文名 / 英文名 / id 三档。 */
    fun entityNames(entityType: net.minecraft.world.entity.EntityType<*>): Names {
        val id = net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES.getKey(entityType)
            ?.toString() ?: "unknown"
        val path = id.substringAfter(':')
        val zh = runCatching {
            Component.translatable("entity.${id.replace(':', '.')}").string
        }.getOrNull()?.takeIf { !it.startsWith("entity.") }
        val en = readableEn(path)
        return Names(id = id, zh = zh, en = en)
    }

    /** 方块：同上。 */
    fun blockNames(block: net.minecraft.world.level.block.Block): Names {
        val id = net.minecraftforge.registries.ForgeRegistries.BLOCKS.getKey(block)
            ?.toString() ?: "unknown"
        val path = id.substringAfter(':')
        val zh = runCatching {
            Component.translatable("block.${id.replace(':', '.')}").string
        }.getOrNull()?.takeIf { !it.startsWith("block.") }
        val en = readableEn(path)
        return Names(id = id, zh = zh, en = en)
    }

    /** 物品：同上。 */
    fun itemNames(stack: ItemStack): Names {
        val id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.item)
            ?.toString() ?: "unknown"
        val path = id.substringAfter(':')
        // 物品的中文名用 hoverName（已含自定义名/附魔等），这是玩家看到的真实名字
        val zh = runCatching { stack.hoverName.string }.getOrNull()
        val en = readableEn(path)
        return Names(id = id, zh = zh, en = en)
    }

    /**
     * 三档名字。`primary()` 按当前语言给出首选，`asJson()` 全部带上，
     * 让模型既能看到眼前的名字，也能查到资料。
     */
    data class Names(val id: String, val zh: String?, val en: String) {

        /** 按语言偏好挑首选名。 */
        fun primary(): String = if (prefersChinese()) {
            zh?.takeIf { it.isNotBlank() } ?: en.ifBlank { id }
        } else {
            en.ifBlank { zh ?: id }
        }

        /** 给模型的字段集合。空值不输出，省 token。 */
        fun asJson(): MutableMap<String, Any> = linkedMapOf<String, Any>("id" to id).apply {
            zh?.takeIf { it.isNotBlank() }?.let { put("zh", it) }
            en.takeIf { it.isNotBlank() }?.let { put("en", it) }
        }
    }
}
