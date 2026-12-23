# 灶暖 Next · StoveSide Next

> **独立开发分支 `next`，不是正式发行渠道。** 当前仅供开发和合成测试。应用 ID 为 `cn.levanll.stoveside.next`，调试包另有 `.debug` 后缀；与旧版 `cn.levanll.stoveside` 分开。请保留旧版应用和数据，不会自动迁移。

- 尚无正式 Next APK，独立生产签名/更新渠道尚未配置或验证。不要将调试包作为正式升级包。
- Next 的完整备份恢复仍未通过安全验证；请勿导入旧版或包含进行中计时的备份。模板导出只是食谱数据副本，暂不支持通过模板恢复。
- 本分支禁用旧版发布、附件修改、手动旧版模拟器测试和旧构建辅助脚本。不要执行旧版发布流程。
- 开发验证仅使用 Next 的只读权限 GitHub Actions 与经审核的隔离合成测试。默认分支、旧版发布及网站不变。

[English](README_EN.md) ｜ [旧版说明（main）](https://github.com/Levanll/StoveSide/blob/main/README.md)

**本地开发：** JDK 17、Gradle 8.9 和 Android SDK 34。只运行调试验证，不进行签名、发布或旧版迁移：

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

请勿仅靠计时器看管灶火。系统限制可能导致提醒延迟或缺失。
