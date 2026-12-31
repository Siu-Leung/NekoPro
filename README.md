# NekoPro

[![CI](https://github.com/Siu-Leung/NekoPro/actions/workflows/ci.yml/badge.svg)](https://github.com/Siu-Leung/NekoPro/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Siu-Leung/NekoPro)](https://github.com/Siu-Leung/NekoPro/releases/latest)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg)](LICENSE)

NekoPro 是一个独立维护、面向 Android 的个人代理客户端开源派生项目，基于
[MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)
深度修改而来，与各上游项目及其维护者无官方关联或背书关系（详见 [`NOTICE`](NOTICE)）。

本项目采用 **AI Coding** 辅助开发：需求分析、代码实现、协议移植、审计与测试流程均有人机协作参与；发布结论以实际编译、单元测试和真机验证为准，而不是仅依赖生成式输出。

> [!WARNING]
> **请勿使用 `-rc` 预览测试版本！**
> 带 `-rc`（Pre-release）标记的版本仅用于开发分支内部联调测试，**容易出现未知问题**；日常使用请务必下载带 **`Latest`** 标记的正式版本：[点击下载最新正式版](https://github.com/Siu-Leung/NekoPro/releases/latest)。

## 主要特性

- 基于上游 [`SagerNet/sing-box`](https://github.com/SagerNet/sing-box) `v1.14.10` 源码集成构建并维护本地适配补丁的核心网络栈（原生 Snell v4–v6 / 原生 AnyTLS / 原生 `uTLS v1.9.0-alpha.1` 与 REALITY 后量子 `X25519MLKEM768` / Typed DNS Schema / 乐观 DNS 缓存 / `quic-go v0.61`；本地补丁清单见 [`docs/VENDORED_PATCHES.md`](docs/VENDORED_PATCHES.md)）
- 基于上游 [`MetaCubeX/mihomo`](https://github.com/MetaCubeX/mihomo) `v1.19.34+`（同步至上游 `Alpha@5807ee08`）源码集成的协议桥接层（内置 `mieru v3.41.0`、XHTTP HTTP/2 接收窗口扩展与时钟初始化修复、Hysteria UDP 分片重组修复）
- **MASQUE (CONNECT-IP over HTTP/3 / Cloudflare WARP)** 协议集成
- **VLESS-XHTTP + REALITY** 完整支持（兼容 `splithttp`、`mode`、`extra` XMUX、自定义证书与 ECH）
- **Mieru `v3.41.0` 协议内置原生出站**（无需外部 `mieru-plugin`）
- **Snell 原生集成**（采用上游 `SagerNet/sing-box v1.14.10` 原生 `protocol/snell` 与最新 `SagerNet/sing-snell`，支持 v4/v5 兼容客户端与 v6）
- **Juicity 协议原生集成**（升级 `sing-juicity v0.3.1`，支持拥塞控制算法配置）
- **真·速度测试与五源 BGP/ASN 拓扑探测**（支持按下载/上传速度排序、一键重测失败节点与出入口 IP/服务商持久化展示）
- **订阅配置文件管理、多格式私有 DoH 提取与候选 UA 智能回退链**
- **Android 15 / 16 原生 `16 KB` 内存页对齐支持**（升级 `NDK r27c` 编译并内置 CI `PT_LOAD` 对齐门禁）
- IPv4 / IPv6 双栈
- AnyTLS、VMess、VLESS、Trojan、Shadowsocks、ShadowTLS
- Hysteria 1/2、TUIC、SSH、SOCKS、WireGuard (Endpoint) 等
- 带三层免密认证的 Clash API 与双内置离线仪表板（默认 **MetaCubeXD `v1.281.0`** + 一键零重载切换 **Yacd-meta `v0.9.0`**）
- Android 包名：`moe.nb4a.siu`

## 当前版本

- [最新正式版及 APK 下载](https://github.com/Siu-Leung/NekoPro/releases/latest)
- 主力推荐：选择 `arm64-v8a` APK。
- 历史版本完整记录：[`CHANGELOG.md`](CHANGELOG.md)

### v1.5.11 正式版改动日志 (2026-12-31)

> 基于 `v1.5.11-rc1`～`rc3` 多轮全量安全审计、红队收敛与真机回归验证。`VERSION_CODE=108`（APK `versionCode=540`），保持相同包名 `moe.nb4a.siu` 与正式发布签名，支持从 `v1.5.10` 及各候选版直接原地覆盖升级。

- **核心网络栈与边界安全加固（`libcore` / `libneko` / `sing-box` / `mihomo`）**：封堵自定义配置 `tor` 外部进程拉起与不受信任 Hysteria2 嵌套 `realm` / `http_client` 注入；加固跨源重定向代理钉死、DoH ECH CNAME 链解析与 AliasMode 校验、SSH 出站主机密钥默认严格校验及连接复用释放、DNS 复用器空 Question `NXDOMAIN` 防投毒与 `mDNS` 规范域名匹配、Clash API 严格 Origin / WebSocket Token 校验，以及 Mihomo UI 更新器 DNS/解压边界、自签 CA 公钥绑定与 DNS/XHTTP/MASQUE/ZeroTier 资源回收。
- **前置/落地代理防丢续接与交互诊断（保持 Fail-Closed）**：
  - 订阅刷新新增严格 1:1 归一化词干与地区编号槽位匹配（如 `HK03-S1` → `HK03-GTM`，区分 IPv4/IPv6、排除流量/到期提示节点与歧义槽位、跨协议族切换自动清理旧自定义 JSON），在机场同时改名与换入口时保留被引用节点 ID 并自动重置过期测速/IP 缓存。
  - 新增跨进程节点名称快照（零数据库表迁移、自动排除备份导出）：当前置/落地/链式跳点确实失效时，在线热切 Toast、冷启动 Snackbar 与分组设置页均直接提示具体分组与「原节点名 (`#ID`)」；识别 `7890` / Clash API 本地端口占用（`EADDRINUSE`）并给出清晰中文排查提示。
- **配置一致性、隐私与运行时降噪**：外部/订阅配置采用严格类型白名单与大小写/Unicode 折叠重复键拦截；自定义路由合并后校验有效匹配条件；订阅刷新与编辑器下载锁定单调 `SubscriptionFetchPlan` 防掉线直连泄露；备份恢复前置校验且默认仅导出安全项；修复 gVisor `CloseWrite()` `endpoint not connected` 与本地客户端提前中断握手的 `ERROR` 误报，精简并按进程去重缺失 `geosite` / `geoip` 告警，非订阅分组自动隐藏「更新当前组订阅」菜单项。
- **发布与防回归门禁**：新增 `.github/scripts/check-invariants.sh` 结构化不变量门禁、NDK `CGO_ENABLED=1` Android Go 漏洞扫描及模拟器原地覆盖升级（含 `v1.5.10` 与 `v1.5.11-rc3` SQLite WAL 完整性）验证。

### v1.5.11-rc3 候选版

> 基于 `v1.5.11-rc2` 真机运行日志分析与智能化改进；`VERSION_CODE=107`（APK `versionCode=535`），保留包名 `moe.nb4a.siu` 与正式签名校验，支持直接覆盖升级，不替换 `Latest` 正式版。

- **前置/落地代理智能续接与清晰报错（保持 Fail-Closed）**：
  - 订阅刷新新增第三阶段严格 1:1 匹配（Pass 3A 归一化去旗帜/倍率词干，Pass 3B 规范地区 + 编号槽位如 `HK03-S1` → `HK03-GTM`，区分 IPv4/IPv6 并自动排除流量/到期提示节点与歧义重复槽位），在机场同时改名与换入口时保留原节点 ID，跨协议族切换自动丢弃不兼容的自定义 JSON，同时清理旧测速/IP 缓存。
  - 新增 [`ChainProxySnapshotStore`](NekoBox/app/src/main/java/io/nekohasekai/sagernet/database/ChainProxySnapshotStore.kt) 记录前置/落地/链式引用节点的最后已知名称（不改 Room 表结构、不进入备份配置）；一旦节点确实被删除或失效，热切 Toast、冷启动 Snackbar 与分组设置页均直接显示具体分组与「原节点名 (`#ID`)」原因，并在 Selector 构建时将同组重复告警去重为 1 条。
- **本地端口冲突友好诊断**：保持 Fail-Closed（绝不跳过 `mixed-in` 避免内部流量误连外部程序），在 `7890` / Clash API 端口被本机其他程序占用（`EADDRINUSE`）时弹出明确的中文排查提示。
- **内核日志降噪与精简**：将客户端提前中断/RST 引起的 `report handshake success: connection refused / reset by peer / aborted` 从 `ERROR` 降级至 `Trace`；精简 `geosite` / `geoip` 缺失代码的四层套娃报错文案，同一缺失分类每进程仅首条输出 `WARN`，后续重载降为 `DEBUG`。

### v1.5.11-rc2 候选版

> 基于 `v1.5.11-rc1` 的三代理全量复审与两轮红队收敛修复；`VERSION_CODE=106`（APK `versionCode=530`），保留包名 `moe.nb4a.siu` 与正式签名校验，支持从旧版直接覆盖升级，不替换 `Latest` 正式版。

- **核心安全与边界加固（`libcore` / `libneko` / `sing-box` / `mihomo`）**：封堵自定义配置 `tor`（外部进程拉起）与不受信任 Hysteria2 嵌套 `realm` / `http_client` 注入；加固跨源重定向代理钉死、DoH ECH CNAME 链解析与 AliasMode 校验、SSH 出站主机密钥默认严格校验及连接复用释放、DNS 复用器空 Question `NXDOMAIN` 防投毒与 `mDNS` 规范域名匹配、Clash API 严格 Origin / WebSocket Token 校验，以及 Mihomo UI 更新器 DNS/解压边界、自签 CA 公钥绑定与 DNS/XHTTP/MASQUE/ZeroTier 资源回收。
- **Android 端一致性与隐私收口**：外部/订阅配置采用严格类型白名单与大小写/Unicode 折叠重复键拦截；备份默认仅导出安全配置并清洗残留敏感项；订阅拉取复用单调 `SubscriptionFetchPlan`；补齐 Activity/Service 生命周期并发护栏与 FFI 边界 `panic` 兜底。
- **运行时日志降噪与交互优化**：识别 gVisor `CloseWrite()` 在对端已先关闭连接时返回的 `close ...: endpoint not connected` 为正常半关闭，不再误报 `ERROR`；非订阅分组自动隐藏右上角「更新当前组订阅」菜单项并降级兜底日志级别。
- **CI 与防回归门禁**：新增 `.github/scripts/check-invariants.sh` 结构化防回归不变量检查、NDK `CGO_ENABLED=1` Android Go 漏洞扫描修正及模拟器升级测试 SQLite WAL 完整性拉取校验。

### v1.5.11-rc1 候选版

候选版修正自定义路由校验、订阅刷新及编辑器下载的代理策略、外部进程清理、备份恢复前置校验，以及部分无效节点切换。候选 APK 的版本码为 525；不替代正式版。见[回归与验证范围](docs/rc-1.5.11-regression.md)。

### v1.5.10 正式版改动日志 (2026-12-24)

> 基于 v1.5.10 候选版回归结果。`VERSION_CODE=104`（APK `versionCode=520`）。与旧版保持相同包名及签名，支持原地升级。

- **内核与传输**：保留 sing-box v1.14.10 与 Mieru v3.41.0；修复 MASQUE L4 断连重拨、XHTTP 正常关闭丢尾包、共享连接池的在途拨号回收、FakeIP 单族切换与 TCP Fast Open 期限。
- **规则与应用**：空屏蔽规则不再扩大匹配范围；保留合法自定义条件与逻辑子规则，恢复纯域名屏蔽的 DNS 应答。修正连续节点选择、嵌套测速地址、IP 探测取消和 Clash API 无效模式返回值。
- **发布验证**：增加入站 XHTTP、回环协议、全 APK DEX 检查及从 RC3 的同签名覆盖升级。真机测试使用隔离副本与原有节点，保持日用数据不变。详见 [审计修复与验收](docs/rc3-audit-remediation.md)。

### v1.5.10-rc4 预览版改动日志 (2026-12-24)

> 基于 RC3 的两轮独立审计修复；APK `versionCode` 为 515。不替换正式版。

- 修正 MASQUE、XHTTP、共享连接池、FakeIP、TFO 的生命周期与数据一致性。
- 修正路由条件、屏蔽 DNS 派生、过期节点快切、嵌套测速和 IP 探测取消；Clash API 无效模式明确返错。
- 扩大协议集成与 APK DEX 检查。逐项见 [审计修复与验收](docs/rc3-audit-remediation.md)。

### v1.5.10-rc3 预览版改动日志 (2026-12-24)

> 本版本基于 `v1.5.10-rc2` 的独立二次复核结果（源码、字节码与配对实测交叉核验）继续收口，修正了 rc2 复核中残留的可达性缺陷，并对误报项不做破坏性改动。`nb4a.properties` `VERSION_CODE=102`（APK `versionCode` 为 `102×5=510`）。

- **跨源重定向与 SOCKS5 防泄露收口（修正 `A-09` 残余边界）**：修复 `queryDNSOverSocks5` 在远端 `1.1.1.1:53` 黑洞时耗尽单一 5s 预算导致次选 `8.8.8.8` 零尝试、`ctx` 超时被误标为本地 SOCKS5 失联（`errFailConnectSocks5`）的问题——现在区分本地监听器不可达与调用方超时/远端失败，并为每个 DNS 服务器分配独立子预算；`TrySocks5` 在跨源重定向路径下若解析经本地代理成功但代理 CONNECT 失败，直接 fail-closed 返回错误，不再回退 OS DNS 直连或 `doH3Direct()`（仅保留初始请求或本地监听器确认死亡时的既有回退策略）。
- **订阅自定义 JSON 出站安全清洗**：对订阅导入的 sing-box JSON 出站（`outbounds` / `endpoints`）递归剥离本地文件路径/目录类字段（`certificate_path`、`private_key_path`、`config_path`、`state_directory` 等 23 项），防止恶意订阅指定读取或写入 App 私有目录文件（包括 `no_backup` 下的 `clash_api.secret`）；精确按完整键名匹配，**不影响 WebSocket / HTTPUpgrade 的 `path`**。
- **共享连接池与 Mieru / MASQUE 桥接稳定性（`ProxyPool` / `A-04` / `A-24`）**：
  - `ProxyPool` 新增 `inFlight` 在途握手计数与优雅退役延迟取消：当 `CloseIdle()` / 未引用清理触发时，只标记代际退役并放入 draining，不再立即 `cancel()` 掐断正在握手的连接上下文，也不会在 `FinishStream` 时把优雅退役中的合法连接错杀为 `net.ErrClosed`；所有在途拨号与已建流归零后再异步关闭旧底层实例。同时修正 `recordHandshakeLocked` 在代际已退役时仍写当前池状态的问题。
  - **Mieru `mieruEarlyConn` 超时分类与 TOCTOU 修复**：增加 `deadlineFired` 原子标记，统一在锁内判定 `localClosed` 与超时原因——本地 `Close()` 一律返回 `net.ErrClosed` 且不触发失败上报；非本地关闭的读超时（无论是 mieru Session 的 `"TIMEOUT"`、通用 socket 的小写 `"i/o timeout"` 还是内部 timer `abort()`）100% 确定性包装为 `ErrMieruHandshakeFailure + context.DeadlineExceeded` 并触发失败上报，消除原先 17.5% 概率丢失哨兵导致死链不轮换与测试 flaky 的竞态（修复后本地 30 个独立进程与 100 次连跑全部通过）。
  - **MASQUE `h3-l4proxy` `L4Client` 连接隔离**：不再因单流 `OpenRequestStream` 超时、本地 ctx 取消或单流 `RST_STREAM` 关闭共享的底层 HTTP/3 `clientConn`（仅在底层 QUIC 连接 `Context().Err() != nil` 真正死亡时才按指针精确清理缓存）；`dialConn` 复用缓存前检查连接存活并消除并发重复建连竞态，避免误杀同节点全部并发流及服务端空闲关连后首次拨号必失败。
- **DNS、FakeIP 与资源生命周期修复（`A-16` / `A-25` / `A-17`）**：
  - FakeIP 仅在地址段本身变更（`rangeChanged`）时才重置全部游标与持久化记录；单独禁用后重新开启 IPv6（或 IPv4）时保留另一地址族未变动的映射与游标，杜绝重绕游标后新域名抢占旧域名 FakeIP 引发跨站连接串号。
  - `fallback` DNS 移除 `250ms` `fallbackMinimumAttempt` 下限（避免在 250–500ms 剩余预算下饿死后续健康备用成员），改为均分剩余预算并仅在非末位成员剩余预算不足 20ms 时 fail-fast。
  - `SpeedTestSession` 将可能阻塞的 `box.Start()` 放入独立生命周期 goroutine 执行，`Close()` 等待 `<-s.done` 增加 5s 有界超时兜底，防止 `box.Start()` 卡在不响应 `ctx` 的组件（如 JNI `OpenTun`）时永久死锁调用线程。
  - Mihomo `PacketUpWriter` 在 `writeMu` 内仅摘取待发缓冲，`RoundTrip` 网络发送移到锁外并通过 `sendMu` 串行化保证序号顺序；`Close()` 第一时间在锁内原子置 `closed` 并唤醒等待者，杜绝 `Close` 超时后与 `Write` 交错导致的静默丢数据及持锁网络 I/O 卡顿。
- **路由、旧系统分应用与代理传输细节（`A-01` / `A-20` / `A-26`）**：
  - 重构 `reconcileUserRouteRule`：改为**一次性合并** `ruleObj` 与自定义 JSON 为最终 `Map` 后写入 `_hack_config_map`（并清空 `_hack_custom_config`，彻底消除序列化时的二次盲 merge 覆盖）；按 sing-box 1.14.10 严格 `RuleAction` 各动作白名单字段清洗（非 `route` 动作移除非法 `outbound`/`sniff_override_destination` 等冲突键、`outbound` 仅允许非空字符串并拒绝对 `route` 动作输出空 `outbound`、`route-options` 空配置与互斥项自动收敛）。
  - Android 5–9 `procfs` 分应用路由查找现在使用目标地址端口过滤 `rem_address`、排除 `TIME_WAIT`/`CLOSE`/`LISTEN` 状态行，且在本地通配端口匹配到多个不同 UID 时返回歧义 `-1` 而非盲猜第一行，杜绝把其他 App 残留连接的归属错配给当前连接。
  - Clash API `/group/{name}/delay`：显式传入 `?url=` 时不再对 `URLTest` 组静默改用组内 `g.link`（仅在未指定 `testURL` 时才回退调用组自身 `URLTest`）；内置面板静态服务新增 `X-Content-Type-Options`、`Referrer-Policy` 与 CSP 安全响应头。
- **XHTTP / TFO / 客户端本地细节修复**：
  - Mihomo `xhttp.Conn` 的 `SetReadDeadline` / `SetWriteDeadline` / `SetDeadline` 改为返回 `nil` 的非破坏性空操作（配合 `NeedAdditionalReadDeadline`），不再向标准 `net/http`、mux 或客户端 TLS 写关闭路径返回 `EINVAL`（修复 CI 未覆盖的 `listener/inbound` `TestInboundVless_XHTTP` 失败）。
  - `tfo.go` `slowOpenConn` 在底层 TCP 连接建立前缓存 `SetDeadline`/`SetReadDeadline`/`SetWriteDeadline` 并返回 `nil`，建连完成后立即应用缓存的 deadline，不再返回 `EINVAL` 丢超时设置。
  - 节点选择器（`select=true`）切分组 Tab 后立即对当前可见 Tab 应用搜索过滤（原先只过滤持久化的初始 `selectedGroup`）；单节点 IP 探测协程取消时立即关闭临时测试 `BoxInstance`，加快打断阻塞中的原生探测。
  - `TrafficLooper` 内存持久化去重水位移至 `withTransaction` 成功提交后再更新，事务回滚时不再丢失已回滚的字节计数（下个周期自动重试）；插件 TOFU 证书校验支持 Android v3 签名证书 lineage 包含关系滚动更新（作者正常轮换密钥不再误拒）；导出日志脱敏补齐带引号 `private_key="..."`、`auth=`、逗号后 `token=`、`server_password` 及无 scheme `user:pass@` 口令遮蔽；CI 发布步骤显式设置 `overwrite_files: false` 防覆盖已发布 Release 资产。
- **构建工具链固定修正（`init.sh`）**：移除 `init.sh` 中的 `gomobile init` 调用（该命令在内部忽略 `GOBIND` 并执行 `go install golang.org/x/mobile/cmd/gobind@latest`，违背 commit 固定原则），改为编译固定 commit `17d6af34` 的 `gomobile-matsuri` / `gobind-matsuri` 后用 `go version -m` 强制校验二进制模块版本包含固定 commit。注：经复核确认原 `build.sh` 本就通过 `GOBIND=gobind-matsuri` 使用固定 commit 生成胶水，本次修正旨在消除构建环境残留未固定工具与脚本自相矛盾的问题。
- **明确不做改动的复核项（避免破坏既有设计）**：不为 STUN 测试 socket 加 `protect()`（STUN 本应按 TUN 内当前路由规则测量对应出站链路的 NAT 行为，强行 `protect` 会绕过 VPN 并向 STUN 服务器暴露物理公网 IP）；不改动 `mihomo` 原生 TUIC ECH 与 `CustomCAOnly` 子分支（NekoPro 常规 TUIC 走 sing-box 原生，桥接 `vless_xhttp` 不映射 ShadowTLS/Restls 子选项，均不可达）。

### v1.5.10-rc2 预览版改动日志 (2026-12-23)

- **`sing-box 1.14.10` 严格规则兼容与配置链路修复（`A-01` / `A-12`）**：修复自定义路由规则 JSON（`rule.config` 声明 `route-options` / `reject` / `hijack-dns` / `sniff` / `resolve` 或覆盖 `outbound`）时残留默认 `outbound` / `action: "reject"` 导致 `1.14.10` 严格解析启动失败的回归；修复 `Hysteria v1 FakeTCP` / `NekoBean` 作为链式出口跳时 `pastInboundTag` 未初始化崩溃。
- **Go 双内核连接、DNS 与协议栈修复（`A-02` / `A-03` / `A-04` / `A-14` / `A-15` / `A-16` / `A-24` / `A-25` / `A-26`）**：修复 `v2rayquic` / `v2raygrpc` 首次切网 `InterfaceUpdated` 后永久 `net.ErrClosed` 变砖；为 `masque` / `vless_xhttp` / `anytls` 补齐活跃流引用计数，防止切组或 `CloseIdleConnections` 硬杀进行中的连接及未引用节点探测泄漏；DoQ 读写超时透传 `ctx.Err()` 并优雅退役黑洞 QUIC 连接；修复并发切节点 `registerInterrupt` 失败时的 `trafficcontrol` 僵尸连接泄漏、跨会话 FakeIP 地址段禁用重开越界缓存、`fallback` DNS 未引用时误 `Reset()` 共享成员、Mieru `HANDSHAKE_NO_WAIT` 本地提前关闭误轮换健康 mux、Clash API `/group/{name}/delay` 嵌套组 `direct` SSRF 校验遗漏，以及 `sing-box` REALITY 证书签名改为常量时间 `hmac.Equal`。
- **`libcore` 跨层边界、启动与旧系统分应用路由（`A-08` / `A-09` / `A-13` / `A-17` / `A-20` / `A-27`）**：统一 Android 10+ 本地 DNS 的 VPN 物理网缺失哨兵（`-1L`），消除 UI 测速切网期间向 `tun0`/FakeIP 的 DNS 泄露，同时放行仅代理模式（`ProxyService`）与第三方 VPN/局域网共存时的本地 DNS；`queryDNSOverSocks5` 区分本地 SOCKS5 握手失联与远端 `1.1.1.1:53` 失败，确保自动回退 `8.8.8.8:53` 且不触发 `TrySocks5` 直连泄露；`InitCore` 先初始化日志再异步解压资产（消除主线程跨进程 `flock` 阻塞）；`SpeedTestSession` 取消/关闭时即时打断阻塞中的 `box.Start()`；`procfs` 补齐双栈 `::ffff:` 与通配符 UDP 查找以修复 Android 5–9 分应用路由；保留服务上下文修复 `ResetAllConnections(false)`。
- **Android `:bg` 服务生命周期、订阅、流量与 UI 调度（`A-05` / `A-06` / `A-07` / `A-10` / `A-11` / `A-18` / `A-19` / `A-21` / `A-22` / `A-23` / `A-28` / `A-29` / `A-30`）**：阻止 `Stopping`/已停止状态收到 `RELOAD` 时复活用户主动停止的服务并处理 Android 12–15 前台异常；加锁同步 `BoxInstance` 创建/关闭与 `VpnService.startProcesses` 销毁回滚，并在 `stopRunner` 等待前主动中断阻塞启动；消除 `TileService` `bindService` 失败时的同步无限递归 `StackOverflowError`；`TrafficLooper` 引入脏标记按增量广播并在单事务内批量落盘；修复订阅端点指纹匹配的纯改名节点被 `AbstractBean.equals` 丢弃及自定义 JSON 破坏指纹匹配；串行化 Doze 休眠唤醒、修复在线切换 VPN↔Proxy 重启目标与 `:bg` `Executable.killAll` 误杀 UI 测速插件；修复节点搜索乱序/主线程查库/被刷新覆盖、单节点 IP 探测与测速并发冲突、全局自定义配置修改重载提示及关于页重复版本前缀（`VERSION_CODE=101`，APK `versionCode=505`）。

### v1.5.10-rc1 预览版改动日志 (2026-12-22)

- **核心升级 `sing-box 1.14.8 → 1.14.10`（同一稳定分支的补丁版本，配置格式不变）**：合入上游 62 个修复提交，包括 TUN TCP/NAT 连接泄漏与端口耗尽、deadline 定时器导致连接无法释放、全局 logger 驻留、v2ray H2 / gRPC-lite 拨号 goroutine 泄漏与空消息读取、UDP/QUIC 嗅探资源耗尽、WireGuard 被误识别为 BitTorrent、IPv6 `tcp_multi_path` 与 SOCKS5 UDP 中继；同步 `sing-tun` / `sing-quic` / `sing-shadowsocks` / `wireguard-go` 等依赖。路由与 DNS 规则动作开始拒绝未知字段，NekoPro 的 `sniff_override_destination` 补丁已保留并验证。
- **外部 UI 下载安全**：在 NekoPro 已有的路径穿越/符号链接/体积限制之上，额外合入上游 `filepath.IsLocal` 校验；保留 `sing-anytls v0.0.13`（上游仍为 v0.0.11）与 NekoPro 的缓存数据库锁与损坏恢复逻辑。
- **Mieru `v3.40.0 → v3.41.0`**：修复 UDP 会话关闭时的数据丢失，优化 UDP 重传与 TCP 分片模式（客户端兼容性不变）。
- **Mihomo WSS + ECH**：合入上游 `39a03b84`，使用 ECH 时不再改写外层 ClientHello 的 ALPN，仅在 ECH 内层使用 `http/1.1`，指纹更接近真实浏览器。
- **内置资产**：MetaCubeXD 更新至 `v1.281.0`（保留本机回环 `config.js`），Yacd-meta 更新至 `v0.9.0`（`gh-pages@4ca0ede7`，含两项连接列表显示修复）；`sing-geosite` 更新至 `20261220104844`。
- **libcore 适配**：实现 sing-box 1.14.10 新增的平台接口；新版 `sing-tun` 会在 VpnService TUN 描述符上探测 `TUNGETIFF` 以自动启用卸载（已核对 Android 8–9 允许应用对 TUN 执行全部 ioctl，Android 10+ 显式放行 `TUNGETIFF`），单元测试改用桩设备。
- **发布验证**：CI 覆盖升级基线改为上一正式版 `v1.5.9`（另保留 `v1.2.2` / `v1.5.1`）；`VERSION_CODE=100`。

### v1.5.9 正式版改动日志

- **纯蜂窝网与切节点稳定性**：将 `:bg` 服务的冷启动、切节点与 Doze 休眠唤醒重活全面移至后台 IO 线程，`DefaultNetworkListener` 改用独立 `HandlerThread` 并在建 TUN 前后主动探测同步底层物理网络；重载改为就地保留前台通知以消除 Android 12–15 后台拉起异常，修复快速连续切节点及异步回声导致的选择覆写与卡死。
- **网络切换与连接中断**：过滤链路本地/回环及禁用 IPv6 时的地址变更，避免蜂窝网 IPv6 SLAAC 临时地址触发全量清流风暴，同时确保断网恢复同 PDN 时清理半开死链；路由在途拨号绑定至 `Selector` / `URLTest` 中断组，切节点立即取消旧拨号，移除 WebSocket 关闭时的 15 秒同步阻塞写。
- **DoH / DoQ / DoH3 / FakeIP 与 DNS 策略**：DoH HTTP/2 补齐 15s 空闲心跳与 5s Ping 超时，死链 EOF 自动触发一次快速重试（显式关闭/重置仍立即中止）；DoQ / DoH3 补齐保活与空闲清理，UDP 复用器加入 30s 空闲超时；默认直连 DNS 升级为阿里 + 腾讯双 DoH（`223.5.5.5` + `1.12.12.12`），新增「直连 DNS 允许回退系统 DNS」可选开关；FakeIP 取消按分组 `cache_id` 隔离并缩短应答 TTL 至 5s，切节点同步清理 detour DNS 缓存，直连 DNS 策略通过 `route.default_domain_resolver` 生效，状态栏连接测试预算提升至 8s。
- **Go 双内核协议与安全加固**：修复 `libcore` SOCKS5 跨源重定向及 Clash API 延迟测试 / 外部 UI 下载的 SSRF 校验缺口；修复 Mihomo XHTTP / MASQUE / Mieru / VLESS Vision & Encryption / REALITY 及 `sing-box` `v2raygrpc` / `v2rayquic` / `ssh` / `tfo` / `trafficcontrol` 等数据竞争与句柄泄漏；升级 `github.com/gobwas/ws` 至 `v1.6.0` 修复 `GO-2026-7150`。
- **订阅、配置与发布验证**：订阅刷新新增端点指纹二次匹配，节点改名自动保留原 ID 不再破坏前置/落地代理引用，分组列表高亮前置/落地代理失效警告；修复 Shadowsocks SIP022 `%3A` 解析、自定义 CA 与证书指纹冲突 fail-closed 校验、备份恢复保留本机 `pluginCertPin:*`、`ConfigEditActivity` `ActivityResult` 回传与 `TileService` 断连重连；更新内置 `sing-geoip`（`20261212`）与 `sing-geosite`（`20261216034132`），并在 CI 中验证从 `v1.5.8` 与 `v1.5.9-rc1` 覆盖升级。

### v1.5.9-rc1 预览版改动日志 (2026-12-17)

- **纯蜂窝网与切节点卡死/断流根治（`F-01` / `F-02` / `F-04` / `F-06` / `F-07` / `F-08`）**：
  - 将 `:bg` 服务冷启动/切节点/Doze 休眠唤醒中的重活（`Executable.killAll`、`proxy.init`、`startProcesses`、`selectOutbound`、`sleep/wake`）与 `ProxyInstance` 标题查询全部移出 `:bg` 主线程至 `Dispatchers.IO`；`DefaultNetworkListener` 改用独立 `HandlerThread` 并在冷启建 TUN 前后主动探测并同步物理底层网络，消除主线程饿死与 `underlyingNetwork` 为空/陈旧问题。
  - 修复快速连续切节点与异步 `selector_OnProxySelected` 启动/回声回调互相覆写 `DataStore.selectedProxy` 导致的跨组切换丢失与节点回弹；重载重启改为就地保留前台服务通知，不再先退前台再无保护重拉 `startForegroundService`（消除 Android 12–15 后台 `ForegroundServiceStartNotAllowedException`）。
  - 过滤链路本地/回环及关闭 IPv6 时的 IPv6 地址，仅在活跃地址被移除或网卡/句柄变更、以及断网恢复同 PDN 时触发 `resetAllConnections(true)` 并加入防抖；运行期断网改传 `setUnderlyingNetworks(emptyArray())`。
  - `sing-box` 路由派发的在途出站拨号绑定至 `Selector` / `URLTest` 中断组，切换节点立即取消旧拨号（消除 `report handshake success: connection refused` / `endpoint not connected`）；移除 `v2raywebsocket.WebsocketConn.Close()` 15 秒同步阻塞写。
- **蜂窝网 DoH / DoQ / DoH3 / FakeIP / DNS 策略全面加固（`F-03` / `F-05` / `F-10` / `F-14` / `F-18` / `F-25` / `F-39`）**：
  - DoH `http2.Transport` 补齐 `ReadIdleTimeout` (15s) + `PingTimeout` (5s) 与 `http.Transport` `IdleConnTimeout` (45s)，死链超时主动关闭旧连接并对复用的陈旧连接 `EOF` 做一次快速重试（显式 `Reset`/`Close` 仍立即中止）；修复 DoH / DoH3 超时取消时的池化缓冲 UAF 数据竞争；DoQ / DoH3 补齐 `KeepAlivePeriod` (15s)、超时失效剔除与 `IdleConnectionKeeper`；UDP DNS 复用器增加 30s 空闲超时。
  - 默认直连 DNS 升级为阿里 + 腾讯双加密 DoH（`223.5.5.5` + `1.12.12.12`），设置页开放「直连 DNS 允许回退系统 DNS」可选开关，状态栏连接测速预算提升至 8s。
  - FakeIP `cache_file` 取消按分组 `cache_id` 隔离并缩短 FakeIP 应答 TTL 至 5s，切换 IPv6 模式按地址族独立清理，根治跨组切换 `missing fakeip record`；`Selector` / `URLTest` 切换同步 `Reset()` 经其 detour 的远程 DNS 传输并清理 DNS 缓存；直连 DNS 策略（`domain_strategy_for_direct`）正式生效于 `route.default_domain_resolver`，服务器解析策略 `auto` 不再强行覆写为 `prefer_ipv4` 且迁移至 `domain_resolver`。
- **Go 双内核协议可靠性与安全收口（`F-11`..`F-13` / `F-15` / `F-19`..`F-23` / `F-26`..`F-36` / `F-42`）**：
  - 修复 `libcore` SOCKS5 跨源重定向 SSRF 校验在 UI 进程（`mainInstance == nil`）Fail-Open 漏洞，改为经 SOCKS5 隧道执行 TCP DNS 校验并 fail-closed 拦截非公网 IP；收紧 Clash API `/proxies/{name}/delay`、`/group/{name}/delay` 与 `downloadExternalUI` detour 分支的 SSRF 校验，移除 `urltest` 15s 硬编码截断并加 `sync.Once` + `DisableKeepAlives`。
  - 修复 Mihomo XHTTP `packet-up` 缓冲复用竞争、`xhttp.Conn` 读写共用定时器错乱、MASQUE `dialEx` 不可取消阻塞与 `http3.Transport` 泄漏、Mieru 超时/`NO_WAIT` 死链代际轮换失效、VLESS `WriteBuffer` 缓冲泄漏 / `PacketConn` 帧错位 / `vision.Conn` 数据竞争 / `encryption` 不可取消等待、Mihomo/sing-box REALITY fallback 无并发与字节上限及切片越界、双栈/并发拨号输家协程未取消。
  - 修复 `trafficcontrol.Manager.leave` 与 `/connections` `ClosedAt` 竞争、`v2raygrpc`/`v2rayquic` 持锁忽略 `ctx` 与关闭竞态、TFO `Write`/`Close`/`WriteTo` 竞争、`ssh` 缺 keepalive 死链钉住、QUIC/H3 动态 ECH 拒绝未重试、Android `interfaceMonitorStub` TUN 防回环前缀追踪、测速远程 DNS 排除 `local`/`direct`、`BoxInstance.Close()` 先取消 `baseCtx`、`vless`/`vmess`/`trojan` 拨号失败漏关连接、`v2rayhttp` H2 握手计时器未在 `WroteHeaders` 停止、`URLTest` `uint16` 容差溢出、以及 `v2rayapi`/`clashapi /gc`/`mixed`/`cachefile`/`ResetAllConnections(false)` 边角缺陷；为 `mieru`、`vless_xhttp`、`masque`、`anytls`、`v2raygrpc` 补齐 `IdleConnectionKeeper`。
- **订阅、分组、协议校验与 Android 基础设施修复（`F-09` / `F-16` / `F-17` / `F-24` / `F-37` / `F-38` / `F-40` / `F-41`）**：
  - 订阅刷新新增唯一端点指纹二次匹配，节点改名自动保留原 ID 不再破坏前置/落地代理引用；删节点/清分组前先快照活跃服务依赖图，并在分组列表显示前置/落地代理失效告警提示；修复 Shadowsocks SIP022 `%3A` 百分号编码链接解析。
  - 外部 Hysteria 1（`faketcp`/`wechat-video`）及 V2Ray/TUIC/Hysteria 1&2 同时配置自定义 CA 与 SHA-256 指纹时改为 fail-closed 拒绝，Hysteria 1 UDP 编辑页恢复显示证书指纹输入框；备份恢复保留本机 `pluginCertPin:*` 插件签名固定哈希。
  - 隔离 `:bg` 按 PID 的 `tmpcfg` 避免冷启动清理竞态；`ServiceStateObserver.stopAndAwait()` 断连时主动重连；`ConfigEditActivity` 通过 `ActivityResult`（超 128 KiB 自动落私有临时文件）回传编辑结果防止后台杀进程丢失自定义 JSON；修复 `TileService` 死亡重连、`triggerFullRestart()` 超时解锁及 `QuickToggleShortcutCreator` 非导出冲突。

欢迎重点在纯蜂窝网与弱网环境下验证连续跨组/组内切换节点、DoH/FakeIP 恢复、后台切网与待机唤醒表现。

### v1.5.8 正式版改动日志

- **SSH 升级提醒**：使用密码登录的节点需要填写经核实的服务器主机公钥。缺少公钥时提示修正配置，固定规则不会因该错误被跳过。
- **Android 服务**：修正服务销毁与重连的先后顺序，旧会话先结算流量，再让新会话加载数据。旧 VPN 不再关掉新会话的连接保护；取消 DNS 请求后不再交付迟到的结果。
- **组内切换和切网**：热切换只关闭原选择器的连接。切网时重建 MASQUE、VLESS XHTTP 和 Mieru 客户端；继续使用内嵌 Mieru，调整握手失败清理与超时处理。
- **订阅和配置**：修正订阅草稿版本冲突、证书指纹编辑及快捷开关标题，导出备份改为流式处理。使用固定节点的路由规则请与分组和节点一起备份、恢复。
- **发布验证**：更新 Android 核心依赖，四种架构的 APK 均纳入依赖扫描；增加从 v1.5.7 和 v1.5.8-rc4 覆盖安装的回归检查。

### v1.5.8-rc4 预览版改动日志 (2026-12-13)

- **组内热切换**时只中断旧选择器下的连接，避免全局重置误关刚建立的新连接。切换网络时重建 MASQUE、VLESS XHTTP 和 Mieru 客户端，并取消卡住的 SSH 握手。
- **Mieru** 沿用 Mihomo v1.19.35 原版 `mieru.go`。取消握手时，桥接层会关闭对应会话。连续两次等待握手响应超时或收到 EOF 时，桥接层会替换客户端，已建立的连接可继续传输。修正 `NO_WAIT` 模式下的首包等待和超时处理。
- **Android 后台服务**断联后重试绑定，忽略旧服务的迟到回调。编辑当前节点时重载服务，避免直接停机。修复 VPN 与代理服务同时启动时的通知冲突。
- 修复**订阅草稿**恢复和并发更新的版本冲突，补齐证书指纹编辑与清理，改进自定义配置预览及快捷开关标题。

建议重点验证 Mieru 冷启动、连续切换节点、移动网络与 Wi-Fi 互切及待机唤醒。实际节点的长期稳定性仍需真机确认。从正式版升级且使用 SSH 密码登录的用户，请先核实并填写服务器主机公钥。

### v1.5.8-rc3 预览版改动日志 (2026-12-13)

- 所有 Mieru 节点统一使用内嵌客户端。[Mihomo v1.19.35 的 Mieru 出站文件](https://github.com/MetaCubeX/mihomo/blob/v1.19.35/adapter/outbound/mieru.go) 原样引入，底层依赖仍为 Mieru v3.40.0。
- 移除 RC2 的独立客户端、本地端口映射和额外进程。握手与多路复用按节点配置执行，保留分组 DNS、UDP MTU、握手失败清理、切网重建连接池和 15 秒连接测试。
- RC2 可用于对照。请在同一网络、相同节点和相同握手设置下比较冷启动和切网表现。尚未确认所有真机握手超时均已解决。正式版用户升级前请留意 RC1 的 SSH 主机公钥要求。

### v1.5.8-rc2 预览版改动日志 (2026-12-13)

- 参考 [Husi 的 Mieru 接入方式](https://github.com/xchacha20-poly1305/husi/blob/4bfa61c9382310d5d99699e07ad499b04a10d075/composeApp/src/jvmMain/kotlin/fr/husi/fmt/mieru/MieruFmt.kt)，APK 内置官方 Mieru v3.40.0 客户端。普通单端口节点优先使用独立进程和标准握手，无需另装插件，订阅原配置保持不变。
- 独立进程通过本机随机认证连接，出站经 NekoPro 转发以保留 VPN 保护和分组 DNS。每个内核实例最多使用四个 Mieru 进程。端口范围、流量特征、自定义配置及超额节点保留内嵌实现。
- 内嵌 Mieru 在握手失败时关闭残留会话，切网重置后重建连接池。Mieru 节点的首页连接测试和 URL Test 超时调整为 15 秒。
- 从正式版升级时请留意 RC1 的 SSH 主机公钥要求。欢迎反馈 Mieru 冷启动、切网重连及节点切换结果，日志请去除账号与订阅链接。

### v1.5.8-rc1 预览版改动日志 (2026-12-13)

- **升级提醒**：Android 内置 SSH 节点使用非空密码登录时，必须填写服务器主机公钥。请先向服务提供方核实公钥，再编辑旧节点。
- **服务与切换**：切入或切出带顶层自定义配置的节点时重建内核。切换 VPN 与代理模式、恢复备份或重启前等待后台确认停机。统一 Android VPN 与内核的 TUN 地址、MTU 和 IPv6 模式。
- **流量与节点**：修正选择器链路各跳流量结算，避免重复计入全局。节点换址后清除旧测速数据，批量清理前复核分组与最新状态。
- **订阅与备份**：修正自动更新首次等待时间，保存过期草稿时提示冲突。备份改为流式导出，恢复后同步自启设置。
- **其他修复**：同步自定义 CA 更新，完善共享 UID 应用识别、路由及规则资源重载，更新 Go 工具链至 1.26.12。

欢迎重点反馈连续切换节点、VPN 与代理模式互切、订阅后台刷新及升级后自启的表现。

### v1.5.7 正式版改动日志

- **按应用分流**：应用规则使用当前 VPN 会话实际建立的 IPv4/IPv6 地址来查询应用 UID。不改变系统分应用名单。
- **流量统计**：服务销毁时结算所属会话的剩余流量。组内热切后，仍被固定规则引用的初始节点继续单独计量。
- **订阅与备份**：提交阶段取消不再把已落库的订阅回滚成旧文件。变更订阅来源时先保存分组，成功后再清理旧缓存。若路由规则指定具体节点，请从同一份备份同时恢复「分组和配置」与「路由规则」，避免旧数字 ID 指向别的节点。
- **导入与热切**：Clash Mieru 多端口和范围分别保留，错误列表不会部分导入；Hysteria 2 JSON 不再误判为 Hysteria 1。Android 不支持 Tailscale 出站：未选中的候选可隔离，选中或由固定规则引用时明确报错。升级保留现有 Selector 开关；若 RC1 已改变你的选择，需要手动调整一次。
- **规则资源**：GeoIP、GeoSite 与 SRS 在替换前解码校验，校验失败保留旧库。接受兼容的 SRS 1–5。沿用 RC1 的证书指纹、GeoSite 缺分类与读盘失败区分、已发布摘要校验和日志修复。

### v1.5.7-rc1 预览版改动日志 (2026-12-12)

- **全协议证书指纹 Fail-Closed 收口、GeoSite 损坏库隔离与规则校验加固（`V-01` / `V-02` / `V-03`）**：
  - 将 VLESS（含 `vless_xhttp`）、VMess、Trojan、HTTP(S)、Hysteria 1/2、TUIC、AnyTLS、Juicity 的 URI 链接、Clash YAML 订阅与出站构造器统一升级为 `parseCertSha256PinListStrict` fail-closed 严格校验：凡配置非空畸形 SHA-256 证书指纹（或在不兼容证书 SHA-256 锁定的 MASQUE Clash 条目上配置 `fingerprint`）均直接拒绝解析/构造，彻底杜绝畸形指纹静默回退至未锁定普通 CA 校验。
  - 在 `sing-box/common/geosite` 拆分导出 `geosite.ErrCodeNotFound` 哨兵错误（仅当类别键不存在于索引表时触发）：对规则库未收录类别（新增 `claude` → `anthropic`、`chatgpt` → `openai` 同义映射）继续单规则安全降级为空规则集，而对截断或 I/O 损坏的 `geosite.db` 载荷严格保持 fail-closed 报错中止。
  - 收紧 `AssetsActivity` 地理规则 `.sha256sum` 摘要校验：API 明确发布 `.sha256sum` 资产时强制校验摘要（任何拉取失败或内容不匹配均拒绝覆盖本地规则库），Web 重定向免配额回退分支仅在显式 `HTTP 404` 时跳过摘要。
- **Selector 分组容错与存量热切迁移、规则资产更新、Clash API `/upgrade/ui` SSRF 防护与日志安全（`P2-F01`..`P2-F10`）**：
  - 修复 Selector 分组中任一未选中的独立节点参数损坏时连坐阻塞当前健康选中节点启动的问题（`buildSelectorMembersSafely` 原子回滚隔离非选中损坏节点，选中节点自身故障仍保持 fail-closed）；将 `ProxyGroup.isSelector` 默认开启并为存量老分组执行一次性 `migrated_selector_default_v157` 自动升级，消除老用户切节点频繁回退全量重载断流。
  - 修复 `ClashAPI` `POST /upgrade/ui` 在未配置 `external_ui_download_url` 时默认拉取 Yacd 覆盖内置离线 `metacubexd` 面板的问题，补齐 `https://` 与公网路由 IP 拨号/重定向 SSRF 拦截及启动期 `metacubexd` 自愈重提；修复 `MetaCubeX/meta-rules-dat` 仅预发布仓库 `releases/latest` 404 无法更新与 `geoip`（8 位）/ `geosite`（14 位）跨量纲版本号倒置覆盖问题。
  - 修复 `sing-box/log/observable` 并发 `SetLevel`/`Log` 数据竞争（改为 `atomic.Uint32` 并纳入 CI `-race` 门禁）；将 `InitCore` 与设置页日志缓冲区严格限制在 `50–8192 KB` 防止 32 位溢出与启动 `OOM`；外部导出日志默认强制脱敏代理地址并扩展 `.win`/`.ms`/`.ovh`/Punycode 域名后缀；统一剥离 Hysteria/TUIC/Juicity/MASQUE/AnyTLS/HTTPS 的 `SNI` `:port` 后缀并在 AnyTLS 存在证书锁定时抑制节点级 `insecure`；校验桌面快捷方式 `profileId` 有效性并清理 `VpnService` 重复 `setMetered` 调用。

### v1.5.6 正式版改动日志 (2026-12-12)

- **规则分流启动崩溃根治、VPN 销毁资源回收与 TUN 子网/热切对齐**：
  - 修复规则分流模式下引用当前 `geosite.db`/`geoip.db` 未收录类别（如官方 `SagerNet/sing-geosite` 不含的 Loyalsoldier 扩展类别 `geosite:win-spy`、`gfw` 等）时直接中断 `Router` 初始化导致无法开启规则分流的 P0 故障：新增 `nekoutils.ErrGeoCodeNotFound` 单规则故障隔离（打印 `Warn` 告警并将缺失类别降级为空规则集，底层库损坏仍保持 fail-closed），同时内置 `apple-cn` → `apple@cn`、`google-cn` → `google@cn`、`steam-cn` → `steam@cn`、`category-games-cn` → `category-games@cn` 同义回退。
  - 修复 `BaseService.onDestroyCleanup()` 遗漏关闭 `VpnService.conn` TUN 文件描述符、`Libcore.stopProtectServer()` Unix Socket 及未同步复位 `State.Stopped` 的生命周期资源泄漏问题。
  - 将 `ConfigBuilder` 传入 `sing-tun` 的 IPv4 前缀与 `VpnService` 统一对齐为 `/30`，并为新建/新导入的订阅分组默认开启 `isSelector = true` 分组热切，避免每次切换同组节点回退全量重载断流。
- **阿里云/Cloudflare 等 CDN 403 深度兼容、SNI 端口净化与全协议证书指纹锁定**：
  - 修复 VLESS / VMess / Trojan 在 `ws`、`httpupgrade`、`http`(H2)、`xhttp` 传输下未显式填写 `sni` 时未回退使用 `host` 作为 TLS `server_name`（触发国内 CDN 边缘 TLS SNI 与 HTTP `Host` 不一致域前置防护返回 `HTTP 403`）的问题；同步为 `v2rayhttpupgrade` 与 `v2rayhttp` 补齐默认浏览器 `User-Agent`、标准端口剥离及 HTTP/2 `:authority` 回退。
  - 修复从 `Host: example.com:8443` 推导 TLS SNI 时误将 `:port` 拷入 `sni` 的问题。
  - 新增纯 Kotlin API 21 DEX 兼容的 `CertificateSha256Pins`，打通 VLESS、VMess、Trojan、HTTP(S)、Hysteria 1/2、TUIC 的 `pinSHA256`/`pcs` 与 Clash 64 位十六进制 `fingerprint` 叶子证书 SHA-256 锁定（`certificate_sha256`）及 Kryo/URI 无损往返。
- **Mieru / VLESS-XHTTP / SS-2022 / AnyTLS 订阅兼容与 GitHub 限流免配额降级**：
  - 升级默认订阅请求 `User-Agent` 携带 `mihomo/1.19.34` 与 `clash.meta` 标识，解决主流订阅面板不向客户端下发 `mieru` 节点的问题；同时兼容 Clash YAML `mieru` 的 `ports` 列表/端口范围写法及上游 `mieru://<base64 protobuf>` 分享链接原生解码。
  - 完整保留并映射 Mihomo Clash YAML `xhttp-opts` 顶层扩展参数（`no-grpc-header`、`x-padding-*`、`uplink-*`、`session-*`、`seq-*`、`sc-*`、`reuse-settings`、`download-settings`）及自定义 `headers`；修复 Shadowsocks-2022 明文 SIP002 链接密钥含 `/` 解析失败、`AnyTLSFmt` 空安全与 `idle_session_*` URI 往返。
  - 为 `AboutFragment` 版本检查与 `AssetsActivity` 规则更新新增 `api.github.com` 403/429 限流自动回退 `github.com/.../releases/latest` 302 重定向免配额解析与 `.sha256sum` 摘要校验；收敛 `TileService` 异步竞态、`WebviewFragment` 正式版控制台日志噪音、`ConfigurationFragment` 测速覆盖流量显示及 PR 16 KB 对齐门禁脚本。

### v1.5.5 正式版改动日志 (2026-12-12)

- **VLESS+WebSocket CDN 403 兼容修复、绕过局域网路由补全、节点编辑与老安卓扫码修复**：
  - 修复 `sing-box` WebSocket 传输在未显式配置 `Host` 头时默认附带 `:443`/`:80` 端口且忽略 TLS `SNI` 回退、以及硬编码 `User-Agent: Go-http-client/1.1` 导致阿里云 CDN 等边缘返回 `unexpected HTTP response status: 403` 的问题；同时新增 `StandardV2RayBean` 向后兼容 Kryo v10 `headers` 字段，完整保留并校验透传 Clash YAML `ws-opts`/`http-upgrade-opts`/`http-opts`/`ws-headers` 中的自定义请求头（如 `Referer`、`User-Agent`、`Origin` 等）。
  - 修复 `arrays.xml` 中 `bypass_private_route` 路由表遗漏 `112.124.47.0/24` 与 `114.114.114.0/24` 两段公网 IPv4 导致流量绕过 VPN 泄漏的问题（合并规范为 `112.0.0.0/8` 与 `114.0.0.0/8`，保留全部 RFC 私有/特殊网段绕过）。
  - 修复节点编辑器（`ProfileSettingsActivity`）保存与移动分组时直接写回陈旧缓存 `ProxyEntity`、覆盖后台延迟/流量/IP 拓扑/排序更新的问题（改为写入前重新读取最新数据库行），并补齐节点与分组编辑页所有子对话框的 `FLAG_SECURE` 防截屏保护。
  - 修复 Android 5–8.1（API 21–27）相册二维码扫描中 `inJustDecodeBounds = true` 恒返回 `null` 导致误判「无法解码图片」的分支缺陷。
- **双内核加密/TLS/传输与控制面全量安全审计修复（`mihomo` / `sing-box` / `libcore` / `libneko`）**：
  - 修复 `mihomo` uTLS ECH 配置列表赋值方向写反导致 ECH 静默丢失、自定义 CA 未隔离系统根证书池（新增 `CustomCAOnly` 严格隔离）、REALITY 验签改用常量时间 `hmac.Equal`、MASQUE 配置 `peerPubKey` 时 `insecure` 误绕过公钥固定、MASQUE `l4proxy` 取消竞态及 `remote-dns-resolve` 允许 `system`/`dhcp` 与 DoH/H3 IP 字面量引导遗漏。
  - 修复 `mihomo` XHTTP HTTP/3 拨号 `gotConn` 永久死锁与取消路径响应体泄漏、`ReuseManager` 并发关闭竞态、`Range.Rand()` 整数溢出与 `session-length`/`x-padding-bytes`/VLESS Encryption padding 拒绝服务上限；修复 VLESS `recvResponse` 丢错、Vision `ReadBuffer` 递归改迭代并限制空填充帧上限（64 帧）、补齐 `FilterTLS` 互斥锁与直连切换顺序。
  - 修复 `sing-box` `mihomo_adapter` 以 `failClosedResolver` 替换 `SystemResolver` 杜绝明文 DNS 泄漏、`vless_xhttp` 严格校验无效证书指纹/uTLS 指纹及与 REALITY 的冲突、`mieru` 拒绝 FakeIP 传输、`LocalRuleSet` 与 `Selector` 回调空指针/竞态、`fallback` DNS 响应覆盖与 `observable` 关闭竞态；收紧 Clash API Cookie `GET`/`HEAD` CSRF 校验（拒绝 `cross-site`/`none`）、支持动态端口与 `::1` 回环来源，并修复外部 UI 下载临时目录路径。
  - 修复 `libcore` SOCKS5 重定向解析支持多 IP 校验回退并联动 `BoxInstance` 关闭取消、`assets_update` 仅对显式 HTTP 404 跳过 `.sha256sum`（网络错误改为 fail-closed）、STUN 拒绝公网服务器回传私有/广播/0 端口 `CHANGED-ADDRESS`/`OTHER-ADDRESS`、`BoxInstance.Sleep/Wake` 与 `Close()` 并发安全、`SpeedTestSession.GetResult()` 空指针防护及 `neko_log` 并发安全无锁读取。
- **协议解析、订阅消毒、备份安全与运行时稳定性加固**：
  - 订阅导入强制拒绝全量配置 `ConfigBean(type != 1)`、对 `ConfigBean(type == 1)`（含 `sn://config`）剥离 `detour`/`domain_resolver`/`tag`/`bind_interface`/`routing_mark` 等特权字段并限制 JSON 嵌套深度防 `StackOverflowError`；移除未维护的 `ini4j` 依赖改用有界 WireGuard INI 解析器（支持行内注释）；加固 Clash YAML 端口范围、SIP003 参数转义与 `http`/`https` 协议校验。
  - 修复 Trojan `?security=none` 明文降级、VLESS/Trojan ECH 参数往返、Juicity 畸形证书指纹 fail-closed、NaiveProxy 拒绝 `naive+http` 与 `host-resolver-rules` 注入、Hysteria2 `obfs` 类型校验、TUIC 丢弃不支持指纹时禁用 `allowInsecure`、Kryo v0 `StandardV2RayBean` 1 字节错位、Shadowsocks 导出误替换主机端口子串及 `isJsonObjectValid` 非字符串崩溃。
  - 备份导出与导入排除高危安全键（`pluginCertPin:*`、`allowFakeTcpRoot`、`globalAllowInsecure`、`allowInsecureOnRequest`、`allowAccess`），导入前严格校验所有 `KeyValuePair` 载荷并等待活跃服务停止；修复 `WebviewFragment` 忽略 Hash 路由查询参数及外部面板跳入本地控制器的问题；修复 `BaseService.onDestroyCleanup` 主线程 ANR、`ServiceNotification` 构建并发冲突、`DefaultNetworkListener` 改用单线程 IO 协程与 `Channel.UNLIMITED`、`TileService` Android 10+ BAL 授权弹窗、`ConfigurationFragment`/`RouteFragment`/`MainActivity`/`AssetsActivity`/`BlankActivity`/`QRCodeDialog`/`QuickToggleShortcut` 生命周期竞态，并在启动时清理陈旧 `tmpcfg` 与编辑草稿缓存。
- **构建链、依赖与 CI 供应链加固**：
  - 升级 Guava 至 `33.3.1-android`（修复 CVE-2023-2976）、移除 `ini4j`、将 JitPack 仓库严格限定至仅使用的两个模块并从 `buildSrc` 移除、恢复 `lint.xml` 中的 `TrustAllX509TrustManager` 与 `InsecureBaseConfiguration` 安全规则；加固 `libcore/init.sh`（去除 `chmod 777` 并校验 `gomobile` 提交哈希）与 `NekoBox/run`；CI 流程增加内置 WebUI 归档 SHA-256 校验、签名后立即销毁临时 keystore 及 `mihomo/transport/vless/...` `-race` 测试。

### v1.5.4 正式版改动日志 (2026-12-11)

- **核心运行时稳定性、流量结算与服务生命周期修复**：修复 `SagerConnection` 重启 `:bg`（`CONNECTION_ID_RESTART_BG`）路径在 `DeadObjectException` 后提前返回导致的无限重启循环，并补齐死亡监听解绑、陈旧 `binderDied` 过滤与跨线程可见性；修复代理链重复累加导致全局流量 3 倍虚高的问题，同时修复 Selector 模式下路由规则 `extraProxies` 节点流量漏计、关机回调 `ACTION_SHUTDOWN` 空实现丢尾段流量与 `ProxyInstance.close()` 并发竞态；修复 `SubscriptionConfigFileStore` 同进程并发绕过文件锁及协程取消导致的分组锁泄漏；补齐 `:bg` 进程启动期通知渠道初始化与 `PackageCache` 冷启动竞态防护。
- **双内核关闭收敛、真上传测速、DoH/DoQ 隔离与 Clash API 校验（`libcore` / `sing-box` / `mihomo`）**：修复 `BoxInstance.Close()`、`SpeedTestSession.Close()`、`sing-box` `Scope.Close()`、`CacheFile.Close()`、`anytls.Outbound.Close()`、`fakeip.Store.Close()` 与 `mihomo` `Masque.Close()` 并发提前返回成功或吞掉关闭错误的问题；修复上传测速在未收到有效 HTTP `2xx` 响应（仅读 64 字节即 EOF 或挂起）时误报成功，改为 `64 KiB → 256 KiB` 渐进分片并准确回传上传失败阶段；修复 `sing-box`（DoH/DoQ/TCP 复用）与 `mihomo`（DoH/DoQ）单次查询超时打断共享连接上并发健康查询的问题，并为 `mihomo` DoH 引入引用计数退役清理（防止 H2/H3 泄漏且保留切网黑洞超时轮换）与响应体上限；修复 WireGuard `IpcSet` 配置失败错误信息附带明文 `private_key`/`preshared_key`（同步在内核错误源头与客户端日志脱敏层双重遮蔽）；修复 WebSocket / HTTPUpgrade / HTTP 传输路径中的 `?` 查询参数被百分号编码为 `%3F` 塞进路径的问题；修复 Clash API `PATCH /configs` / `PUT /configs` / `PATCH /script` 对不支持设置项静默返回 `204` 的假成功，改为显式返回 `400`/`501` 并串行化 WebSocket 并发写帧；为 `mihomo` REALITY 回落探测增加超时与连接清理防慢速连接泄漏。
- **19 种协议导入安全、MASQUE DNS 保真与凭据收敛**：修复 MASQUE 导入保留「远程 DNS」开关却丢失自定义 `dns` 服务器列表的问题（新增向后兼容 Kryo v2/v3 持久化与链接/Clash YAML 往返）；修复 VLESS 在未启用 VLESS Encryption 时仍可保存并下发 `XHTTP + Vision` 导致内核拨号必拒的问题（编辑页自动隐藏/清理不兼容 Flow，出站构造与内核双重校验）；修复 SSH/Hysteria/SOCKS/VLESS-XHTTP 切换认证或安全模式后在分享链接、二维码或配置生成中残留已停用凭据/TLS 参数的问题；修复 Clash YAML 指定 64 位十六进制 SHA-256 `fingerprint` 时未清除 `allowInsecure`、Clash `socks5 tls: true` 静默降级明文、混合订阅含 `ssr://`/`brook://` 导致整份订阅失败、非严格 `sn://` 误导为 `127.0.0.1:1080`、Juicity `+` 号指纹损坏、Clash `hysteria` v1 丢 `auth`/`protocol`、显式 `client-fingerprint: none` 被全局指纹覆盖、`bypassLanInCore` 掩盖组播 `reject` 等兼容性缺陷。
- **大备份流式导入、编辑防丢、分应用与界面交互可靠性**：将备份导入/导出升级为流式 JSON 读写，消除可导出却无法导回 >32 MiB 备份的不对称限制并统一文件原子替换权限；修复订阅配置「保存并应用」期间继续输入被静默丢弃关页的问题；修复路由规则快速开关倒序写回数据库、分组列表拖拽/排序并发覆盖与节点切点重入丢弃；修复分应用管理冷启动完成前点击「自动选择」/「反选」/「清空」/「剪贴板导入」误覆写旧名单以及共享 UID 在「仅代理」与「绕过」模式下不互补的问题；修复 `SwitchActivity`/`ProfileSelectActivity` 旋转丢参、资源下载无上限校验、`LongClick*Preference` 复用视图监听串扰与监听泄漏；修正简中 `backup_summary` 与 `force_resolve_sum` 语义写反及外部仪表板密钥提示。

### v1.5.3 正式版改动日志 (2026-12-10)

- **Android 5–7（API 21–25）与 Android 14/15 兼容性全链路闭环**：彻底移除密钥、订阅快照、根证书及通用 Base64 编解码路径中的 API 26 `java.nio.file` 与 `java.util.Base64` 调用（统一改为同目录 `0600` 临时文件 + `fd.sync()` + 单次原子 `Os.chmod`/`Os.rename` 与 `okio.ByteString` Base64，消除跨进程 `chmod 0000` 竞态与老安卓闪退）；为 `VpnService` 声明 `systemExempted|specialUse` 及子类型属性并将 `:bg` 启动期数据库查询移出主线程（先同步拉起前台通知防 5 秒超时崩溃）；`BootReceiver` 兼容 Android 15 代理模式启动限制；新增 `NewApi` Fatal Lint、全包 DEX 字节码扫描（覆盖 `java.nio.file` 与 `java.util.Base64`）、Android 7.0（API 24）模拟器冒烟及 API 35 `v1.2.2`/`v1.5.1` 升级回归门禁。
- **全仓安全、隐私与控制面加固**：修复 SSH 私钥、WireGuard 私钥/PSK、AnyTLS 密码、TUIC/Juicity UUID 与 HTTP 密码明文展示及 `PreferenceBinding` 懒加载重建失效问题，为节点/分组/订阅配置编辑页与二维码弹窗启用 `FLAG_SECURE`；收紧 `HTTPClient`/`SpeedTest` 经 SOCKS5 重定向的 SSRF 校验，移除 `IpInfoStore` 失败静默直连回退，强制订阅配置编辑器与私有 DoH 弹窗遵守「仅连接时更新」与 `http://` 确认门禁；收敛外部面板 Cookie 作用域、本机参数护栏并移除面板注入脚本中的 ES2018 对象展开与 `async`/`await` 以提升旧版 WebView（API 24+ / Chrome 51+）兼容性；补齐日志导出合并 `.1` 轮转段、过滤分应用包名与 JSON 凭据字段。
- **双内核稳定性、切网恢复与路由/DNS 修复（`libcore` / `libneko` / `sing-box` / `mihomo`）**：修复 STUN 畸形 UDP 回包 panic、`BoxInstance` 空默认出站与生命周期竞态、`sing-box`/`mihomo` REALITY 空证书切片 panic、`neko_log` `Flock` `EINTR` 跨进程死锁与 TUN `fd` `FD_CLOEXEC` 泄漏；打通同接口 Wi-Fi 漫游（`onLinkPropertiesChanged`）全链路切网重置（含 `UpdateWIFIState`、`dns.Router.ClearCache()` 与 Juicity/AnyTLS 接口更新监听）；修复 `sniff_override_destination` 漏存 `RouteOriginalDestination` 导致的 UDP NAT 断流、FakeIP 写失败返回未落盘 IP、远程规则集无超时/无上限 OOM、ClashAPI `/connections?interval=` 溢出与 `CacheFile` 关闭竞态；修复 `mihomo` MASQUE 重连僵尸 TUN 读协程与 24h 证书自刷新、XHTTP `scMaxEachPostBytes=0-*` 死循环与 `Conn.deadline` 数据竞争、`mihomo/dns` 双栈空结果与 VLESS Encryption AEAD 验错。
- **节点选择、代理链、订阅并发与流量结算一致性**：修复 Selector 分组 `A → B → A` 切回、非活动成员变更即时重载与 Clash 面板选过期节点重载弹回旧节点；修复嵌套代理链双重反转、跳过坏链污染共享出站图、重复跳自环、链改名静默丢缺跳与全配置 `ConfigBean(type=0)` 混入；删除规则引用节点改为分块自动停用规则并保留缺失 ID（不再静默改走默认代理）；路由规则无效端口 token 拒绝扩权匹配全端口，限定 `hijack-dns` 入站作用域；跨进程订阅提交加 `FileChannel.lock()` 串行保护并将 `selectedProxy` 更新移出事务；列表拖拽重排改用 `LinkedHashMap` + 单事务 `updateUserOrder` SQL，批量删除保护当前活动节点，冻结确认框快照防误清误导，`TrafficLooper` 引入单调结算序号与重复 `ent.id` 聚合。
- **19 种协议兼容与核心 UI/编辑器可靠性**：修复 VLESS `security=TLS/Reality` 大小写明文降级、`XHTTP → Mihomo` 显式 `packetEncoding=none`、Mieru 非 443 往返与 `mierus://` 深链、Hysteria v1→v2 残留非 UDP 必崩与 `wechat-video` 绕过链泄漏、Clash YAML 裸 Base64 `ech-opts.config` PEM 包装、TUIC v5 空 `token` 误判、sing-box 1.14 `endpoints` 导入、`SOCKSBean.toV2rayN()` 往返与 MASQUE/WireGuard/Naive `+` 号保真；修复分应用总开关关不掉、开机自启开关不同步、隐私遮罩异步回填与重建失效、编辑页旋转丢自定义 JSON、备份 SAF 进程恢复文件被启动误删、扫码拒相机权退出与大图 OOM、资产滑删撤销竞态及 `PackageCache` 主线程 ANR。

### v1.5.2 正式版改动日志 (2026-12-08)

- **核心升级**：更新至 `sing-box 1.14.8`，合入 DNS 连接复用和网络恢复修复，保留 Android VPN 和组级 DNS 补丁。
- **VLESS 兼容性与导入修复（#17）**：支持 VLESS Encryption（`encryption=mlkem768x25519plus…`，TCP / XHTTP 经内置 Mihomo 桥接），导入导出保留该字段与 HTTP `method`；兼容 `insecure=1`、`peer`/`servername` SNI 别名；规范化 `client-fingerprint`（兼容 `none`/`chrome120`/`firefox120`/`safari16`，未知指纹回退标准 TLS）；按传输类型强制 WS/HTTPUpgrade 用 `http/1.1`、gRPC/H2 用 `h2` ALPN；WS `ed` 自动补全 `Sec-WebSocket-Protocol`；链接默认 XUDP；自动拼接终端换行折断或 `&amp;` 转义的分享链接，避免长 VLESS Reality 链接尾部参数丢失。
- **Mieru 兼容性与秒切优化（#17）**：支持上游/Mihomo 的 `mierus://`（含多端口绑定）导入与导出，保留 `traffic-pattern`（修复 `+` 号解码）；UDP 节点禁用 TCP Ping；导入校验账密、规范化枚举与 MTU；优化 Mieru 出站关闭耗时（1.5 秒有界等待后异步回收），消除切换节点卡顿 8–13 秒的问题。
- **Snell 连接稳定性**：取消硬编码 `reuse = true`，改为可配置且默认关闭（支持 YAML、`snell://` 链接与编辑页开关），修复长连接复用池超时引发的 `unexpected EOF` 与 `zero chunk has trailing data`。
- **测速、仪表板与规则体验**：单节点测速支持查看下载/上传期间 HTTP 响应延迟（「网络质量」），并将测速延迟同步显示到节点卡片右上角（与 URLTest 一致）；仪表板活动连接支持一键带入规则编辑器；JSON 编辑器保存前校验语法行列并提示未声明出站；脱敏诊断新增协议、传输类型与测速失败阶段。
- **稳定性、DNS 与日志脱敏**：跳过同节点重复的 `SelectorOnly` VPN 重载；死节点 IP 探测增加 5 分钟冷却与 `connection refused` 快速中止；私有网段与 FakeIP（`198.18.0.0/15`）反向 PTR 本地返回 `NXDOMAIN`、FakeIP 下 `HTTPS`/`SVCB` 返回 `NOERROR`；精简绕过应用列表日志并修复脱敏器遗漏 `.sb`/`.is` 及误伤包名的问题。

## 主要改动

相较上游 `MatsuriDayo/NekoBoxForAndroid`，本项目主要结构性改动包括（详细本地补丁清单见 [`docs/VENDORED_PATCHES.md`](docs/VENDORED_PATCHES.md)）：

- 将客户端配置生成迁移至 `sing-box 1.14` Typed DNS Schema、Endpoint 模型与新版路由/嗅探结构，支持按订阅组隔离的 `domain_resolver` 与有序 `fallback` DNS 传输。
- 直接采用上游原生 `sing-snell`（Snell v4–v6）与 `sing-anytls` 出站实现，并通过 `mihomo_adapter` 桥接 VLESS-XHTTP、MASQUE (Cloudflare WARP) 与内置 Mieru 出站（统一接入 Android VPN `protect` 与出站级严格 DNS 解析）。
- Clash API 仅监听本机回环地址，使用安装级随机 Secret，提供三层免密认证（同源 `HttpOnly` Cookie + `Document-Start` 脚本预注入 + CSRF 校验）与双内置离线仪表板（MetaCubeXD `v1.281.0` / Yacd-meta `v0.9.0`，独立子路由零重载秒切）。
- 对导入、分享、拓扑探测、通知栏与日志路径做敏感字段收敛与一键隐私遮蔽，避免记录或展示完整 URI、代理地址、密码、PSK 和 Token。

## 构建与内置资产校验

完整 Android 工程位于 [`NekoBox/`](NekoBox/)（Gradle Wrapper `8.10.2` 已通过 `distributionSha256Sum` 固定二进制校验和）。

```bash
# 需要：JDK 21、Go 1.26.0+、Android SDK、NDK 27.2.12479018 (r27c)
# 确保 ANDROID_HOME 与 ANDROID_NDK_HOME 指向有效目录
cd NekoBox

# 首次构建：安装固定版本的 gomobile/gobind 工具并编译 16 KB 页对齐的 libcore.aar
cd libcore
bash ./init.sh
bash ./build.sh
cd ..

# libcore.aar 会被安装到 app/libs；随后运行单元测试、Lint 门禁与打包
bash ./gradlew :app:testOssReleaseUnitTest :app:lintVitalOssRelease assembleOssRelease
```

APK 内置离线仪表板压缩包来源与 SHA-256 校验值如下：

| 内置资产路径 | 上游来源与版本 | 打包资产 SHA-256 | 许可证 |
| :--- | :--- | :--- | :--- |
| `NekoBox/app/src/main/assets/metacubexd.zip` | [`MetaCubeX/metacubexd` `v1.281.0`](https://github.com/MetaCubeX/metacubexd/releases/tag/v1.281.0)（`compressed-dist.tgz` 解包封装为 `MetaCubeXD-dist/`） | `b388f633d4a0c871289e33533551a25de1fc7486e56248eadbcf79b36d7bd50f` | MIT |
| `NekoBox/app/src/main/assets/yacd.zip` | [`MetaCubeX/Yacd-meta` `v0.9.0`](https://github.com/MetaCubeX/Yacd-meta/releases/tag/v0.9.0)（`gh-pages@4ca0ede71deccdcf1d7db8a668e8280d5c0f297d` 封装为 `Yacd-meta-gh-pages/`） | `dec23bb0faae5c9520a6e1a173571dcd28b37a9395e6d0f9cee0bc22bf7c5853` | MIT |

## 项目说明

- 本项目为独立个人维护的开源派生工程，**不是** `MatsuriDayo/NekoBoxForAndroid`、`SagerNet/sing-box` 或 `MetaCubeX/mihomo` 的官方版本，与各上游项目及其作者不存在隶属、合作或官方认可关系；文档中提及上游项目名称仅用于客观说明源码来源与协议兼容架构。
- 本项目不会在日志中故意记录或公开代理密码、PSK、Token、完整导入链接等敏感信息。
- 内置 Clash API 仅监听本机回环地址，并使用安装级随机 Secret 认证。
- 协议实现与前端面板来自多个上游开源项目；请同时遵守对应目录中的许可证与 [`NOTICE`](NOTICE) 第三方声明。
- 使用代理工具时，请遵守所在地法律、服务条款和网络管理要求。

## 上游与致谢

- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)
- [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo)
- [SagerNet/sing-snell](https://github.com/SagerNet/sing-snell)
- [MetaCubeX/metacubexd](https://github.com/MetaCubeX/metacubexd)
- [MetaCubeX/Yacd-meta](https://github.com/MetaCubeX/Yacd-meta)
- [throneproj/ThroneForAndroid](https://github.com/throneproj/ThroneForAndroid)（感谢参考其测速交互、测试套件与多 UA 回退链设计）
- [exclavenetwork/sing-juicity](https://github.com/exclavenetwork/sing-juicity)（感谢维护 sing-juicity 协议适配库）
- [Mahdi-zarei/speedtest-go](https://github.com/Mahdi-zarei/speedtest-go)（提供 Go speedtest 驱动核心）

## License & Third-Party Notices

本项目根许可证见 [`LICENSE`](LICENSE)（`GPL-3.0-or-later`），Android 应用沿用上游的 `GPL-3.0-or-later` 许可（详见 [`NekoBox/LICENSE`](NekoBox/LICENSE)）。
仓库内 vendored/派生组件及内置前端面板保留其各自原始许可证与附加条款（包括 [`sing-box/LICENSE`](sing-box/LICENSE) 中的名称与非关联附加条款、[`mihomo/LICENSE`](mihomo/LICENSE) 等）；完整的第三方开源组件归属、许可证及校验信息见 [`NOTICE`](NOTICE)。
