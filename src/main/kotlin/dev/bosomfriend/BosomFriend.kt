package dev.bosomfriend

import com.mojang.logging.LogUtils
import net.minecraftforge.fml.common.Mod
import org.slf4j.Logger

/**
 * 挚友 · bosom_friend
 *
 * 阶段 0：仅注册 mod 本体与 HDR 骨架。
 * 实体注册、渲染、tick 调度按 docs/00-architecture.md 的模块顺序逐步接入。
 */
@Mod(BosomFriend.MOD_ID)
class BosomFriend {
    init {
        LOGGER.info("[bosom_friend] loaded (skeleton)")
    }

    companion object {
        const val MOD_ID = "bosom_friend"
        val LOGGER: Logger = LogUtils.getLogger()
    }
}
