package dev.bosomfriend.command

import com.google.gson.JsonObject
import com.mojang.brigadier.arguments.ArgumentType
import dev.bosomfriend.BosomFriend
import net.minecraft.commands.synchronization.ArgumentTypeInfo
import net.minecraft.commands.synchronization.ArgumentTypeInfos
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.registries.DeferredRegister
import net.minecraftforge.registries.RegistryObject

/**
 * `/w` 目标参数的**网络同步**。
 *
 * 为什么必须做：
 * 自定义 `ArgumentType` 如果不注册到原版 `COMMAND_ARGUMENT_TYPE` 注册表，
 * 服务端构造命令树时会直接抛 `Unrecognized argument type`。
 * 这是 Forge 模组的标准做法，之前漏了导致进不了世界。
 *
 * 实现：
 * - `serializeToNetwork` / `deserializeFromNetwork`：客户端/服务端同步时不需要额外字段
 *   （这个参数类型无配置，只是读到空白为止），所以直接读写空即可。
 * - `unpack`：把 `WhisperTargetArgument` 包成 `Template`。
 */
class WhisperTargetArgumentInfo : ArgumentTypeInfo<WhisperTargetArgument, WhisperTargetArgumentInfo.Template> {

    override fun serializeToNetwork(template: Template, buf: FriendlyByteBuf) {
        // 无配置字段，不需要写任何东西
    }

    override fun deserializeFromNetwork(buf: FriendlyByteBuf): Template {
        return Template()
    }

    override fun serializeToJson(template: Template, json: JsonObject) {
        // 无配置字段，JSON 也是空对象
    }

    override fun unpack(argument: WhisperTargetArgument): Template {
        return Template()
    }

    inner class Template : ArgumentTypeInfo.Template<WhisperTargetArgument> {
        override fun instantiate(ctx: net.minecraft.commands.CommandBuildContext): WhisperTargetArgument {
            return WhisperTargetArgument()
        }

        override fun type(): ArgumentTypeInfo<WhisperTargetArgument, *> {
            return this@WhisperTargetArgumentInfo
        }
    }

    companion object {
        /** 注册到原版 `COMMAND_ARGUMENT_TYPE` 注册表。 */
        private val ARGUMENT_TYPES: DeferredRegister<ArgumentTypeInfo<*, *>> =
            DeferredRegister.create(
                net.minecraft.core.Registry.COMMAND_ARGUMENT_TYPE_REGISTRY,
                BosomFriend.MOD_ID
            )

        val WHISPER_TARGET: RegistryObject<WhisperTargetArgumentInfo> =
            ARGUMENT_TYPES.register("whisper_target") {
                ArgumentTypeInfos.registerByClass(
                    WhisperTargetArgument::class.java,
                    WhisperTargetArgumentInfo()
                )
            }

        /** 在模组初始化时调用，触发注册。 */
        fun register(bus: net.minecraftforge.eventbus.api.IEventBus) {
            ARGUMENT_TYPES.register(bus)
            BosomFriend.LOGGER.info("[bosom_friend] whisper target argument registered")
        }
    }
}
