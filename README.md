# 灶暖 Next · StoveSide Next

> **Next v1.0.9 候选（versionCode 10），待独立签名和同包升级验收后发布。** 已发布的 [Next v1.0.8（versionCode 9）](https://github.com/Levanll/StoveSide/releases/tag/next-v1.0.8) 与本候选使用同一应用 ID `cn.levanll.stoveside.next`；调试包另有 `.debug` 后缀，与旧版 `cn.levanll.stoveside` 分开。请保留现有 Next 和旧版应用及数据，不卸载以换装。

- 计划使用独立标签 `next-v1.0.9` 和附件 `StoveSide-Next-1.0.9.apk`，不替换旧版最新发布。仅在该标签下出现已发布且通过同签名升级验收的 APK 后手动更新；应用内更新仍未启用。请勿安装调试或未签名包。
- 本次候选改进食谱列表：空列表提供明确的新建入口，非空或搜索无结果时的新建按钮固定在列表外；普通及紧凑布局的合成调试测试已通过，正式签名升级验收仍待完成。
- Next 请求 Android 关闭自动备份，并为云备份及设备间转移配置全部应用数据排除规则。在遵守规则的设备上，换机或重装不会自动恢复食谱、烹饪记录或设置；厂商迁移行为可能不同。这不会删除本机已有数据。应用内导入及完整恢复暂不可用；数据副本和食谱模板导出均不是已验证的恢复备份，请保留旧版应用及现有数据。
- 本分支禁用旧版发布、附件修改、手动旧版模拟器测试和旧构建辅助脚本。不要执行旧版发布流程。
- 开发验证仅使用 Next 的只读权限 GitHub Actions 与经审核的隔离合成测试。默认分支、旧版发布及网站不变。

[English](README_EN.md) ｜ [旧版说明（main）](https://github.com/Levanll/StoveSide/blob/main/README.md)

**本地开发：** JDK 17、Gradle 8.9 和 Android SDK 34。日常开发只运行调试验证，不进行签名、发布或旧版迁移。CI 另外构建未签名 release 验证包身份；该产物不可直接发布：

```sh
gradle --no-daemon --stacktrace :app:compileDebugKotlin :app:testDebugUnitTest
```

请勿仅靠计时器看管灶火。系统限制可能导致提醒延迟或缺失。
