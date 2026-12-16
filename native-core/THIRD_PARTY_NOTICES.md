# 第三方来源与许可（首批直接依赖）

本工程新写Rust源码，未复制GGAT模块代码/规则或用户配置。整体发布许可尚待项目负责人确定；此文件不是完整依赖审计结论。

| 直接依赖 | 固定版本 | 上游声明许可 | 核实来源 |
|---|---|---|---|
| serde | =1.0.228 | MIT OR Apache-2.0 | https://raw.githubusercontent.com/serde-rs/serde/v1.0.228/serde/Cargo.toml |
| serde_json | =1.0.145 | MIT OR Apache-2.0 | https://raw.githubusercontent.com/serde-rs/json/v1.0.145/Cargo.toml |

真实Cargo.lock已由成功云run49823795289生成并保存；实际图包含serde/serde_core/serde_derive 1.0.228、serde_json 1.0.145、proc-macro2 1.0.107、quote 1.0.47、syn 2.0.119、unicode-ident 1.0.27、itoa 1.0.19、memchr 2.8.4、ryu 1.0.23。版本与源包checksum已锁定，本文修订未改锁文件。

锁定依赖图不等于完成全量许可审计：各传递包许可/归属核实、许可分支选择、完整LICENSE/NOTICE分发整理及整体发布许可仍未完成。当前仅记录上表直接依赖的上游声明，不宣称完整供应链或发布许可审查通过。

Rust工具链/Android NDK仅云构建工具，遵守各自分发条款；产品不捆绑工具链。没有TLS、HTTP、规则下载来源或第三方规则数据，本轮不引入这些来源的许可声明。

t38持久存储增量没有新增crate或修改Cargo.lock。writer锁直接调用Linux/Android公开flock C ABI，仅自写声明及局部unsafe调用，不复制bionic实现源码、不捆绑libc crate；运行链接平台libc，不把系统API存在视为设备权限保证。整体及传递许可审查未完成的边界保持不变。
