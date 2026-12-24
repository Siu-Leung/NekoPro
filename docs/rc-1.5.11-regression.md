# Neko Pro v1.5.11-rc1 回归说明

对照基线：v1.5.10 正式版，主分支提交 [`0b3658e`](https://github.com/Siu-Leung/NekoPro/commit/0b3658e27d667be094229c6de5f0d9f315766bd9)。本次按可确认的回归逐项修复，并不代表外部报告的全部条目已经修完。

## 改动、来源及防回归

| 场景 | 旧修为什么没有挡住 | 本次变化和回归断言 |
| --- | --- | --- |
| 自定义路由扩大匹配 | [RC3](https://github.com/Siu-Leung/NekoPro/commit/2f92c276df0eb1e1f1391312236cb241e9d546b6) 改为统一合并规则时移除了旧的 `checkEmpty()`。随后 [RC4](https://github.com/Siu-Leung/NekoPro/commit/eb9a50f) 恢复了纯界面规则的空条件保护，但带自定义片段的规则不受这层保护。 | 在 `ConfigBuilder.reconcileUserRouteRule` 校验自定义 JSON 和合并后的有效匹配。无效字段或条件被清空时拒绝该配置，而不是跳过规则或扩大匹配；原有纯界面空规则仍不下发，明确的无条件动作保留。覆盖条件拼错、空条件、修饰项不能独立匹配、合法逻辑规则和 DNS 屏蔽派生。并非对整个内核规则语义做完整预校验。 |
| 订阅操作中途失去代理 | [`771d3c0`](https://github.com/Siu-Leung/NekoPro/commit/771d3c0) 让单次读取等待服务就绪，但未绑定同一个更新/下载操作，后一次读取仍可能把状态变化当作可直连。 | `SubscriptionFetchPlan` 将已就绪代理的要求带到 `RawUpdater`；`GroupUpdater` 刷新、编辑器自动加载和手动下载都使用同一计划。原本获准离线的操作保持既有策略；开始时已就绪、实际下载前代理停止则停止操作，而非改走直连。覆盖两次读取之间的就绪、离线、取消和来源/策略变化。只涉及这些调用链，不是所有网络请求的统一策略。 |
| 外部插件进程退出 | [`db95ec66`](https://github.com/Siu-Leung/NekoPro/commit/db95ec66) 加了启动前后检查；[`d248735f`](https://github.com/Siu-Leung/NekoPro/commit/d248735f) 等待清理；[`e64d91fd`](https://github.com/Siu-Leung/NekoPro/commit/e64d91fd) 改用 IO 并限制清理等待。最后一次检查通过不等于负责清理的协程已开始：启动成功、协程首次调度前仍可能被取消。 | `GuardedProcessPool` 先登记监督协程，再创建进程，并在第一次挂起前进入清理保护，即使创建期间取消也由其接管。保留同步报告启动错误，关闭等待仍有上限。覆盖创建期间关闭、第一次调度前关闭、已关闭不再创建、启动异常。 |
| 备份失败前先停 VPN | 旧恢复入口先停服务以避免运行时写库；之后追加的所选数据及规则引用校验仍在停服之后，拒绝坏备份也会中断 VPN。 | `BackupFragment` 按所选部分先解码并校验，检查设置类型、服务模式和 ID/引用约束，再停服务、写入数据。保留旧规则时在写事务内复查，防止停服期间其他写入改变引用。覆盖错误模式、重复规则 ID、部分导入缺引用和停服失败不写入；不承诺两个数据库及磁盘文件原子恢复。 |
| 快切回退重载误停当前节点 | 快切失败回退完整重载时，旧流程先停 A 后才发现 B 无效；异步检查或更早启动的失败结果也可能落到新会话。 | `BaseService` 在仍运行 A 时检查 B 是否存在、代理链及分组前置/落地引用能否解析，检查前后核对请求序号和会话代次。拒绝时只修正仍属于该请求的选择，避免覆盖后续点击；旧代次启动结果不关闭新服务。覆盖缺失目标、断链、新请求到达和过期启动结果。这里只是本地预检，不提前拨号，也不回滚后续插件、内核或运行时启动失败。 |

## 验收范围

- 回归用例在 `NekoBox/app/src/test`：`UserRouteRuleRegressionTest`、`SubscriptionFetchPlanTest`、`GuardedProcessOwnershipTest`、`BackupRestorePreflightTest`、`SelectorRestartGuardTest`。这类用例不代替实际 APK 或真机验证。
- 签名预检不发布。它保留原编译、签名、DEX、ELF 和模拟器门禁，并增加 Android 15 x86_64 从官方 v1.5.10（520）覆盖到候选版（525）、保留测试节点的验证，旧包按 SHA-256 固定。以该提交实际通过的工作流及产物为准；本文不报告候选版 CI 已通过。
- 真机仍需在有备份的测试环境验证 Wi-Fi 与蜂窝双向切换、纯蜂窝热切及失败目标、VPN 在线时拒绝坏备份。不要把模拟器升级当成这些场景已通过，也不要在日用数据无备份时用 RC 覆盖正式版。
