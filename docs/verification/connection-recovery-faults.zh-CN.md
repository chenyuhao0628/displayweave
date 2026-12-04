[English](connection-recovery-faults.md) | [简体中文](connection-recovery-faults.zh-CN.md)

# 连接恢复故障回归

## 实现

此前，发送端控制消息准入在解析 JSON 或检查对端就绪之前，就会刷新看门狗并清除重连期限。因此，损坏的载荷和未知控制类型也会被当作存活证明。生产方法夹具在修复前使用 `not JSON` 复现了此问题。

发送端现在仅采纳通过校验的 hello、已接受的协议进度，或已准入对端发来的有效 ping／pong。布尔、缺失、负值、非有限值与字符串心跳时间戳不刷新活动状态。保留兼容 ping 与 pong；单纯传输／TLS 就绪不清除恢复期限。不改变协议帧格式、标识、偏好或信任策略。

看门狗／重连期限改为单调运行时间，不再采用墙上时钟。保留原有已建立连接 10 秒、附件连接 20 秒、初次连接至少 30 秒的恢复预算。重复失败保留原始起点及一个排队重连。预算耗尽时先使传输失效并取消延迟任务，再仅通知归属方一次，避免清理尚未完成时过期定时器重新拨号。

## 自动化验证

```sh
python3 tools/test-sender-recovery.py
./tools/run-swift-self-tests.sh
```

Python 夹具提取当前生产控制准入、活动更新、重连和取消方法。调度器保留真实工作项，直至测试主动执行；不会打开网络套接字、采集显示器或睡眠等待超时。断言覆盖损坏／未知输入、hello 前拒绝、有效 ping／pong、重复失败突发、取消、预算耗尽与仅一次归属回调。可通过 `--admission-only --source-path <saved-source>` 与修复前源码快照比较准入回归。

`ConnectionRecoveryFaultSelfTest` 用假单调时钟遍历 10／20／30 秒预算，检查无效时钟输入及心跳字段，并测试旧对象／代际组合。现有 `SessionLifetimeSelfTest` 验证失败／替换前完成清理且只执行一次；完整门禁还覆盖 Apple／Android 传输和角色策略。

本地验证通过：77 个独立 Swift 套件与 8 个生产方法夹具；未签名 macOS arm64／x86_64 构建；双语文档、发布完整性与空白检查。保存的修复前准入源码在同一损坏控制消息断言处失败。

## 真机验证与暂缓项

真实断网、拔线、设备睡眠／唤醒、权限与恢复延迟在此夹具中均为 **SKIP**。请在实体设备上按[快速恢复清单](quick-recovery-checklist.zh-CN.md)与[基准规程](benchmark-guide.zh-CN.md)测试，单独记录首帧恢复与资源增长，并用[连接诊断导出](../guides/connection-diagnostics.zh-CN.md)保留阶段证据。

此改动不发布公开版本；源码／夹具通过不证明双设备可靠性或性能。
