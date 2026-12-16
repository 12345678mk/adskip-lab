# 第三方来源与许可（首批直接依赖）

本工程新写Rust源码，未复制GGAT模块代码/规则或用户配置。整体发布许可尚待项目负责人确定；此文件不是完整依赖审计结论。

| 直接依赖 | 固定版本 | 上游声明许可 | 核实来源 |
|---|---|---|---|
| serde | =1.0.228 | MIT OR Apache-2.0 | https://raw.githubusercontent.com/serde-rs/serde/v1.0.228/serde/Cargo.toml |
| serde_json | =1.0.145 | MIT OR Apache-2.0 | https://raw.githubusercontent.com/serde-rs/json/v1.0.145/Cargo.toml |

选择许可分支、保留完整LICENSE/NOTICE、审查serde_derive/serde_core/proc-macro2/quote/syn/itoa/memchr/ryu等实际解析版本，均在真实Cargo.lock生成后完成；上述传递包名只是预期，非已锁版本。构建依赖源包校验和由Cargo产生，不凭空填写。

Rust工具链/Android NDK仅云构建工具，遵守各自分发条款；产品不捆绑工具链。没有TLS、HTTP、规则下载来源或第三方规则数据，本轮不引入这些来源的许可声明。
