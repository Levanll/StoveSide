# 灶暖 · StoveSide

**多流程并行烹饪计时 · 步骤备注 · 同菜多份独立追踪 ｜ Multi-timer cooking companion for Android**

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?style=flat-square&logo=kotlin)](https://kotlinlang.org/)
[![Compose](https://img.shields.io/badge/Compose-BOM%202024.06-4285F4?style=flat-square&logo=jetpackcompose)](https://developer.android.com/jetpack/compose)
[![Room](https://img.shields.io/badge/Room-2.6.1-3DDC84?style=flat-square)](https://developer.android.com/training/data-storage/room)
[![minSdk](https://img.shields.io/badge/minSdk-24-3DDC84?style=flat-square&logo=android)](https://developer.android.com/about/versions/nougat)
[![APK](https://img.shields.io/badge/APK-10.1%20MiB-success?style=flat-square)](https://github.com/Levanll/StoveSide/releases/latest)
[![i18n](https://img.shields.io/badge/i18n-%E4%B8%AD%E6%96%87%20%7C%20English-C96F4A?style=flat-square)](#)

> **原包名 1.0.12 正式版（versionCode 13）已发布。** 原包名 `cn.levanll.stoveside` 与原正式签名保留（API 24–34 独立核验）。Android 14 隔离合成环境实测 1.0.11 → 1.0.12 同 UID 覆盖升级，保留两份食谱、三个食谱步骤、两次烹饪记录（含归档）、三个烹饪步骤及偏好、归档文件、数据库结构与序列；升级后仅编辑一条烹饪备注并验证重启后持久化。未使用真实用户数据。 [原签名覆盖验收](https://github.com/Levanll/StoveSide/actions/runs/53130142705)。 直接覆盖安装原包，不卸载或清除数据，独立 Next 不自动迁移。不保证所有设备、任意恢复、真实计时提醒交付或停止、在线更新、下载或系统安装。带安装包核验的应用内更新入口限 Android 14（API 34），其他 Android 版本请在本机更新状态已核实后手动覆盖升级；若上次更新状态未确认，不要再次安装、卸载或清除数据。从 [正式 Release](https://github.com/Levanll/StoveSide/releases/tag/v1.0.12) 下载并核对 `SHA256SUMS`。

**中文** ｜ [English](README_EN.md) ｜ **[官方网站](https://levanll.github.io/StoveSide/)** ｜ [Releases](https://github.com/Levanll/StoveSide/releases)

![StoveSide 灶暖](docs/images/hero-banner-zh.png)

---

## 10 秒看懂

一个 Android 上的**厨房计时器**，但它记的不是菜谱，是「现在这一刻哪口锅走到哪一步」。

把一道菜拆成带时长的步骤，一次下厨开一份「烹饪实例」。**几口锅同时在跑时，每个步骤各走各的表**，到点提醒；随手写下的「这次火大了」留在这一次里，不会污染原食谱。同一道菜今天做三份？开三个实例，**各自独立推进、各自记录**。

食谱和烹饪记录保存在本机 Room 数据库，**无账号、应用本身无云同步**。系统可能根据设备和 Android 设置备份或转移应用数据。换机前先在烹饪和提醒结束后手动导出 JSON，保留旧数据，再在新设备核对受支持的备份并确认恢复；不保证所有版本、设备或数据形态均可恢复。

---

## 核心卖点

| | 名称 | 解决什么 | 为什么重要 |
|---|---|---|---|
| ⏱ | 多流程并行计时 | 同时跑多个流程，每步独立计时 | 炖汤 40 分钟、蒸鱼 8 分钟、炒菜 3 分钟的剩余时间可以放在一起看 |
| 📝 | 步骤备注 | 每个节点可写备注，实例内可再改 | 火候、临时替换的配料、「下次少两分钟」都记在当场 |
| 🍲 | 同菜多份追踪 | 同一食谱开多个实例，互不影响 | 一次做两锅、反复试做，进度和备注不会串到一起 |
| 📋 | 粘贴文本拆分 | 粘贴菜谱原文，自动切步骤并识别时长 | 省掉逐条手打，解析结果可继续编辑 |
| 🧾 | 食谱卡片适配 | 食谱标题与备注使用整行空间，窄屏或较大字号下操作紧凑排列／换行 | 查看步骤、开始烹饪与删除入口不再挤占标题空间；原搜索、只读步骤总览和操作逻辑保留 |
| 🗑️ | 删除烹饪确认 | 显示所选流程 ID、永久删除范围及提醒边界 | 取消／返回不删除；紧凑显示时可整页滚动 |
| 🌏 | 中英双语 | 界面与文案双语言，选择持久化 | 同一台手机换语言不用重装，下次启动沿用 |
| 💾 | 导出 / 导入 | 单文件 JSON 导出；受支持的备份可预览并确认替换，不合并 | 留存自己的数据记录，恢复前明确范围与风险 |
| 🔄 | 应用内更新 | Android 14（API 34）提供手动检查、核验下载及系统安装入口，受授权和活动任务状态限制；其他 Android 版本使用原同签名 APK 手动覆盖升级 | v1.0.12 未验收完整线上流程，建议手动下载正式 APK；更新状态未确认时不要再次安装 |

> 强行停止应用、重启手机、省电限制或未开启通知时，提醒可能延迟或缺失。重新打开应用可查看计时状态，但无法补回错过的准点提醒。请勿仅靠计时器看管灶火。

---

## 快速开始

### 1. 下载安装

从 [v1.0.12 正式 Release](https://github.com/Levanll/StoveSide/releases/tag/v1.0.12) 下载 [`StoveSide-1.0.12.apk`](https://github.com/Levanll/StoveSide/releases/download/v1.0.12/StoveSide-1.0.12.apk)（10,574,849 字节）和 [`SHA256SUMS`](https://github.com/Levanll/StoveSide/releases/download/v1.0.12/SHA256SUMS)，核对 SHA-256 后按系统要求授权安装。直接覆盖原包，不要卸载或清除数据；独立 Next 不自动迁移。

APK SHA-256：`55b1090d2fa25ab872b12c33ff81473f20942f6d5bd0bd223b98dd2c23f59e7f`

### 2. 建一份食谱

「食谱」页点右下角 `＋ 新建食谱`。可以直接粘贴一段菜谱原文，点「解析预览」看它识别出的步骤与时长，确认无误后「采用 N 步」。

已有食谱时，在「食谱」页的卡片直接阅读整行标题和备注，点「查看步骤」打开只读总览，或使用原开始烹饪／删除入口。较窄屏幕或较大字号会自动将操作紧凑排列或换行。v1.0.11 的隔离 Android 14 调试包以五种显示配置、中英文两种语言完成 442 个合成视觉与交互验收阶段；不代表所有手机或正式包所有页面已验收。

在「在煮」页删除烹饪记录前，确认框显示所选流程 ID，明确告知永久删除本次烹饪及其步骤和备注，原食谱保留。取消或返回不会提交删除；切换页面、活动重建或所选记录／步骤变化使过期确认失效。窄屏，或较大字体且显示空间有限时，对话框可整页滚动，保留自然字号和独立取消／删除按钮。成功删除后仅请求停止该次提醒，不能保证实际停止，请自行检查。 [普通布局独立 58/58 合成阶段](https://github.com/Levanll/StoveSide/actions/runs/53122975254)通过，包括一次明确选定删除和其他数据保留。[中英文五种显示配置 V7](https://github.com/Levanll/StoveSide/actions/runs/53119140794) 达到 123/131（FINAL_SETUP）后整体 HOLD，未完成最终删除；两条独立 debug 证据不代表一次完整矩阵或正式包所有界面。

### 3. 开火

回到「在煮」页，点顶部的食谱胶囊或卡片上的 ▶。每次点都是一份**新实例**，编号自动递增（`红烧肉 #1`、`#2`）。

### 4. 做饭中

- 点步骤右侧 ▶ 开始这一步的倒计时，⏸ 暂停，`+1'` 加一分钟，✓ 标记完成并自动点亮下一步
- 点步骤标题下方的备注行，可以随时补写这次的做法
- 有计时在跑时，通知可显示剩余时间；到期提醒取决于通知权限、系统限制与所选提醒方式

### 系统要求

- Android 7.0（API 24）及以上
- 约 10.1 MiB，日常烹饪可离线使用。Android 14（API 34）的手动更新检查／下载需要联网；其他 Android 版本可主动打开官方发布页手动升级（本机更新状态须已核实）。

---

## 界面预览

> 历史 Android 14 模拟器界面示例，并非 v1.0.12 新截图或所有页面的重新验收。

| 在煮 · 多流程并行 | 食谱 · 模板与实例 |
|---|---|
| ![在煮](docs/images/zh/cooks.png) | ![食谱](docs/images/zh/recipes.png) |
| *番茄牛腩 #1 与红烧肉 #1 同时推进，各自剩余时间独立倒数* | *同一份食谱可反复开火，开出的实例互不干扰* |

| 步骤备注 · 这次的做法 | 设置 · 语言 / 数据 / 更新 |
|---|---|
| ![备注](docs/images/zh/note.png) | ![设置](docs/images/zh/settings.png) |
| *点步骤下方即可写这次的做法，只留在本次实例* | *语言、导出导入、版本更新入口都在这一页；实际支持范围见下文* |

---

## 能力一览

| 能力 | 说明 |
|---|---|
| 多流程并行 | 多个流程独立计时，单一调度循环 |
| 墙钟计时 | 到期时间保存在数据库；重新打开应用时，按保存的到期时间重新计算剩余时间 |
| 到点提醒 | 提醒可用时，可选择响铃加震动、仅震动或仅通知 |
| 步骤备注 | 模板备注 + 实例备注两层，实例改动不回写模板 |
| 粘贴解析 | 中文数字、`1.5 小时`、`一个半小时`、`90 seconds`、`1h` 都能识别 |
| 双语切换 | 立即生效并写盘，下次冷启动还原 |
| 导出导入 | 单文件 JSON；支持的备份需确认替换（明确空备份可清空数据），不合并；活动烹饪／提醒时不恢复。先自动留档；失败或结果未确认时保留留档，按提示重启核对，不盲目重试 |
| 应用内更新 | 仅 Android 14（API 34）提供带安装包核验的检查／下载／安装入口：手动检查 GitHub Releases，核验下载的原包名、签名、版本和文件后由用户明确授权系统安装。活动计时／提醒／数据操作或未确认状态可能阻止操作；其他 Android 版本仅支持手动下载原包同签名 APK 直接覆盖（更新状态未确认时不要再次安装、卸载或清除数据）。本版未验收真实线上更新成功 |

---

## 为什么是「模板 + 实例」

这是整个应用的地基。两道菜同时做，如果共用一份步骤状态，就会互相踩踏；改模板又追溯改历史记录，「可追溯」就没了。

```
Recipe（食谱模板） ──< Step（模板步骤）
Recipe（食谱模板） ──< Cook（烹饪实例） ──< CookStep（实例步骤记录）
```

| | 回答什么 | 谁改它 |
|---|---|---|
| Recipe / Step | 这道菜**应当**怎么做 | 编辑食谱时 |
| Cook / CookStep | 这次**实际**怎么走的 | 开火后每次操作 |
| 备注 | 模板放经验，实例放临时 | 实例改动不回写模板 |

---

## 项目结构

```
cooking-timer/
├─ app/src/main/java/cn/levanll/stoveside/
│  ├─ data/       Room 实体、DAO、数据库与仓库
│  ├─ domain/     时间格式化、粘贴文本解析
│  ├─ service/    前台计时服务、通知
│  ├─ backup/     导出与导入、快照回滚
│  ├─ update/     Android 14（API 34）应用内更新与安装入口
│  ├─ i18n/       中英文案
│  └─ ui/         Compose 界面与主题
├─ docs/          GitHub Pages 站点与截图
└─ scripts/       构建、发版、快照与图标脚本
```

---

## 技术栈

| 项 | 说明 |
|---|---|
| 语言 | Kotlin 1.9.24 |
| 界面 | Jetpack Compose（Material 3，Compose BOM 2024.06） |
| 存储 | Room 2.6.1 + KSP |
| 并发 | Kotlin Coroutines + StateFlow，单一 tick 循环 |
| 序列化 | Gson（导出格式） |
| 包名 | `cn.levanll.stoveside` |
| minSdk / targetSdk | 24 / 34 |
| 原包名正式版本 | 1.0.12（versionCode 13，原正式签名） |

## 从源码构建

仓库自带 `scripts/build.ps1`，默认任务为 `assembleRelease`，可传入其它任务：

```powershell
./scripts/build.ps1 -Task assembleDebug

# 或者直接用 Gradle
gradle assembleRelease
```

`assembleRelease` 产出 `app-release-unsigned.apk`，Gradle 不读取正式签名材料；未签名正式包不可安装或发布。`assembleDebug` 仅供开发测试。正式签名与发布必须通过独立、受控的审核流程，旧自动发布脚本已禁用。

---

## 隐私速览

| 项 | 本项目 |
|---|---|
| 账号 | 无 |
| 数据在哪 | 本机 Room 数据库 |
| 联网 | Android 14（API 34）的手动更新检查和下载可能连接 GitHub 与允许的安装包服务器；用户主动打开官方发布页时使用浏览器。日常烹饪无需联网，不发送食谱和烹饪记录 |
| 上传 | 应用不主动上传食谱和烹饪记录；系统备份或设备间数据转移取决于设备和 Android 设置（[官方说明](https://developer.android.com/identity/data/autobackup)） |
| 权限 | 通知（到期提醒）、振动、网络、安装未知来源应用 |

---

## 版本记录

见 [CHANGELOG.md](CHANGELOG.md) 和 [1.0.12 正式说明](notes/v1.0.12.md)。

## 文档

- [设计方案](docs/设计方案.md) — 数据模型、计时调度、解析策略
- [页面规格](docs/页面规格.md) — 三个页面的信息层级与交互约束
- [交付报告](docs/交付报告.md) — 上线结果与审查修复记录
- [安全说明](SECURITY.md) — 漏洞报告方式与发布脱敏流程

## 贡献

缺陷与建议走 [Issues](https://github.com/Levanll/StoveSide/issues)。提问题时请附：Android 版本、机型、复现步骤、期望与实际。

## 许可证

MIT © 2026 Levanll。见 [LICENSE](LICENSE)。