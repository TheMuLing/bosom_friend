package dev.bosomfriend.identity

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64

/**
 * 每个世界一次的身份解析（决策 1/3）：
 * - 最多抽 3 次；每次都要「账号存在」且「有 SKIN」；
 * - **网络异常不消耗抽数**（重试 3 次仍失败直接进保底）；
 * - 全部失败 → 保底角色 弗兰德 / bosom_friend:friend / 内置皮肤。
 */
class IdentityResolver(
    private val cacheFile: Path,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .build()
) {
    private val gson = Gson()
    private val cache: MutableMap<String, CachedIdentity> = loadCache()

    data class CachedIdentity(
        val uuid: String,
        val skinUrl: String?,
        val skinFile: String?,
        val fetchedAt: Long
    )

    sealed interface Outcome {
        /** 联网解析成功。name 的大小写以 Mojang 返回为准（决策 3）。 */
        data class Resolved(val name: String, val identity: CachedIdentity) : Outcome

        /** 3 抽用尽或无网络：保底。 */
        data class Fallback(val reason: String) : Outcome
    }

    fun resolve(random: kotlin.random.Random = kotlin.random.Random.Default): Outcome {
        var draws = 0
        var networkFailures = 0
        while (draws < MAX_DRAWS) {
            val candidate = WordParts.generate(random)
            when (val lookup = lookup(candidate)) {
                is Lookup.Hit -> {
                    cache[candidate] = lookup.identity
                    saveCache()
                    return Outcome.Resolved(lookup.officialName, lookup.identity)
                }
                Lookup.Miss -> draws++                 // 名字不存在 / 无皮肤 → 消耗抽数
                Lookup.NetworkError -> {
                    networkFailures++
                    if (networkFailures >= MAX_NETWORK_RETRIES) {
                        return Outcome.Fallback("network_unavailable")
                    }
                }
            }
        }
        return Outcome.Fallback("draws_exhausted")
    }

    private sealed interface Lookup {
        data class Hit(val officialName: String, val identity: CachedIdentity) : Lookup
        object Miss : Lookup
        object NetworkError : Lookup
    }

    private fun lookup(name: String): Lookup {
        cache[name]?.let { return Lookup.Hit(name, it) }
        return try {
            val profile = getJson("$MOJANG_PROFILE$name") ?: return Lookup.Miss
            val uuid = profile.get("id")?.asString ?: return Lookup.Miss
            val official = profile.get("name")?.asString ?: name
            val session = getJson("$MOJANG_SESSION$uuid")
            val skinUrl = session?.let { extractSkinUrl(it) }
                ?: return Lookup.Miss
            Lookup.Hit(official, CachedIdentity(uuid, skinUrl, null, System.currentTimeMillis() / 1000))
        } catch (e: Exception) {
            Lookup.NetworkError
        }
    }

    private fun getJson(url: String): JsonObject? {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Accept", "application/json")
            .GET()
            .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        return when (resp.statusCode()) {
            200 -> gson.fromJson(resp.body(), JsonObject::class.java)
            404, 204 -> null
            else -> throw IllegalStateException("http ${resp.statusCode()}")
        }
    }

    /** textures property → base64 JSON → textures.SKIN.url */
    private fun extractSkinUrl(session: JsonObject): String? {
        val props = session.getAsJsonArray("properties") ?: return null
        for (el in props) {
            val p = el.asJsonObject
            if (p.get("name")?.asString != "textures") continue
            val raw = p.get("value")?.asString ?: continue
            val decoded = String(Base64.getDecoder().decode(raw))
            val tex = gson.fromJson(decoded, JsonObject::class.java)
            val skin = tex.getAsJsonObject("textures")?.getAsJsonObject("SKIN") ?: continue
            val url = skin.get("url")?.asString ?: continue
            return url.replace("http://", "https://")
        }
        return null
    }

    private fun loadCache(): MutableMap<String, CachedIdentity> {
        return try {
            if (!Files.exists(cacheFile)) mutableMapOf()
            else {
                val obj = gson.fromJson(Files.readString(cacheFile), JsonObject::class.java)
                val out = mutableMapOf<String, CachedIdentity>()
                obj.entrySet().forEach { (k, v) ->
                    val o = v.asJsonObject
                    out[k] = CachedIdentity(
                        uuid = o.get("uuid").asString,
                        skinUrl = o.get("skinUrl")?.takeIf { !it.isJsonNull }?.asString,
                        skinFile = o.get("skinFile")?.takeIf { !it.isJsonNull }?.asString,
                        fetchedAt = o.get("fetchedAt")?.asLong ?: 0L
                    )
                }
                out
            }
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun saveCache() {
        try {
            cacheFile.parent?.let { Files.createDirectories(it) }
            val obj = JsonObject()
            cache.forEach { (k, v) ->
                obj.add(k, JsonObject().apply {
                    addProperty("uuid", v.uuid)
                    addProperty("skinUrl", v.skinUrl)
                    addProperty("skinFile", v.skinFile)
                    addProperty("fetchedAt", v.fetchedAt)
                })
            }
            Files.writeString(cacheFile, gson.toJson(obj))
        } catch (e: Exception) {
            // 缓存写失败不影响本世界使用
        }
    }

    companion object {
        private const val MAX_DRAWS = 3
        private const val MAX_NETWORK_RETRIES = 3
        private const val MOJANG_PROFILE = "https://api.mojang.com/users/profiles/minecraft/"
        private const val MOJANG_SESSION = "https://sessionserver.mojang.com/session/minecraft/profile/"

        /** 保底角色（决策 4）。 */
        const val FALLBACK_NAME = "弗兰德"
        const val FALLBACK_ID = "bosom_friend:friend"
        const val FALLBACK_SKIN = "assets/bosom_friend/textures/entity/fried.png"
    }
}
