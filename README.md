# 灶暖 Next · StoveSide Next

> **独立开发分支 `next`，不是正式发行渠道。** 当前仅供开发和合成测试。应用 ID 为 `cn.levanll.stoveside.next`，调试包另有 `.debug` 后缀；与旧版 `cn.levanll.stoveside` 分开。请保留旧版应用和数据，不会自动迁移。

- 尚无正式 Next APK，独立生产签名/更新渠道尚未配置或验证。不要将调试包作为正式升级包。
- Next 请求 Android 关闭自动备份，并为云备份及设备间转移配置全部应用数据排除规则。在遵守规则的设备上，换机或重装不会自动恢复食谱、烹饪记录或设置；厂商迁移行为可能不同。这不会删除本机已有数据。应用内导入及完整恢复暂不可用；数据副本和食谱模板导出均不是已验证的恢复备份，请保留旧版应用及现有数据。
- 本分支禁用旧版发布、附件修改、手动旧版模拟器测试和旧构建辅助脚本。不要执行旧版发布流程。
- 开发验证仅使用 Next 的只读权限 GitHub Actions 与经审核的隔离合成测试。默认分支、旧版发布及网站不变。

[English](README_EN.md) ｜ [旧版说明（main）](https://github.com/Levanll/StoveSide/blob/main/README.md)

**本地开发：** JDK 17、Gradle 8.9 和 Android SDK 34。只运行调试验证，不进行签名、发布或旧版迁移：

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

请勿仅靠计时器看管灶火。系统限制可能导致提醒延迟或缺失。
