# HANDOFF — 项目交接

> **当前正式发布锚点（2027-01-01 UTC）：** 原包 v1.0.12/code13，正式 Release 506384033，实际发布 11:24:52 UTC；唯一原签名 APK 983275501（10,574,849 字节，SHA256 `55b1090d2fa25ab872b12c33ff81473f20942f6d5bd0bd223b98dd2c23f59e7f`）及 SHA256SUMS 983372369（88 字节，SHA256 `be159f7d66ed4d235fc1deb7a498f347bf85617a08a8104d2b8c666bbde2b9e6`），原正式证书 `c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a`。直接 tag 指向冻结提交 `f656b9c79460de4e68a9e944c45854141ca56a46`／树 `2adefa4a1f8ebfb952154537f548cc7f0bdc1bf3`，不得移动。实际公开匿名 HTTPS 完整下载二资产均 HTTP200、大小及 SHA256 精确相符，校验清单为小写摘要、双空格、规范文件名及 CRLF。原包／签名未变，手动覆盖安装、不卸载或清除、独立 Next 不自动迁移。

- 在「在煮」页删除烹饪记录前，确认框显示所选流程 ID，明确告知永久删除本次烹饪及其步骤和备注，原食谱保留。取消或返回不会提交删除；切换页面、活动重建或所选记录／步骤变化使过期确认失效。窄屏，或较大字体且显示空间有限时，对话框可整页滚动，保留自然字号和独立取消／删除按钮。成功删除后仅请求停止该次提醒，不能保证实际停止，请自行检查。 [普通布局独立 58/58 合成阶段](https://github.com/Levanll/StoveSide/actions/runs/53122975254)通过，包括一次明确选定删除和其他数据保留。[中英文五种显示配置 V7](https://github.com/Levanll/StoveSide/actions/runs/53119140794) 达到 123/131（FINAL_SETUP）后整体 HOLD，未完成最终删除；两条独立 debug 证据不代表一次完整矩阵或正式包所有界面。
- [实际 metadata main CI](https://github.com/Levanll/StoveSide/actions/runs/53126251055) 全 14 步；[独立两次未签名构建](https://github.com/Levanll/StoveSide/actions/runs/53126924846)（job 164514530521）全 14 步，原包 unsigned 10,569,465 字节 SHA256 `de31a3a31d0a8b6d7c23c561b7e85960e75697972f481990989dbe0de2ba19eb`，本次两次实际字节／内容／opaque extra 相同、无上传产物；所有者本地一份精确源码 unsigned 构建（无本地功能测试）和原正式签名 API24–34 验证通过，自己的 156 个解压项内容完全一致，未访问或暴露签名凭据，不宣称一般跨次构建字节复现。
- Android 14 隔离合成环境实测 1.0.11 → 1.0.12 同 UID 覆盖升级，保留两份食谱、三个食谱步骤、两次烹饪记录（含归档）、三个烹饪步骤及偏好、归档文件、数据库结构与序列；升级后仅编辑一条烹饪备注并验证重启后持久化。未使用真实用户数据。 [原签名覆盖验收](https://github.com/Levanll/StoveSide/actions/runs/53130142705)。 实际 signed V1 run 53130142705/job 164524562217 全 8 步、尝试 1，head `95719d71cd5ebcdf55a4a009953c0b08833960cc`／tree `9e36fad99e146d968e2b1fe0085662fa1cfab2c2`；11:19:58 UTC 单次备注写入，11:21:11 UTC terminal/restart、11:22:16 UTC 宿主与私有传输清理通过，未使用真实数据。不保证所有设备、任意恢复、真实提醒交付或停止、线上更新或系统安装。双语 README 与 main/docs 源本次同步，实际 gh-pages 构建部署及线上验证仍须独立确认。下方旧版本锚点和发布命令均为历史，非新操作授权。

> **历史正式发布锚点（2026-12-31 UTC，当时 v1.0.11）：** 原包名 v1.0.11/code12，正式 Release 505163049，发布于 2026-12-31 10:07:42 UTC；签名 APK 977158936（10,566,657 字节，SHA256 `e0663f101a9ed66e6ee0784976dcc0fbf22bc348563b308caa79dffdf446406b`），`SHA256SUMS` 977303791（88 字节，SHA256 `c3c5a74f604ff2534eacec410ba596fb56647f5783144c361b7043af403dd9ae`），原正式证书 `c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a`。正式 tag 固定 `a853fcd670596ef040411a398c1791cc75cae03e` / tree `7021fc80bbc0702a09f6364dd9de05d732904126`，不得移动。原包名 `cn.levanll.stoveside` 与原正式签名保留。Android 14 隔离合成环境实测 1.0.10 → 1.0.11 同 UID 覆盖升级，保留两份食谱、三个食谱步骤、两次烹饪记录（含归档）、三个烹饪步骤及偏好、归档状态、数据库结构与序列；升级后仅编辑一条烹饪备注并验证重启后持久化。未使用真实用户数据。 合成验收凭据：正式签名 V3 run 52943185026/job 163914217729 全 8 步成功，head `cb291b50352eab39839f10074a075dfaa261d1b9` / tree `e7a137937cc120356db92735516c0c571969463d`；09:57:16 UTC 同 UID 安装覆盖，旧合成数据重开、新版首次启动前及冷重启 typed 相等；10:02:25 UTC 单次备注编辑，10:03:38 UTC 重启持久化，10:04:41 UTC 完整宿主与私有传输清理通过。正式发布后独立匿名公开 HTTPS 下载 APK 与校验清单均 HTTP 200，完整字节数与 SHA256 精确匹配，校验清单为单行小写 APK 摘要、双空格、规范文件名及 CRLF。两次隔离未签名构建实际完全相同（run 52938350360/job 163898028631），APK 10,559,381 字节 / SHA256 `ca39a7d6ad952a4bca2fe35c8668967789046e1e10a24a09b732fc71364bfdbc`，本机原签名后 API 24–34 单证书及 156 个解压条目等同核验通过。食谱卡片排版在五种显示配置、中英文两种语言下通过 442 阶段隔离 Android 14 调试包合成视觉与交互验收（run 52933249106/job 163880992580），不代表所有真实设备／正式包所有页面。直接覆盖原包，不卸载或清除数据；独立 Next 不自动迁移。不保证任意恢复、真实计时提醒交付、在线更新、下载或系统安装。网站 Pages 后续部署须单独核验，不从正式 APK 发布推断网站已更新。下方旧版本锚点及发布命令均是历史，不可执行新发布。

> **历史正式发布锚点（2026-12-31 UTC）：** 原包名 v1.0.10/code11，正式 Release 503795234，发布于 06:54:27 UTC；签名 APK 971132994（10,562,561 字节，SHA256 `bb4db28afb5d4afa78802fa90af6c3ab7a3fa358e4eadaf7feb2c5f0bdd67e60`），`SHA256SUMS` 976493483（88 字节，SHA256 `84d2434bf605449b79d2908a71f4b7f6e030533557038470329181e2b5621252`），原正式证书 `c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a`。正式 tag 固定 `0b78f93637decdaea8a752a14543fa6a9c0daa61` / tree `2a8038fb91b07e95ce7c868686ee720877c4ac53`，不得移动。原包名 `cn.levanll.stoveside` 与原正式签名保留。Android 14 隔离合成环境实测 1.0.7 → 1.0.10 同 UID 覆盖升级、数据保留、一次烹饪备注编辑及重启通过；直接覆盖安装原包，不卸载或清除数据，独立 Next 不自动迁移。不保证所有设备、任意恢复、真实计时提醒交付、在线更新、下载或系统安装。 合成测试保留两份菜谱、三个模板步骤、两次烹饪（含归档）、三个烹饪步骤、偏好、归档及 schema，备注仅预期变更。未使用真实用户数据。网站后续元数据部署须单独核验，不从正式 APK 发布推断 Pages 已更新。下方旧候选说明、发布命令和 1.0.7 状态均为历史记录，不能执行新发布。

> **历史记录：2026-12-27 原包名候选交接（当时未发布）：** 1.0.10/code11，package cn.levanll.stoveside。保留正式版原包名、数据库、设置、既有导入/恢复和更新渠道；不得卸载、清除或降级。Next 是历史独立包，不自动迁移。候选仅移植已审查的食谱/烹饪只读 UI、倒计时显示及解析改进，备份/恢复与新模板流程分阶段审查。构建故意未签名，不读取签名材料；旧云签名、publish.py 和附件修改脚本已禁用。仅在独立原签名证书验证、真实同包覆盖安装与合成数据留存、正式审核全部通过后发布。正式 APK v1.0.7/code8 与历史 v1.0.7 tag 源码版本声明 1.0.2/code3 不一致，不能从标签推断实际安装版本。下方为历史资料，旧发布命令不适用；勿执行。


> 给接手这个项目的下一个 AI 会话 / 开发者。读完这一份就能继续干活，不必翻历史对话。
> 以下旧主体最后更新于 2026-11-22，对应历史 v1.0.7（versionCode 8）。

---

## 一、项目是什么

**灶暖 / StoveSide** — Android 原生烹饪计时 App。

- 仓库：https://github.com/Levanll/StoveSide （公开，MIT）
- 站点：https://levanll.github.io/StoveSide/ （中文）/ `/en/` （英文）
- 包名：`cn.levanll.stoveside`
- 一句话：它记的不是菜谱，是「现在这一刻哪口锅走到哪一步」。

核心设计是**模板与实例分离**：`Recipe` 是食谱模板，每次真正下厨开一个 `Cook`（烹饪实例），
实例的步骤状态与备注写在 `CookStep` 上，永不回写模板。同一道菜今晚做三份就开三个实例，各自独立推进。

用户明确同意的功能边界（P0 + A1–A4），**没有做**的：内置示例食谱（A5）、桌面小组件（A6）、云同步、账号。

---

## 二、历史状态（v1.0.7）

| 项 | 状态 |
|---|---|
| 版本 | 1.0.7（versionCode 8） |
| main 分支 | 干净，与 origin 同步 |
| Releases | v1.0.0 – v1.0.7 七个版本，各含 `StoveSide-<版本>.apk` + `SHA256SUMS` |
| Pages | 已部署（gh-pages 分支），中英双页 |
| About | 中英双语，中文在前，185 字符（源文件 `notes/about.txt`） |
| Topics | android / kotlin / jetpack-compose / cooking / timer / room / bilingual |
| 单测 | 14 个用例，全过 |

### 已验证可用（模拟器实测）

- 3 个实例并行计时，各自倒数，互不干扰
- 粘贴文本解析：`1. blanch beef 8 mins / 2. fry tomato 10 mins / 3. simmer 30 mins` → 3 步 480s/600s/1800s
- 步骤备注：点备注行 → 弹窗 → 保存 → 落库到该实例的 `CookStep.note`
- 中英切换：切换后杀进程重启仍保持
- 前台服务：冷启动 0 个 ServiceRecord；点开始 = 1；全部暂停 7 秒后归 0
- 到期通知：响铃档走 `due_loud_v2`，仅通知档走 `due`
- **持续响铃（1.0.4 起）**：`AlarmService` 前台服务 + `MediaPlayer` 循环 + `Vibrator` 波形循环 + `PARTIAL_WAKE_LOCK`；实测 STREAM_ALARM 正在播放
- **两条确认通道共用记账（1.0.7 起）**：App 内弹窗与通知栏「知道了」/划走通知都写 `AlarmAck`，从通知栏确认过的到点回到 App 不再重复弹。模拟器实测：4 步同时过期 → 下拉通知确认 → 回 App 时该条消失、弹窗直接接到下一条
- **响铃停止路径（1.0.5 起）**：点「知道了」、划掉通知（`setDeleteIntent`）、点「+1 分钟」、暂停、完成、删除实例，六个入口实测都能让 `AlarmService` 计数归 0
- **到点 App 内弹窗（1.0.6 起）**：前台不再只能从通知栏停铃。任意 tab 到点都会弹 `AlertDialog`，带「+1 分钟」与「知道了」；「知道了」只停铃 + 记下这轮 `(stepId, dueAt)`，步骤仍保持 `running`（红色 00:00 已到点原样保留）。模拟器实测：连环到点会依次接续、点「+1 分钟」后 `due_at` 推进且弹窗清空、杀进程重开过期步骤会重新弹
- 粘贴区已改为 `ModalBottomSheet`，键盘弹出时最后一行与光标手柄不再越界
- 签名：`CN=StoveSide, O=Levanll`，全版本一致，可覆盖安装

### 未验证 / 已知风险

- ~~**CI workflow 从未在 GitHub 上真实跑过**~~ **已验证通过（2026-11-12）**：手动 `workflow_dispatch` 触发 run
  [43226009748](https://github.com/Levanll/StoveSide/actions/runs/43226009748)，两个 job 全部 success——
  build（JDK17 / Gradle 8.9 / 读版本 / 签名材料 / assembleRelease / 打包 / SHA256SUMS / 上传产物）与
  attach（下载产物 / 组装说明 / 创建 Release）。`${{ }}` 修正确实生效，表达式中断问题不再存在。
  验证用的临时 tag `ci-verify-20261112` 与其 draft Release 已删除（当时远端只留到 v1.0.2，现已到 v1.0.5）。
  **注意**：CI 里没有配置签名 secrets，本次产物走的是降级路径 `StoveSide-1.0.2-unsigned.apk`（未签名，不可直接安装）；
  正式发布仍走本地 `publish.py`。
- **导入语言恢复** 没有单测覆盖（需要 Android Context），只做了代码路径接入。
- ~~未在真机（非模拟器）上跑过~~ **已在真机验证（2026-11-22，荣耀 BKQ-AN00 / Android 17）**：响铃、震动用户实测正常；`dumpsys` 侧同时确认 `MediaPlayer` 状态 `state:started`、`usage=USAGE_ALARM`、`StoveSide:Alarm` 的 `PARTIAL_WAKE_LOCK` 连续持有超过 3 分钟、息屏 `Dozing` 期间仍在播。
- ~~持续响铃的真机表现未经证实~~ **已证实**（同上）。仍未覆盖的是**厂商省电策略下的长时表现**：本次只连续观察了约 5 分钟，荣耀的激进省电是否会在更长时间（如 30 分钟以上）掐掉前台服务，尚未测。
- **通知渠道不可迁移**：`due_loud_v2` 是新建的 id。如果用户装过 1.0.4 之前的版本，旧 `due_loud` 渠道仍留在系统里，且新渠道会被系统当作全新渠道重置为默认。渠道属性一旦创建即归用户所有，代码无法改回。
- ~~「+1 分钟」修复的端到端验证缺失~~ **已端到端验证**：真机上归零 399 秒后点一次，`due_at` 从过去跳到 `now+60s`、`durationSec` 从 120 累加到 180、UI 立即显示 00:58。列表重排导致固定坐标打偏的问题仍在，解决办法是先 `screencap` 定位再点，不要沿用上一张截图的坐标。
- **CHANGELOG 已修复并提交**（`88da59e`）：`9c69615` 曾把文件从 56 行砍到 28 行，现已从 `8458ef0` 取回 `## [Unreleased]`、
  `## [1.0.0]` 整节（8 条双语 Added + Known limitations）、文件头说明段与底部 compare/tag 链接，
  H1 已提到文件最前，版本按倒序排列（Unreleased → 1.0.2 → 1.0.0），共 64 行。
- ~~`scripts/__pycache__/` 未被 `.gitignore` 覆盖~~ **已解决**：`.gitignore` 现有 `__pycache__/` 与 `*.pyc`，
  跑过 `py_compile` 也不会再被 `git add -A` 带进公开仓库。

---

## 三、环境（这台机器上的实际路径）

| 项 | 路径 |
|---|---|
| JDK | `C:\Program Files\Java\jdk-17` |
| Gradle 发行版 | `F:\android-dev\gradle-dist\gradle-8.9` |
| GRADLE_USER_HOME | `F:\android-dev\gradle-home`（1.8G，已含全部依赖） |
| Android SDK | `F:\android-dev\sdk`（platform 34 / build-tools 34.0.0） |
| AVD | `F:\android-dev\avd`（`ANDROID_AVD_HOME`，名 `stoveside34`，x86_64 API 34） |
| 项目根 | `D:\Documents\deepseek-harness\default-workspace\cooking-timer` |
| GitHub Token | `D:\Documents\deepseek-harness\default-workspace\lanpulse\.gh_token`（93 字节） |
| 快照归档 | `F:\deepseek-harness\_archive\<时间戳>-cooktimer\` |

**所有缓存、构建产物、下载物一律不落 C 盘。**

### 构建命令

```bash
cd D:/Documents/deepseek-harness/default-workspace/cooking-timer
export GRADLE_USER_HOME=F:/android-dev/gradle-home
F:/android-dev/gradle-dist/gradle-8.9/bin/gradle --offline \
  -Pkotlin.compiler.execution.strategy=in-process assembleRelease
```

> 这条命令历史上被记为「**必须加 `-Pkotlin.compiler.execution.strategy=in-process`**，不加必挂」。
> 2026-11-12 重新实测后，这个归因不准确：真正的分水岭是**用哪个入口调 Gradle**，不是这个参数。
> 下面第一条补充给出实测证据与可复现的做法。保险起见保留 `in-process` 无害，但不要再把它当成必挂的解药。

> **2026-11-12 补充实测（命令行入口差异，务必区分）**：
> - 从 **cmd / gradle.bat** 入口跑：不加 `in-process` 也能 `BUILD SUCCESSFUL`（冷启动实测 31s 通过）。
> - 从 **bash / 上面的 `bin/gradle`（sh 脚本）** 入口跑：脚本第 89 行会 `cd -P` 再 `APP_HOME=$(cygpath --path --mixed …)`，
>   本机 niubash/winuxcmd 带的 `cygpath.exe` 把 `F:/android-dev/…` 转成 `F;C:/Users/…/winuxcmd/android-dev/…`（冒号变分号），
>   `-javaagent` 与 `-classpath` 全被写坏，于是无论加不加 `in-process` 都报 `agent library failed to init: instrument`。
> - 实测结论：**`in-process` 不是必需项，入口才是。** 从 cmd 入口冷启动、完全不传 `in-process` 重编 Kotlin：`BUILD SUCCESSFUL in 31s`（连测两次均过）；
>   从 sh 入口冷启动、带着 `in-process`：仍然 `agent library failed to init: instrument`。两边报错字符串相同，根因不同——
>   后者是被 `cygpath` 写坏的 Gradle 客户端 `-javaagent` 路径，不是 Kotlin worker。
> - 稳妥做法（两种都可以）：① 一律用 `cmd.exe /c gradle.bat ...` 调起；② 或先用 `cmd` 跑一次让 daemon 起来（sh 客户端连上已有 daemon 就不再走自己的 javaagent）。
> - 判断方法：报错里出现 `F;/android-dev/...` 就是 cygpath 写坏了路径，与 `in-process` 无关。

跑单测需要联网拉 junit（首次），之后可 `--offline`：

```bash
gradle -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=8686 \
  -Pkotlin.compiler.execution.strategy=in-process testDebugUnitTest
```

### 签名

- `keystore/release.jks`（别名 `stoveside`）+ `keystore/keystore.properties`
- **两者都在 `.gitignore`，绝不入库、绝不上传**
- 口令在 `keystore.properties` 里；文件不存在时 Gradle 自动降级产出 `app-release-unsigned.apk`（见第四节）

### 模拟器

```bash
export ANDROID_AVD_HOME=F:/android-dev/avd
export ANDROID_SDK_ROOT=F:/android-dev/sdk ANDROID_HOME=F:/android-dev/sdk
/f/android-dev/sdk/emulator/emulator.exe -avd stoveside34 -no-snapshot -no-audio \
  -no-window -gpu swiftshader_indirect -no-boot-anim -port 5554
```

`-no-window` 下用 `adb shell input tap x y` + `adb exec-out screencap -p` 操作与截图。
屏幕 1080×2340，底部导航三个 tab 的 y 约 2090，x 分别 180 / 540 / 907。

---

## 四、架构（改代码前必读）

### 数据模型

```
Recipe ──< Step                (模板：这道菜应当怎么做)
Recipe ──< Cook ──< CookStep   (实例：这次实际怎么走的)
```

- 开火时把模板步骤**整份拷贝**成 `CookStep`，之后两条线各自演化
- 备注两层：模板 `Step.note` 是经验沉淀，实例 `CookStep.note` 是临时记录，实例改动不回写
- 删 Recipe 级联删 Step / Cook / CookStep（外键 CASCADE）

### 计时调度的三条硬规则

1. **墙钟为准**：`dueAt = startedAt + durationSec * 1000` 存数据库。UI 每次刷新用 `dueAt - System.currentTimeMillis()` 算剩余。杀进程、重启、息屏都不影响准确性。
2. **单一 tick 循环**：`StoveViewModel` 里一个 `while(true) { refresh(); delay(...) }`，有运行中计时 500ms 一次，否则 2s。**不要为每个计时器开协程**。
3. **数据库是唯一真相**：UI 不持有独立的计时状态，只有派生的 `remainingMs`。

### 前台服务的进出条件（曾经出过 bug）

- `MainActivity` **先查有没有 running 步骤**，有才 `TimerService.start()`
- `TimerService.tickLoop` 连续 3 次查不到 running 就 `stopSelf()` 自行退出
- 到点**只提醒、不改状态**。曾经提醒时把状态打回 `pending`，导致「+1 分钟」无处可点、用户也看不出这锅还在跑

### 到点提醒（`service/AlarmService.kt`，1.0.4 起）

系统通知的响铃只在发出瞬间响一次（1–2 秒），人不在灶台边必然错过。要做「持续响铃」就没有捷径，必须由应用自己持有播放器并用前台服务保活：

| 组件 | 作用 |
|---|---|
| `AlarmService` | 前台服务；持 `MediaPlayer` 循环、`Vibrator` 波形循环、`PARTIAL_WAKE_LOCK` |
| `AlarmPrefs` | 三档偏好（响铃+震动 / 仅震动 / 仅通知），存 `stoveside_prefs` / `alarm_mode` |
| `AlarmDismissReceiver` | 通知上「知道了」按钮的广播接收器 |
| `Notifier` | 三个 channel：`due`（仅通知）、`due_loud_v2`（响铃，channel 静音）、`due_vibrate`（仅震动） |

四条硬约束：

1. **channel 属性一经创建即不可改**。想改声音/震动只能换 channel id——`due_loud_v2` 的 `_v2` 就是因为 `due_loud` 带了 channel 级声音、会与 MediaPlayer 叠成「重音」。
2. **channel 自身必须静音**。声音统一由 `AlarmService` 的 `MediaPlayer` 出，否则开头会响两次。
3. **声音走 `USAGE_ALARM` 音频流**，不是通知流。做饭时手机常放得远或连着音箱，通知流会被压得很低。
4. **每个「结束这锅」的路径都必须停铃**。`AlarmService.stop` 现在挂在 `addOneMinute` / `pauseStep` / `completeStep` / `deleteCook` 四处，外加通知的「知道了」与 `setDeleteIntent`（划掉通知）。**新增任何改变计时状态的入口时，记得补这一行**，否则又会出现「处理完了铃声还在响」。

另外：`ACTION_DISMISS_ALARM` 这个 action 目前没有发送方，是 1.0.5 清掉的死代码；通知用 `PendingIntent.getBroadcast` 而非 `getService`，因为后台点通知时拉前台服务会撞 Android 12+ 的后台启动限制。

### 到点弹窗（`ui/StoveViewModel.kt` + `ui/screen/AppRoot.kt`）

通知栏之外必须有前台入口，否则用户看着屏幕也得下拉通知才能停铃。做法是最小改动：

| 组件 | 作用 |
|---|---|
| `AlarmPrompt` | `title` / `subtitle` / `overdueMs` / `extraCount` / `step: CookStep?`；`step == null` 表示试听 |
| `vm.alarmPrompt` | `StateFlow<AlarmPrompt?>`，在**已有的**单一刷新循环里由 `deriveAlarmPrompt` 派生 |
| `vm.ackAlarm()` | `AlarmAck.mark(stepId, dueAt)` → 停铃 → 清空 → 触发一次 `refresh()` 接上下一条 |
| `AlarmAck` | 进程内共享的确认记录（`service/AlarmAck.kt`）；`mark` / `isAcked` / `forget`。通知栏确认经 `AlarmDismissReceiver` 写入同一份 |
| `vm.tryAlarm()` | 试听走同一条链路，`previewing = true` 让 step 为 null，不写库 |
| `AlarmDialog` | 挂在 `AppRoot` 的 `Scaffold` **外层**，因此任意 tab 都会弹 |

三条约束：

1. **不新增 tick、不新增数据库字段**。判据是已有的 `StepView.isOverdue`（`overdueMs > 0`），此前定义了却没人消费。
2. **确认键不改步骤状态**。到点只提醒是 1.0.4 定下的规则，弹窗同样遵守；改状态会让「+1 分钟」无处可点。
3. **去重键必须带 `dueAt`**。只记 `stepId` 的话，点过「+1 分钟」后再归零就不会弹了。记录只在内存（`AlarmAck`），杀进程重开会重新提醒——那个步骤客观上还没处理完。
4. **两条确认通道必须共用同一份记录**。App 内弹窗写 `AlarmAck.mark`，通知栏的「知道了」/划走通知经 `AlarmDismissReceiver` 也写它；步骤身份靠 `AlarmService.EXTRA_STEP_ID` / `EXTRA_DUE_AT` 一路带进 `PendingIntent`。**只停铃不记账的话，用户下拉通知确认完，回到 App 还会被同一个到点再问一次**——这是 1.0.6 发布后审查发现的 P2 缺陷，已在 1.0.7 修复并发布。

超过 1 小时不再显示「已过 236 小时」，改为「早就到点了」；1 小时内仍给精确时长。

### 文本解析（`domain/RecipeParser.kt`）

- 正则顺序：`halfHourPattern`（「一个半小时」）**必须排在** `timePattern` 之前，否则 `个` 会截断数字段，「一个半小时」被算成 30 分钟
- 支持：`5分钟`、`十五分钟`、`1.5 小时`、`一个半小时`、`两小时半`、`90 seconds`、`2 mins`、`1h`
- 单步超过 12 小时判定误判，丢弃时长
- 解析不出的行不丢弃，整行作为标题保留

### 国际化

- 语言存 SharedPreferences（`stoveside_prefs` / `lang`），**不跟随系统 Locale**
- 文案用 `I18n.t("中文", "English")` 就地双语，**不用两套 strings.xml**——避免资源错位与漏翻
- 需求：切换后下次冷启动必须还原

### 备份与导入

- 导出单文件 JSON：`{schemaVersion, app, exportedAt, recipes[], cooks[], settings}`
- `schemaVersion` 是唯一兼容性判断依据，高版本直接拒绝
- **导入前自动快照**到 `files/backups/auto-<时间戳>.json`，保留最近 20 份；写库失败自动还原
- 导入与回滚都会恢复 `settings.lang`

### 新克隆能构建（曾经不能）

`app/build.gradle.kts` 里：

```kotlin
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseSigning = keystorePropsFile.exists() && keystoreProps.getProperty("storeFile") != null
```

没有 `keystore/` 时 `signingConfig = null`，产出未签名包而不是抛 `FileNotFoundException`。**别把这段改回去。**

---

## 五、发布流程

```powershell
cd D:\Documents\deepseek-harness\default-workspace\cooking-timer
.\scripts\snapshot.ps1                              # 高危修改前先快照
D:/python/python.exe scripts/publish.py --public --yes
```

`publish.py` 的 8 个步骤，**每步执行前都先跑 `scan_secrets.py`，命中即中止**：

1. 检查仓库是否存在
2. 不存在则创建（`/user/repos` 或 `/orgs/{owner}/repos`）
3. **同步版本号到站点与文档**（`sync_version.py`，先改盘，再与源码一起提交）
4. `git add/commit/push`
5. 打 tag 并推送
6. 建 Release，正文优先读 `notes/<tag>.md`，上传 `StoveSide-<版本>.apk` + `SHA256SUMS`
7. **更新仓库 About**（读 `notes/about.txt`）
8. 部署 `docs/` 到 `gh-pages`

支持 `--dry-run`（只打印动作，不发网络请求）与 `--skip-pages`。

### 版本号只有一个真相来源

`app/build.gradle.kts` 的 `versionName` / `versionCode`。`scripts/sync_version.py` 会把它同步到：

- `docs/index.html` 的「版本 x.y.z」
- `docs/en/index.html` 的「Version x.y.z」
- README / README_EN 的版本表述

**这个脚本是补上一个真实事故的**：1.0.1、1.0.2 两版发出去后，站点首页还写着「版本 1.0.0」，
因为那句是手写死在 HTML 里的。现在发布流程第 3 步强制同步，同步结果随源码一起提交。

### Release 附件的命名（有坑）

要求是 `StoveSide-<版本>.apk`（连字符），因为 **GitHub 上传附件时会把文件名里的空格替换成点**：

| 尝试 | 结果 |
|---|---|
| `StoveSide 1.0.2.apk` | 被存成 `StoveSide.1.0.2.apk` |
| 用不换行空格 U+00A0 | HTTP 422 拒绝 |

所以实际用**连字符**：`StoveSide-1.0.2.apk`。`publish.py` 的 `asset_name()` 就是这个规则，别改回空格。

### 双语 Release 说明

`notes/v<版本>.md`，格式参考 `Levanll/InventoryLedger` 的 `notes/v1.3.1.md`：

```
## 本次更新
概述一段
### 新增 / 修复 / 下载（表格）
升级提示
---
<!-- English version below / 以下为英文版 -->
## What's new
... 完全对称的英文段 ...
```

**中文在前，两段章节必须对称，每段自带下载表。** 新版本发版前先写这个文件。

### About

`notes/about.txt`，185 字符，中英双语中文在前。GitHub description 上限 350 字符，`step_about` 会截断。

---

## 六、备份与回滚

```powershell
# 高危修改前快照
.\scripts\snapshot.ps1

# 预览还原（默认不落盘）
.\scripts\snapshot.ps1 -Restore F:\deepseek-harness\_archive\20261112-1534-cooktimer

# 实际还原
.\scripts\snapshot.ps1 -Restore <快照目录> -Force
```

快照 zip 排除 `build/`、`.gradle/`、`.venv/`，同时记录 `HEAD.txt`（HEAD / 分支 / 工作区是否干净）。
脚本带 UTF-8 BOM——PowerShell 5.1 对无 BOM 的中文脚本会按 GBK 解码并报语法错误。**编辑它时保留 BOM**。

---

## 七、文档与站点

| 文件 | 作用 |
|---|---|
| `README.md` / `README_EN.md` | 两份独立完整文档，不是摘要 |
| `docs/index.html` + `docs/en/index.html` | Pages 站点，共用 `docs/style.css` |
| `docs/设计方案.md` | 数据模型、计时调度、解析策略 |
| `docs/页面规格.md` | 三个页面的信息层级与交互约束 |
| `docs/交付报告.md` | 上线结果与审查修复记录 |
| `notes/` | Release 说明与 About 源文件 |
| `CHANGELOG.md` | 目标是 Keep a Changelog + 中英双语；**目前残缺，见第二节「已知风险」** |

### 截图按语言分目录

```
docs/images/zh/{cooks,recipes,note,settings}.png   ← 中文界面 + 中文内容
docs/images/en/{cooks,recipes,note,settings}.png   ← English UI + English content
docs/images/hero-banner-{zh,en}.png                ← README 首图
```

**中文 README 只能用 zh/，英文只能用 en/**。曾经因为模拟器语言没换回来，中文 README 里混进了英文界面截图。

### 重新生成截图

1. 准备两份演示库（内容也要对应语言，不能只换界面）：

```bash
D:/python/python.exe scripts/make_demo_db.py   # 生成 shots/db_zh.db 与 shots/db_en.db
```

2. 推库 + 设语言 + 重启 + 截图：

```bash
ADB=/f/android-dev/sdk/platform-tools/adb.exe
$ADB push shots/db_zh.db /data/local/tmp/d.db
$ADB shell "run-as cn.levanll.stoveside.debug sh -c 'rm -f databases/stoveside.db*; cat /data/local/tmp/d.db > databases/stoveside.db'"
$ADB shell "run-as cn.levanll.stoveside.debug sh -c 'printf \"<map><string name=\"lang\">zh</string></map>\" > shared_prefs/stoveside_prefs.xml'"
$ADB shell am start -n cn.levanll.stoveside.debug/cn.levanll.stoveside.MainActivity
sleep 8
$ADB exec-out screencap -p > shots/zh-cooks.png
```

3. 首图由 `scripts/make_banner.py` 生成（PIL，1280×420，奶油底 + 陶土橙 + 右侧三行实例卡片）。

### 本地预览 Markdown

```bash
D:/python/python.exe scripts/preview_md.py README.md _pv-zh.html
```

**必须在项目根目录生成**，否则 `docs/images/...` 相对路径解析不到。预览文件已在 `.gitignore`。

### Pages 部署有 CDN 延迟

推送后立刻访问新图片可能 404，等 30–60 秒再试。不是配置问题。

---

## 八、视觉规范（三种媒介必须一致）

| 用途 | 色值 |
|---|---|
| 奶油底（背景） | `#FDF8F3` |
| 卡片底 | `#FFFDFA` |
| 陶土橙（主色） | `#C96F4A` |
| 深陶土 | `#9C4F2F` |
| 鼠尾草绿（点缀） | `#7E9B80` |
| 墨色（正文） | `#3D3229` |
| 浅灰褐（次要文字） | `#7A6A5D` |
| 深色模式底 | `#211A16` |

- 卡片圆角 16–18dp，胶囊按钮 999dp，卡片内边距 14dp，屏幕边距 16dp
- 图标是「碗 + 两缕热气」的极简图形，应用图标 / README 首图 / Pages 共用同一套
- 深色模式在 Compose 用 `darkColorScheme`，Pages 用 `prefers-color-scheme`

---

## 九、踩过的坑（别再踩）

| 现象 | 原因 | 处理 |
|---|---|---|
| Gradle 报 JVM `agent library failed to init: instrument` | 本机 Kotlin 编译 worker 的 agent 冲突 | 加 `-Pkotlin.compiler.execution.strategy=in-process` |
| 写 Kotlin 源码后编译报 `Illegal escape` | 用脚本写文件时反斜杠被多转义了一层 | 写正则改用手写/逐行核对，`Regex("^\\s*")` 在源码里应是两个反斜杠 |
| `git add -A` 报 `unable to stat CON` | git 的凭据提示把 "Username for..." 写进了名为 `CON` 的文件（Windows 保留名） | 该文件已加入 `.gitignore`，**不要删这行** |
| `git push` 卡在 `read Username` | token 未注入 | `publish.py` 用 `GIT_CONFIG` 凭据 helper 注入，token 不进 URL、不进进程参数、不落盘 |
| Release 附件名带点 `StoveSide.1.0.2.apk` | 上传时 GitHub 把空格替换成点 | 统一用连字符 |
| 站点首页版本号不跟着变 | 手写在 HTML 里 | `sync_version.py`，已进发布流程第 3 步（提交前） |
| 英文长菜名把胶囊挤成竖条 | `Row` 放不下 | 已改 `horizontalScroll` |
| 英文步骤标题和时间贴在一起 | 缺间距 | 时间加了 8dp 左间距，标题/备注限 2 行 + 省略号 |
| 工作流写成 `${ ... }}` | 缺一个 `$`，GitHub 只认 `${{ }}` | 已修 13 处；改完用 `python -c "import yaml;yaml.safe_load(open(...))"` 验一遍 |
| 改了通知渠道声音/震动却不生效 | channel 创建后属性归用户所有，代码再改无效 | 换新 channel id（如 `due_loud_v2`），代价是系统把新渠道当全新渠道 |
| 铃声停不掉，只能强杀 App | 响铃与计时状态脱钩，或通知被划走导致「知道了」消失 | 每个改状态的入口补 `AlarmService.stop`；通知补 `setDeleteIntent` |
| 设置页「选中的反而是灰的」 | 用 `OutlinedButton(enabled = 未选中)` 表示单选：选中项被画成灰色禁用态，未选中项才是亮边框，语义也读成「不可用」 | 用 `FilterChip(selected = ...)` + 前置勾选；选中填充、未选中描边，绝不用 `enabled=false` 表达「已选中」 |
| 到点弹窗只弹一次就再也不弹 | 去重键只用了 `stepId` | 键必须是 `(stepId, dueAt)`；延期后 `dueAt` 变化才会重新弹 |
| 通知栏点过「知道了」，回到 App 又弹一次同一个到点 | 两条确认通道各记各的：receiver 只停铃、不记账 | 确认记录统一放 `AlarmAck`，步骤身份经 `EXTRA_STEP_ID` / `EXTRA_DUE_AT` 带进 `PendingIntent` |
| 发版后 CHANGELOG 的版本仍被算进 Unreleased | 只加了 `## [x.y.z]` 标题，忘了改底部 `[Unreleased]` compare 基线并补链接定义 | 发版时同步改底部链接；`sync_version.py` 只管 docs/README，不碰 CHANGELOG |
| 隔夜回 App 弹窗写「已过 236 小时」 | 直接回显 `overdueMs` | 超过 1 小时降级为「早就到点了」 |
| 真机 `adb exec-out screencap` 从某刻起一律失败（`Failed to take screenshot`，`/sdcard` 也写不进） | 未定位，疑似系统侧截图服务被占用/降级 | 换模拟器取证；真机行为靠人工点击确认 |
| bash 里跑 `bin/gradle` 报 `agent library failed to init: instrument` | winuxcmd 的 `cygpath` 把 `F:` 转成 `F;`，写坏 `-javaagent` 路径 | 用 `cmd /c gradle.bat` 走原生入口，别走 sh 脚本 |

---

## 十、下一步可以做什么

已完成（不用再做）：CHANGELOG 修复（`88da59e`）、CI 首次真实跑通（run 43226009748）、编辑器 IME 遮挡与选区手柄（`2b7fafd`）、持续响铃与 +1 分钟修复（1.0.4 / 1.0.5）、**真机验证持续响铃与「+1 分钟」**（2026-11-22，用户实测响铃与震动正常、+1 分钟点击生效）、**到点 App 内弹窗 + 设置选中态重做**（`fe9f35c` / `1ccb033`）、**发布 1.0.6**（`0745958`）与 **1.0.7**（`eb350dc`，修复通知栏确认后重复弹窗）。

按优先级：

1. **长时后台验证** — 只在真机连续观察了约 5 分钟。荣耀/小米这类激进省电是否会在 30 分钟以上掐掉 `AlarmService`，仍是未知
2. **给导入恢复语言加测试** — 需要 Robolectric 或 instrumented test
3. **全屏闹钟界面（可选）** — 现在有了 App 内弹窗，全屏闹钟的边际收益下降了；且 Android 14+ 对 `USE_FULL_SCREEN_INTENT` 默认拒绝，要处理系统设置跳转。做之前先和用户确认
4. **A5 内置示例食谱 / A6 桌面小组件** — 用户当时没勾选，要做先确认

---

## 十一、提交信息约定

- `feat(版本):` 新功能
- `fix(范围):` 修 bug（范围如 `ci` / `release` / `1.0.2`）
- `docs:` 文档
- `chore:` 杂项

历史提交示例见 `git log --oneline`。
