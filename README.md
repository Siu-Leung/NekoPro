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

`Neko-Pro-1.5.2`（最新正式版 `Latest`）

- [最新正式版 v1.5.2 Release](https://github.com/Siu-Leung/NekoPro/releases/tag/v1.5.2)
- 主力推荐 APK：`NekoBox-Neko-Pro-1.5.2-arm64-v8a.apk`
- 历史版本完整记录：[`CHANGELOG.md`](CHANGELOG.md)

### v1.5.3-rc1 预览版改动日志 (2026-12-08)

- **节点选择、路由与多跳链一致性**：修复 Selector 分组内 `A → B → A` 切回初始节点静默跳过与返回值未校验问题；修复 Dashboard 切换节点后列表双卡片同时高亮；修复显式锁定节点的路由规则在 Selector 模式下随选中节点漂移、内置标签（`proxy`/`direct`/`bypass`/`block`）重名启动失败、多跳代理链重复引用生成重复中间标签，以及代理链缺跳静默降级、目标应用未安装时分应用规则扩大为全局规则的问题；支持 `Connecting` 阶段切换路由模式重载与 `Wi-Fi → 断连 → 蜂窝` 跨网连接重置。
- **双核协议桥接与 Android 原生 DNS/VPN 加固**：拆分 `VLESS-XHTTP` / `VLESS-Encryption` 服务端信任 CA（`CustomCA`）与 mTLS 客户端证书语义，自动剥离归一化 PEM 格式 ECH 配置；修复 Android 10+ 本地原生 DNS 查询 `fd` 二次关闭隐患与响应长度边界校验；修复 MASQUE 开启 `remote_dns_resolve` 时的 `ParseNameServer` 空指针与 `h3-l4proxy` UDP 能力声明；将双核保护钩子移至 `Start` 成对纳管，并延迟释放 Mieru 后台关闭钩子；开启绕过局域网时补齐 IPv6 FakeDNS `fc00::/18` 路由，保留全局 DoH/H3 查询串与显式根路径 `/`。
- **数据并发写入、订阅保护与备份安全**：批量连通性测试与清除流量改为按列定向 SQL 更新并联动重置后台 `TrafficLooper` 内存基线，防止覆盖并发节点编辑与统计；引入 `speedTestMode = "failed"` 独立测速失败标记；订阅刷新区分损坏链接与注释行（防部分解析失败误删旧节点），并增加跨进程文件锁 + 版本 CAS 防止后台在途刷新覆盖用户刚保存的本地订阅编辑；恢复备份改为数据库事务成功后再清理旧快照、自动重建 WorkManager 定时更新任务并防止空备份导出。
- **19 种协议兼容与分享往返修复**：修复 Mieru 非 443 单端口 `mierus://` 导出往返变为 `443`、补注册 `mierus://` 系统深链与多绑定完整列表导入；修复 `Nets.toLink` 默认端口替换误改密码/参数、VLESS `packetEncoding=none` 往返、AnyTLS `fp=none` 规范化、Trojan 含 `:` 密码、Naive `extra-headers` 二次解码、Hysteria 冒号端口段与多行 ALPN、WireGuard `peers:` 列表与链接解析、Clash `*-opts` 跨传输污染、`global-client-fingerprint` 普通 TLS 覆盖及单对象 JSON 默认值初始化。
- **控制面安全、隐私脱敏、编辑器与交互优化**：禁止向第三方远程 HTTPS 面板自动注入本机 `ClashApiSecret`，收敛 Clash API（含静态面板）CORS/PNA 白名单并修复控制器探活轮询提前退出；外部订阅深链确认框强制回显真实 URL 并拦截非 HTTP(S) 协议；自定义根证书先经核心校验再落盘；补齐 Android 13+ 敏感剪贴板标记、`ConfigEditActivity` 防截屏与日志凭据常驻脱敏；统一节点/分组/路由/代理链 4 处跨行拖拽排序与链式反向环路检测；修复 `SimpleMenuPreference` 覆盖未知选项、编辑页进程重建丢 `editingId`、旋屏丢草稿、自定义空 MTU 崩溃、扫码页顶栏遮挡及 About 页动态版本展示。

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
