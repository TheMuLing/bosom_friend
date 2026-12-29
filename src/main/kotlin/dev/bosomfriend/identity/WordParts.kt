package dev.bosomfriend.identity

import kotlin.random.Random

/**
 * 名字生成：词根 + 中间词? + 后缀。
 * 词表硬编码（决策 2：不开放配置）。命中率实测见 docs/00-architecture.md §1.5。
 */
object WordParts {

    val roots = listOf(
        "Frost", "Ember", "Ash", "Iron", "Stone", "Mist", "Night", "Storm", "Silver", "Thorn",
        "Hollow", "Cinder", "Gloom", "Bramble", "River", "Cobalt", "Amber", "Slate", "Wren", "Fox",
        "Wolf", "Crow", "Hare", "Owl", "Lark", "Moth", "Fern", "Moss", "Flint", "Shade",
        "Vale", "Ridge", "Dusk", "Dawn", "Rime", "Sable", "Tarn", "Quill", "Brisk", "Lumen"
    )

    val middles = listOf(
        "Bell", "Ward", "Watch", "Heart", "Song", "Fall", "Rest", "Light", "Break", "Weave",
        "Chase", "Guard", "Path", "Gate", "Hold", "Rise", "Bloom", "Call", "Mark", "Drift"
    )

    val suffixes = listOf(
        "Fox", "Wolf", "Crow", "Owl", "Hare", "Lark", "Moth", "Wren", "Fern", "Moss",
        "Ash", "Rime", "Vale", "Ridge", "Thorn", "Bell", "Song", "Gate", "Bloom", "Mark"
    )

    private const val NAME_MIN = 3
    private const val NAME_MAX = 16

    /**
     * 生成一个候选名。`Root+Suffix` 60%，`Root+Middle+Suffix` 40%。
     * 结果 PascalCase，长度 [3,16]，只含 [A-Za-z0-9_]。
     */
    fun generate(random: Random = Random.Default): String {
        while (true) {
            val root = roots.random(random)
            val suffix = suffixes.random(random)
            val candidate = if (random.nextFloat() < 0.60f) {
                root + suffix
            } else {
                root + middles.random(random) + suffix
            }
            if (candidate.length in NAME_MIN..NAME_MAX && candidate.all { it.isLetterOrDigit() || it == '_' }) {
                return candidate
            }
        }
    }
}
