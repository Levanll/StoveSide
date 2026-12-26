# 灶暖 Next v1.0.8 / StoveSide Next v1.0.8

> 首版候选发布说明；具体安装验证和正式附件以独立发布验收为准。

本版为独立应用 `cn.levanll.stoveside.next`（versionCode 9），可与旧版并行安装，不会自动迁移旧数据。

### 已合入的改进
- 烹饪步骤、备注及计时状态的防过期写入保护；更完整的步骤标题及备注查看。
- 剩余时间显示及不完整、歧义时长文本的处理。
- 有边界的数据副本和食谱模板导出组件；这些导出不是已验证的恢复备份。

### 安装与限制
- 仅在独立标签 `next-v1.0.8` 下发布经过签名和安装验收的 `StoveSide-Next-1.0.8.apk` 后，手动下载安装。保留旧版应用和数据。
- 不支持自动迁移、应用内导入、完整恢复或自动更新；遵守 Android 排除规则的设备重装/换机不会自动恢复数据，厂商行为可能不同。
- 不要仅靠计时器看管灶火；系统限制可能使提醒延迟或缺失。

---

> First Next release candidate notes; actual installation verification and assets are subject to the independent release gate.

This is a separate app, `cn.levanll.stoveside.next` (versionCode 9), installed alongside the legacy app without automatic data migration.

### Merged improvements
- Guards against stale cooking-step, note and timer-state writes; more complete step-title and note reading.
- Remaining-time display and handling of incomplete or ambiguous duration text.
- Bounded data-copy and recipe-template export components; these exports are not verified recovery backups.

### Installation and limitations
- Manually install only after a signed, installation-verified `StoveSide-Next-1.0.8.apk` is published under the separate `next-v1.0.8` tag. Keep the legacy app and data.
- No automatic migration, in-app import, full restore or automatic updates. Devices honoring Android exclusion rules do not automatically restore data after reinstall or transfer; manufacturer behavior may vary.
- Never rely on a timer alone to supervise a stove; system restrictions may delay or prevent reminders.
