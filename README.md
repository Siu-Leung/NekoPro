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

- 基于上游 [`SagerNet/sing-box`](https://github.com/SagerNet/sing-box) `v1.14.8` 源码集成构建并维护本地适配补丁的核心网络栈（原生 Snell v4–v6 / 原生 AnyTLS / 原生 `uTLS v1.9.0-alpha.1` 与 REALITY 后量子 `X25519MLKEM768` / Typed DNS Schema / 乐观 DNS 缓存 / `quic-go v0.61`；本地补丁清单见 [`docs/VENDORED_PATCHES.md`](docs/VENDORED_PATCHES.md)）
- 基于上游 [`MetaCubeX/mihomo`](https://github.com/MetaCubeX/mihomo) `v1.19.34+`（同步至上游 `Alpha@5807ee08`）源码集成的协议桥接层（内置 `mieru v3.40.0`、XHTTP HTTP/2 接收窗口扩展与时钟初始化修复、Hysteria UDP 分片重组修复）
- **MASQUE (CONNECT-IP over HTTP/3 / Cloudflare WARP)** 协议集成
- **VLESS-XHTTP + REALITY** 完整支持（兼容 `splithttp`、`mode`、`extra` XMUX、自定义证书与 ECH）
- **Mieru `v3.40.0` 协议内置原生出站**（无需外部 `mieru-plugin`）
- **Snell 原生集成**（采用上游 `SagerNet/sing-box v1.14.8` 原生 `protocol/snell` 与最新 `SagerNet/sing-snell`，支持 v4/v5 兼容客户端与 v6）
- **Juicity 协议原生集成**（升级 `sing-juicity v0.3.1`，支持拥塞控制算法配置）
- **真·速度测试与五源 BGP/ASN 拓扑探测**（支持按下载/上传速度排序、一键重测失败节点与出入口 IP/服务商持久化展示）
- **订阅配置文件管理、多格式私有 DoH 提取与候选 UA 智能回退链**
- **Android 15 / 16 原生 `16 KB` 内存页对齐支持**（升级 `NDK r27c` 编译并内置 CI `PT_LOAD` 对齐门禁）
- IPv4 / IPv6 双栈
- AnyTLS、VMess、VLESS、Trojan、Shadowsocks、ShadowTLS
- Hysteria 1/2、TUIC、SSH、SOCKS、WireGuard (Endpoint) 等
- 带三层免密认证的 Clash API 与双内置离线仪表板（默认 **MetaCubeXD `v1.278.0`** + 一键零重载切换 **Yacd-meta `v0.8.0`**）
- Android 包名：`moe.nb4a.siu`

## 当前版本

`Neko-Pro-1.5.3`（最新正式版 `Latest`）

- [最新正式版 v1.5.3 Release](https://github.com/Siu-Leung/NekoPro/releases/tag/v1.5.3)
- 主力推荐 APK：`NekoBox-Neko-Pro-1.5.3-arm64-v8a.apk`
- 历史版本完整记录：[`CHANGELOG.md`](CHANGELOG.md)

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
- Clash API 仅监听本机回环地址，使用安装级随机 Secret，提供三层免密认证（同源 `HttpOnly` Cookie + `Document-Start` 脚本预注入 + CSRF 校验）与双内置离线仪表板（MetaCubeXD `v1.278.0` / Yacd-meta `v0.8.0`，独立子路由零重载秒切）。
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
| `NekoBox/app/src/main/assets/metacubexd.zip` | [`MetaCubeX/metacubexd` `v1.278.0`](https://github.com/MetaCubeX/metacubexd/releases/tag/v1.278.0)（`compressed-dist.tgz` 解包封装为 `MetaCubeXD-dist/`） | `50334de6f8b1ebc3251582fceda91b9b29a57567ab43eabe5a5c0f3fcfe4bd97` | MIT |
| `NekoBox/app/src/main/assets/yacd.zip` | [`MetaCubeX/Yacd-meta` `v0.8.0`](https://github.com/MetaCubeX/Yacd-meta/releases/tag/v0.8.0)（`gh-pages@255466981cc24030151d27abb395b2b8e0ec7cc1` 封装为 `Yacd-meta-gh-pages/`） | `8b0990b472b9d6db9fde6db08485201a7d7e004eacc10399886064f02f69980d` | MIT |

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
