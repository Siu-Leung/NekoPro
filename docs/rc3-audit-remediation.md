# v1.5.10-rc3 审计合并与修复

基线：`v1.5.10-rc3`（`2f92c276df0eb1e1f1391312236cb241e9d546b6`）。综合两次审计，去重后为 13 项功能问题和 2 个 CI 缺口。此文记录修复工作树，不代表已有新包或已更改发布标签。v1.5.9 包含部分既有问题，不应把所有条目都标为 RC3 回归。

## 功能变更与验收

| 项目 | 修复契约 | 验收 |
|---|---|---|
| H-1 MASQUE L4 | 失效缓存锁内摘除、锁外关闭；重拨不得重入同一信号量 | 健康缓存复用，真实回环 QUIC 死连接后重拨，关闭能返回 |
| H-2 空屏蔽 | 已编辑的纯 GUI 空规则不得转成无条件拒绝；内置和显式自定义动作不受影响 | 空 GUI、有效域名与显式自定义对照 |
| H-3 动作字段 | 保持匹配字段、逻辑子树及 `bypass` 出站；仍拒绝动作不支持的字段 | 生成配置对照 `reject`、`bypass` 及 `logical` |
| H-4 FakeIP | 保留未变更族；清除重启用或变更的族时，正反向索引和元数据一起更新 | bbolt 双栈→单栈→双栈双方向对照 |
| M-1 节点连点 | 旧请求进入协调器或实际调用内核前被丢弃 | 顺序与乱序均以最新目标为准，过期时不触碰内核 |
| M-2 屏蔽 DNS | 纯 GUI 域名屏蔽继续派生 DNS 应答；混合条件不简化为域名屏蔽 | 纯域名、混合条件和绕过对照 |
| M-3 XHTTP | 正常关闭按顺序冲刷已有数据；发送失败必须返错 | 即时关闭尾包、在途 POST 后尾包、失败返回 |
| M-4 硬切网 | 硬退役覆盖优雅退役；旧代迟到拨号不能交给调用方 | CloseIdle → Reset / Close 与仅 CloseIdle 对照 |
| M-5 不保活 | 关闭最后一条流时不误杀已在途拨号 | 两条 lease、保持/不保持空闲的对照 |
| L-1 TFO | 首次写遵循写期限；读写期限分别支持覆盖和清除 | 普通回环 TCP 对照，期限更新与清除 |
| L-2 嵌套测速 | 显式 URL 传给嵌套成员，默认测速维持子组 URL，保留既有目标校验 | 平铺/嵌套、默认/显式 URL 对照 |
| L-3 Clash mode | 不支持的 `PATCH /configs` 模式返回 HTTP 400，不改状态 | 合法模式、无效模式和混合键对照 |
| L-4 IP 探测取消 | 取消只发原生上下文信号，不在取消线程阻塞关闭；所有者负责销毁临时实例 | 取消可在实例锁被持有时生效；正常关闭仍幂等 |

## CI、构建及兼容性

- 将 mihomo 入站 XHTTP 和 sing-box 独立 `test` 模块选定的回环协议用例加入现有 GitHub Actions，保持只读依赖解析和固定超时；不引入新的发布触发器。
- DEX 兼容性检查扫描 APK 中每个打包类，保留应用包名命中数量作为工具健康检查。
- 使用现有 Go 1.26.12 CI 工具链与 Android SDK/NDK；项目的 `NekoBox` Gradle wrapper 仍是 Android 构建入口。未新增依赖安装步骤、环境变量、密钥或 API。

## 本地验收入口

使用各 Go 模块目录分别执行对应的定向 `go test`，官方构建标签和完整检查命令见 `.github/workflows/ci.yml`。面板接口保持现有契约，除未支持模式由误返回 204 改为 400；响应为现有错误对象 `{"message":"unsupported mode"}`。检查 SDK DEX 门禁可运行 `python3 .github/scripts/check-apk-dex-api.py "$ANDROID_HOME/build-tools/35.0.1/dexdump" /path/to/app.apk`。

完整 Android 签名构建、覆盖升级及蜂窝切网仍需在官方 Actions 和独立测试设备补验；本地定向测试不等同于新 APK 验收。

### 本轮验证结果

- mihomo 的 MASQUE、XHTTP 定向测试和 `TestInboundVless_XHTTP` 入站集成通过。
- sing-box 六个受影响 Go 包以发布标签配置连跑 3 次通过；libcore 的取消与关闭定向测试通过。
- 节点切换 JVM 配对：正常、乱序均保留最后一次选择。12 组路由 JVM 输出经 sing-box 严格解析及实际规则构造，无解析或构造错误。该夹具不等同于完整 Router 或 VPN 启动。
- DEX 全类扫描重验四个已发布 RC3 包，每包 5,339 个类，均未检出受检旧系统不兼容引用。`actionlint`、`git diff --check` 通过。
- `sing-box/test` 的四个协议用例本身通过，但模块退出时 `goleak` 报告 `sing-tun` netlink 监视 goroutine 未退出。原版 RC3 同环境同命令亦复现。未屏蔽泄漏检查，不将该步骤计为通过；完整 GitHub Actions、Android 构建及真机仍未验收。

### 发布前复验

- 原生 netlink 不是回环协议用例的测试对象，改为仅在这些测试实例注册无接口发现的测试平台，生产实现不变。保留 `goleak` 检查，唯一例外是已确认随 mihomo 日志包初始化并随进程退出的常驻 observable。同一门禁在本地连跑三轮，ECH、uTLS、Trojan 和 HTTPUpgrade（包括 VMess / Trojan 子项）均通过，测试进程正常退出。
- 候选分支的 Go、Android 发版构建、JUnit、Lint 和四 ABI 检查均通过。Linux 沙箱的本地执行与官方 CI 互为对照。
- Android 16 / arm64 真机：将旧节点库复制至隔离测试包（831 条，SQLite 完整性正常），测试前清除日志并临时停用 BFK 接管。三条原有节点（Trojan ×2、Shadowsocks ×1）的 VPN 和 SOCKS 路径均返回 HTTPS 204，TUN 收发计数同步增长；其余未通过的节点不视为已验证。测试包无新增崩溃，BFK 的 IPv4/IPv6 接管规则在测试后恢复。
- 正式候选使用签名预验工作流出包，不在此阶段创建 Release。发布门禁包含 API 24 VPN 冒烟、API 35 覆盖升级、签名和四 ABI 校验。真机隔离包与正式签名包的结果分别记录。
