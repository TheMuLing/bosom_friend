# 挚友（ZhiYou）架构约定 v0

> 本文件是重写前的接口契约。任何实现必须先满足这里的定义，再谈细节。
> 旧仓库 `aicompanion` 的实体名「露娜 / Luna」不再使用；**不做旧存档兼容**。

---

## 0. 项目

| 项 | 值 |
|---|---|
| 显示名 | 挚友 |
| modid | `bosom_friend` |
| 语言 | Kotlin（Kotlin For Forge，1.19.2） |
| 目标 | Forge 43.5.2 / MC 1.19.2 |
| 前置 | 仅 `kotlinforforge`（使用率 100%：全部源码即 Kotlin） |
| 旧存档 | 不兼容。新 NBT key 前缀 `BF`；**不写任何检测旧实体的代码** |

前置准入规则：**任何新前置必须被 >70% 的模块直接调用**，否则不引入。目前只有 kotlinforforge 满足。

---

## 1. 命名系统（每个世界一次）

### 1.1 触发

- 世界**首次创建**时生成一次，写入 `SavedData`（`bosom_friend_identity`）。
- 同一世界关闭重开、服务器重启、实体死亡重生 → **不重新生成**。
- 旧世界（没有 `bosom_friend_identity`）首次进入时生成一次，之后固定。

### 1.2 生成规则

名字 = `词根 + 中间词? + 后缀`，PascalCase 拼接，长度 3–16，仅 `[A-Za-z0-9_]`。

词表**硬编码在源码中**（不开放配置）：

- 词根（name root，40 个）：`Frost, Ember, Ash, Iron, Stone, Mist, Night, Storm, Silver, Thorn, Hollow, Cinder, Gloom, Bramble, River, Cobalt, Amber, Slate, Wren, Fox, Wolf, Crow, Hare, Owl, Lark, Moth, Fern, Moss, Flint, Shade, Vale, Ridge, Dusk, Dawn, Rime, Sable, Tarn, Quill, Brisk, Lumen`
- 中间词（20 个）：`Bell, Ward, Watch, Heart, Song, Fall, Rest, Light, Break, Weave, Chase, Guard, Song, Path, Gate, Hold, Rise, Bloom, Call, Mark`
- 后缀（20 个）：`Fox, Wolf, Crow, Owl, Hare, Lark, Moth, Wren, Fern, Moss, Ash, Rime, Vale, Ridge, Thorn, Bell, Song, Gate, Bloom, Mark`

拼接概率：`Root+Suffix` 60%，`Root+Middle+Suffix` 40%。

### 1.3 校验（联网）

每次「抽」= 生成 1 个候选并校验，最多 **3 抽**：

1. `GET https://api.mojang.com/users/profiles/minecraft/{name}`
   - `200` → 得到 `id`，继续第 2 步
   - `404` → 名字不存在，**消耗 1 抽**
2. `GET https://sessionserver.mojang.com/session/minecraft/profile/{id}`
   - `properties[].name == textures` 且 base64 解码后有 `textures.SKIN` → 命中
   - 无 SKIN → **消耗 1 抽**
3. **网络异常（超时 / 5xx / DNS 失败）不消耗抽数**，重试至多 3 次；3 次仍失败 → 直接进保底。

### 1.4 保底

3 抽全部失败，或网络不可用：

- 名字 = **弗兰德**
- 注册 id = **`bosom_friend:friend`**
- 皮肤 = 内置 `assets/bosom_friend/textures/entity/fried.png`（即 `skin_424255.png`，64×64，蒙面忍者造型）
- 保底**只此一个**，不会生成第二个保底角色。

### 1.5 命中率实测（2026-12-29，本机）

| 候选 | API | 皮肤 |
|---|---|---|
| FrostWolf | 200 | 有 |
| ShadowFox | 200 | — |
| EmberFox | 200 | — |
| IronOwl | 200 | — |
| AshCrow | 200 | — |
| StoneLark | 200 | — |
| NightHare | 200 | — |
| MistFox | 200 | 有 |

8/8 存在，抽查 2/2 有皮肤。常见英文组合词长期被抢注，这是本方案可行的前提。

### 1.6 缓存

解析结果写入 `config/bosom_friend/identity-cache.json`：

```json
{ "FrostWolf": { "uuid": "a13149ef...", "skinUrl": "http://textures.minecraft.net/texture/9788...", "skinFile": "skins/FrostWolf.png", "fetchedAt": 1798516020 } }
```

皮肤 PNG 下载到 `config/bosom_friend/skins/<name>.png`。有缓存则**不再联网**。

---

## 2. 皮肤加载

1. 下载 `textures.minecraft.net` 的 64×64 PNG（`http://` 需替换成 `https://`）。
2. 存盘后注册为 `DynamicTexture`，绑定到该实体的渲染层。
3. 渲染用玩家式 64×64 UV 模型（与内置皮肤同布局），支持 slim/classic 由 `textures.SKIN.metadata.model == "slim"` 决定。
4. 失败回退顺序：缓存 → 内置 `fried.png` → 原版 Steve。

---

## 3. HDR 架构（Sense / Think / Act）

专有名词：**Hybrid Deliberative/Reactive（HDR）**，LLM 场景下即 **Asynchronous Dual-System**。

### 3.1 三层

| 层 | 频率 | 线程 | 职责 |
|---|---|---|---|
| Reactive | 每 tick | 服务端主线程 | 执行当前命令（移动、攻击、交互、拾取），物理与碰撞不变 |
| Tactical | 4–10 Hz | 主线程 | 从命令展开为具体动作序列；本地寻路推进；可取消的本能 |
| Deliberative | 事件触发 / 0.2–0.5 Hz | **独立线程池** | 调 LLM（`tool_calls`），产出 `Decision` |

### 3.2 数据契约

```kotlin
/** 世界快照：不可变，只含原始字段，不做语义解释。 */
data class WorldSnapshot(
    val worldTick: Long,                  // 决策版本号
    val dim: String,                      // minecraft:overworld
    val self: EntityState,
    val inventory: List<ItemSlot>,        // 结构原样，不提炼成建议
    val effects: List<EffectState>,
    val nearby: List<EntityState>,        // 半径内实体，按距离排序
    val owner: EntityState?,
    val blocksAround: List<BlockState>,   // 只给方块 id + 坐标，不给“可通行/障碍”判断
    val environment: EnvironmentState     // 时间、天气、光照、游戏规则
)

data class EntityState(
    val uuid: String,
    val type: String,                     // 注册名，如 the_slumbering_omen:thegodfromafar
    val name: String,                     // 显示名原样（含 § 格式码）
    val pos: Vec3,
    val velocity: Vec3,
    val health: Float,
    val maxHealth: Float,
    val armor: Int,
    val effects: List<EffectState>,
    val mainHand: String?,
    val offHand: String?,
    val armorItems: Map<String, String>,
    val flags: EntityFlags
)

data class EntityFlags(
    val alive: Boolean,
    val onGround: Boolean,
    val inWater: Boolean,
    val invisible: Boolean,
    val invulnerable: Boolean,
    val spectator: Boolean,
    val creative: Boolean,
    val sleeping: Boolean,
    val passenger: Boolean,
    val vehicle: String?,
    val pose: String
)

data class EffectState(
    val id: String,
    val amplifier: Int,
    val durationTicks: Int,
    val visible: Boolean,
    val ambient: Boolean
)

/** LLM 决策：带版本号，过期即丢弃或重评估。 */
data class Decision(
    val decisionId: String,
    val baseTick: Long,                   // 基于哪个 snapshot
    val intent: String?,                  // 模型自然语言意图（可空）
    val calls: List<ToolCall>             // tool_calls 原样
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, JsonElement>   // 协议层已解析，不再字符串扫描
)

/** 命令：由 Decision 展开，主线程消费。 */
data class Command(
    val decisionId: String,
    val baseTick: Long,
    val kind: CommandKind,
    val params: Map<String, Any>,
    val expiresAtTick: Long
)

enum class CommandKind { MOVE_TO, ATTACK, INTERACT, USE_ITEM, EQUIP, STORE, MINE, PATH, SPEAK, IDLE }
```

### 3.3 线程与版本规则

1. `WorldSnapshot` 只在**主线程**构建，构建后不可变，跨线程传递安全。
2. `Decision` 只在**后台线程**产生，投递到 `ConcurrentLinkedQueue`。
3. 主线程每 tick 取队列，**校验 `baseTick`**：
   - `worldTick - baseTick <= 40`（2 秒）→ 接受
   - 超过 → 标记 stale，回灌 `ERR stale_decision`，不执行
4. 模型调用**永不阻塞 tick**。tick 里只做快照、执行、取命令。
5. 同一实体同一时刻**最多 1 个 in-flight 请求**；新的触发排队，队满丢弃最旧并回灌。

### 3.4 工具返回格式（结构化，不允许口语）

```json
{"ok": true, "data": {...}}
{"ok": false, "error": "missing_param", "param": "query", "hint": "..."}
{"ok": false, "error": "not_found", "query": "xxx", "scanned": 64, "origin": [-12, 64, 368]}
{"ok": false, "error": "stale_decision", "baseTick": 10432, "currentTick": 10520}
{"ok": false, "error": "rejected", "reason": "stance_friendly_cannot_attack_player"}
```

`hint` 允许英文短句解释，但**不得进公屏**。公屏只输出 `SPEAK` 命令的内容。

---

## 4. Kotlin 模块划分

```
src/main/kotlin/dev/bosomfriend/
├── core/            Snapshot 构建、Command 队列、tick 调度
├── sense/           世界读取 → WorldSnapshot（只读，无判断）
├── act/             Command 执行器（移动、攻击、交互、装备）
├── think/           LLM 客户端、tool schema、Decision 解析
├── identity/        命名、皮肤拉取、缓存
├── render/          皮肤渲染层
└── compat/          Forge/MC 版本适配
```

依赖方向：`act → core`，`sense → core`，`think → core`，`core` 不依赖任何上层。

---

## 5. 已确认的决策

| # | 决策 |
|---|---|
| 1 | 网络失败**不消耗抽数**：重试 3 次仍失败则直接进保底 |
| 2 | 词表**硬编码**，不提供配置文件 |
| 3 | 名字大小写以 Mojang API 返回的官方写法为准（`FrostWolf`） |
| 4 | 保底角色注册 id = **`bosom_friend:friend`**，名字 = 弗兰德 |
| 5 | 旧存档**不兼容**，且**不写任何检测旧实体的逻辑**；`bosom_friend` 只认自己的实体 |
