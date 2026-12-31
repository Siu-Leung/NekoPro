# Changelog

本文件归档 **NekoPro** 历次版本的完整改动日志。当前最新正式版说明亦可参见 [`README.md`](README.md)。

### v1.5.11 正式版改动日志 (2026-12-31)

> 基于 `v1.5.11-rc1`～`rc3` 多轮全量安全审计、红队收敛与真机回归验证。`VERSION_CODE=108`（APK `versionCode=540`），保持相同包名 `moe.nb4a.siu` 与正式发布签名，支持从 `v1.5.10` 及各候选版直接原地覆盖升级。

- **核心网络栈与边界安全加固（`libcore` / `libneko` / `sing-box` / `mihomo`）**：封堵自定义配置 `tor` 外部进程拉起与不受信任 Hysteria2 嵌套 `realm` / `http_client` 注入；加固跨源重定向代理钉死、DoH ECH CNAME 链解析与 AliasMode 校验、SSH 出站主机密钥默认严格校验及连接复用释放、DNS 复用器空 Question `NXDOMAIN` 防投毒与 `mDNS` 规范域名匹配、Clash API 严格 Origin / WebSocket Token 校验，以及 Mihomo UI 更新器 DNS/解压边界、自签 CA 公钥绑定与 DNS/XHTTP/MASQUE/ZeroTier 资源回收。
- **前置/落地代理防丢续接与交互诊断（保持 Fail-Closed）**：
  - 订阅刷新新增严格 1:1 归一化词干与地区编号槽位匹配（如 `HK03-S1` → `HK03-GTM`，区分 IPv4/IPv6、排除流量/到期提示节点与歧义槽位、跨协议族切换自动清理旧自定义 JSON），在机场同时改名与换入口时保留被引用节点 ID 并自动重置过期测速/IP 缓存。
  - 新增跨进程节点名称快照（零数据库表迁移、自动排除备份导出）：当前置/落地/链式跳点确实失效时，在线热切 Toast、冷启动 Snackbar 与分组设置页均直接提示具体分组与「原节点名 (`#ID`)」；识别 `7890` / Clash API 本地端口占用（`EADDRINUSE`）并给出清晰中文排查提示。
- **配置一致性、隐私与运行时降噪**：外部/订阅配置采用严格类型白名单与大小写/Unicode 折叠重复键拦截；自定义路由合并后校验有效匹配条件；订阅刷新与编辑器下载锁定单调 `SubscriptionFetchPlan` 防掉线直连泄露；备份恢复前置校验且默认仅导出安全项；修复 gVisor `CloseWrite()` `endpoint not connected` 与本地客户端提前中断握手的 `ERROR` 误报，精简并按进程去重缺失 `geosite` / `geoip` 告警，非订阅分组自动隐藏「更新当前组订阅」菜单项。
- **发布与防回归门禁**：新增 `.github/scripts/check-invariants.sh` 结构化不变量门禁、NDK `CGO_ENABLED=1` Android Go 漏洞扫描及模拟器原地覆盖升级（含 `v1.5.10` 与 `v1.5.11-rc3` SQLite WAL 完整性）验证。

### v1.5.11-rc3 预览版改动日志

> 基于 `v1.5.11-rc2` 真机运行日志分析与智能化改进；`VERSION_CODE=107`（APK `versionCode=535`），保留包名 `moe.nb4a.siu` 与正式签名校验，支持直接覆盖升级，不替换 `Latest` 正式版。

- **前置/落地代理智能续接与清晰报错（保持 Fail-Closed）**：订阅刷新新增严格 1:1 归一化词干与地区编号槽位续接（`HK03-S1` → `HK03-GTM`，排除流量/到期横幅与歧义槽位，跨协议族切换不继承旧自定义 JSON）；新增无数据库迁移的名称快照，在热切 Toast、冷启动 Snackbar 与分组设置页精确提示失效的分组与「原节点名 (`#ID`)」，并去重 Selector 同组重复告警。
- **本地端口冲突友好诊断**：保持 Fail-Closed 阻止启动（绝不跳过 `mixed-in` 误连外部 `7890`），识别 `7890` / Clash API 端口占用（`EADDRINUSE`）并提示对应中文排查说明；Snackbar 文本上限提升至 5 行防截断。
- **内核日志降噪与精简**：将本地客户端提前取消/RST 触发的 `report handshake success: connection refused / reset by peer / aborted` 降为 `Trace`；简化 `geosite` / `geoip` 缺失报错并按进程去重告警（首条 `WARN`，后续 `DEBUG`）。

### v1.5.11-rc2 预览版改动日志

> 基于 `v1.5.11-rc1` 的三代理全量复审与两轮红队收敛修复；`VERSION_CODE=106`（APK `versionCode=530`），保留包名 `moe.nb4a.siu` 与正式签名校验，支持从旧版直接覆盖升级，不替换 `Latest` 正式版。

- **核心安全与边界加固（`libcore` / `libneko` / `sing-box` / `mihomo`）**：封堵自定义配置 `tor`（外部进程拉起）与不受信任 Hysteria2 嵌套 `realm` / `http_client` 注入；加固跨源重定向代理钉死、DoH ECH CNAME 链解析与 AliasMode 校验、SSH 出站主机密钥默认严格校验及连接复用释放、DNS 复用器空 Question `NXDOMAIN` 防投毒与 `mDNS` 规范域名匹配、Clash API 严格 Origin / WebSocket Token 校验，以及 Mihomo UI 更新器 DNS/解压边界、自签 CA 公钥绑定与 DNS/XHTTP/MASQUE/ZeroTier 资源回收。
- **Android 端一致性与隐私收口**：外部/订阅配置采用严格类型白名单与大小写/Unicode 折叠重复键拦截；备份默认仅导出安全配置并清洗残留敏感项；订阅拉取复用单调 `SubscriptionFetchPlan`；补齐 Activity/Service 生命周期并发护栏与 FFI 边界 `panic` 兜底。
- **运行时日志降噪与交互优化**：识别 gVisor `CloseWrite()` 在对端已先关闭连接时返回的 `close ...: endpoint not connected` 为正常半关闭，不再误报 `ERROR`；非订阅分组自动隐藏右上角「更新当前组订阅」菜单项并降级兜底日志级别。
- **CI 与防回归门禁**：新增 `.github/scripts/check-invariants.sh` 结构化防回归不变量检查、NDK `CGO_ENABLED=1` Android Go 漏洞扫描修正及模拟器升级测试 SQLite WAL 完整性拉取校验。

### v1.5.11-rc1 预览版改动日志

> 基于 v1.5.10 正式版；`VERSION_CODE=105`（APK `versionCode=525`），保留包名 `moe.nb4a.siu` 与正式签名校验，不替换正式版。

- 自定义路由合并后检查有效条件，避免配置错误被静默忽略并扩大匹配；保留有意设置的无条件动作。
- 订阅刷新与编辑器下载沿用操作开始时的代理要求，下载之前掉线不会自行改走直连。
- 外部插件进程先登记后启动，归属明确后再等待退出；备份先校验所选部分，再停 VPN 写入。
- 节点快切需完整重载时，先做目标和代理链本地检查；旧请求和旧会话的启动结果不应打断新请求。原生启动失败不在此回滚范围内。
- 签名 CI 新增从 v1.5.10 原位升级保留测试节点的检查；细节及验证边界见[回归说明](docs/rc-1.5.11-regression.md)。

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
- **Android `:bg` 服务生命周期、订阅、流量与 UI 调度（`A-05` / `A-06` / `A-07` / `A-10` / `A-11` / `A-18` / `A-19` / `A-21` / `A-22` / `A-23` / `A-28` / `A-29` / `A-30`）**：阻止 `Stopping`/已停止状态收到 `RELOAD` 时复活用户主动停止的服务并处理 Android 12–15 前台异常；加锁同步 `BoxInstance` 创建/关闭与 `VpnService.startProcesses` 销毁回滚，并在 `stopRunner` 等待前主动中断阻塞启动；消除 `TileService` `bindService` 失败时的同步无限递归 `StackOverflowError`；`TrafficLooper` 引入脏标记按增量广播并在单事务内批量落盘；修复订阅端点指纹匹配的纯改名节点被 `AbstractBean.equals` 丢弃及自定义 JSON 破坏指纹匹配；串行化 Doze 休眠唤醒、修复在线切换 VPN↔Proxy 重启目标与 `:bg` `Executable.killAll` 误杀 UI 测速插件；修复节点搜索乱序/主线程查库/被刷新覆盖、单节点 IP 探测与测速并发冲突、全局自定义配置修改重载提示及关于页重复版本前缀（`VERSION_CODE=101`）。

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

### v1.5.1 正式版改动日志 (2026-12-06)

- **导入**：保留手动剪贴板导入。只有点击「从剪贴板导入」时才读取。新增 Android 分享导入，可从其他 App 分享节点或订阅文本，确认后导入。
- **连接与测速诊断**：失败时显示 DNS、TLS 握手、超时或测速服务不可用等原因。可预览并复制脱敏摘要，摘要只包含版本、测试类型和错误类别。
- **构建与升级**：构建会刷新过期的地理规则库，发布前核对 APK 版本和标签。模拟器回归覆盖旧版配置保留、VPN 启动、HTTPS 连通性、下载测速和手动剪贴板导入。

### v1.5.0 正式版改动日志 (2026-11-29)

- **核心网络栈升级：`SagerNet/sing-box` `v1.14.4 → v1.14.6`（全量合入上游 162 项提交并完整保留 NekoPro 本地补丁）**
  - **Snell 五重连接与握手稳定性修复**：升级 `SagerNet/sing-snell`（`6dfe5904`）修复服务端返回空错误文本时静默半开问题，并同步上游 5 项连接池空闲驱逐、并发读写竞争与握手超时修复。
  - **原生 `uTLS v1.9.0-alpha.1` 与 REALITY 后量子密钥交换**：主内核原生支持 Chrome 155+ 指纹与 REALITY `X25519MLKEM768` 后量子混合密钥交换，避免特征降级。
  - **DNS、FakeIP 与底层传输性能优化**：DNS 传输层初始化不再阻塞 TUN 网卡启动；修复隐藏 Socket 模式下 `quic-go`（Hysteria2 / TUIC / QUIC）无法调优内核 UDP 缓冲区导致的吞吐受限；FakeIP `addressPool` 改为批量预留提升高并发分配吞吐；补齐 DNS 截断回退、RuleSet 热更新校验与 HTTP/3 客户端生命周期收敛。
- **协议桥接层升级：`MetaCubeX/mihomo` 同步上游 `Alpha`（`v1.19.34..5807ee08`）+ `mieru v3.40.0`**
  - **Mieru 升级 `v3.39.0 → v3.40.0`**：合入上游协议栈稳定性与传输层改进，保留 NekoPro 出站级 `DomainResolver`、`TargetResolver` 与 UDP `MTU` 适配。
  - **VLESS-XHTTP 与传输层关键修复**：修复 XHTTP 包初始化阶段偶发时钟未就绪 Panic（`#3521`），上调 XHTTP HTTP/2 流接收窗口消除大带宽测速吞吐瓶颈（`#3331`），修复网络切换 `ResetConnection` 清理在途 DNS 请求死锁（`#3533`）、Hysteria UDP 分片重组缺陷（`#3537`）与 ShadowTLS v2 `X25519MLKEM768` 握手兼容问题。
- **Android 15 / 16 原生 `16 KB` 内存页对齐支持**
  - 编译工具链从 `NDK r25b`（`25.0.8775105`）升级至 `NDK r27c`（`27.2.12479018`），为 `libgojni.so` 显式启用 `-Wl,-z,max-page-size=16384` 链接对齐，并在 GitHub Actions CI 新增 `arm64-v8a` / `x86_64` APK 全量 `.so` 的 ELF `PT_LOAD >= 0x4000` 门禁校验，完美兼容新款旗舰机 `16 KB` 内核页模式。
- **内置离线面板全量升级 + 彻底根除旧版 `/ui/` ServiceWorker 缓存劫持与零重载秒切**
  - **双面板同步上游最新版**：内置默认面板 **MetaCubeXD** 升级至 `v1.278.0`，内置 **Yacd-meta** 从 2023 年遗留的 `v0.3.6` 跨代升级至最新 `v0.8.0`（支持现代分流/连接视图与自动深浅色主题），同步更新内置 `sing-geosite` 至 `20261127135030`。
  - **独立子路由 + 三重清剿残留 SW**：`clashapi` 同时挂载独立静态路由 `/panel/metacubexd/` 与 `/panel/yacd/`（兼容保留 `/ui/`），右上角菜单切换 MetaCubeXD / Yacd 直接秒切页面且**不再触发 `:bg` 与整机 VPN 重载断流**；服务端 `server_fs.go`、`ServiceWorkerController` 与 `DOCUMENT_START` 对所有 `sw.js` / `registerSW.js` / `workbox-*.js` 返回 `200 OK` 自卸载清缓存脚本，彻底消除历史 `/ui/` Workbox 劫持导致的 `sw.js 404`、CSS `text/plain` 与 `<!DOCTYPE` JSON 报错。
- **修复 Android 启动 `missing default interface` 误报与 `pauseManager` 误挂起**
  - 在 `sing-box/route/network.go` 识别 Android `VpnService.protect` 托管的 `interfaceMonitorStub` 模式，消除每次启动/重载打印的虚假 `ERROR[0000] network: missing default interface` 日志，并保持 `pauseManager` 唤醒态以确保自动测速组、WireGuard 绑定与远程规则集刷新正常运转。

### v1.4.8 正式版改动日志 (2026-11-26)

- **三层免密直连 Clash 仪表板 + 内置 MetaCubeXD `v1.276.0` 默认面板**
  - **内置离线双面板一键切换**：APK 内置打包官方 **MetaCubeXD `v1.276.0`**（默认启用）与 **Yacd-meta**，无外网/首次启动离线秒开，右上角菜单支持一键切换 MetaCubeXD / Yacd 或自定义远程 `https://` 面板（如 Zashboard），未开代理时点击侧栏「仪表板」也会自动启动服务并就绪连接，无需手输后端地址与密钥，并在本地离线沙箱静默拦截内置面板对 `api.github.com` 的版本更新探测以清零 CORS 报错。
  - **三层零密码自动认证（Cookie + Document-Start 注入 + 内核同源校验）**：
    1. **Layer 1（App 私有 WebView `HttpOnly` Cookie）**：进入面板前向 `http://127.0.0.1:9090` 注入 `nekopro_clash_auth=<secret>; Path=/; HttpOnly; SameSite=Strict` 会话 Cookie（对外部浏览器与其他 App 完全隔离）；
    2. **Layer 2（`WebViewCompat.addDocumentStartJavaScript` 预注入与回环鉴权代理）**：在前端框架挂载前按面板规范预置 `localStorage`（修正 MetaCubeXD VueUse 原始字符串 `selectedEndpoint` 规范），并仅针对本机 `127.0.0.1:9090` 自动补齐 `fetch` / `XHR` `Authorization: Bearer` 与 `WebSocket` `?token=`（兼容第三方自定义 `https://` 面板跨域免密连接本地控制器），同时在资源拦截层屏蔽陈旧 ServiceWorker 缓存；
    3. **Layer 3（Clash API 双栈鉴权与 CSRF 防护）**：保留外部客户端 `Authorization: Bearer` 与 WebSocket `?token=` 常量时间比对，新增 `nekopro_clash_auth` Cookie 兜底鉴权，严格校验 `Sec-Fetch-Site` 与本机端口匹配的 `Origin`/`Referer` 以阻断跨站请求伪造，并彻底修复 `/logs`、`/traffic`、`/connections`、`/memory` WebSocket 协程泄漏与 `external_ui_download_url` 解压路径穿越防护。
- **全栈 24 项深度审计修复与真机回归加固（Android UI / `:bg` 服务 / `libcore` / 双核适配层）**
  - **崩溃、沉浸式顶栏与交互收口（P0）**：修复 `BaseService` 在 `Stopping` 阶段收到启动指令未调 `startForeground()` 触发的 Android 12+ `ForegroundServiceDidNotStartInTimeException`；修复全部二级设置页（分组、节点、路由）左上角 `X` 返回失效、快速连点空指针与未保存变更拦截丢失；为 `ToolbarFragment` 子页独立绑定 Android 15+ 状态栏高度留白（修复「设置」等侧栏子页顶栏与状态栏重叠）；移除设置页冗余的「显示节点拓扑」开关，统一交由主页右上角「眼睛」图标管控；消除 `ConfigurationFragment`、`GroupFragment`、`SettingsPreferenceFragment`、`StunActivity`、`SendLog` 脱离宿主或后台线程弹窗崩溃，切页时保留 `ConfigurationFragment` 使后台测速跨页不中断。
  - **测速修复、FakeIP 切点保活与 DNS 防泄漏加固（P0/P1）**：修复 `validateSpeedTestCandidateURL` 将 Ookla `http://<host>:8080/speedtest/upload.php` 测速节点误判为降级重定向的问题（保留防私网/FakeIP SSRF 校验），补齐浏览器 `User-Agent` 并在机房出口被 Ookla 封禁时自动回退 Cloudflare 443 HTTPS 测速；开启 FakeDNS 时自动启用按分组隔离共享的 `cache_file (store_fakeip = true, cache_id = group-<id>)`，同组切节点完整保留 `198.18.0.0/15` 域名映射；修复 `mihomo_adapter` 漏调 `installSingBoxResolverOnce()` 及系统 DNS 回退隐患，补齐 VLESS-XHTTP / Mieru / MASQUE UDP `TargetResolver` 与 `IPVersion`；封堵 Mihomo MASQUE HTTP/2 Capsule OOM、`MustNew` 崩溃与中间 CA 误匹配 pin；修复 `multiplexConn.Upstream()` UoT DNS 回退、末位 DNS 超时截断、`forTest` `dns-remote`、链式代理落地 DNS 抢占及 `IpInfoStore` 非 HTTPS 组 DNS 解析盲区。
  - **流量统计、并发与隐私脱敏闭环（P1/P2）**：修复 `SetV2rayStats` 晚于 `box.Start()` 注册的数据竞争、分组切换与面板选点跨进程状态漂移、`StatsBar` 直连速率开关失效与测速多行文案溢出；将 `protect_path` 生命周期绑定至 `VpnService`；为 Android 14+ 代理模式补齐 `specialUse` 前台服务类型；多进程 Room 迁移至 `Dispatchers.IO` 并为 `extractAssets` 增加 `flock` 跨进程文件锁；保护本地手动编辑的订阅配置不被自动刷新静默覆盖；补全通知栏、磁贴、二维码、路由、日志导出、去重弹窗与内联搜索的「隐藏节点地址」全链路脱敏（含域名/IPv4 尾部 `:port`）。
- **开源合规与工程卫生收口**
  - 新增 [`NOTICE`](NOTICE) 第三方开源许可与非官方关联声明，优化文档中上游组件事实性表述，拆分历史版本日志至 [`CHANGELOG.md`](CHANGELOG.md)，为 Gradle Wrapper 补齐官方 `distributionSha256Sum` 校验，记录内置离线面板资产来源与 SHA-256，并清理遗留的无效嵌套工作流目录 `NekoBox/.github/`。

### v1.4.7 正式版改动日志 (2026-11-22)

- **全新 Surge 风格全量视觉体系与极简三图标顶栏**
  - **全量页面与二级菜单 Surge 化**：主列表、顶部状态/分流控制条、底部常驻速率坞、全部 19 套协议设置页、全局/分组/路由设置页、二级/三级弹出菜单、日志控制台与侧边抽屉全面统一为 Surge 浅灰分组画布 + 14dp 圆角纯净表面 + 1dp 轻描边风格。
  - **顶栏三图标重构（`[ 👁 ] [ + ] [ ⋮ ]`）**：彻底消除手机屏宽下双 `⋮` 溢出割裂感；常驻回归 `+` 并将「从剪贴板导入」置顶为首位；「搜索节点」收口至 `⋮` 并展开 Surge 内联搜索栏；「截图隐私脱敏」移除设置页冗余开关，交由顶栏眼睛图标单一管控（开启即高亮并同步遮蔽节点、拓扑与错误中的地址）。
- **订阅配置文件本地管理（FlClash 风格）与 DoH 管理直达**
  - **订阅配置文件查看/编辑（`SubscriptionConfigStore` + `SubscriptionConfigActivity`）**：拉取订阅时优先协商 `FlClash` / `Clash Verge` / `clash-meta` 完整配置并以 `0600` 权限持久化于私有 `noBackupFilesDir`，支持一键定位 DNS 段、仅看 DNS 原文、检测提取 DoH 及编辑后保存解析节点。
  - **多格式私有 DoH 识别增强与主界面「DoH 管理」**：兼容 Mihomo `#DIRECT` / `#h3=true` / `#ecs=...` 后缀、`doh://` / `+local://`、`system` 兜底列表、sing-box JSON `dns.servers` 与 Surge `.conf` `doh-server`；主界面 `⋮` 菜单新增「DoH 管理」与「订阅配置文件」，订阅分组直达 DoH 扫描与候选勾选。
- **「测拓扑」（入口/出口 IP + 服务商）全链路打通与五源 BGP/ASN 容灾**
  - **内核级严格代理探测**：`libcore` 新增 `FetchHttpsJson` 与 `LookupDomainWithTag`，支持全协议 DNS 与 WireGuard Endpoint，接入 `api.ip.sb` → `api.ipapi.is` → `ipinfo.io` → `freeipapi.com` → `ipwho.is` + Cloudflare `trace` 五源容灾，持久化双行展示入口/出口 IP、国旗与 ASN/服务商（自动去重如 `AS401984` 并区分 `[中转]` / `[直连]`）。
- **测速 `SERVFAIL` 根因修复、UoT DNS `short buffer` 修复与实时速率校准**
  - **`dns-direct` 自动故障转移至 `dns-local`**：非导出模式为直连 DNS 建立 `fallback` 容灾链并保留 `forTest = true` 的组级 `groupNodeDnsRules`，彻底解决 `223.5.5.5` 对 `.sbs` 等机场域名返回 `SERVFAIL` 导致测速与出口探测失败的问题；加固 `LocalResolverImpl` 物理网卡识别、`SpeedTestSession` 严格代理拨号与卡片错误防溢出（DNS 错误弹窗内置一键跳转「DoH 管理」）。
  - **UoT UDP DNS 与底部速率栏修复**：`sing-box` `UDPTransport` 缓冲提升至 `4096` 字节并对失步 `*uot.Conn` 自动回退 DNS-over-TCP；`TrafficUpdater` / `TrafficLooper` 切换单调时钟并聚合 Selector 子出站与直连速率，测速时实时投射 `MB/s (Mbps)` 至底部速率栏；彻底清除日志页 ANSI 256 色转义乱码。
- **彻底修复内置与外部仪表板 `secret 被拒绝` / 未登录问题**
  - **实时 Bearer 认证探测 + 跨进程密钥自动同步**：加载内置仪表板前先直连校验 `GET http://127.0.0.1:9090/version` 的 `Authorization: Bearer <secret>` 返回 `200 OK`；若 `:bg` 进程返回 `401` 或端口未就绪则自动触发 `ClashApiChanged` 重载同步密钥；`ClashApiSecret` 改为按文件签名跨进程实时刷新，并修复设置页开关 Clash API 先重载后落盘的竞态。
  - **多面板 `localStorage` 自动同步 + PNA 放行 + 一键复制 API 密钥**：开启 `access_control_allow_private_network = true`、`VpnService` 排除本地回环代理、自动同步 Yacd / MetaCubeXD / Zashboard 本地密钥并卸载陈旧 ServiceWorker；仪表板 `⋮` 菜单新增「复制 API 密钥 (Secret)」，使用外部面板连接 `http://127.0.0.1:9090` 时一键复制粘贴即可认证。

### v1.4.6 改动日志 (2026-11-21)

- **全新 Surge 风格界面精修（日间浅灰分组底板 + 夜间深邃黑曜石表面）**
  - **Surge 扁平发丝线层次**：全局切换为 iOS/Surge 分组画布底色（日间 `#F2F2F7` / 夜间 `#0B0D11`）与纯净卡片表面（日间 `#FFFFFF` / 夜间 `#16181F`），移除厚重阴影改用 `1dp` 轻描边，顶栏与分组标签改为无阴影平铺导航并自动适配系统状态栏/导航栏明暗图标，全面兼容 21 套主题强调色与深浅色模式。
  - **Surge 顶部状态与快捷分流条**：主界面节点列表顶部新增轻量状态卡片，实时展示连接状态绿/黄/灰圆点与当前选中节点名，右侧内置一键「规则模式 / 全局模式」切换胶囊，点击卡片可快速定位到当前节点。
  - **Surge 风格节点卡片与底部测速坞**：节点延迟采用等宽数字与三色语义分级（≤150ms 翠绿 / ≤350ms 琥珀 / >350ms 珊瑚红），选中卡片高亮描边与胶囊指示条；底部状态坞改为 Surge 纯净表面 + 右下角拇指区 FAB 停靠与水平单行上下行速率展示；侧边栏补齐极简 NekoPro 双核标题头，订阅、路由、规则库与备份页同步统一为 Surge 视觉语言。
- **修复「出入口 IP / 服务商」按钮消失与探测稳定性**
  - **彻底解决按钮被挤出卡片的问题**：将节点卡片的「测速」与「IP/归属」操作按钮独立为专属操作行，无论单列还是双列布局、长协议名或测速结果多行展示，均不再被挤压裁剪，文字采用高对比主色在全部主题下清晰可读。
  - **Surge 诊断面板样式呈现入口/出口 IP 与服务商**：探测结果以独立的柔和内嵌诊断面板展示，点击面板即可再次刷新；探测过程新增「查询中…」实时状态与忙碌提示。
  - **增强探测成功率**：`IpInfoStore` 为组内 DoH 查询补齐底层网络失败时的安全回退（仍严格过滤 FakeIP `198.18.0.0/15` 与保留段），放宽 `api.ip.sb` 服务商查询（8s）与隔离测试盒出口探测（12s）超时，并优化出口探测放行条件。
- **全量 31 项深度代码审计修复（P0–P3）**
  - **P0 安全与兼容性**：彻底加固本地 Clash 仪表板 WebView（同源子资源拦截、阻断恶意 `hostname`/`port` 参数注入、严格按本地 `baseURL` 同步 `secret`、防隐藏 iframe 静默外跳）；重构 `speedTest`/`pingTest`/`urlTest` 统一并发令牌状态机与 `NonCancellable` 清理；将 `UniversalFmt` 与 `AnyTLSCertificatePin` 从 API 26 专有 `java.util.Base64` 迁回 API 21 兼容的 Guava `BaseEncoding`，并在 `lint.xml` 将 `NewApi` 设为 `fatal` 与补齐 PR Android 编译单测门禁。
  - **内核、DNS 与网络防泄漏**：为 MASQUE 增加实例级 `TargetResolver` 修复测试盒解析故障；`probeNodeExit` 补传 `LocalResolverImpl`；`IpInfoStore` 严格屏蔽 FakeIP `198.18.0.0/15`/私网/CGNAT/ULA 并使组 DoH 绑定底层物理网络与自定义 `ca.pem`；`libcore/http.go` 增加重定向防降级/SSRF 策略与 8 MiB/超时硬上限；`GroupNodeDnsPlan` 导出 JSON 自动将私有 `fallback` 降级为上游标准端点并在含私有 DNS 时弹窗确认；`GroupSettingsActivity` 输入框启用 `FLAG_SECURE`。
  - **订阅、协议与存储可靠度**：收紧 SnakeYAML 防别名炸弹与深层嵌套；拒绝 HTML 维护页误作订阅清空整组；Clash YAML 跳过已知不支持协议并补齐 `wireguard` 支持；修齐 Mieru 上游分享链接（`?port=`/`?profile=`/`a:b` 冒号范围与枚举大小写）、WireGuard 多行 `AllowedIPs`/CIDR/Keepalive、AnyTLS `alpn`/含冒号密码/PEM 冲突检测、Snell 拒绝不支持的 v1–v3；备份导入改用严格 Kryo 校验（不再吞掉 `KryoException`）；`WorkManager 2.10` 多进程组件绑定 `:bg` 且保留 `InitializationProvider`；修复 `TestInstance`/`GuardedProcessPool`/`SpeedTestRunner` 并发取消资源泄漏与 `AssetsActivity`/`ConfigurationFragment` 主线程列表更新竞态。

### v1.4.5 改动日志 (2026-11-21)

- **订阅 DNS 识别改为按客户端回退**：默认先用 FlClash 的 UA 请求完整配置，拿不到 DNS 就依次换 Clash Verge、Clash Meta、NekoPro；只要某个客户端返回了带 `dns` 的完整配置就采用。仍然只读解析，不访问候选端点。
- **可手动指定客户端**：识别失败或只返回纯节点时，弹窗提供「换个客户端重试」，可指定用哪个客户端 UA 再拉一次，不再只能靠默认顺序碰运气。
- **测速可强制打断**：卡住的测试会一直占着令牌，导致之后点测速无反应。现在令牌被占用时会提示「强制开始」，打断上一个测试（URL Test / ping / 测速）并立即开始新的。三个入口都支持。
- 组 DNS 输入框继续支持多行；提示文案区分「已有测试仍在运行」与「强制打断」。

### v1.4.4 改动日志 (2026-11-21)

- **修复：组 DNS 多端点只剩一个**。分组设置里的「节点域名 DNS」编辑器此前沿用 AndroidX 默认单行输入，多行内容被压成一行显示；现在改为多行输入框，并在摘要里显示已配置的端点数量。
- **修复：点过「IP/归属」后测速和 URL Test 失效**。入口/出口探测会临时创建一个测速盒，它此前按主实例身份注册全局 mihomo DNS 解析器，临时盒关闭后全局解析器指向已销毁的实例。现在测试实例只登记 socket protect，不再改写进程级解析器。
- **测速改为独立按钮**：卡片底部新增「测速」按钮，长按节点不再触发测速，避免与入口查询和列表滑动冲突。
- 单次 DNS 回退尝试改为 1.2 秒、URL 测速超时放宽到 8 秒，给多端点解析留出握手时间；剩余预算不足时直接失败，不再启动无法完成的子查询。

### v1.4.3 改动日志 (2026-11-21)

- **组 DNS 容错**：完整 Clash 配置可从分组设置 →「订阅 DNS 候选」按类型查看并多选，按顺序主备。只有明确指向本配置 DNS 监听的回环项，才允许自动采纳 `nameserver` 的同路径私有 DoH 镜像；纯节点订阅缺 DNS 时会说明，不猜测地址。
- **真实入口导出**：导出节点链接、二维码、配置或整组节点时，使用组内私有 DoH 的实际解析结果替换可转换节点的连接地址，保留 TLS SNI、证书固定与显式 Host。不改原节点、不从公网 DNS猜测；解析失败或不支持时保留原域名并提示。固定 IP 是导出时的快照。
- **节点地址和服务商**：节点卡片可按需检测入口/出口 IP 与归属。开启「隐藏地址」后仍显示服务商，只遮住地址和名称里的地址；服务商查询使用 `api.ip.sb`，仅在确认后请求。无法证明出口经过指定节点时不显示出口结果。
- 组 DNS 缺失不再阻止公网可解析的节点测速；运行中的任务占用测速时会明确提示。Room 9/10 升级仅新增字段，保留已有节点和备份。

### v1.4.2 改动日志 (2026-11-21)

- 参照 Husi 将「节点域名 DNS」提升为**所有分组**通用的「出站 DNS」，保留订阅组自动采纳和旧手填值；普通订阅即使没有 `dns.proxy-server-nameserver` 也能手填解析器刷新。
- 精确隔离节点域名：显式 `domain_resolver` 跟随每个节点所属分组（含跨组链与测速）；同名节点域名被两个组指定不同解析器时，TUN 查询直接拒绝，不再任意选一个私有 DNS。
- 自动采纳仅接受一个可移植的公网 DNS 端点：排除网站 DNS、其他客户端的回环监听和 Mihomo 专有后缀；自动模式缺 DNS 时保留原节点和解析器，并显示明确状态。
- AnyTLS 导入将证书 DER 的 SHA-256 固定 `fingerprint` 与 uTLS `client-fingerprint` 分开存储，参考 Husi 上游 sing-box 1.15 补齐叶证书固定，修复 `x509: certificate signed by unknown authority` 时“明明有 pin 却被当成浏览器指纹”的问题；**不使用全局跳过证书验证**。

### v1.4.1 改动日志 (2026-11-21)

- **紧急热修（真机崩溃定位）**
  - **修复连接/测速 `StackOverflowError` 崩溃**：升级 `Gson 2.11.0` 后，`SingBoxOptionSerializer` 向 `getDelegateAdapter` 传入未注册匿名 `TypeAdapterFactory` 会返回自身序列化器并触发无限递归；现改为标准注册的 `SingBoxOptionTypeAdapterFactory` 并补充 `SingBoxOption.asMap()` 纯 JVM 回归单测。
  - **修复「关于」页快速切换 `IllegalStateException` 崩溃**：`AboutContent.getMaterialAboutList` 在后台 `AsyncTask` 执行时改用传入的 `activityContext.getString(...)`，避免页面切换脱离宿主后调用 `Fragment.getString(...)` 崩溃。
  - **补齐主题属性 `itemShapeFillColor`**：消除 `MainActivity` 启动加载侧栏颜色列表时的 `ResourcesCompat` `UnsupportedOperationException` 警告。
- **全量逻辑审计修复（v1.3.0 → v1.4.1 二次复核）**
  - **修复 Kryo 分块流边界错位与备份恢复污染**：移除 `MieruBean`、`WireGuardBean`、`SnellBean` 与 `SubscriptionBean` 按版本字段上的 `input.limit() - input.position() > 0` 误判（`ByteBufferInput(InputStream)` 按 4096 字节分块读取，跨块边界会误跳过字段并污染后续 `AbstractBean`/`ProxyGroup` 流），`KryoConverters.deserialize` 改为直接构造 `ByteBufferInput(bytes)`，并补充 32 字节极小分块流回归单测。
  - **补齐 MASQUE / VLESS-XHTTP (QUIC/ECH) 与 Mieru 出站域名解析隔离**：在 `mihomo` `BasicOption`、`Base.DialOptions()` 与 `ECHOptions` 接入出站级 `Resolver` 并由 `mihomo_adapter.NewOutboundResolver` 绑定 sing-box `domain_resolver`（阻断 QUIC `common.DialQuic` 与 ECH `HTTPS` 记录绕过订阅组节点 DNS 回落全局直连）；修复 `singBoxMieruResolver` `ip4`/`ip6` 过滤、实例级 `ResolveDialer` 绑定与空传输管理器严格报错。
  - **堵死非测速实例 mihomo 远端解析回落直连**：`mihomo_adapter` 严格模式在非测速主实例缺失 `dns-remote` 时禁止回退至默认 `dns-direct` / `dns-local` 传输，彻底阻断自定义配置下的远端目标域名泄漏。
  - **加固订阅组「节点域名 DNS」严格失败与防泄漏闭环**：`ConfigBuilder` 对非法组节点 DNS 直接报错中止（不再静默降级 `dns-direct`）并在 `GroupSettingsActivity` 输入时即时校验；跳过外部插件本地 SOCKS 占位出站绑定；将配置了专属节点 DNS 的组排除出 `bypassDNSBeans`（防止 TUN 劫持 DNS 将私有节点域名发往 `dns-direct`），同时将组节点 DNS 服务器自身域名加入 `domainListDNSDirectForce` 引导解析；`RawUpdater` 在配置节点 DNS 时自动跳过本地 `forceResolve`。
  - **修复自定义根证书注入一致性与 HTTP/2 连接复用**：去除 `NewSingBoxInstance` 重复调用 `injectCustomRootCA`、补齐 `NewTestSingBoxInstance` 与 `UrlTest` 自定义根证书注入并尊重 `certificate.store = "none"`；`certs.go` / `http.go` 引入证书代际计数 `customCertGen`，修复加载 `ca.pem` 后每次请求重建 Transport 导致 `KeepAlive()` 连接池失效的问题。
  - **修复订阅更新锁误删、重复通知与截断 JSON 误解析**：`GroupUpdater.executeUpdate` 在并发重入时于 `try` 之前直接返回（避免 `finally` 误清正在运行的更新锁与抛出 `CancellationException` 中断批量更新），移除 `RawUpdater.doUpdate` 尾部重复的 `finishUpdate`；截断 JSON 订阅在 `forSubscription` 下严格报错，不再静默回落文本节点抓取；Mieru 仅填 `port-range` 时自动提取起始端口作为有效默认 `serverPort`；「关于」页检查更新与规则库在线更新在已连接代理时切换为严格 `forceSocks5`。

### v1.4.0 改动日志 (2026-11-20)

- **订阅组专属「节点域名 DNS」（手动绑定 + Clash 自动采纳）**
  - **分组隔离绑定**：在订阅组设置新增可选「节点域名 DNS」与「自动采用订阅节点 DNS」开关（Kryo v2 向后兼容）；`ConfigBuilder` 为配置了节点 DNS 的订阅组注册独立 `dns-group-<id>` 解析器并逐出站绑定 `domain_resolver`（支持链式代理各跳按所属组独立解析、测速与正常连接一致），不接管普通网站、规则集与 FakeIP。
  - **Clash 自动采纳与 UA 协商**：开启自动模式后按 `clash-meta` → `FlClash/v0.9.4 clash-verge Platform/android` 顺序协商完整 Clash YAML，严格校验 `dns.proxy-server-nameserver`（拒绝 `#PROXY` 后缀、多服务器截断与 `?query` 失真）并要求与节点来自同一份响应；刷新失败保留旧节点与旧 DNS 快照。
- **协议参数保真与清理（WireGuard / Mieru / Snell）**
  - **WireGuard**：`WireGuardBean` 与 `.conf` 导入保留 `AllowedIPs` 与 `PersistentKeepalive`（已有节点默认行为不变），并接入编辑页与 sing-box Endpoint 生成。
  - **Mieru**：补全 `port_range`、`multiplexing`、`handshake_mode` 字段、`mieru://` 分享链接导入导出与 Clash YAML `type: mieru` 解析，移除已不可达的外部 `mieru-plugin` 启动与导出残支。
  - **Snell**：补全 `userkey` 编辑页、`snell://` 链接与 Clash YAML 导入导出并接入原生 `sing-snell` 出站。
- **工程维护与 CI 修复**
  - 新增 [`docs/VENDORED_PATCHES.md`](docs/VENDORED_PATCHES.md) 记录 `sing-box` 与 `mihomo` 的全部私有补丁边界。
  - 修复 `android-emulator-runner` 多行脚本拆分子 shell 导致升级测试变量丢失的问题。
  - 彻底移除 `libcore/certs.go` 对 `//go:linkname crypto/x509.systemRoots` 的依赖，改为线程安全自定义证书池并分别注入 `httpClient`、sing-box `options.Certificate` 与 `mihomo/component/ca`。
  - 关闭 `android.enableJetifier`，并将 Coroutines（`1.9.0`）、AndroidX Core/AppCompat/Fragment/Navigation/Work 与 Material（`1.12.0`）、Gson（`2.11.0`）升级至现代版本。

### v1.3.1 改动日志 (2026-11-20)

- **安全与代理隔离加固**
  - **阻断订阅与规则库更新静默回退直连**：`libcore/http.go` 新增严格代理模式 `ForceSocks5(port)` 并补齐 `c.mu` 并发锁；订阅更新在已连接代理或后台「仅连接时更新」模式下强制走本地 SOCKS5（失败直接报错，不再回退直连 TCP 或 HTTP/3），并在请求结束后释放 HTTP 客户端；`assets_update.go` 下载 `geoip.db` / `geosite.db` 后先校验 `maxminddb` / `geosite` 结构完整性再原子替换。
  - **堵死 mihomo 桥接 DNS 泄漏**：`sing-box/protocol/mihomo_adapter/protect.go` 将远程解析传输收窄为 `["dns-remote"]`，并在 `activeDNSRouter == nil` 时于 `Lookup*` 与 `ExchangeContext`（含 ECH）统一禁止回退系统 DNS。
  - **自定义根证书重置修复**：`libcore/certs.go` 首次修改前快照原始系统证书池并加锁串行更新，修复清空 `ca.pem`（`UpdateRootCACerts(nil)`）后旧自定义 CA 仍残留的问题。
  - **本地 Clash 仪表板同源隔离**：`WebviewFragment` 加载本地 `http://127.0.0.1:9090/ui` 面板时限制 WebView 仅允许同源导航，外部链接改由系统浏览器打开。
- **订阅稳定性、协议桥接与 CI 修复**
  - **订阅取消与防误删**：`GroupUpdater` 不再吞掉 `CancellationException`，并在 `NonCancellable` `finally` 中保证清理更新状态；`RawUpdater` 为 SIP008 JSON 订阅补齐半坏快照拒接保护。
  - **Mieru 出站支持独立 `domain_resolver`**：在 `mihomo/adapter/outbound/mieru.go` 增加 `Resolver` 注入并在 `sing-box/protocol/mieru/outbound.go` 接入 `options.DomainResolver`，不再绕过出站 DNS 硬走全局解析器。
  - **CI 升级回归测试去硬编码**：`.github/workflows/ci.yml` 与 `.github/scripts/check-android-upgrade.sh` 改为从 `NekoBox/nb4a.properties` 动态读取版本号并覆盖所有 `v*` 发版标签。

### v1.3.0 改动日志 (2026-11-20)

- **内核跨代升级（原生优先）**
  - **主内核升级至 `sing-box 1.14.4`**：采用「原生优先」策略，Snell（v4/v5/v6）与 AnyTLS（含 `client_metadata` 安全保护）全面切回上游原生实现并移除历史魔改；仅保留上游尚未提供的 `vless_xhttp`、`masque`、`mieru` 与 `juicity`（升级至 `sing-juicity v0.3.1` 并接入拥塞控制）适配器；同步启用 `no_tailscale` 裁除未使用的 mihomo Tailscale 代码。
  - **应用生成的 DNS 配置迁移至 `sing-box 1.14` Typed DNS Schema**：使用 `local`、`fakeip`、`predefined NOERROR`、`route.default_domain_resolver` 与 `query_type`。DNS 服务器地址为域名时，即使同时设置了 `detour`，也保留指定的 `domain_resolver`；IP 字面量不需要域名解析器。
  - **旧完整配置**：常用旧 DNS 服务器写法（如 UDP、系统 DNS、DoH）、FakeIP 和引用固定响应的 DNS 规则在启动时转换；不改已保存的 JSON，导出仍为原文。带有不支持的旧选项时会指出相应字段，而不是猜测出口或解析行为。
  - **Mihomo XHTTP 连接复用修复**：合入 `MetaCubeX/mihomo@2be2f08`（#3479），避免 XHTTP 复用池挑到已过期或关闭的底层连接。
  - **Mieru UDP MTU**：应用生成的 Mieru 出站在 UDP 传输时使用节点配置的 MTU（默认 1400），并传递给 Mihomo 客户端；TCP 传输不应用该设置。
  - **版本命名**：应用显示名为 `Neko Pro`，应用版本标识为 `Neko-Pro-1.3.0`；内核统一显示 `sing-box 1.14.4` 和 `mihomo 1.19.34`。
- **高优先级安全与数据保护修复**
  - **数据库迁移与防数据丢失（H16）**：补齐 Room `MIGRATION_1_2` / `MIGRATION_2_3` 手写迁移，移除无条件 `fallbackToDestructiveMigration()`，改为仅降级回退。
  - **跨进程日志锁与 Protect 错误传播（H1 / H7）**：`libneko/neko_log` 增加跨进程 `flock` 锁与轮转后 `os.SameFile` 自动重开；`protect_server` 真实回传 `AutoDetectInterfaceControl` 错误码并在客户端校验。
  - **隐私隔离与解压炸弹防护（H12 / H17 / H6）**：收窄 FileProvider `cache_paths.xml` 仅暴露 `share_backup/` 与 `log/` 并启动自动清理残留明文备份；`libcore/io.go` `Unxz`/`Unzip` 增加 512 MiB 上限、4096 条目上限、符号链接拦截与隐式父目录创建；`assets_update.go` 改用 `os.CreateTemp` 并支持代理。
  - **Root / 插件 / 自定义根证书治理（C1 / C10）**：Hysteria FakeTCP Root 执行增加默认关闭的显式开关；插件校验支持同签名免打扰 + 白名单与 TOFU；新增应用私有目录自定义 Root CA PEM 导入/清除管理入口。
- **订阅、协议与稳定性修复**
  - **Clash 订阅刷新**：如果 YAML 或任一节点解析失败，不用仅解析成功的部分覆盖现有订阅；没有候选返回完整可用列表时，保留已有节点。手动导入可跳过坏节点，与订阅刷新不同。另修复订阅节点重排和选中节点清理，以及 WireGuard IPv6、SIP008 JSON、VLESS-XHTTP 等格式的部分解析问题。
  - **协议与 `libcore`**：AnyTLS 遵循全局 `globalAllowInsecure`；Mieru 不再依赖外部插件；修复 DNS 解析协程的取消、测速超时与并发、资源解压和 Android Q 以下本地解析回落等问题。
  - **序列化、WebView 与服务**：修复 `SubscriptionBean` 按版本反序列化、`AbstractBean` 并发序列化、部分 WebView URL 跳转和后台服务取消/重启问题；生成的 WireGuard 配置使用 `endpoints[]`。
- **正式发布检查**：CI 通过 `libneko`（含竞态检测）、Mihomo 的 XHTTP 与 outbound 包（含 Mieru MTU 回归测试）、`sing-box`（指定构建标签，不含 `common/netns`）及 `libcore` 的 Go 测试后，才进行 Android 发布构建。发布前还须通过 `ossRelease` JVM 单元测试和 Lint，并验证四个 APK 均使用 v1.2.2 的签名证书。v1.3.0 另在隔离模拟器上检查从 v1.2.2 覆盖安装后，原先保存的测试节点仍在。这些检查不代表所有协议已在真机验证。

### v1.2.2 改动日志 (2026-11-20)

- **更新与自动发布链路闭环**
  - **「关于」页接入正式版检查更新**：新增 `AppUpdatePolicy` 语义化版本比对（修复子串匹配导致 `1.2.1` 漏检 `1.2.10` 或反向提示降级的问题），修复 `Libcore.newHttpClient()` 未关闭资源泄漏、GitHub API 限流/异常 JSON 报错与防连点，校验官方 Release 链接后安全跳转下载页。
  - **规则库（GeoIP / GeoSite）热更新生效**：`AssetsActivity` 导入与在线更新改为唯一临时文件原子替换、最小体积校验并显式调用 `ResetGeoipCache`/`ResetGeositeCache` 及提示重载；Go 层 `geoip.go`/`geosite.go` 增加基于 `os.FileInfo`（inode/大小/mtime）的自动变更检测，跨 `:bg` 进程更新规则库后无需重启进程即可生效。
  - **CI 自动推送 GitHub Releases**：合入 `main` 且检测到 `nb4a.properties` 为未发布的新版本时自动创建 `v*` tag 并发布签名 APK + 校验和至 Releases 下载页，自动从 `README.md` 提取对应版本更新说明；避免 `main`/发版 tag 触发并发误取消，收紧 job 权限并纳入 `libneko` Go 单测。
- **稳定性、测速一致性与编辑页修复**
  - **测速结果防覆盖与状态一致（H10）**：`TrafficLooper` 持久化流量改为仅更新 `tx`/`rx` 的局部 SQL，避免断开或切换节点时用旧快照覆盖期间的测速结果与编辑；测速成功自动清理残留错误状态，测速失败清空过期速度值并同步 UI；修复速度排序分组测速后自动重排、`speedTest` `finally` 块在 `NonCancellable + Main` 线程安全关闭弹窗以及 `pingTest` `underlyingNetwork!!` 空指针。
  - **后台服务并发与生命周期修复（H11）**：`BaseService.Binder.callbackIdMap` 改用 `ConcurrentHashMap<IBinder, Int>` 并在 `onCallbackDied` 清理已死客户端；`SelectorOnly` 重载、`urlTest` 与待机休眠回调均先校验 `proxy.isInitialized()` 避免未初始化 `lateinit box` 崩溃；`ProxyInstance.close()` 改为先停止 `TrafficLooper`（含等待轮询退出）再关闭 `box`。
  - **屏幕旋转编辑数据保护（H13）**：`StandardV2RaySettingsActivity` 旋转重建后自动恢复 `tmpBean` 与 Trojan/VLESS 字段绑定（不再清空 Trojan 密码或把 VLESS `xhttp` 重置为 `tcp`）；`ProfileSettingsActivity` 旋转保留 `dirty` 与 `isSubscription` 状态；`RouteSettingsActivity` 与 `GroupSettingsActivity` 旋转后重新注册变更监听，并修复 `EXTRA_PACKAGE_NAME` 预填路由保存时报“Empty route”的问题。

### v1.2.1 改动日志 (2026-11-19)

- **安全与权限加固**
  - **插件加载校验与 Root 隔离**：优先加载 APK 内置原生插件，对第三方插件实施已知包名白名单与首次使用（TOFU）签名证书固定，限制可执行路径不得逃逸 `nativeLibraryDir`；Hysteria FakeTCP 仅允许使用内置插件并将 `su -c` 命令整体转义为单参数。
  - **资产导入与快捷方式保护**：自定义规则库导入接入 `AssetImportPolicy` 防止路径穿越；为 `QuickToggleShortcut` 增加签名权限保护，并将 `ACTION_CREATE_SHORTCUT` 隔离至独立 `<activity-alias>`；`BootReceiver` 显式校验系统广播 Action。
  - **密钥防泄漏与存储隔离**：导出配置时自动剔除 `clash_api`（避免泄漏 `ClashApiSecret` 与本地路径）；WebView 控制台日志脱敏、限制仅允许 `http/https` 面板地址并将 `localStorage` 密钥比对改为安全 JSON 引用；自动备份配置全面排除 `root/file/sharedpref/database`；崩溃日志扩大敏感键脱敏并统一脱敏代理链接解析报错；自定义 `ca.pem` 改为仅从应用私有内部目录同步加载并追加至系统证书池（不再替换系统根证书）。
  - **Unix Socket 保护服务加固**：`protect_server` 强制校验 `SO_PEERCRED` 同 UID、设置 `0600` 权限、单连接 5 秒超时并在任何异常路径关闭所有收到的文件描述符。
- **Go 内核与协议栈修复**
  - **多实例并发隔离与 DNS/UDP 修复**：测速临时实例不再覆盖主代理实例的保护回调；`mihomo_adapter` 区分直连主机解析与远端目标解析，MASQUE 开启远端 DNS 解析时走隧道内 DNS；VLESS-XHTTP/MASQUE/Mieru 补齐 UDP NAT 地址映射与实例引用释放，AnyTLS 未配置 `client_metadata` 时恢复默认客户端标识。
  - **GeoIP/GeoSite 并发竞态与句柄泄漏修复**：以 `sync.RWMutex` 与代际校验保护缓存读写与重置，释放旧句柄防止 FD 泄漏。
  - **日志轮转与 HTTP 客户端修复**：修复 `neko_log` 首次轮转后因残留已关闭文件句柄导致的持续写入失败并同步重定向 `stderr`；`libcore/http.go` 改为按响应头超时（避免大文件下载中途超时）、隔离单请求 `AllowInsecure` TLS 配置、修复 `Execute()` panic 返回 `(nil, nil)` 及 H3 竞速 panic 死锁与慢分支阻塞。
- **DNS / 路由、解析与稳定性修复**
  - **路由与配置生成修复**：`ConfigBuilder` 增加链式代理成环保护与前置/落地代理递归解析；修复 `globalOutbounds` 复用导致悬空 `detour`；非纯域名/UID 规则不再误生成 DNS 规则；`hijack-dns` 置后于 `sniff`；多播阻断拆分为目标/源两条独立规则；移除尾跳直连 DNS 注入；`Rule_DefaultOptions.checkEmpty()` 补全 `ip_is_private`、`source_ip_is_private`、`source_port`、`network`、`protocol` 检查。
  - **崩溃、死循环与兼容性修复**：修复 Android 8+ `VpnService` 未进入前台即停止导致的崩溃；以 Okio 替代 `java.util.Base64` 恢复 API < 26 兼容；修复 `rulesProvider` 偏好数组越界、`TrafficLooper` 忙等死循环、`NativeInterface` 空指针、WireGuard 缺省 MTU 空指针与 v1 反序列化、`GroupUpdater` IPv6 排序反转、Shadowsocks `sUoT` 开关失效、`RawUpdater` 多处字段映射错误及 `SubscriptionUpdater` 延迟计算错误。
  - **备份恢复与导入防炸弹**：备份恢复改为先全量解析再在 Room 事务内原子写入（避免异常清空现有数据），修复 `ProxyGroup` 序列化字段缺失与 `KeyValuePair` UTF-8 字节长度计算；为 ZIP 导入与 `zlibDecompress` 增加体积/条目上限防护；对齐测速默认参数与 `DataStore` 一致。

### v1.2.0 改动日志 (2026-11-19)

- **内核与新协议升级**
  - **Mihomo 升级至 `1.19.34`**：同步上游 `uTLS v1.9.0-alpha.1`（Chrome 155+ 指纹）、DoH 拨号泄漏修复与 TCP MSS 优化。
  - **新增 MASQUE (Cloudflare WARP) 协议**：完整支持 `masque://` 链接导入导出、Clash YAML 订阅解析、UI 编辑（支持 IPv4/IPv6 本地地址、UDP 转发开关、远端 DNS 解析、BBR 拥塞控制）与 Room 数据库 v9 自动迁移。
  - **VLESS-XHTTP + REALITY 全链路打通**：补齐 XHTTP 出站的 `reality_public_key` / `reality_short_id`、`xhttp_mode`、`xhttp_extra`（XMUX JSON）及 `type=splithttp` 别名兼容；构建通用 `mihomo_adapter` 拨号与 DNS 桥接器，支持链式代理 `detour` 前置跳点并消除嵌入式明文 UDP DNS 泄漏。
  - **WireGuard 迁移至 `endpoints` 架构**：适配 sing-box 1.13+ Endpoint 规范，并显式指定 `route.final = proxy` 防止单 WireGuard 节点直连泄漏。
  - **Snell 连接池复用修复**：修正 `snell/outbound.go` 旁路 `sing-snell` `Reuse` 连接池的问题，补全 v6 `mode` 配置与标准分享链接导出，修复 `v6_test.go` 单测编译。
- **测速闭环与全量审计修复（Closes [#3](https://github.com/Siu-Leung/NekoPro/issues/3)）**
  - **按下载/上传速度排序 & 一键重测失败节点**：分组排序菜单新增“以下载速度 / 以上传速度”降序排列，右上角菜单新增“一键重测失败节点”。
  - **Cloudflare 200M 限时测速结算修复**：10 秒测试窗口到期时只要已有传输流量即按实测时长正常结算吞吐速率，不再将 `<160 Mbps` 节点误判为超时失败。
  - **HTTP 客户端提前 `cancel()` 修复**：修复 `libcore/http.go` 在读取响应体前提前取消上下文导致大订阅或规则集下载断流的问题，并保证错误响应体关闭幂等。
  - **UI 崩溃与路由规则修复**：修复“关于/设置”页旋转屏幕 `FragmentManager` 崩溃、测速最小化切页崩溃、自定义路由规则同填域名与 IP 时清空 `geosite:` 及正则表达式被强制转小写等问题。

### v1.1.4 改动日志 (2026-09-17)

- **直连更新订阅 malformed HTTP response 彻底修复**
  - **根因修复**：在不挂代理（直连）拉取订阅时，底层的 ECH TLS 拨号由于未约束 ALPN，对端 Nginx/OpenResty 服务端优先协商了 `h2`（HTTP/2），并向客户端发送了 HTTP/2 SETTINGS 初始二进制帧（`\x00\x00\x12\x04...`）；而外部的 `http.Transport` 属于纯 HTTP/1.x 传输器，无 HTTP/2 帧解码器，进而抛出 `net/http: HTTP/1.x transport connection broken: malformed HTTP response` 错误。
  - **解决方案**：在 `libcore/http.go` 的直接传输器中明确限制 ALPN 仅协商 `http/1.1`，确保服务端以标准的纯文本 HTTP/1.1 协议响应，彻底解决直连更新订阅失败的问题。

### v1.1.3 改动日志 (2026-09-17)

- **关于界面遮挡修复与沉浸式优化**
  - 进入“关于”页面时自动隐藏底部连接状态栏与悬浮飞机（ServiceButton）按钮，切回配置列表时无缝自动恢复，彻底解决底部悬浮遮挡文字问题。
  - 为关于页面增加底部 48dp 滚动安全留白，优化长文本列表阅读体验。
- **关于界面版本点击与更新链路收敛**
  - 版本卡片点击直接跳转至 `Siu-Leung/NekoPro/releases`，不再回跳原项目。
  - 在线检查更新 API 对齐 NekoPro 官方最新 Release。
  - 彻底移除关于说明文字中的 `-siu` 私人后缀。

### v1.1.2 改动日志 (2026-09-17)

- **Snell 协议全面去胶水化：接入官方原生 `sing-snell` 引擎**
  - 彻底拔除借道 mihomo 桥接 Snell 的过渡胶水代码，采用 sing-box 1.14 官方原生 `protocol/snell` 与 `sing-snell`（v4/v5/v6）。
  - 直接复用 sing-box 核心原生 Dialer，支持 VpnService 保护、原生双栈/纯 IPv6 拨号与低延迟连接复用。
- **集成 Cloudflare 官方 200M 极速测速端点**
  - 默认简单测速端点升级为 Cloudflare 官方 200MB 测试文件（`https://speed.cloudflare.com/__down?bytes=200000000`），充分激发 TCP 拥塞控制（BBR/Cubic）峰值带宽。
  - 自动化注入 Cloudflare WAF 鉴权头（`Referer` 与桌面浏览器 `User-Agent`）。
- **根除测速收尾 EOF 伪错误**
  - 过滤测试连接关闭时的 `EOF` 与 `context canceled` 伪错误，只要成功传输数据并测出速率，卡片状态仅呈现纯净的速率信息（`↓ / ↑ Mbps`），不再产生红字报错干扰。

### v1.1.1 改动日志 (2026-09-17)

- **Snell IPv6 与节点导入全链路修复**
  - **剪贴板导入防错与告警消除**：在 `RawUpdater.kt` 中加入明文协议头预检（`snell://`、`vmess://`、`vless://`、`ss://`、`trojan://`、`hysteria2://` 等），识别到明文 URI 时优先走明文解析，跳过 Base64 尝试，消除 `Cannot decode base64` 警告提示。
  - **Snell URI 健壮化与解码增强**：`SnellFmt.kt` 增加 URI 预处理与 safe fragment 解码，完美支持包含 emoji（如国旗）、空格或未转义中文字符的节点名称，避免 OkHttp 抛出解析异常导致导入失败。
  - **IPv6 双重方括号 Bug 彻底根除**：在 UI 转换层与底层 Core（`protocol/snell`）中对 `server` 统一执行 `removeSurrounding("[", "]")` 规整化，彻底解决底层拨号拼接出的 `[[...]]` 双重方括号问题，打通纯 IPv6 与双栈节点。
  - **Snell v5 服务端向下兼容**：底层出站对 Snell v5 自动平滑对齐 v4 协议栈，并确保 `resolver.DisableIPv6` 放行 IPv6 路由解析。
  - **Clash YAML 导入补全**：在 Clash 配置解析中补全 Snell 的 `obfs-opts`（`mode`、`host`）字段支持。

### v1.1.0 改动日志 (2026-09-11)

- **新增 Juicity 代理协议支持**
  - 在 `libcore` 引入 `github.com/exclavenetwork/sing-juicity v0.1.6` 与 `github.com/gofrs/uuid/v5`，在 outbound registry 中注册 `juicity`。
  - 支持 TLS 证书哈希固定校验（`PinCertSha256`）与 ALPN（默认 `h3`）。
  - Android 端完整支持 `juicity://` 节点链接导入、导出、编辑（`JuicitySettingsActivity`）与 UI 管理。
- **集成真·速度测试（Speed Test）模块**
  - 接入 `github.com/Mahdi-zarei/speedtest-go`，通过 Go 会话向应用层导出测速接口。
  - 分组菜单提供“速度测试本组”功能，支持下载+上传、仅下载、仅上传、简单下载四种模式。
  - 实时显示测速阶段、瞬时速率、服务器信息与最终吞吐量（`↓ / ↑ Mbps`），并直接呈现在节点卡片状态栏。
  - 支持测速弹窗最小化至通知栏后台运行，切回前台自动恢复交互。
- **订阅更新“多 UA 智能候选回退链”与标准 UA 规范**
  - 标准化默认客户端 UA 为 `NekoPro/Android/[VERSION_NAME]`。
  - 在订阅拉取时，按照 `用户自定义 UA` → `默认 UA` → `clash-meta` → `v2rayN/7.8.2` → `sing-box/1.14.0` 智能链式回退轮询，直至成功解析有效节点，大幅提升各类型机场与中转转换的兼容性。
- **架构升级与版本递增**
  - 遵循“加协议版本号 +0.1”规范，版本号升级至 `1.1.0`（Version Code: `49`）。
  - 数据库 Room Schema 升级至版本 8（`AutoMigration(from = 7, to = 8)`），新增测速与协议字段，保持零丢失平滑升级。

### v1.0.1 改动日志 (2026-09-03)

- **修复 VLESS-XHTTP 携带 uTLS 指纹时无法连接的问题**（Fixes [#1](https://github.com/Siu-Leung/NekoPro/issues/1)）
  - **修复**：在 `sing-box/protocol/vless_xhttp` 中引入智能指纹分流逻辑，自动区分 64 位 SHA-256 证书哈希与浏览器伪装指纹（`chrome`、`firefox` 等），分别映射到 `Fingerprint` 与 `ClientFingerprint`。
- **构建与发布流优化**
  - CI 工作流支持 Git Tag 自动触发四 ABI 完整编译打包、签名校验与发布。
