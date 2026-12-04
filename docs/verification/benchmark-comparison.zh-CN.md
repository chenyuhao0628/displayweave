[English](benchmark-comparison.md) | [简体中文](benchmark-comparison.zh-CN.md)

# 受控基准对比与真机验收

本文描述源码实现，不表示现有发布下载已经变化。工具处理录制器真实 JSONL；单元测试夹具属于合成数据，不是真机证据。

## 每次只改变一个变量

使用[基准录制器](benchmark-guide.zh-CN.md)，仅连接一个接收端，固定手动目标码率、编解码器、编码画面尺寸、请求 FPS 与可重复场景。硬件、系统、源码提交、显示缩放、供电与起始温度条件保持一致。每次预热 30 秒，随后记录 180／300／600 秒，或明确选择的 1800／7200 秒耐久模式。

录制器现在从活动发送端媒体会话获取 `mediaPath`（`tcp` 或 `udp`），写入每个 JSONL 样本并追加为 CSV 末列。它独立于 USB／局域网传输。回退会改变此字段；旧文件缺失时保持不可用，不会推断为 TCP。

建立受控 TCP 基线时，以 `-benchmark-tcp-only` 启动已签名的 **Debug** 应用。此开发覆盖仅对本进程有效，Release 忽略且不会写入偏好。移除参数重新启动后恢复正常 UDP 协商。可使用原有参数 `-benchmark-auto -benchmark-scene textScroll -benchmark-duration 180`，并在实际样本中核对 `mediaPath`、编解码器、画面尺寸和码率。USB 与 Wi-Fi 对比的两侧都使用 TCP；UDP 与 TCP 对比保持同一局域网路径，仅改变媒体覆盖参数。

确认独立在线显示器和可用桌面会话后，才能开始采集或创建虚拟屏。使用仓库的已签名开发启动流程；报告工具不会启动应用或改变网络路由。

## 生成可追溯报告

将每次运行的 `benchmark.jsonl` 复制到独立本地证据目录，为每次运行生成并填写操作者上下文：

```sh
python3 tools/benchmark-report.py context-template --output build/bench/A-context.json
python3 tools/benchmark-report.py context-template --output build/bench/B-context.json
python3 tools/benchmark-report.py summarize build/bench/A/benchmark.jsonl --output build/bench/A-summary
python3 tools/benchmark-report.py compare build/bench/A/benchmark.jsonl build/bench/B/benchmark.jsonl \
  --axis transport --baseline-context build/bench/A-context.json \
  --candidate-context build/bench/B-context.json --output build/bench/AB-comparison
```

媒体协议对比使用 `--axis mediaPath`。上下文需填写完整 `git rev-parse HEAD` 源码提交、发送／接收机型及系统版本、确切场景操作、显示缩放、供电、起始温度、运行时长，以及 `physical` 或 `synthetic` 类型的 `evidenceKind`。模板初始为 **unverified**，未知字段保留 null。上下文是操作者声明，不是硬件认证。报告仅保留指定上下文字段；分享前检查机型／上下文文字。

每个新输出目录包含 `report.json` 与 `report.md`，不会覆盖已有证据。输入上限为 128 MiB、每行 64 KiB、16384 个样本。损坏 JSON、重复字段、非有限／负值／布尔指标、时间倒退／重复、混入其他会话和重新进入预热阶段均会校验失败。

条件匹配时退出码为 **0**；**2** 保存不可比较报告，列出原因且不输出差值；**1** 表示输入／输出错误。要求仅有一个不同的对比变量，其余源码／上下文／配置固定，正式阶段至少 120 个样本，时长与声明的 180–7200 秒相差不超过 5%（计入一个采样间隔），最大样本空隙不超过 3 秒与 3 倍中位采样间隔中的较大值，且实际渲染 FPS／帧龄 P95 覆盖率至少 90%。中途回退或分辨率／码率变化会保留可见记录，并阻止作为固定条件合并比较。中止运行应保留为失败证据。

## 正确解释测量结果

排除预热后，计数、缺失量、均值和最近秩 P50／P95／P99 描述的是**采样窗口**。接收端帧龄 P95／P99 已经汇总窗口，对这些字段再次取分位数不等于全局逐帧分位数。窗口 FPS 不能证明逐帧时长的 1%-low FPS。缺失值保持不可用，不填零。E2E 样本要求时钟状态稳定，仍不能证明光子到光子延迟。可选指标差值要求两侧覆盖率都达到 90%。跨时钟 E2E 估算不自动计算差值，需单独审查时钟不确定性及路径不对称；报告保留偏移置信度样本。

报告保留采样节奏、媒体路径变化、通过指标最大值体现的队列峰值、CPU／内存及观测内存变化，不据此推断泄漏、音频漂移或视觉保真。静态场景 FPS 自然降低并不异常。至少运行两组成对测试，检查全部结果后再形成性能结论。

## 真机验收矩阵

每项记录为 **PASS／FAIL／SKIP**，附原因、源码提交、操作者上下文、时长和证据路径。先测试 1080p60，再验证设备支持的更高规格。每次恢复测试前后保存[连接诊断](../guides/connection-diagnostics.zh-CN.md)。

| 场景 | 观察并保留 | 验收边界 |
| --- | --- | --- |
| AOA 首次授权、拒绝、拔插、ADB 仲裁 | 实际路径与恢复提示，重复 3 轮 | 单一归属、有界重试，不发生 USB／Wi-Fi 振荡 |
| 局域网中断与 TCP／UDP 回退 | 路径转换，分别记录对端就绪与首帧时间 | 旧回调不能修改替换会话，输入已释放 |
| 锁屏／睡眠／唤醒、旋转、接收端前后台 | 布局、首帧恢复、诊断及资源快照 | 无遗留采集／解码／传输；失败时有明确恢复动作 |
| 同条件 USB／Wi-Fi 和 UDP／TCP | 至少两组受控 3 分钟配对测试 | 工具接受元数据／覆盖率，不改变第二变量 |
| 30 分钟与 2 小时耐久 | 连续样本、队列峰值、内存趋势、重连 | 排查持续增长及画面失败，保留中止证据 |
| 音频、高刷新、5K／P3、笔输入与辅助功能 | 支持设备、实际画面／声音检查及独立测量 | 未测量的音画漂移、颜色精度或光子延迟保持不可用 |
| 两个同时连接的接收端 | 逐会话生命周期／输入隔离 | 独立真机场景，不混入单接收端录制器 |

禁止通过重启 WindowServer 或远程访问服务清理测试。停止本应用自己的测试会话并保留失败。

## 此源码改动的证据

- **实现：** 实际媒体路径导出、Debug TCP 基线、有界 30 分钟／2 小时录制选项、报告／校验 CLI 与 CI 解析／比较回归。
- **自动化：** 合成测试覆盖有效比较、条件不匹配、回退、缺失上下文／指标、短时或不连续运行、不可用值、损坏／超大输入、CLI 退出码及输出保护；Swift 录制器测试覆盖实际 CSV／JSONL 结构和时长边界。
- **本地自动化证据：** 全部 77 个 Swift 套件、8 个生产方法夹具与 11 个报告回归测试通过；未签名 macOS Debug／Release arm64／x86_64 及 iOS Simulator SDK 构建通过；127 组双语文档与发布完整性检查通过。
- **真机：SKIP。** 本地清点发现 ADB 实体接收端为零、可用 iOS Simulator 设备为零，且仅一个内置显示器在线，无独立外接显示器。未创建虚拟屏或启动双设备基准。
- **暂缓：** 实际性能数值、音画漂移、广泛硬件／线材兼容、耐久、色彩与辅助功能验收；这些与构建成功或合成测试结果分开记录。
