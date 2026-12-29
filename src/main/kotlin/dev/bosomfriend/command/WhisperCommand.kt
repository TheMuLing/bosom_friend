package dev.bosomfriend.command

import com.mojang.brigadier.StringReader
import com.mojang.brigadier.arguments.ArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.CommandSyntaxException
import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import dev.bosomfriend.BosomFriend
import dev.bosomfriend.Log
import dev.bosomfriend.entity.FriendEntity
import dev.bosomfriend.identity.IdentitySavedData
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.MessageArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.RegisterCommandsEvent
import java.util.concurrent.CompletableFuture

/**
 * `/w <目标> <内容>` —— 聊天框私聊，**唯二**的聊天入口之一（另一个是普通聊天）。
 *
 * 为什么必须接管原版 `/w`：
 * 原版 `/w` 是 `literal("w").redirect(msg)`。Brigadier 1.0.18 的 redirect 分支在
 * `CommandDispatcher.parseNodes` 里是「有 redirect 就跳过 children」——
 * 字节码 205–216 先算 `reader.canRead(node.getRedirect() != null ? 1 : 2)`，
 * 226 才分流到 redirect / children。所以往 `w` 上挂自定义子节点**永远不会被走到**。
 * 离线探针 `probeWhisperRemove` 实测：移除 `w` 节点后重新注册，`/w X Y` 才命中我们的执行器。
 *
 * 接管范围刻意最小：只移除 `w` 这一个别名，`/msg` 与 `/tell` 原样保留。
 * 原版的私聊语义在我们这里原样重建（玩家名、`@` 选择器、收发两条消息）。
 */
object WhisperCommand {

    const val TOKEN = "w"
    private const val ARG_TARGET = "target"
    private const val ARG_MESSAGE = "message"

    fun register(event: RegisterCommandsEvent) {
        val dispatcher = event.dispatcher
        val root = dispatcher.root

        val removed = removeLiteral(root, TOKEN)
        Log.action("whisper: removed vanilla /$TOKEN = $removed")

        val node = Commands.literal(TOKEN)
            .then(
                Commands.argument(ARG_TARGET, WhisperTargetArgument())
                    .suggests { ctx, builder ->
                        suggestTargets(ctx.source, builder)
                    }
                    .then(
                        Commands.argument(ARG_MESSAGE, MessageArgument.message())
                            .executes { ctx -> execute(ctx) }
                    )
            )

        try {
            dispatcher.register(node)
            Log.action("whisper: /$TOKEN registered (friend + player fallback)")
        } catch (t: Throwable) {
            BosomFriend.LOGGER.error("[bosom_friend] /$TOKEN register failed", t)
            Log.action("whisper: register failed ${t.javaClass.simpleName} ${t.message}")
        }
    }

    /** 从根节点移除指定 literal。RootCommandNode 的 children 是 LinkedHashMap.values()，可删。 */
    private fun removeLiteral(
        root: com.mojang.brigadier.tree.RootCommandNode<CommandSourceStack>,
        name: String
    ): Boolean {
        return try {
            @Suppress("UNCHECKED_CAST")
            val children = root.children as MutableCollection<com.mojang.brigadier.tree.CommandNode<CommandSourceStack>>
            children.removeAll { it.name == name }
        } catch (t: Throwable) {
            Log.action("whisper: remove failed ${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    // ------------------------------------------------------------------ 执行

    private fun execute(ctx: CommandContext<CommandSourceStack>): Int {
        val source = ctx.source
        val server = source.server
        val target = ctx.getArgument(ARG_TARGET, String::class.java)
        val message = MessageArgument.getMessage(ctx, ARG_MESSAGE)
        val plain = message.string
        val senderName = source.textName

        // 1) 目标是挚友 → 走聊天入口（实体收件箱），不伪造玩家
        val identity = IdentitySavedData.get(server)
        if (target == identity.name) {
            val friend = findFriend(server)
            if (friend == null) {
                Log.action("whisper -> friend '${identity.name}' but entity absent; fallback to player lookup")
            } else {
                friend.receiveWhisper(senderName, plain)
                Log.action("whisper -> friend '${target}' from $senderName (${plain.length} chars)")
                source.sendSuccess(
                    Component.translatable(
                        "commands.message.display.outgoing",
                        Component.literal(identity.name),
                        message
                    ),
                    false
                )
                return 1
            }
        }

        // 2) 否则按原版语义找玩家（支持玩家名与 @ 选择器）
        val players = resolvePlayers(source, target)
        if (players.isEmpty()) {
            Log.action("whisper -> no such player '$target'")
            source.sendFailure(Component.translatable("argument.entity.notfound.player"))
            return 0
        }
        for (player in players) {
            player.sendSystemMessage(
                Component.translatable(
                    "commands.message.display.incoming",
                    source.displayName,
                    message
                )
            )
            source.sendSuccess(
                Component.translatable(
                    "commands.message.display.outgoing",
                    player.displayName,
                    message
                ),
                false
            )
        }
        Log.action("whisper -> ${players.size} player(s) '$target' from $senderName")
        return players.size
    }

    private fun findFriend(server: net.minecraft.server.MinecraftServer): FriendEntity? {
        for (level in server.allLevels) {
            for (entity in level.allEntities) {
                if (entity is FriendEntity && entity.isAlive) return entity
            }
        }
        return null
    }

    /** 用原版 `EntityArgument.players()` 解析，玩家名和 `@a`/`@p` 都能吃。 */
    private fun resolvePlayers(
        source: CommandSourceStack,
        target: String
    ): List<ServerPlayer> {
        return try {
            val selector = EntityArgument.players().parse(StringReader(target))
            selector.findEntities(source).filterIsInstance<ServerPlayer>()
        } catch (t: CommandSyntaxException) {
            Log.debug("whisper: resolve '$target' failed: ${t.message?.lineSequence()?.first()}")
            emptyList()
        }
    }

    private fun suggestTargets(
        source: CommandSourceStack,
        builder: SuggestionsBuilder
    ): CompletableFuture<Suggestions> {
        return try {
            val identity = IdentitySavedData.get(source.server)
            builder.suggest(identity.name)
            val names = source.server.playerList.players.map { it.gameProfile.name }
            SharedSuggestionProvider.suggest(names, builder)
        } catch (t: Throwable) {
            builder.buildFuture()
        }
    }
}

/**
 * `/w` 的目标参数：**必须是自定义类型**，因为 Brigadier 的 `StringArgumentType.word()`
 * 只接受 `[0-9A-Za-z_.+-]`，`StringArgumentType.string()` 的 unquoted 分支同样受限，
 * 都读不了中文保底名「弗兰德」。这里自己读到空白为止，引号仍交给 Brigadier 处理。
 */
class WhisperTargetArgument : ArgumentType<String> {

    override fun parse(reader: StringReader): String {
        if (!reader.canRead()) {
            throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownArgument().createWithContext(reader)
        }
        // 引号形式交给 Brigadier（支持空格名字）
        if (reader.peek() == '"' || reader.peek() == '\'') {
            return reader.readString()
        }
        val start = reader.cursor
        while (reader.canRead() && !reader.peek().isWhitespace()) {
            reader.skip()
        }
        val value = reader.string.substring(start, reader.cursor)
        if (value.isEmpty()) {
            throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownArgument().createWithContext(reader)
        }
        return value
    }

    override fun getExamples(): Collection<String> = listOf("弗兰德", "Notch", "@a")

    override fun <S : Any?> listSuggestions(
        context: CommandContext<S>,
        builder: SuggestionsBuilder
    ): CompletableFuture<Suggestions> {
        // 通用补全：不做世界查询（避免非服务端上下文报错）
        builder.suggest("\"")
        return builder.buildFuture()
    }
}
