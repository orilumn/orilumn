# AGENTS.md

## 0. 工作流程（每轮必走）

1. **先核查规则再动手**：做任何事前先核查本文件与 `docs/` 的相关规则；需要突破规则的，先取得用户认可，不得先做后报。
2. **任务完成即更新 `CHANGELOG.md`**：
   - 一句话说明，自然语言；不堆类名、函数名、常量名、日志字段等内部标识符。
   - 内部重构、文档修订也要记；**测试不记**。
   - 只记相对上次发版的净变化：被回退、最终与已发版状态相同的不写；新功能的内部迭代（改名、微调、反复修补）合并成一条最终结果。

## 1. 分页调度（最高依据：让用户少等待）

### 1.1 三级优先级

1. **P1 锚页**：开书、跳转、翻页未命中磁盘表，或旋转/调参等改变版面时，立即同步排版渲染；同时确定锚页所在章用临时表还是磁盘表。
   - 小章一律用磁盘表、不用临时表；非小章一旦用了临时表，本章内始终用临时表。
   - 翻回章首且磁盘表已就绪：抛弃临时表，直接从磁盘表显示对应页（不要先用临时表顶一下）。
   - 离开本章：临时表立即废弃。
2. **P2 临时表**：调参面板关闭且排版参数变化，以及上述其他场景；按距锚页的页码偏离（+1、-1、+2、-2……）串行排全章。方向与最近翻页方向一致者为正；±1 必须排在 ±2 前（分页连续）。翻页方向默认 0，跳转/旋转/调参时清零，翻页时重新赋值。
   - 例外：±1 页属于另一章时，对应章改用磁盘表，并提到 P2 全量预排。
3. **P3 磁盘表**：按章相对锚页章的偏移（本章为 0）从小到大；正负号同样由翻页方向决定。除 ±1 相邻章特例外，其余所有章全量在 P3。
   - 目标页在章第 2 页、逼近章首时，本章全量提到 P2（交接无缝）。

### 1.2 P1 未就绪的三种情况

| 情况 | 处理 |
|---|---|
| 版面未变，单页或小章已在排 | 直接同步，不等 |
| 版面未变，尚未开排 | 立即同步排锚页并切换；章内临时表作废重建；P2 整体重启 |
| 大章在途 | 不等，直接走临时路径 |

版面改变时（旋转、调参关面板时判定）：废弃临时表与全书磁盘表，全部重来。

## 2. 磁盘表与临时表：互斥，禁止对比

1. **两张不同的表**：磁盘表是正典全章分页的落盘结果；临时表是磁盘表就绪前给锚章用的占位分页。两者只共用屏幕尺寸与排版参数；页界、页数、页首页尾、块切点都不同，也不要求相同。
2. **互斥使用**：某一刻只用一张；禁止拼接，禁止临时页与磁盘页页对页对接。翻回章首且磁盘表就绪时，是抛弃临时表、由磁盘表从章首重新起排；离开本章即废弃。页面没有“等价的另一张表”，属于哪张表由调度决定，与内容无关。
3. **禁止两表对比**：不要写“临时页等于磁盘某页 / 页数相等 / 页界一致 / 切表无缝”这类断言、验收判据或设计前提。两张表各自独立成立；对比会把临时表绑死在磁盘表的实现细节上。
4. **各自只看自己**：
   - 磁盘表：正典分页自身（`Paginator` 单源、forced/avoid 规则、tiling、页高约束）。
   - 临时表：自己的义务——锚点字落在首行、页与页首尾相接不丢不重、页高不超版心、页尾不因约束量不全而空掉、同一手势稳定复现同一页。

## 3. 项目架构约束

1. 层级职责严格区分，不得越界：
   - 用户层：UI 样式、单行定制 CSS、样式主体、批注修订。
   - 排版层（上）：全量/增量分页、垂直滚动、竖排。
   - 排版层（下）：分层引擎基础设施。
   - 渲染层：盒模型、样式层叠、分行、字体渲染、几何测量。
2. KMP + CMP：程序逻辑与基本组件跨平台共享，只允许少量平台适配；平台差异代码集中存放，不散落到共享核心。
3. 新增代码、重构、方案设计前先校验层级边界；必须跨层时提前说明理由；输出方案、代码、注释时标注所属层级。

## 4. 样式层叠优先级（最高依据：读者层永远压过书）

**顺序：自定义样式（读者规则） > UI（间距/行距/密度） > 主题 > 书本原样 > UA。** 前三层合成一次，直接覆盖内核级联结果。（出处 `docs/KMP迁移-功能架构.md` §6；实现 `common/.../css/Cascade.kt`。）

### 4.1 tier 表

- 书本侧：author 20 / inline 30 / author-important 40 / inline-important 41。
- UA：10 / important 50。
- 读者三层严格夹在 41 与 50 之间：theme 42（important 46）< UI 44（48）< 自定义样式 45（49）。43/47 为历史空档，不再分配。
- 自定义样式也是读者层，不是书本层；它整体压过书本。读者内部，自定义样式是对具体内容的明确规则（选择器 + 声明），所以高于 UI 的全局偏好。

### 4.2 判定规则

1. **先比 tier，再比特异度**（`Winner.beats`：`if (tier != cur.tier) return tier > cur.tier`）。读者层一条裸标签选择器（0,0,1）也压过书在同名元素上的任何声明（含 `.class` 与 `!important`）；把选择器写窄不能让书赢。想让书赢只能放低层（如 `ua.css` tier 10，作者层 20 压得过）。
2. **只声明它声明的**：读者层只发读者真配了的声明；没配就不发，书原样生效（范例：`ReaderUiSheet.fontRules` 的字重槽）。反过来，读者层一旦发了就是覆盖书的承诺；动手前先按标签归属量该属性在书里的声明分布，不能只数规则条数。
3. **不经内核级联事后改写**（决策 6 铁律：upper layers … without any post-hoc mutation）。用户字重曾被 `SkParagraphFactory.anchoredWeight` 在级联后私改 `fontWeight`，判架构违规并整体退役（Q19）。读者意图只能以层叠声明进入，不得在渲染层打补丁。
4. **层内仍走标准级联**：同层按特异度与源码序。读者层选择器另有收紧纪律（首行缩进只给 `p`，`li` 绝不套用）。纵边距在 UI 层零声明——段间距与疏密是百分比，随版式乘算，不进层叠。
5. **主题值分两类**：
   - **读者可调**（有滑块/可换字体，能配出第三状态）→ 存 `ReaderSettings`，由 UI 层 tier 44 发声明。现状：`firstLineIndent` / `fontBody` 等。例外：段间距 `paragraphSpacing`（只乘 p/li）与疏密 `paragraphGap`（乘其余一切块）都是百分比，随版式乘算、不发声明（100 = 书/主题节奏，0 = 对应域清零）。
   - **不可调的基线预设**（这套主题就长这样）→ 主题层 asset tier 42：`modern.css` / `traditional.css`。现状：`body{font-family}`、`p{text-indent}`、`p,li{margin:1em 0}`、正文两端对齐 `p,div,li,blockquote,dd,td{text-align:justify}`。不要为此新增 `ReaderSettings` 字段：主题按钮不写它就是死字段（写死值＝UI 无条件覆盖），老存档没这个键还会让现代/传统主题实际不生效，并需补 `schemaVersion` 迁移。
   - 三主题切换时，`withLayoutTheme` 只写可调那一类；`useOriginalStyle` 时整张主题表不加载，主题层声明全不参与，正文对齐/字体/缩进全由书作者 CSS 决定。
6. **自定义样式层（`customStyleSheet`，tier 45/49）未实现，优先级已定**：`BoxChapterLayouter.customStyleSheet` 恒为 `null`，无调用方。它代表读者自写的样式规则（选择器 + 声明），压在 UI（44/48）之上、UA-important（50）之下。规则必须以样式表形式进入，不能写成元素上的内联 `style`（内联属书本侧 tier 30，会被任何读者层压掉）。未实现前，不要按“自定义样式能覆盖”来设计方案。

## 5. 校验规则

- 任何代码修改/方案设计，若违反第 3 节的架构约束或第 4 节的层叠优先级，禁止直接生成实现代码；先指出冲突点，并给出合规调整思路。
- 涉及样式/级联的改动，必答三问：
  1. 这条声明进哪一层、哪个 tier？相对书本侧（author 20 / inline-important 41）是赢是输？
  2. 它会盖掉书在同名元素上的什么声明？量过没有（按标签归属统计，不是数规则条数）？
  3. 读者没配这个值时，是否应该干脆不发声明？

## 6. 行尾

1. 仓里的文本文件一律 LF；在 Windows 上写文件也不许 CRLF，否则 `git status` 会把整份文件报成改动，刷出上万行假 diff。
2. `.gitattributes`（`* text=auto eol=lf`）在 git 层兜底；`.editorconfig` 让 IntelliJ / Android Studio / VS Code 在 Windows 上也按 LF 存。例外：`.bat` / `.cmd` 仓里存 LF、签出成 CRLF。
3. 发现“内容没改却被标成改动”，先 `git diff --ignore-cr-at-eol` 确认；是行尾就 `git checkout -- <文件>` 恢复（或 `git add` 一次归一后确认暂存区为空）。不要把这种假 diff 直接提交。

## 7. 发版与 tag

1. **tag 必须与 `gradle.properties` 的 `orilumn.versionName` 完全一致**（带 `v` 前缀）。`build-release.yml` 的 `Verify tag matches versionName` 是硬门禁，不一致直接 `exit 1`。
2. **打 tag 前先提一个 bump 提交**：`versionName` 增到与 tag 相同，`app/build.gradle.kts` 的 `versionCode` 同步 `+1`，tag 落在该提交上。同一提交里必须把 `CHANGELOG.md` 的“未发布”落实为 `<版本号> - <日期>`（自 0.4.3 起记录，之前版本不追述；内部重构与文档也记，测试不记；自然语言，不堆内部标识符）。`versionCode` 只是发版时把旧分页表全量作废一次的兜底；实际保障是 `common` 的 `LAYOUT_VERSION` 引擎源码指纹（见该文件注释，生产额外成本 0）。
3. **`orilumn.versionName` 是版本号唯一来源**（app 与 desktopApp 共读），同时决定 `versionName` / `archivesBaseName`（APK 文件名）/ 桌面 `packageVersion`。历史坑：`versionName` 0.3.0 而 `archivesName` 0.2.2，产出包内容新号、文件名旧号的 APK 且无人报错。全仓不留硬编码版本号（`grep -rn "0\.3\.0"` 命中处只应剩注释里的历史事故记述）。
4. **推 tag 是不可逆的公开副作用**：会触发签名 Release workflow（构建 APK + 建 Release）。推前本地模拟门禁，并确认版本联动生效：

   ```bash
   TAG_VER="0.3.1"; CODE_VER=$(sed -n 's/^orilumn.versionName=//p' gradle.properties | head -1 | tr -d '[:space:]"')
   [ "$TAG_VER" = "$CODE_VER" ] && echo "门禁通过" || echo "门禁会红"
   ./gradlew :app:assembleDebug && ls app/build/outputs/apk/debug/*.apk   # 文件名应随 versionName 变
   ```

5. **装机验证前必须 `assembleDebug`**：只跑 `jvmTest` 不会重建 APK，push 的是旧产物。历史坑：拿旧产物当 A/B 基线，把正确实现测成“反斜”，差点改回符号。任何截图/像素 A/B，两个输入都必须当次构建，并用 `shasum -a256` 确认是不同版本。
6. **README 的“点此下载”链接要跟版本一起改**，否则新版本首页全是 404。链接形如 `https://github.com/orilumn/orilumn/releases/latest/download/Orilumn-<版本>-windows-x64.msi`；`latest/download` 按精确资产名找文件，文件名带版本号，所以 bump 提交里必须同步改 **8 个下载链接**的文件名（带 `latest` 是为了不用改 tag，只改文件名里的版本号）。改完逐条核对：链接里的资产名必须与 `build-release.yml` 里 `Rename … with version` 生成的最终文件名逐字一致——APK 是小写 `orilumn-<版本>-android.apk`，桌面产物是大写 `Orilumn-<版本>-…`；平台后缀见该文件（`macos-x64` / `macos-arm64` / `linux-x64.deb` / `linux-x64.rpm` / `linux-x64.AppImage` / `linux-x64.pkg.tar.zst` / `windows-x64.msi`）。发布后 `gh release view --json assets -q '.assets[].name'` 对一遍最省事。

## 8. 平板日志（无线 adb，vivo PA2353）

详见 `docs/调试日志与分页跟踪.md`；下面是每次必走的摘要。

- **连接**：端口每次会变，优先 mDNS 自查：`dns-sd -L "adb-400D91019H00000-rg2R7j" _adb-tls-connect._tcp local` 取端口（输出 `Android.local.:<端口>`），再 `adb connect 172.16.0.203:<端口>`；Linux 上没有 `dns-sd`，组播也常收不到，改用 `python3 tools/adb_port.py 172.16.0.203`（单播 mDNS 查 SRV）取端口；两样都不行才去平板无线调试界面抄；双条目时命令一律带 `-s`。
- **定论只看落盘**：`adb -s <addr> shell run-as orilumn.reader cat files/logs/日志_YYYYMMDD.txt`，配 `grep -E "Orilumn.FLIP|PGAP|PGL|DISK-HIT"`。logcat 会被 OEM 限流丢行，只做实时 tail。
- **禁止拉取 logcat**（`logcat -d` 等）：系统级日志含其他应用隐私，只看 APP 私有目录落盘文件。
- 先看文件时间戳：无新日志 = 新包没跑起来；先 `am force-stop orilumn.reader` 再 `am start -n orilumn.reader/.MainActivity`。
- `Orilumn.DBGPAGE` / `Orilumn.View` 已退役（R1 后零调用）；当页区间看 `FLIP` 的 `slice`。
