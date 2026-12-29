package dev.bosomfriend.think

import net.minecraftforge.common.ForgeConfigSpec

/**
 * 挚友的配置。沿用 Forge 标准 `config/bosom_friend-common.toml`，不引入新格式。
 *
 * 安全约束：
 * - apiKey 可以留空；为空时走离线模式（只记「未配置」，不假装联网成功）。
 * - **任何代码路径都不得把 apiKey 写进日志**。
 */
object ThinkConfig {

    private val BUILDER = ForgeConfigSpec.Builder()

    private val API_URL: ForgeConfigSpec.ConfigValue<String>
    private val API_KEY: ForgeConfigSpec.ConfigValue<String>
    private val MODEL: ForgeConfigSpec.ConfigValue<String>
    private val MAX_TOKENS: ForgeConfigSpec.IntValue
    private val TEMPERATURE: ForgeConfigSpec.ConfigValue<Double>
    private val MAX_HISTORY: ForgeConfigSpec.IntValue
    private val CHAT_RADIUS: ForgeConfigSpec.IntValue
    private val REQUIRE_MENTION: ForgeConfigSpec.ConfigValue<Boolean>

    val SPEC: ForgeConfigSpec

    init {
        BUILDER.push("ai")
        API_URL = BUILDER
            .comment("OpenAI-compatible chat/completions endpoint")
            .define("apiUrl", "http://127.0.0.1:3425/v1/chat/completions")
        API_KEY = BUILDER
            .comment("API key. NEVER logged. Empty disables network calls.")
            .define("apiKey", "")
        MODEL = BUILDER
            .comment("Model name to send to the gateway")
            .define("model", "deveco/DeepSeek-V4.1-Flash-1214")
        MAX_TOKENS = BUILDER
            .comment("Max completion tokens per turn")
            .defineInRange("maxTokens", 1200, 64, 16384)
        TEMPERATURE = BUILDER
            .comment("Sampling temperature")
            .defineInRange("temperature", 0.8, 0.0, 2.0)
        BUILDER.pop()

        BUILDER.push("chat")
        MAX_HISTORY = BUILDER
            .comment("How many prior turns to keep per player (raw messages)")
            .defineInRange("maxHistory", 8, 0, 50)
        CHAT_RADIUS = BUILDER
            .comment("Public chat only reaches the friend within this radius (blocks)")
            .defineInRange("triggerRadius", 16, 3, 128)
        REQUIRE_MENTION = BUILDER
            .comment("If true, public chat must contain the friend's name to trigger a reply. " +
                    "Private /w always triggers.")
            .define("requireMention", true)
        BUILDER.pop()

        SPEC = BUILDER.build()
    }

    fun apiUrl(): String = API_URL.get()
    fun apiKey(): String = API_KEY.get()
    fun model(): String = MODEL.get()
    fun maxTokens(): Int = MAX_TOKENS.get()
    fun temperature(): Double = TEMPERATURE.get()
    fun maxHistory(): Int = MAX_HISTORY.get()
    fun chatRadius(): Int = CHAT_RADIUS.get()
    fun requireMention(): Boolean = REQUIRE_MENTION.get()
}
