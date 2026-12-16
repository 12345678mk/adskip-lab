# Rust native 核心第一切片（云编译通过，未做设备执行）

## t50 小清单与热应用事务库（本版本待云验证）

预审修复：新ApplyStore句柄一律未恢复；即使apply.json已是终态，status也返回recovery_required/applied=None，历史succeeded操作查询降为recovery_required。recover必须对当前固定namespace集合逐项实际verify（禁用时核baseline），再成功目录fsync，才为该句柄对应精确磁盘快照开启已恢复门禁；另一个writer改变快照或新句柄均重新失效。门禁不改旧持久schema、不以读取success证明durability。首次baseline固定namespace集合，后续增/删均MOUNT_CONFLICT且不动任何挂载/账本。新增终态rename故障/恢复verify失败/fsync失败门禁及namespace增删回归（现共3策略+6事务，预期总27）。

`minimal_policy.rs` 空起步：候选只入候选池，confirm必须带候选revision及policy generation；调用方负责获得真实用户确认，库不伪造用户认证。C/allow/eligibility/reward工程上限各256，候选与来源池2048（不是推荐清单数量），无真实域名默认。有效source仅S∩eligibility，再复用精确规则/白名单/奖励公式；空C/L合法，坏来源不改旧策略。未将该库接通RPC，也未迁移t38旧文件；不把新库当现有接口已自动收敛。

`apply.rs`是独立可信宿主目录的**库事务harness**，不读取/覆盖t38 state.json。apply.json v1同时保存policy、saved/applied、操作终态与ApplyJournal；写者flock，真实文件/父目录fsync及原子rename。先持久intent预留递增代，再create_new不可变generations/N/hosts，逐namespace调用注入MountBackend并verify。崩溃故障后以新ApplyStore重开读取真实journal回滚并核验，保留已预留代；禁用恢复首次账本记录的底层。操作查询不重做副作用，重复操作ID报REQUEST_ID_REUSED，不提供生产异步请求协议。

FakeMount仅在`tests/apply.rs`集成测试中，模拟owner/代/inode/mount_id；Android产品无fake CLI、任意挂载目标或调用该事务库的入口。status scope=injected-backend-only、production_ready=false、cache_effect_unknown=true；模拟applied只表示注入后端核验，不证明Android挂载/广告效果。没有实际setns/mount、网络、更新守护、强杀应用或系统重启。

新增3项策略+4项事务测试：候选/确认代/源交集/白名单/失败保持，inode指针不隐式换挂载、自有层/外来冲突、多namespace回滚、13阶段故障后重开及原操作查询/禁用恢复。原18测试未改。下一授权云执行cargo test --locked --offline与arm64交叉命令前不称本版本通过。可信根/不防恶意文件、无全量manifest摘要/生产namespace探测、未模拟真实断电存储设备；旧版或内存backend通过都不是产品热应用证明。

## 持久状态增量（t38，尚待本版本云验证）

- 新增 `HostStore` 原生参考存储：严格typed snapshot/规范域名/ledger校验，单一state.json；坏文件返回IO_FAILED/12且不覆写。缺文件才初始化空白状态。
- 非Android构建专用 `corectl host-rpc --state-dir <自有临时目录>` 提供持久RPC；Android构建不接受此CLI入口，仅保留原stateless rpc。此为native **reference slice**，持久响应referenceOnly=true、productionReady=false，非生产root接口；生产PRODUCT_ID/固定状态目录另任务确定。
- 实现rules.replace(custom/allow/reward)、rules.list(含source/effective及代绑定分页)、config.get/set（仅rewardAllowed）、requests.get、status/capabilities。source初始空，本批不开放源更新；config不实现enabled/schedule/source/network设置，均明确BACKEND_UNSUPPORTED。
- 写入需expectedGeneration；UUID形状与类型校验、冲突保护、成功写请求完整canonical JSON及响应同快照持久化，重放原响应，不同内容REQUEST_ID_REUSED。未缓存读取/失败请求；ledger无驱逐、最多1000条，state最多64MiB，request最多256KiB。只存规则/配置协议请求，不接模型/凭据。
- 所有操作持有OwnedLock独占File的非阻塞flock，store/apply统一使用；EINTR最多尝试16次，WouldBlock→BUSY，合法多writer竞争仍保留BUSY。创建进程离开持锁范围时先LOCK_UN再关闭fd，避免fork共享OFD仅父close后延长持锁；fork子继承guard只关闭引用，PID门禁不主动解父锁。析构不panic，unlock错误best-effort且无业务返回通道，不保证系统unlock故障下立即释放。原子同目录临时文件write/sync_all→rename→父目录sync_all。rename前失败保持旧代；rename后目录fsync失败返回RECOVERY_REQUIRED且savedGeneration未知，调用者只能查询原requestId/状态核验，不以新ID重试。
- 已提交快照含成功请求结果，目录fsync出错后可重开读取/重放；尚无持久recovery marker、journal或掉电恢复协议，不能称完整崩溃一致性契约已满足。没有失败预留代数或7天时间语义；完整请求保存有界但不是摘要算法。
- 文件系统信任边界是可信调用者创建并独占的临时目录；未宣称对恶意目录/symlink/其他owner防护，绝不用于系统hosts或真实Android状态目录。故障注入仅Rust库闭包，CLI无注入参数。生产unsafe限于局部Linux/Android flock/getpid C ABI，无新crate依赖，Cargo.lock未变。
- `tests/lock_release.rs`以test-only path载入同一store源码，访问crate-private guard而不扩大生产API；Linux fork/双pipe屏障覆盖close-only基线、父释放子仍活重获、子release不解父锁，并测试重入BUSY/早返回/unwind。子进程仅执行窄syscall及PID门禁，无分配/格式化/一般析构；父有界等待并统一kill/waitpid回收。Rust1.86 Command先尝试posix_spawn再条件fallback fork，此回归不声称确认旧CI实际走了fork。原27项断言未改；新增回归与默认并行全套/arm64尚待真实云验证，未push、未设备执行。
- 本增量源码/测试已写，尚无本版本cargo/arm64结果；下方旧云结果只覆盖旧切片。新增持久测试为真实临时目录/进程/线程，验证重开、幂等/冲突、公式、并发写锁、坏状态、提交前失败与提交后不确定窗口。待云执行 `cargo test --locked --offline` 与 `cargo build --release --locked --offline --target aarch64-linux-android`。
- 挂载、TLS/HTTP、自动更新/调度、手机操作、生产固定目录和安装包仍未实现。下文“stateless/未实现持久化”为首批历史说明，以本增量精确边界为准，不把旧证据当新版通过。

这是独立 Rust 产品源码的最小协议/规则切片，不是 Python 参考程序，也不是完整 Android 模块或已验证安装物。`referenceOnly:false` 表示 native 实现，**不表示生产可用**：所有响应同时给出 `productionReady:false`、`implementationStage:native-slice`，无持久代/挂载代，无生效声明。

## 当前范围

- Rust1.86.0 工具链声明，精确固定 serde1.0.228 / serde_json1.0.145；Cargo.lock逐字复制自成功云run生成的真实锁文件，未制造checksum。
- `src/rules.rs`：ASCII/punycode裸域名规范化与校验、hosts多域名/注释/CRLF/去重、精确域名集合、allow优先、reward人工豁免公式、localhost双栈基线；来源/策略数量限制。
- `corectl rpc`：一请求一JSON响应；仅 `capabilities/status`，明确 stateless/unconfigured/disabled；请求256KiB上限、UUID形状、版本与字段验证。退出0/10业务/11请求/12 I/O。
- 规则引擎目前仅Rust library入口；CLI不接受任意文件/路径/命令/规则下载地址，不隐式读取用户配置。其余op一律 `BACKEND_UNSUPPORTED`，结构不合法的请求优先报请求错误。
- Rust测试含规则公式与边界、协议与实际子进程stdin/stdout。测试无网络/真实系统路径/特权操作。

## 明确未实现

持久存储与journal、generation/requestId幂等账本、rules/config写接口、root授权、flock/fsync/setns/mount、namespace核验、TLS/HTTP/来源许可、自动更新/调度、启动/禁用/卸载钩子及模块ZIP。状态读取成功只表示本进程完成查询；去广告和自动更新产品验收仍未达到。

本批不引libc/rustls/HTTP解析器，保持纯协议/规则切片。产品ID、真实安装/状态路径尚未冻结，无GGAT路径绑定；无上游规则快照、用户配置或GGAT源码复制。新代码整体许可由项目负责人另行确定，当前不发布。

## 已验证云端结果与复现命令

队长回传GitHub Actions run `49823795289` 正式success，已读取下载的原始日志：宿主 `cargo test --locked --offline` 7项integration tests全部通过；`cargo build --release --locked --offline --target aarch64-linux-android` 成功。仅云端准备工具与依赖，未在当前手机安装。

证据目录：[run原始日志](</root/workspace/ggat-development/ci-evidence/run-49823795289/native-core-evidence-49823795289/host-tests.txt>)、[交叉构建](</root/workspace/ggat-development/ci-evidence/run-49823795289/native-core-evidence-49823795289/android-build.txt>)、[ELF检查](</root/workspace/ggat-development/ci-evidence/run-49823795289/native-core-evidence-49823795289/elf.txt>)。云工作目录为 `native-core`，对应本地本目录；此为队长代执行证据，非成员本机运行。

```sh
rustc --version
cargo --version
cargo test --locked --offline
# NDK路径由CI固定，依赖/工具已准备后执行；此处不隐式安装NDK
rustup target add aarch64-linux-android --toolchain 1.86.0
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
cargo build --release --locked --offline --target aarch64-linux-android
"${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h -l -d target/aarch64-linux-android/release/corectl
```

已观察ELF：AArch64、DYN/PIE、`/system/bin/linker64`、LOAD对齐0x4000、DT_NEEDED仅libdl.so/libc.so，无Python/jq依赖。Cargo.lock已获范围修订并保存。传递许可完整审查仍属发布门槛；云测试和交叉构建通过不代表Android执行、root管理器/SELinux/真实挂载验证，未改变上述未实现清单，仍无可安装完整模块。
