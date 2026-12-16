# Rust native 核心第一切片（待云编译核验）

这是独立 Rust 产品源码的最小协议/规则切片，不是 Python 参考程序，也不是完整 Android 模块或已验证安装物。`referenceOnly:false` 表示 native 实现，**不表示生产可用**：所有响应同时给出 `productionReady:false`、`implementationStage:native-slice`，无持久代/挂载代，无生效声明。

## 当前范围

- Rust1.86.0 候选工具链，精确固定 serde1.0.228 / serde_json1.0.145；Cargo.lock须在真实Cargo环境生成，不手工制造checksum。
- `src/rules.rs`：ASCII/punycode裸域名规范化与校验、hosts多域名/注释/CRLF/去重、精确域名集合、allow优先、reward人工豁免公式、localhost双栈基线；来源/策略数量限制。
- `corectl rpc`：一请求一JSON响应；仅 `capabilities/status`，明确 stateless/unconfigured/disabled；请求256KiB上限、UUID形状、版本与字段验证。退出0/10业务/11请求/12 I/O。
- 规则引擎目前仅Rust library入口；CLI不接受任意文件/路径/命令/规则下载地址，不隐式读取用户配置。其余op一律 `BACKEND_UNSUPPORTED`，结构不合法的请求优先报请求错误。
- Rust测试含规则公式与边界、协议与实际子进程stdin/stdout。测试无网络/真实系统路径/特权操作。

## 明确未实现

持久存储与journal、generation/requestId幂等账本、rules/config写接口、root授权、flock/fsync/setns/mount、namespace核验、TLS/HTTP/来源许可、自动更新/调度、启动/禁用/卸载钩子及模块ZIP。状态读取成功只表示本进程完成查询；去广告和自动更新产品验收仍未达到。

本批不引libc/rustls/HTTP解析器，保持纯协议/规则切片。产品ID、真实安装/状态路径尚未冻结，无GGAT路径绑定；无上游规则快照、用户配置或GGAT源码复制。新代码整体许可由项目负责人另行确定，当前不发布。

## 云端验证命令（未执行，不作为通过证据）

工作目录为本目录；Ubuntu24.04 x86_64。仅云端准备工具与依赖，不在当前手机安装。

```sh
rustc --version
cargo --version
cargo generate-lockfile
cargo test
# 先核实sdkmanager可安装的精确NDK包号；以下NDK路径由CI固定
rustup target add aarch64-linux-android --toolchain 1.86.0
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
cargo build --release --target aarch64-linux-android
"${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h -l -d target/aarch64-linux-android/release/corectl
```

预期：宿主Rust测试全部通过；交叉ELF为AArch64 PIE，Android linker64，无Python/jq依赖；记录NDK revision/ELF页对齐/传递许可与锁文件。Cargo.lock不在本任务写入范围，由下一云端任务生成并审查保存。尚未产生cargo test或Android交叉编译通过证据，因此本任务保持进行中；源码存在不等于工具链验证。
