# 更新日志 · Changelog

本文件遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 格式，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。
每条变更同时给出中文与英文：中文 / English.

## [Unreleased]

### Added · 新增

- 烹饪页面新增手动开启的“保持屏幕亮起”，默认关闭，仅在当前烹饪页面且原绑定烹饪仍在进行时生效。离开页面、进入后台、活动重建或最后一个原绑定烹饪结束后自动关闭；返回页面或开始新烹饪不会自动重新开启。不改变设备全局屏幕设置；可能增加耗电，不可用作安全监控。
  A manually enabled Keep screen on option in the cooking screen is off by default and applies only during the current visit while an originally bound cooking session remains active. It turns off on leaving, backgrounding, activity recreation or the last originally bound session ending; returning or starting a new session does not turn it back on automatically. Global display settings are unchanged; it may increase battery use and is not a safety monitor.

### Changed · 变更

- 优化窄屏及显示空间有限的大字体烹饪步骤布局：标题和备注使用独立整行空间，计时信息与操作分开，保留原有备注、计时操作及删除确认行为。
  Responsive cooking-step layouts use full-width titles and notes on narrow cards or limited card widths with larger text, separating timer information and actions. Existing note, timer-action and deletion-confirmation behavior is retained.
- [隔离 Android 14 debug 合成验收](https://github.com/Levanll/StoveSide/actions/runs/53144270572) 通过中英文及五种显示配置全部 201 阶段，覆盖功能自身的常亮请求及解除、与其他请求共存、滚动、生命周期及合成数据保留；不是正式签名覆盖升级，也不保证真实设备屏幕熄屏时限、提醒交付或停止。
  [Isolated Android 14 debug synthetic acceptance](https://github.com/Levanll/StoveSide/actions/runs/53144270572) passed all 201 stages across both languages and five display profiles, covering feature-owned display votes and revocation, coexistence with other votes, scrolling, lifecycle and synthetic data preservation. This is not signed upgrade acceptance or a guarantee of actual device screen timeout, reminder delivery or stopping.

## [1.0.12] - 2027-01-01

### Changed · 变更

- 删除烹饪记录前新增独立确认：明确显示所选流程 ID，提醒将永久删除该次烹饪及其步骤、备注，保留原食谱。取消或返回不提交删除；切换页面、活动重建或所选记录变化会使过期确认失效。窄屏，或较大字体且显示空间有限时，对话框可整页滚动，保留自然字号和独立操作按钮。成功删除后仍仅请求停止该次提醒，不能保证提醒已停止，请自行检查。
  Before deleting a cooking session, an explicit confirmation shows the selected Run ID and explains permanent deletion of the session, its steps and notes while keeping the recipe. Cancel or Back does not submit a deletion; page changes, activity recreation or a stale selected record retire the confirmation. On narrow screens, or compact screens with larger text, the dialog scrolls as a whole, retaining natural text size and distinct actions. Successful deletion still only requests stopping that session's reminders; stopping is not guaranteed, so check them yourself.
- [普通布局独立合成验收](https://github.com/Levanll/StoveSide/actions/runs/53122975254) 在隔离 Android 14 debug 环境通过全部 58 阶段（取消、返回、重建、过期确认及一次明确删除，所选记录与其步骤删除，食谱、同名其他记录、归档记录和偏好等保留）。较宽范围的中英文五种显示配置 [整页滚动路线](https://github.com/Levanll/StoveSide/actions/runs/53119140794) 已到达 FINAL_SETUP 前的各配置与数据检查，整条路线仍为 HOLD，未完成其最终删除阶段。两条独立合成证据并非一次完整矩阵通过，也不是正式签名覆盖升级或实际提醒停止验证。
  An [isolated Android 14 debug normal-layout route](https://github.com/Levanll/StoveSide/actions/runs/53122975254) passed all 58 stages (Cancel, Back, recreation, stale selection and one explicit deletion with the selected run and its steps removed; recipe, same-title peer, archived run and preferences retained). The broader [whole-scroll route](https://github.com/Levanll/StoveSide/actions/runs/53119140794) across five display profiles and both languages reached checks before FINAL_SETUP, but the overall route remains HOLD with its final deletion phase incomplete. These are separate synthetic proofs, not one completed matrix or signed upgrade or actual reminder-stop acceptance.

- 原包名 `cn.levanll.stoveside`、versionCode 13、原正式证书 API24–34 验证通过。Android 14 隔离合成环境实测 1.0.11 → 1.0.12 同 UID 覆盖升级，保留两份食谱、三个食谱步骤、两次烹饪记录（含归档）、三个烹饪步骤及偏好、归档文件、数据库结构与序列；升级后仅编辑一条烹饪备注并验证重启后持久化。未使用真实用户数据。 [原签名覆盖验收](https://github.com/Levanll/StoveSide/actions/runs/53130142705)。 正式 APK 与 SHA256SUMS 已匿名完整下载，大小及摘要精确核验；手动覆盖安装，不卸载或清除数据，独立 Next 不自动迁移。无任何设备／数据形态、真实提醒停止或恢复、完整应用内更新保证。
  Original package and signer retained (versionCode 13, certificate verified across API 24–34). An isolated Android 14 synthetic fixture passed a same-UID in-place upgrade from 1.0.11 to 1.0.12, retaining two recipes, three recipe steps, two cooking sessions (including archived), three cooking steps, preferences, archive file, schema and sequences. One cooking-note edit persisted after restart. No real user data was used. [Original-signed upgrade acceptance](https://github.com/Levanll/StoveSide/actions/runs/53130142705). Public APK and checksum downloaded anonymously in full and verified exactly. Manual in-place installation; no automatic Next migration or guarantee for every device, reminder stopping, recovery or the full in-app online update flow.

## [1.0.11] - 2026-12-31

### Changed · 变更

- 优化食谱卡片排版：食谱标题与备注使用整行空间，窄屏／较大字体下查看步骤、开始烹饪与删除入口可紧凑换行。保留原搜索、只读步骤总览及操作逻辑。
  Recipe cards give titles and notes full-width space; View steps, start cooking and delete use a compact arrangement on narrow screens or with larger text. Existing search, read-only step overview and action behavior are preserved.
- 隔离 Android 14 调试包以五种显示配置、中英文两种语言通过 442 阶段合成视觉与交互验收，不代表所有真实设备或正式包所有页面。
  Isolated Android 14 debug builds passed 442 synthetic visual and interaction stages across five display profiles and both languages; this does not establish coverage of every real device or every signed-build screen.
- 原包名 `cn.levanll.stoveside` 与原正式签名保留。Android 14 隔离合成环境实测 1.0.10 → 1.0.11 同 UID 覆盖升级，保留两份食谱、三个食谱步骤、两次烹饪记录（含归档）、三个烹饪步骤及偏好、归档状态、数据库结构与序列；升级后仅编辑一条烹饪备注并验证重启后持久化。未使用真实用户数据。 直接覆盖原包，不卸载或清除数据；独立 Next 不自动迁移。不保证所有设备、任意恢复、真实计时提醒交付或完整线上更新成功。
  The original `cn.levanll.stoveside` package and official signer are retained. An isolated Android 14 synthetic fixture passed a same-UID in-place upgrade from 1.0.10 to 1.0.11, retaining two recipes, three recipe steps, two cooking sessions (including archived), three cooking steps, preferences, archive state, schema and sequences. One cooking-note edit persisted after restart. No real user data was used. Install over the original app; do not uninstall or clear data. Separate Next installations are not migrated automatically. No guarantee for every device, arbitrary restoration, actual alarm delivery or a successful full live update.

## [1.0.10] - 2026-12-31

### Changed · 变更

- 食谱新建入口、只读步骤总览和烹饪备注展示改进；精确处理倒计时小数秒与有歧义的粘贴时长。
  Recipe creation, read-only step overview and cooking-note display improvements; correct fractional-second countdown display and preserve ambiguous pasted durations.
- 原包名 `cn.levanll.stoveside` 与原正式签名保留。Android 14 隔离合成环境实测 1.0.7 → 1.0.10 同 UID 覆盖升级、数据保留、一次烹饪备注编辑及重启通过；直接覆盖安装原包，不卸载或清除数据，独立 Next 不自动迁移。不保证所有设备、任意恢复、真实计时提醒交付、在线更新、下载或系统安装。
  The original `cn.levanll.stoveside` package and official signer are retained. An isolated Android 14 synthetic fixture passed same-UID in-place upgrade from 1.0.7 to 1.0.10, data retention, one cooking-note edit and restart. Install over the original app; do not uninstall or clear data. Separate Next installations are not migrated automatically. No guarantee for all devices, arbitrary recovery, actual alarm delivery, online update, download or installer success.

## [1.0.7] - 2026-11-22

### Fixed · 修复

- **通知栏确认后，App 内还会再弹一次同一个到点**：1.0.6 的确认记录只存在弹窗那条路径上，下拉通知点「知道了」或划走通知都不记账，回到 App 就把同一个到点再问一遍。现在两条通道共用同一份记录，确认一次就够。
  Dismissing from the notification shade no longer causes the same expiry to pop up again inside the app: both paths now share one record of what has been acknowledged.

### Changed · 变更

- CHANGELOG 底部的版本链接补齐（1.0.6 曾被算进 Unreleased），HANDOFF 的发布状态与提交哈希对齐到当前 HEAD。
  Changelog link definitions are up to date again, and the handoff document now matches the current HEAD.

## [1.0.6] - 2026-11-22

### Added · 新增

- **到点后在 App 内弹窗**：此前只有通知栏能停铃，人在前台看着屏幕也得下拉通知。现在任意页面到点都会弹出对话框，带「+1 分钟」与「知道了」；「知道了」只停铃、不改步骤状态，这一锅仍显示为「00:00 已到点」，可以接着续时或勾完成。
  A timer that runs out now raises an in-app dialog on any screen, with "+1 min" and "Got it". Dismissing only stops the alarm; the step stays marked as overdue and can still be extended or completed.
- **试听也走同一个弹窗**：设置页的试听不再只出现在通知栏，和真实到点是同一条链路。
  The test alarm in Settings uses the same dialog instead of a notification only.

### Changed · 变更

- **设置页选中项改为填充高亮**：原先用「禁用态」表示已选中，导致选中项是灰的、未选中项反倒是亮的，和「亮 = 已选」的常识相反；无障碍朗读也会把它读成「不可用」。现在选中项填充主色并带勾选图标，未选中项只描边。
  Selected options in Settings are now filled and ticked; previously the selected one was drawn greyed-out and the unselected ones bright, the opposite of what most people expect, and screen readers announced the choice as "unavailable".
- **超时提示不再显示夸张的时长**：隔夜才回到 App 时，弹窗显示「早就到点了」而不是「已过 236 小时」；1 小时内仍给精确时长。
  When you come back to the app much later, the dialog says "Due a while ago" instead of an absurd number of hours; exact durations are still shown within the first hour.

## [1.0.5] - 2026-11-13

### Fixed · 修复

- **暂停 / 完成 / 删除不停止响铃**：1.0.4 只有「知道了」与「+1 分钟」两个停机点，用户把步骤勾完成后铃声仍在响。现在三个业务收尾路径都会调用 `AlarmService.stop`。
  Pausing, completing or deleting a cook now stops the alarm; previously only "Got it" and "+1 min" did.
- **通知被划走后铃声无法停止**：Android 13+ 前台服务通知可被划走，`addAction` 随之消失。补 `setDeleteIntent`，划走等同「知道了」。
  Swiping the notification away now dismisses the alarm, via `setDeleteIntent`.
- **响铃开头重音**：channel 级 `setSound` 与 `MediaPlayer` 各响一次。channel 换为静音的 `due_loud_v2`（旧 id 属性不可改）。
  Removed the doubled sound at alarm start by silencing the channel (`due_loud_v2`; channel properties are immutable once created).
## [1.0.4] - 2026-11-12

### Added · 新增

- **持续到点提醒**：到点后持续响铃 + 震动，直到用户点通知上的「知道了」或在「在煮」页点「+1 分钟」续上。此前只是一次性通知，一两秒就结束，人不在手机边就会错过。
  Persistent alarms that ring and vibrate until dismissed, instead of a one-shot notification that is easy to miss.
- **提醒方式可配置**：设置页三档——响铃 + 震动（默认）、仅震动、仅通知，并附「试听」入口。
  Selectable alarm style in Settings: sound + vibrate (default), vibrate only, notification only, with a test button.

### Fixed · 修复

- **「加一分钟」加不满一分钟**：到点后 `dueAt` 停在过去且越走越远，原先以它为基准加 60 秒，加上的时间被已过期时长吃掉——归零 40 秒后点只剩 20 秒，归零 60 秒后点等于没反应。改为 `max(now, dueAt)` 起算，并抽出 `TimeText.extendDue` 加 6 条回归测试。
  "Add one minute" added less than a minute: once overdue, the stale deadline ate most of the added time. Now computed from `max(now, dueAt)`, extracted into `TimeText.extendDue` with six regression tests.
- **「+1」按钮不显眼**：由无边框小字改为描边按钮，文案为「+1 分钟 / +1 min」。
  The "+1" control was bare text; it is now an outlined button labelled "+1 min".
- **到期后无法区分已过多久**：归零步骤额外显示「已到点 / Overdue」。
  Overdue steps now show an "Overdue" label instead of looking identical to the moment they hit zero.
## [1.0.3] - 2026-11-12

### Fixed · 修复

- **新建食谱时最后几行被键盘挡住**：`enableEdgeToEdge()` 之后窗口不再随键盘缩放，界面又没有任何一处消费 IME inset，键盘弹起时内容原地不动。编辑页现在正确让出键盘高度。
  The last lines were hidden behind the keyboard on the new-recipe screen: after edge-to-edge the window stops resizing, and nothing consumed the IME inset. The editor now reserves the keyboard height.
- **光标选区手柄浮在键盘上方**：同一根因，手柄按光标位置绘制而光标行正被键盘盖住。现在手柄随文字上移，不再越界。
  The selection handle floated above the keyboard for the same reason: it is drawn at the cursor position while that line sat under the keyboard. It now moves up with the text.
- **输入框获得焦点后不会自动滚入可视区**：菜名、整体备注、步骤标题、分钟四个输入框现在获焦即滚到可见位置。
  Text fields did not scroll into view on focus; the name, notes, step title and minutes fields now do.
- **粘贴区改为独立底部弹层**：原先内嵌在列表里受滚动容器约束，现在输入框独占一屏、识别结果单独滚动。
  The paste area is now a modal bottom sheet instead of an inline list item, giving the input its own space and letting the parsed result scroll separately.
## [1.0.2] - 2026-11-12

### 文档改版

README / About / Release 排版对齐 `Levanll/InventoryLedger` 的既有约定：

- README 首图改为按同一构图生成的 `docs/images/hero-banner-zh.png` 与 `hero-banner-en.png`（左侧标题+标签组+脚注，右侧主题卡片；配色沿用灶暖的奶油底 + 陶土橙）
- README 结构改为：10 秒看懂 / 核心卖点 / 快速开始 / 界面预览 / 能力一览 / 为什么是模板+实例 / 项目结构 / 技术栈 / 从源码构建 / 隐私速览 / 版本记录 / 文档 / 贡献 / 许可证
- About 改为中英双语、中文在前（`notes/about.txt`，由发布脚本同步到仓库描述）
- Release 改为中英双语、中文在前，格式参考 `notes/v1.3.1.md`：本次更新 / 修复 / 下载表 → 分隔线 → What's new / Fixes / Downloads

### Fixed / 修复

- **CI 表达式**：GitHub Actions 工作流里 13 处模板表达式缺少第一个 $（写成 ${ ... }}），流水线必然启动失败——已全部改为 ${{ ... }}。
- **实例备注**：「在煮」页每个步骤现在可直接点开写这次的做法，改动只留在本次实例，不回写模板。
- **前台服务常驻**：冷启动不再无条件拉起计时服务；只有确实存在进行中的计时才启动，空闲约 3 秒后自行停止并释放通知栏。
- **「一个半小时」解析**：「一个半小时 / 1个半小时」此前被算成 30 分钟，现正确得到 90 分钟；「半小时」仍为 30 分钟。
- **英文 h 单位**：bake 1h、simmer 1.5h 现在能正确解析（此前注释声称支持但正则里没有）。
- **新克隆无法配置 Gradle**：缺少 keystore/keystore.properties 时不再抛 FileNotFoundException，改为产出未签名包；克隆后可直接 gradle tasks / assembleRelease。
- **导入丢失语言设置**：导入备份与回滚快照现在都会恢复 settings.lang，不再是只写不读的字段。

### Tests

- 新增「一个半小时」与英文 h 两组断言，修正「两小时半」应为 9000 秒。

## [1.0.0] - 2026-11-12

首个公开版本 · First public release.

### Added · 新增

- 多流程并行烹饪计时：同时进行多个烹饪流程，每个步骤独立计时、互不阻塞；全程展示剩余时间并在到点提醒。
  Parallel multi-flow cooking timers: run several cooks at once, each step with its own countdown, none blocking the others; remaining time stays visible and an alert fires when a step is due.
- 步骤备注：每个步骤都可写备注，用于记录火力、临时替换与下次改进项。
  Per-step notes on every step, for heat level, on-the-fly substitutions and reminders for next time.
- 同一食谱的多实例追踪：模板与实例分离，同一份食谱可同时开启多个烹饪实例，各自记录进度与备注，实例备注不回写模板。
  Multiple instances per recipe: templates and instances are separated, so one recipe can run as several cook instances with independent progress and notes, and instance notes never write back to the template.
- 粘贴文本自动拆分步骤：粘贴一段菜谱文本即可按行与序号自动切分为步骤。
  Paste-to-steps parsing: pasting a block of recipe text splits it into steps by line breaks and numbering.
- 中英双语界面：跟随系统语言在中文与英文之间切换。
  Chinese and English interface that follows the system language.
- 导出与导入：数据可整体导出备份，并可在换机或重装后导回。
  Export and import: the whole data set can be exported as a backup and imported back after a reinstall or a device change.
- 应用内更新：启动后检查新版本，可在应用内下载并安装更新。
  In-app updates: a newer build is checked on launch and can be downloaded and installed from inside the app.
- 完整视觉规范：奶油底配陶土橙主色，卡片圆角 16–18dp，提供深色模式。
  A complete visual language: cream base with clay orange as primary, 16–18dp card corners, and a dark mode.

### Known limitations · 已知限制

- 最低支持 Android 7.0（API 24）。
  Requires Android 7.0 (API 24) or newer.
- 应用内更新依赖 GitHub Releases 的发布产物。
  In-app updates rely on the assets published in GitHub Releases.

[Unreleased]: https://github.com/Levanll/StoveSide/compare/v1.0.12...HEAD
[1.0.12]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.12
[1.0.11]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.11
[1.0.10]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.10
[1.0.7]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.7
[1.0.6]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.6
[1.0.5]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.5
[1.0.4]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.4
[1.0.3]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.3
[1.0.1]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.1
[1.0.2]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.2
[1.0.0]: https://github.com/Levanll/StoveSide/releases/tag/v1.0.0
