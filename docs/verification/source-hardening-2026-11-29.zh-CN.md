[English](source-hardening-2026-11-29.md) | [简体中文](source-hardening-2026-11-29.zh-CN.md)

# 源码加固检查 — 2026-11-29

基线：`f7a78b0`。分支：`codex/project-audit-hardening`。本文记录本地源码改动，不表示已经发布。本次不推送远程或公开发布。

## 范围与验收

检查 Mac 收发所有权、Apple 共用媒体／协议边界、iOS 接收端、Android 会话／UI 生命周期及仓库构建／文档／分发门禁。优先处理对端输入崩溃、异步工作上限、替换回调、加密状态复用和资源回收。保留角色互斥、TCP 恢复、偏好键、线协议、应用／服务标识、签名／更新配置、GPL 和上游署名。

这是按风险开展的源码检查与完整仓库回归，不是穷尽全部执行路径，也不证明双设备性能。原有基线门禁全部通过，但补充边界探针仍发现可复现崩溃。

## 已实现修复

| 编号 | 问题与修复 | 回归证据 |
| --- | --- | --- |
| H01 | 完整／局部面板尺寸在浮点数整数边界可崩溃；极端负 FPS 在校验前参与乘法会溢出。改用可失败的精确整数转换，先校验 FPS。iOS 忽略不可表示的时间戳，RTT 先限幅再转整数。 | 生产边界探针、设备／视频策略测试、UDP 准入和 iOS 方法 fixture。 |
| H02 | 帧闭包在进入有界 UDP pacer 前可无限积压。派发前预留容量：两帧、十六个音频提交、一个最新光标。音频拥塞时丢弃，避免积压或重复转发到 TCP。 | 暂停队列后提交 100 帧，最多接收两帧，其余丢弃且不退役 UDP。 |
| H03 | 无法分片的超大帧被报告为已接收，随后静默丢失。准入前校验 packetizer 推导出的上限；尺寸拒绝或队列积压 0.5 秒内未排空时退役 UDP、串行通知一次回退并请求 IDR；短暂积压只丢弃该帧、保留 UDP 并请求 IDR。UDP 丢帧或退役后，发送端在任何路径上都暂扣预测帧，直到下一个 IDR。 | 积压窗口策略测试；超大帧和持续队列压力测试验证拒绝、退役及单次回退。 |
| H04 | 重组完成的帧可积压在接收端下游队列。Apple／Android 均限制两个待交付帧。短暂溢出丢弃该帧、只请求一次关键帧，并在其到达前丢弃预测帧；持续 0.5 秒的溢出才退役 UDP 并让排队任务失效。 | 阻塞目标队列测试；沿用反馈静默触发 TCP 恢复，不宣称已测恢复耗时。 |
| H05 | Android 重复配置会重建接收器、重置加密／重放计数器。复用活跃匹配会话，拒绝用相同配置重启已关闭会话；Apple／Android 替换时均比较 epoch 和根密钥。 | Android 身份／换钥测试、Mac 实际 loopback 换钥与音频连续性、iOS 生产方法 fixture。 |
| H06 | 退役会话保留回调／资源，旧回调还可能修改替换会话。同步标记失效，清理回调／缓冲，使用弱引用并核对实际活跃所有者。 | 回调释放、旧帧／音频／关键帧交付及并发生命周期回归。 |
| H07 | 换钥前接收的光标仍可能稍后绘制。将所有权保留到合并后的 UI 交付并重新校验，丢弃旧任务不得阻塞新更新。 | Mac 生产方法修复前后对比；Android 实际 lifecycle slot 替换／退役检查；iOS 延迟 UI 检查。 |
| H08 | Android 声明处理 `uiMode`，却未重建已有主题视图。恢复系统 Activity 重建；修正 runtime fixture 失效的退役注入锚点，并在再次漂移时立即报错。 | 一次性环境中的浅／深色、模式切换和旧服务器回调运行测试。主题切换可能重建 Activity 并重新连接。 |

Swift runner 改为统计实际执行次数：75 组独立测试，加七个当前方法 fixture。新增 Mac／iOS fixture 抽取当前生产方法，不维护另一份实现。

## 修复前后证据

- 基线完整／局部面板值 `9.223372036854776e18` 和 HEVC `fps = Int.min` 均导致 `SIGTRAP`；修正后的边界测试通过。
- 基线 UDP 准入测试分别在待处理帧增长、接收后无法分片、停止后仍保留会话三种场景失败；修正后通过。
- iOS 方法 fixture 在基线的同 epoch 换钥场景失败；现覆盖重复配置、替换、旧回调、弱引用释放和非法时间戳。
- Mac 待交付光标 fixture 在保存的修复前生产源码快照上失败；修正后通过，并确认当前光标还能继续交付。
- Android 初次运行依次暴露主题生命周期故障和过时的测试锚点；失败记录保留作为诊断，不计入通过的验收。

## 自动化与运行时结果

| 检查 | 结果 |
| --- | --- |
| Swift 独立测试与当前方法 fixture | PASS：75 组测试及七个 fixture，包含两项新增媒体生命周期 fixture。 |
| Mac Debug 构建 | PASS：未签名 arm64 与 x86_64；最终回调串行化后再次构建。 |
| iOS Simulator SDK 构建 | PASS：未签名；最终回调串行化后再次构建。runtime 仍为 SKIP。 |
| Android | PASS：九组 Java 测试、Debug APK 及配置内 lint；最终 lint XML 无问题项。Gradle 标为 NO-SOURCE 的单元测试任务不另计测试数量。 |
| Apple ↔ Java 双向 TLS | PASS：临时身份及证书固定验证。 |
| 实际 Mac Keychain | PASS：隔离命名空间中的持久化、重置及缺失密钥修复。 |
| 隔离 Android runtime | PASS：20 次前台服务启停、Keystore／TLS／证书固定／撤销、三轮加密／明文切换、浅／深色设置、合成画面比例、指标即时开关、实际黑边／中心／长按输入、后台关闭及旧服务器回调隔离。 |
| 网站及依赖锁 | PASS：离线冻结安装及 TypeScript／client／SSR／预渲染生产构建。 |
| 文档及发布完整性 | PASS：124 对中英文文档及链接，包含本报告。既有 v0.3.5 表格覆盖八个产物，不表示新源码已发布。 |
| 分发与维护测试 | PASS：13 项 Apple 分发、20 项签名、15 项目录、九项文档、六项打包测试；36 个品牌资源通过。 |

已检查 Android 浅色／深色安全设置及合成视频截图的主题对比、文本换行、按钮可达性和画面比例。最终源码曾在 Apple 构建／自测并发时等待视频超时；相同 Android 源码随后独立复验通过，用时 229 秒。两份日志均保留（`android-runtime.log` 与 `android-runtime-isolated.log`），仅后者计为通过的运行验收，不能据此证明实机性能。现有 Xcode 27 弃用警告在后文单独说明。

使用[开发流程](../development/workflow.zh-CN.md)中的完整命令复现，包括 `./tools/run-swift-self-tests.sh`、两个 Apple 未签名构建、Android `test assembleDebug lintDebug`、网站／文档／发布检查、TLS 互通及分发／维护测试。新增定向命令：

```bash
python3 tools/test-mac-media-lifecycle.py
python3 tools/test-ios-media-lifecycle.py
python3 tools/test-ios-media-lifecycle.py --source-ref f7a78b0 # 预期基线失败
python3 tools/test-apple-keychain.py
python3 tools/test-android-experience.py --screenshots build/diagnostics/audit-2026-11-29/android-ui
git diff --check
```

Android 需要文档指定的 JDK／SDK、Android 35 ARM64 镜像及 ffmpeg。fixture 创建并清理专属 AVD、测试应用和端口转发；Mac Keychain 使用随机命名空间，不替换正式应用或身份。完整日志、快照与合成画面截图保留在被忽略的 `build/diagnostics/audit-2026-11-29/`；`final-complete/` 包含最终门禁和标明的定向复验。不得提交原始日志、设备标识、邀请或私密截图。

## 跳过与后续验收

- **iOS runtime — SKIP：**未安装 Simulator runtime。SDK 构建和方法抽取测试不能替代安全 iOS／Keychain 运行测试；安装适用 runtime 后执行文档中的隔离 fixture。
- **实机／显示器 — SKIP：**不宣称完成桌面捕获、虚拟显示器、接收窗口、真实 LAN／USB／AOA、5K／高刷新率、Intel runtime、温控、延迟或耐久测试。创建虚拟显示器前确认独立显示器在线，不得为清理测试重启 WindowServer 或远程访问服务。
- **无障碍／耐久 — 待验收：**验证 VoiceOver／TalkBack、触控／Pencil、锁屏／休眠／旋转／重新插拔及 30 分钟／两小时会话，分别记录编码／渲染 FPS、帧龄、队列峰值、恢复和资源增长。
- **API 迁移 — 延后：**Xcode 27 对现有媒体／音频 API 发出弃用警告。迁移需要支持的旧系统可用性覆盖及运行证据；构建通过不等于警告清零。
- **分发 — 未执行：**未签名／公证发布包或公开发布；后续稳定版仍须遵守仅 GitHub 分发及完整发布门禁。
