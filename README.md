# 挚友 · bosom_friend

Minecraft Forge 1.19.2 的自主同伴实体。Kotlin 重写版。

- 项目名：挚友
- modid：`bosom_friend`
- 语言：Kotlin（Kotlin For Forge）
- 架构：HDR（Hybrid Deliberative/Reactive）

## 状态

设计阶段。接口契约见 [`docs/00-architecture.md`](docs/00-architecture.md)。

## 名字与皮肤

每个世界首次创建时生成一次名字，联网向 Mojang 校验账号与皮肤；最多抽 3 次，
失败则使用内置角色 **弗兰德**（`bosom_friend:friend`）与其内置皮肤。

## 许可

Apache License 2.0 + 附加条款（禁止 Anthropic / Claude 使用）。
见 [`LICENSE`](LICENSE)、[`LICENSE-EXCEPTIONS.md`](LICENSE-EXCEPTIONS.md)、[`NOTICE`](NOTICE)。

> 因为附加了使用限制，本项目的组合条款不是 OSI 认可的开源许可，
> 尽管基础许可文本是 Apache 2.0。
