package dev.bosomfriend.command

import dev.bosomfriend.BosomFriend
import dev.bosomfriend.Log
import net.minecraft.commands.arguments.selector.EntitySelector
import net.minecraft.commands.arguments.selector.EntitySelectorParser
import net.minecraft.network.chat.Component
import net.minecraftforge.common.command.EntitySelectorManager
import net.minecraftforge.common.command.IEntitySelectorType

/**
 * 自定义选择器 `@friend`：原生命令的实体参数里可以直接用，例如
 * `/tp @friend ~ ~ ~`、`/effect give @friend minecraft:speed 30 1`、`/kill @friend`
 *
 * 注册进 Forge 的 `EntitySelectorManager`，因此原版 `@` 补全列表里会多出 `@friend`，
 * 并且带 tooltip。语义等价于 `@e[type=bosom_friend:friend]`，也支持 `[distance=..,limit=..]`
 * 之类的原版选项（选项由 `parse()` 自己解析，这里不重复实现）。
 *
 * 关键点（1.19.2 official 映射的真实 API，不是 SRG 的 m_xxxxx）：
 * - `setMaxResults(int)` / `setIncludesEntities(boolean)` —— 与 `@e` 一致
 * - `addPredicate(Predicate<Entity>)` —— 附加谓词，与 `[...]` 选项是「与」关系，不会被覆盖
 * - `parse()` —— 内含 `[...]` 解析，返回最终 `EntitySelector`
 */
object FriendSelector : IEntitySelectorType {

    const val TOKEN = "friend"

    fun register() {
        try {
            EntitySelectorManager.register(TOKEN, this)
            BosomFriend.LOGGER.info("[bosom_friend] custom selector registered: @$TOKEN")
        } catch (t: Throwable) {
            // 重复注册或 token 冲突都不应让游戏崩溃
            BosomFriend.LOGGER.warn("[bosom_friend] selector register failed: ${t.message}")
            Log.action("selector register failed: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    override fun build(parser: EntitySelectorParser): EntitySelector {
        BosomFriend.LOGGER.debug("[bosom_friend] parsing @$TOKEN")
        Log.debug("selector @$TOKEN parse start")

        // 与 @e 一致：匹配所有实体、不限数量
        parser.setMaxResults(Int.MAX_VALUE)
        parser.setIncludesEntities(true)

        // 只匹配挚友实体。用 addPredicate 而不是 limitToType，
        // 这样玩家自己写的 [type=...] 只是再「与」一层，不会悄悄替换掉挚友过滤。
        parser.addPredicate { entity -> entity is dev.bosomfriend.entity.FriendEntity }

        // 复刻原版 parseSelector() 尾部的 "[...]" 处理（91 = '['）
        val reader = parser.reader
        if (reader.canRead() && reader.peek() == '[') {
            reader.skip()
            parser.parseOptions()
        }

        // 关键：Forge 的钩子在 parse() 里是
        //    EntitySelector sel = EntitySelectorManager.parseSelector(this);
        //    if (sel != null) return sel;      // ← 直接返回，跳过外层的 finalizePredicates()
        // 所以 build() 必须自己收尾，否则 getSelector() 还是 null / 谓词没装进 selector。
        parser.finalizePredicates()
        val selector = parser.getSelector()
        Log.debug("selector @$TOKEN parsed ok")
        return selector
    }

    override fun getSuggestionTooltip(): Component =
        Component.translatable("bosom_friend.selector.friend.tooltip")
}
