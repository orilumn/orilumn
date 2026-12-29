# 批注同步与 EPUB 导出可行性分析

> 定位：研究两件事与现有批注体系、EPUB 导出的对接——① 批注随 EPUB 保存（书内附件）并导出成可弹注的 EPUB；② 对接 Calibre 内容服务器（含其书内批注格式与批注同步接口）。
> 调查日期：2026-12-20。仓库内结论全部基于当次读码；Calibre 侧结论核对的是 `kovidgoyal/calibre` 的 `v9.21.0` 标签源码（2026-12-19 发布），引用的源码路径均在文档内标明。未改动任何代码。
> 2026-12-21 更新：讨论后用户拍板一系列决定（见 §0.1 决定记录），分期据此重排（§5）；仓库事实按远程书库落地情况更新（§1.1 迁移号、§1.5 网络能力）。本次更新仍未改动代码。
> 2026-12-27 更新：功能未正式发布，用户撤销了面向外部阅读器的导出——删除导出副本的 EPUB 脚注标记/自家弹注弹窗、Calibre 离线集合导出与内容服务器批注推送；只保留 Orilumn 自家书内附件导出与读回、Calibre 书内批注只读导入、内容服务器批注只读拉取（下文 §3.5、§3.7 的弹注与推送设计仅存档）。
> 2026-12-27 更新（修订导出取消）：导出修订后的 EPUB 功能已整体取消——书架设置开关、导出与下载入口的修订重放、附件修订坐标换算一并移除；修订只保留外挂式（库内 `text_revisions`，阅读时叠加），书库原件与导出产物正文一律保持原书正文。下文 §0.1 第 5、6 条，§3.3「导出修订版时的换算规则」，§3.5「修订与批注同时导出」，§3.6 中关于重放修订/导出修订版的描述均为已撤销方案；附件坐标统一按原书文本坐标写入。
> 2026-12-27 更新（附件四类内容）：书内附件导出与读回扩展到笔记、书签、本书私有设置、正文修订四类；正典附件名为 `META-INF/orilumn.json`（兼容读取旧名 `META-INF/orilumn-annotations.json`），只追加附件、正文与 OPF 一字不改，修订只外挂不烘焙。书架设置新增「书籍导出」子页与四个默认开的全局开关；合并与冲突规则见 §0.1、§3.4。
> 2026-12-28 更新（去投影与懒校验）：导出附件不再逐章做章投影，不再写 `chapterFingerprint`、`prefix`、`suffix`，也不再从投影现切缺失的 `quote`；附件只写库内已有字段、从 spine 取的章节 `chapterHref` 与整书 `fileFingerprint`。导入/开书合并同样不再计算章指纹，书签不再按章指纹整章跳过；位置核对移到读到该章时按 `quote` 懒校验，异常时重定位或标「位置待确认」。旧附件自带的章指纹与上下文仍兼容读取并保留指纹快路径；附件版本保持 `version: 1`。详细整改与数据保护口径见 [`附件导出去投影与懒校验整改方案.md`](附件导出去投影与懒校验整改方案.md)。
> 2026-12-28 更新（修订烘焙恢复为派生版）：以新名字“导出原书修订版”恢复烘焙导出，但语义改为派生版——烘焙产物导入时作为新书、不并入原书，附件不再带修订；手工改过的书禁止自动合并修订。上述“修订导出取消”结论对原书附件路径仍有效；烘焙路径的身份、判重与分层比对见 [`修订写入正文-导出方案.md`](修订写入正文-导出方案.md)。
> 2026-12-29 更新（导入即合并 Calibre 批注）：所有导入书库入口在合并自有书内附件后立即检测 `META-INF/calibre_bookmarks.txt`，有则临时构造引擎上下文转换并合并进本地笔记（只读不回写，失败只记日志）；开书导入保留为兜底。阅读页批注面板不再显示内容服务器「同步批注」入口（下文 §3.7 该入口描述已作废；数据层只读拉取接口保留）。
> 规划呼应：`README.md` 后续开发计划已列「支持弹窗式脚注显示」「增加 OPDS 书库支持」「笔记、书签、修订、设置、阅读进度等跨平台同步（需要服务器支持）」。

## 0. 总评

| 方向 | 可行性 | 改动量 | 主要障碍 |
|---|---|---|---|
| 导出「弹注 EPUB」（批注文字变脚注弹窗） | **高** | 中 | Zip 重打包当前不能新增条目；字符区间→DOM 定位；导出修订版时必须经 `ChapterRevisionMap` 换算批注坐标并计入标记位移（§3.3） |
| EPUB 被外部工具修改后的批注定位 | **中**（常见修改可保，任意改写无法绝对保证） | 中 | 内容证据（摘录，旧附件可选上下文/指纹）与歧义/失败显式降级；读章时按 `quote` 懒校验，不再导出时全章投影（§3.2.1） |
| EPUB 内附件保存批注（自有格式，与书原脚注区分） | **高** | 小～中 | 需要 uuid、摘录/偏移与 Zip 新增条目（§3.2.1、§3.4） |
| 读写 Calibre 书内附件 `META-INF/calibre_bookmarks.txt` | **中** | 中 | CFI ↔ 章内字符偏移的互转（白空格归一、替换叶、表格行） |
| Calibre 内容服务器批注同步 | **中** | 大 | 书身份映射；同 CFI 依赖；无删除接口只能发墓碑（HTTP 传输骨架远程书库落地后已有、可复用，见 §1.5） |
| 阅读器自己显示 `epub:type="noteref"` 弹窗 | **中** | 中 | 现有内链只能跳转（`openLinkTarget`），无脚注弹窗；属 README 已列但未做项 |

> 2026-12-21：原建议顺序已被用户重排为五期（§5）——第一优先不再是「弹注导出」，而是「笔记导出（写附件）+ 读回」。

### 0.1 2026-12-21 决定记录（已拍板，分期重排的依据）

1. **术语与范围**：高亮、划线及其附属的批注文字统称**笔记**；所有笔记必须**原样导出**、能在其他 Orilumn 终端**原样读回**；暂不关心它们在 Calibre 等其他阅读器中的呈现。纯高亮的 span 标色因此这轮不做（信息全走附件通道，不丢）。
2. **读回语义：合并**（不是覆盖）：笔记、书签、修订按 uuid 对账，同一条记录时间新者整条胜出，目标终端自己的记录保留，删除靠墓碑传播；本书私有设置本地非空值优先、附件只补本地为空的字段；不覆盖本地更新的记录。书签直接按 uuid/时间/墓碑合并，不再在合并时按章指纹整章跳过（2026-12-28 修订，位置核对改到读到该章时按摘录懒校验）；修订遇到会破坏同章区间不重叠的插入或更新时跳过并保留本地。代价明确接受：**存量老笔记没有跨端身份，同步后可能同文两条，手动清理**。
3. **弹注放 P3**：弹注 = EPUB 脚注机制（`noteref` 引用标记 + `footnote` 容器），与 Orilumn 自家弹窗式脚注显示（原 P4）合并落地；P1 导出**不插弹注标记**、只写附件。标记文法与插入规则（§3.5）保留为 P3 设计。
4. **不写 Calibre 兼容附件**：不主动适配 Calibre 格式（`META-INF/calibre_bookmarks.txt` 不写）；但 **Calibre 写过的批注必须能读**——解析成普通 Orilumn 笔记（可看/改/删，不回写），放 P4。
5. **「书籍导出」四项开关**：书架设置「书籍导出」子页提供导出书籍设置、导出笔记、导出书签、导出修订四行，**默认都开**，登记全局区、互相独立；任一类别的内容只写进书内附件，不改书库原件与导出副本正文。原「导出修订后的 EPUB」开关已于 2026-12-27 取消，修订导出改由附件通道承载。
6. **修订偏移纪律不变（§3.3）**：开修订重放导出 → 批注坐标经 `ChapterRevisionMap.toRenderedRange` 确定性换算到重放后产物文本坐标，附件记产物坐标；整段被删且无替换文字的跳过并计数；不开重放 → 附件偏移 = 原书偏移。读回时对端的书就是产物本身，产物坐标即其「原书空间」，直接命中。（**2026-12-27 已撤销**：导出不再重放修订，见文首更新。）
7. **存量笔记 uuid 回填**：迁移时按**设备本地确定性派生**（`bookId/chapter/charStart/charEnd/createdAt/id` 拼哈希成 UUID 形状，`id` 参与派生保证库内唯一）——稳定、库内唯一、零用户动作；派生只用本地字段，**同一老笔记在两台终端派生出不同 uuid**，这是存量数据的天花板而非缺陷；功能上线后新建的笔记有真 uuid，跨端匹配是准的。
8. **墓碑必做**（合并方案的配套）：现状删除是硬 DELETE、零痕迹（`Annotations.sq` 核实），需新增「已删笔记记录表」（书签与修订同此）；导出时墓碑写进附件，读回时按时间戳删本地记录并阻止旧条目复活（做法照 Calibre 的 `removed:true`，§2.4）。
9. **Calibre 书库管理器存活已实测**（2026-12-21，本机 `calibredb`，与书库管理器 GUI「添加书籍」同后端）：含 `META-INF/orilumn-annotations.json` 的最小 EPUB 加入全新临时库后，**库内文件与原件字节一致**（sha256 相同），含附件的全部条目原样在 → 「导入书库不被删」成立。注意：测的是 calibre 本体；内容服务器若为 calibre-web（另一项目），导入路径不同、需另验。
10. **服务器用户库的批注**（内容服务器数据库里按 `user_type='web'` + 登录名分桶的批注，桌面查看器「与内容服务器用户同步」即走此通道；HTTP 拉/推接口见 §2.5）→ 归 **P5 内容服务器**阶段。
11. **附件导出与读回不做章投影（2026-12-28）**：导出只写库里已有的原始字段（偏移、摘录、样式、修订数据、设置、墓碑）、spine 的 `chapterHref` 与整书 `fileFingerprint`，不写 `chapterFingerprint`/`prefix`/`suffix`，不为了补字段去解析章节或做排版准备；导入合并也不计算章指纹，书签不再因指纹缺失整章跳过。读到某章且该章文本已就绪时，笔记按 `quote` 核对偏移，不一致再重定位，定不住标「位置待确认」；旧附件带章指纹时保留指纹一致快路径。附件格式保持 `version: 1`，缺省可选字段按空读；不改已有数据库表、不迁移也不改写用户已有笔记/书签/修订/设置。

---

## 1. 现状盘点（与本次对接直接相关的仓库事实）

### 1.1 批注模型与存储

- 模型：`common/.../data/annotation/Annotation.kt` 的 `Annotation`——`bookId` + `chapter` + 章内字符区间 `[charStart, charEnd)` + `kind`（只有 `Highlight` / `Underline`）+ `color`（ARGB）+ `lineStyle`（straight/wavy/dashed）+ `note: String?`（批注文字，不是独立类型）+ `quote`（创建时原文摘录快照）+ `createdAt` / `updatedAt`。
- **没有 uuid 列**：主键是自增 `id`（`common/src/commonMain/sqldelight/orilumn/reader/db/Annotations.sq`）。跨端同步/Calibre 合并都按 uuid 对账，这是一个必须补的缺口。
- 锚点口径：章内**原书**字符偏移，与 `PageSlice.charStart`、`ReadingLocator` 同源；不随字号/边距/主题/旋转漂移。宿主 `TabletReaderHost` 在读显时用 `renderedRange`/`originalRange` 在「原书偏移」与「展示偏移（嵌入批注会让展示文本整体后移）」之间换算——**落库的永远是原书偏移**。
- 存储接口：`AnnotationStore`（`data/annotation/AnnotationStore.kt`），实现是 `LibraryDb`；SQLDelight schema 已到 v22（远程书库用掉 `19.sqm`～`21.sqm`），下一个迁移文件是 `22.sqm` → v23，预留给批注 uuid 与删除记录。
- 时间戳现状（2026-12-21 核码）：创建时两端宿主都填 `createdAt`（调用方未给才用 now）与 `updatedAt`（`DesktopReaderHost.kt:620-628`、`TabletReaderHost.kt:601-609`），任何修改都刷 `updatedAt`（`DesktopReaderHost.kt:638-639`、`TabletReaderHost.kt:619-621`），时钟是设备墙钟（`System.currentTimeMillis()`）。两个缺口：**删除零痕迹**（`deleteAnnotation` 是硬 DELETE，库里不留记录——墓碑要新增删除记录表，见 §0.1 第 8 条）；**摘录回填会刷时间戳**（老记录缺摘录时开章经 `updateAnnotation` 回填 `quote`，`AnnotationState.kt:324-344`，`updatedAt` 被刷成「开书那一刻」）——对合并仲裁是假信号，P2 读回前必须修成回填不碰时间戳。
- 绑定关系只有本地 `bookId INTEGER`；书表 `books(id,title,author,filePath,addedAt,coverPath,readTime)`，没有远端书号、没有内容哈希。

### 1.2 章内字符偏移是怎么算出来的（CFI 互转的关键约束）

- `engine-skia/.../ChapterText.kt` 的 `ChapterUnit.chapterText()`：整章投影 = 把每个排版叶按文档序拼成一条字符串（`NormalFlowLayout.leafStreamText`），**块之间不加分隔符**。
- 叶文本 `NormalFlowLayout.leafText` 对文本节点走 `normalizeAnonymousRun(el.text, ws)`（共 `StyledText.kt:480`）——按 `white-space` 折叠空白、首尾裁切、`<br>` 处理。所以**投影偏移 ≠ 原始 DOM 文本节点偏移**。
- 两类特殊叶在字符流里占格：替换叶（单独成叶的 `img` 等）占 1 格 `U+FFFC`；表格行叶 `tr` 占「格内各块归一文本之和」。
- 现有代码没有保存「投影字符 → 源 DOM 节点 + 原始偏移」的映射；需要新增（见 §3.2）。

### 1.3 EPUB 解析、章节 DOM 与属性保留

- `common/.../data/epub/EpubParser.kt` + `EpubBook.kt`：`spine: List<SpineItem(index, href, fragment, mediaType)>`、`uid`、`modifiedAt`；`EpubFingerprint.kt` 只取书名/作者/版本时间，**没有内容哈希**。
- 章节树：`HtmlTreeConverter` 保留 `epub:type`、`role`、`aria-*`、`data-*`、`id`、`href` 等属性（`engine/html/HtmlTreeConverter.kt`、P0-B 属性保留），`ChapterUnit.markup` 持有解析后的语义树，修订重放只改内存副本。
- 内链已有跳转能力：`BookDocumentController.linkTargetAt` / `openLinkTarget`（`LinkNavigationProbeTest` 锁了跨章链接、同章 `#fragment` 与纯文本/外链区分）；但没有脚注弹窗路径。

### 1.4 EPUB 导出链路

- 入口：书架导出（`ShelfScreen.kt` 的「导出」+ 设置项 `exportRevisedEpub` → `FileManagerRequest.applyTextRevisions`）→ 平台壳 `sourcePath()`（Android `AndroidFileManagerHost.kt:380`，桌面 `DesktopFileManagerHost.kt:374`）→ `RevisedEpubExporter.export(original, output, revisions)`。
- `engine-skia/.../epub/RevisedEpubExporter.kt` 流程：`ZipEpubResourceReader` → `EpubParser().parse` → 只对**有修订的章**：`HtmlTreeConverter.convertWithStyles` → `ImportStructures.collectChapterCssTexts` → `BoxChapterLayouter.prepareLight(...)`（固定 `CONTENT_W=1600` / `CONTENT_H=2400`、`IMPORT_PROFILE`）→ `RevisedChapterReplay.apply` → `MarkupXhtmlWriter.writeChildren` → `replaceBody`（只换 `<body>` 内部，`<head>` 原样）→ `normalizeEncoding`（UTF-8）→ `EpubZipWriter.write(reader, outputPath) { normalized, _ -> replacements[normalized] }`。
- **`EpubZipWriter.write` 的替换回调只能替换包里已有条目**（`names = reader.entryNames()`），不能新增 `META-INF/...` 附件。要加附件必须扩这个写入器（纯数据层、手写 STORE，改动可控）。
- 导出目前**完全不碰批注**：`docs/文本标注与修订方案.md:525` 明确「不做（v3）：… 导出」。
- 导出产物不改书库原件（临时副本，`revisedTempPath`，带 TTL 清理），这为「导出时插入批注标记」提供了安全边界。

### 1.5 网络能力

- common 只有 Ktor **服务端**（`common/.../net/FileTransferServer.kt`、`FontUploadServer.kt`）与局域网地址工具；没有 Ktor Client / OkHttp 依赖。
- `shared-ui/.../ui/network/NetworkService.kt` 只是局域网文件传输服务的开关面板。
- **2026-12-21 更新（远程书库已落地并入 main）**：OPDS 浏览与下载已实现——common 有 `OpdsHttp` 契约，`OpdsHttp.jvm.kt`（jvmLikeMain）提供带重定向/认证的 `HttpURLConnection` 传输骨架，`data/opds/` 有解析、封面/logo/下载落盘。P5 内容服务器的批注拉/推可直接复用该骨架；原「全仓没有 HTTP 客户端、没有 OPDS 代码」的结论作废。

---

## 2. Calibre 侧事实（`v9.21.0` 源码核对）

### 2.1 批注存三处，EPUB 内只有一个文件

| 位置 | 内容 | 证据 |
|---|---|---|
| 库数据库 `metadata.db` 的 `annotations` 表 | 按 `(book, format, user_type, user)` 分桶；`user_type` 为 `local`（桌面查看器）或 `web`（内容服务器用户）；`annot_data` 是单条注释 JSON | `src/calibre/db/backend.py` |
| 查看器配置目录 | 缓存一份 JSON | `src/calibre/gui2/viewer/annotations.py` 的 `save_annotations` |
| **EPUB 包内 `META-INF/calibre_bookmarks.txt`** | **`encoding=json+base64:\n` + base64(UTF-8 JSON 数组)，base64 每 80 字符插一个 `\n`** | 写：`src/calibre/gui2/viewer/annotations.py` 的 `save_annots_to_epub` / `annot_list_as_bytes` / `split_lines`；读：`src/calibre/srv/render_book.py` 的 `EPUB_FILE_TYPE_MAGIC = b'encoding=json+base64:\n'` 与 `get_stored_annotations` |

要点：

- 书内附件只在 EPUB / KEPUB 写（`save_annotations` 里 `can_save_in_book_file = ext in ('epub', 'kepub')`），受查看器偏好「Keep a copy of annotations/bookmarks in the e-book file」控制。
- 查看器渲染时 `render_for_viewer(..., extract_annotations=True)` → `get_stored_annotations` 读这个文件，所以**外部工具写进去的注释，Calibre 查看器打开独立 EPUB 也能看到**。
- `calibre-book-annotations.json` 只是 Calibre 解包缓存目录里的文件（`render_book.py:901`、`convert_book.py` 的 `update_book`），**不在 EPUB 里**，不要和书内附件混淆。
- 旧格式（非 base64 的 `calibre_bookmarks.txt`）由 `parse_bookmarks` 兼容，我们不写旧格式。

### 2.2 注释记录 JSON 字段

`highlight`（高亮/划线/批注）：

```json
{
  "type": "highlight",
  "uuid": "…",
  "timestamp": "2026-01-01T00:00:00+00:00",
  "spine_index": 0,
  "start_cfi": "/4/2/1:0",
  "end_cfi": "/4/2/1:3",
  "highlighted_text": "摘录原文",
  "notes": "批注文字",
  "style": {"type": "builtin", "kind": "color", "which": "yellow"}
}
```

（字段来自 `src/calibre/srv/tests/annotations.py` 的导入样例与 `src/calibre/db/annotations.py` 的 `highlight_sort_key`/`render_highlight_as_text`；`toc_family_titles` 仅库内导出用，书内附件可不带。）

`bookmark`（书签）：`{"type":"bookmark","title":"…","pos_type":"epubcfi","pos":"epubcfi(…)","timestamp":"…"}`。
`last-read`（阅读位置）：`{"type":"last-read","pos":…,"pos_type":"epubcfi","timestamp":"…"}`。
删除墓碑：`{"removed":true,"type":"highlight","uuid":"…","timestamp":"…"}`（书签用 `title` 代替 `uuid`）——见 `src/calibre/db/backend.py` 的 `delete_annotations`。

**style 不是单一字符串**，是「样式定义」字典（`calibre/constants.py` 的 `builtin_colors_light` / `builtin_decorations`，`calibre/gui2/viewer/highlights.py` 的 `builtin_highlight_styles`）：

- 内置色：`{"type":"builtin","kind":"color","which":"yellow|green|blue|red|purple"}`（对应 `#ffeb6b / #c0ed72 / #add8ff / #ffb0ca / #d9b2ff`）。
- 内置装饰：`{"type":"builtin","kind":"decoration","which":"wavy|strikeout"}`（波浪线 / 删除线）。
- 自定义：`{"type":"custom","friendly_name":"…","kind":"color","background-color":"#…"}`；装饰型自定义可带 `text-decoration-line/style/color` 键（`decoration_for_style` 直接读这些键）。→ 我们的任意 ARGB 颜色与实线/虚线/波浪都能表达。

### 2.3 CFI 形态

- 高亮的 `start_cfi` / `end_cfi` 是**相对所属 spine 文档的 CFI 串**（如 `/4/2/1:0`，无 `epubcfi()` 外壳），`spine_index` 单独给；书签的 `pos` 是完整 `epubcfi(…)`。
- 步数规则是标准 EPUB CFI：偶数是元素子节点序（`/2` 第一个元素子节点、`/4` 第二个…），奇数是文本节点序，`!` 进内容文档后以 `body` 为起点的路径；`:n` 是文本节点内的字符偏移。字符偏移按 UTF-16 码元计（Calibre 查看器是 JS 字符串下标）——**Kotlin `String` 同样是 UTF-16 下标，这一点天然对齐**。
- 从 `annotations.py` 的 `highlight_sort_key`（`f'/{si}' + cfi`）可见，Calibre 内部排序时再拼 spine 下标；存储的仍是相对串。

### 2.4 合并规则（客户端必须照做，否则会被覆盖）

`src/calibre/db/annotations.py` 的 `merge_annotations` / `merge_annots_with_identical_field`：

- 高亮按 `uuid` 分组，书签按 `title` 分组；同组取 `timestamp` 最新的一条，**整条替换**（不是字段级合并）。
- `timestamp` 是 ISO-8601 字符串，比较前统一解析成微秒精度（`safe_timestamp_sort_key`）。
- `removed:true` 墓碑只要时间更新就能把已有条目删掉；`last-read` 取最新一条。
- 推论：**推送时必须带上完整的记录字段**（CFI、text、notes、style），带半条会把别的字段冲掉；删除必须在本地留墓碑，否则下一次拉取会把它「复活」或推不上去。

### 2.5 内容服务器 HTTP 接口（`src/calibre/srv/books.py`）

- 读：`GET /book-get-annotations/{library_id}/{book_id1}-{fmt1}_{book_id2}-{fmt2}`（可一次查多本）。返回：
  `{"<book_id>:<fmt>": {"last_read_positions": [...], "annotations_map": {"highlight": [...], "bookmark": [...], "last-read": […]}}}`
  其中 `annotations_map` 是 `user_type='web'`、`user=<登录名或 '*'>` 的批注。
- 写：`POST /book-update-annotations/{library_id}/{book_id}/{fmt}`，请求体是 JSON 对象（按类型分组的 map，值必须是数组；服务端会 `for val in amap.values(): alist.extend(val)` 拍平），内部调用 `db.merge_annotations_for_book(..., user_type='web', user=…)`，即按 §2.4 规则合并。
- 权限：写接口在 **9.12.0 之前缺少写权限校验**（GitHub Advisory `GHSA-5x64-w63v-x2g6`，9.11.0 上只读用户和匿名都可写；修复提交给 `update_annotations` 加上 `needs_db_write=True`）。客户端应只对 `>= 9.12` 假设权限正确，并在设置里提示。
- 没有按条删除接口；删除只能推墓碑。也没有 ETag/增量游标，每次是全量拉、全量合并推。
- 临近能力（可以后顺带做）：`/book-set-last-read-position/{library_id}/{book_id}/{fmt}` 同步阅读进度；目录浏览是 OPDS：`/opds`（`src/calibre/srv/opds.py`，支持 OPDS 1 Atom 与 `Accept: application/opds+json` 的 OPDS 2），书下载链接为 `/get/{fmt}/{book_id}/{library_id}`（`src/calibre/srv/content.py:497`）。
- 离线交换格式：`calibredb annotations export/import` 的 JSON 集合为
  `{"version":1,"type":"calibre_annotation_collection","annotations":[{...含 book_id/format}]}`，合并规则同上、只允许单本书、可用 `--user-type web --annotation-user USER` 指定用户（2026 年新增命令，见 `src/calibre/srv/tests/annotations.py` 与 9.21 手册）。可不加网络代码直接做「导出给 Calibre 导入」。

### 2.6 Calibre 定位为何会漂（用户提到的 bug）

Calibre 只存 CFI：DOM 子树步数 + 文本节点内偏移。EPUB 被任何工具改过（重排/重新保存/编辑器改写 XHTML 结构/删改段落）后，步数或字符偏移都会变，Calibre 没有任何基于摘录的回退定位。我们的 `Annotation` 同样存「章内字符偏移」，文件一改也会错位——但我们**额外存了 `quote` 摘录**，附件还带章节 `chapterHref`、uuid 与整书 `fileFingerprint`（旧附件另有章指纹与前后文），具备读章时按摘录核对/自愈重定位的基础（见 §3.2.1）；这些证据都不需要在导出时现算章投影。应用内修订与导出修订版走既有修订坐标映射，不靠摘录猜位置。

---

## 3. 对接设计

### 3.1 数据模型改动

1. **给 `annotations` 增 `uuid TEXT`**（`22.sqm` → v23）：新建时在 common 生成 UUID v4（`kotlin.random` 拼 v4 格式即可，无平台依赖）；存量行按**设备本地确定性派生**回填（`bookId/chapter/charStart/charEnd/createdAt/id` 拼哈希成 UUID 形状，`id` 参与派生保证库内唯一）——重复迁移稳定、零用户动作；派生只用本地字段，同一老笔记跨终端 uuid 不同（§0.1 第 7 条：存量跨端身份是天花板，接受）。`AnnotationStore` 增加按 uuid 查询/合并的方法。
   - 定位辅助字段**暂不加库列**：库里已有 `quote`（可选摘要）与偏移；章节 `chapterHref` 导出时从 spine 取，整书 `fileFingerprint` 现算，旧附件另带 `chapterFingerprint`/`prefix`/`suffix`。2026-12-28 起新导出不再写章指纹与前后文，读回定位靠 `quote` 与已有偏移；只有「重定位从没导出过的笔记」成为需求时再考虑补库列。
2. **远端书绑定表**（等做服务器同步时再加）：`remote_books(bookId, serverId, libraryId, remoteBookId, format, remoteTitle, remoteAuthors, linkedAt)`；本地 `bookId` 与 Calibre `book_id` 不是一回事，必须显式绑定。
3. **删除记录（墓碑，P1 就要做）**：现状删除是硬 DELETE、零痕迹；新增「已删笔记记录表」（uuid + 删除时间，可带内容快照），导出时墓碑写进附件（§3.4）、读回时按时间戳删本地记录（§0.1 第 2、8 条）。日后做服务器同步时每条笔记的 `updatedAt` 直接充当 Calibre `timestamp`（转 ISO-8601 UTC），同一张墓碑表兼作删除推送依据（§2.4）。
4. 合并纯逻辑放 common 数据层（按 uuid/title + 时间戳最新胜出），Android/桌面共用并有 JVM 单测。

### 3.2 锚点：章内字符偏移 ↔ DOM 节点 / CFI

这是整个对接最硬的一块，但范围可控：

- **导出侧**（偏移 → DOM/CFI，只服务弹注/Calibre 等需要 DOM 的边界，自有附件导出不用）：`RevisedEpubExporter` 已经示范了「重新解析章 XHTML → `prepareLight` 拿样式 → 走排版同源函数」的路径。新增一个 `ChapterAnchorMap`：遍历章 DOM 的排版叶，用与 `leafStreamText`/`leafText` 同一口径生成整章投影，同时记录「投影偏移 → (文本节点, 原始偏移)」的反向表。叶内映射需要把 `normalizeAnonymousRun` 的归一化过程带出索引映射（给 `WhiteSpaceNormalize.normalizeNode` 加一个「同时产出输出字符→原始下标」的变体，或对每叶先按节点分段算再拼）；替换叶（`U+FFFC`）与表格行叶单独处理（表格行映射到行内各格的文本节点）。
- **读入侧**（CFI → 偏移）：解析步数定位到文本节点与原始偏移，再走同一张表换成投影偏移（正查表）。CFI 解析是纯字符串逻辑，放数据层；DOM 遍历与投影映射放排版层（引擎），不碰渲染层。
- **兼容旧 UI 的展示偏移**：落库仍是原书偏移；阅读面展示走既有的 `renderedRange` / `originalRange`。导出与同步按 §3.3 的约束换算——同步回库先换回原书空间，只有导出修订版才换算到渲染空间。
- **兜底**：映射失败或文件被改过时，用 `quote` 在当前章文本里查找（优先在记录的 `charStart` 附近 ±一定窗口内找，多次命中取最近的一次）。这条兜底同时服务导入 Calibre 批注和自有附件的自愈重定位；**自己导出的修订版不靠它**（见 §3.3）。

#### 3.2.1 EPUB 文件被修改后的定位保证

结论先说：**对「读者任意改写正文」无法 100% 保证；但能保证绝大多数场景不错位，且失败时宁可不定位也不错位。**

Calibre 的失位根因是锚点只有结构坐标（CFI：DOM 第几个节点 + 文本节点内偏移），没有内容证据；文件重存、DOM 结构调整或编辑后结构坐标整体失效，它又无法纠正。

**按修改来源分三种情况，各走各的路（2026-12-28 修订：不再在导出/导入时做章投影）**

| 情况 | 判定 | 定位方式 |
|---|---|---|
| 文件没变 | 旧附件章指纹一致，或当前章对应区间的摘录一致 | 直接用落库的原书偏移，零误差 |
| 自己改的（应用内修订、导出修订版、插入弹注标记） | 代码知道具体变换 | 用既有 `ChapterRevisionMap` 确定性换算（§3.3），不靠文本搜索；导出产物内部偏移见 §3.3 与 §3.4 |
| 被外部工具改过（重存、元数据编辑、重排 DOM、轻微改字） | 摘录与当前区间不符，变换未知 | 读章时按摘录重定位，见下 |

**内容证据与锚点（库里已有 + 附件补充）**

- 原文摘录 `quote`：库里已有（可能为空；摘录是去掉审阅痕迹与接缝空白后的可见文字，最多 200 字）。新旧附件都只写库值，不为补齐而现切。
- 章节标识 `chapterHref`：导出时从 spine 取；`chapter` 序号只当提示，正式配对靠 href。旧附件另有当时章指纹，保留作兼容快路径。
- 批注自身 `uuid`：与位置无关的身份，用于跨版本对应同一条批注；墓碑也靠它传播。
- 原书偏移 `charStart / charEnd`：主锚点；文件没变时直接命中，多处命中时只作“取最近”的提示。
- 旧附件可选字段 `chapterFingerprint` / `prefix` / `suffix`：新导出不再写（写入它们要逐章投影，实测全书约 20 秒）；读旧附件时仍读取并照旧参与指纹快路径与多处消歧。
- 整书 `fileFingerprint`：流式哈希源文件，仅记录同源信息；不参与删除或覆盖判断。

**核对/重定位流程**（读章时进行，在引擎已就绪的章文本上做，不再另起投影）

1. 进入章节且章文本就绪、非审阅/嵌入批注/本章有修订污染时，只核对本章带 `uuid` 的附件条目；本地 `updatedAt` 晚于附件条目的记录视为本地已改，跳过不覆盖。
2. 旧附件若带 `chapterFingerprint` 且与当前章文本的 `contentFingerprint` 一致 → 直接用偏移，清掉旧的「位置待确认」标记。
3. 没有可用指纹或指纹不一致 → 按摘录的存储口径（去当前章接缝空白、按 200 字截断前缀处理）比较当前区间与 `quote`：一致视为命中。
4. 不一致 → 在当前章可见文本上精确查找 `quote`（旧附件带 `prefix`/`suffix` 时按上下文相似度 + 邻近度消歧；新附件无上下文，多处命中沿用离原偏移最近的既有规则），定位成功则只更新区间、不刷 `updatedAt`。
5. 找不到或置信不足 → 标为**「位置待确认」**，保留批注内容、原文摘录与旧锚点，界面提示用户手动指定，**不擅自移动、不删除**。`quote` 为空时没有证据，保持原样、不误标待确认。
6. 摘录本身也被改了几个字 → 可在原偏移附近做近似匹配（字符/词元重叠度），仍须过阈值才接受；实现顺序上先做精确匹配，近似匹配可后补。
7. 书签按 uuid/时间/墓碑直接合并，不在合并时按指纹跳过；本轮不做书签自动重定位（没有「位置待确认」列，整页摘录又会被截断/trim）。修订合并与重叠校验规则不变，也不自动重定位（原书区间替换错会改坏正文）。详见 [`附件导出去投影与懒校验整改方案.md`](附件导出去投影与懒校验整改方案.md) §6。

**不自动覆盖内容与已确认的本地编辑**

核对只动区间与「位置待确认」标记，不改批注内容、摘录、颜色、`updatedAt`，不删除；本地更新过的记录不参与覆盖。一次错误的自动重定位最多是可回退的区间变化，且悬而未决时显式标待确认，不会永久挪错后继续叠加。

**与 Calibre 兼容附件的分工**

- 自有的 `META-INF/orilumn.json` 存原始偏移与摘录等数据，读章时按需核对/自愈；新导出不再投影现算上下文和章指纹；
- Calibre 的 `META-INF/calibre_bookmarks.txt` 只能存 CFI：按导出时那份文件生成，保证它在那一份上准确；读入时 CFI 能换偏移就直接用，换不了再走上面的 quote 重定位；
- 两边互不替代，Calibre 能读我们的批注，我们也不受其 CFI 缺陷限制。

**真正的难点**

1. 摘录口径（去接缝空白、200 字截断、空白归一）下比较当前区间——必须按同一口径核对，否则没改过的书也会误判；
2. 歧义与失败处理——同一句话在一章出现多次、原文被删改时无法从数学上确定用户当时指哪一处，只能显式暴露「待确认」，不能装成准确。新附件没有 `prefix/suffix`，多处命中只能靠旧偏移最近消歧，风险已在整改方案 §8 说明。

主路径不难，难在边界和「不骗用户」。

### 3.3 修订与导出修订版不得影响批注定位（硬约束）

仓库现状是**修订本来就不改批注锚点**：批注落库一律是原书空间（`Annotation.kt`、`ChapterRevisionMap.kt` 的约定——原书空间存锚点，渲染空间给排版/分页/选中/装饰）；阅读面由 `BookDocumentController.renderRangeOf` / `originalRangeOfRendered` 经 `ChapterRevisionMap.toRenderedRange` / `toOriginalRange` 换算，审阅视图再叠 `toReview` / `toOriginalFromReview`，嵌入批注再叠 `NoteDisplayMap`（`renderedRange` / `originalRange`）。审阅模式改写文字不会挪动已存批注；导出只写临时副本，也不碰书库原件和 DB。

这条约束是给新增的「导出弹注 / 附件 / 同步」定口径，防止在导出路径上另起一套定位：

**不变量**

1. **书库锚点只存原书空间**：`annotations` 表的 `chapter / charStart / charEnd` 永远以原书为准；修订、导出、导入附件、服务器同步都不改写已有记录的原书区间。
2. **导出产物内的批注只以「产物自身文本坐标」为锚**：未重放修订时 = 原书空间；开启「重放修订」导出时 = 该章的**渲染空间**（`ChapterRevisionMap.toRenderedRange`，不是审阅空间）。换算用现成的 `ChapterRevisionMap`（纯算术，输入 = 该章 `TextRevision` 列表与 `delta`，导出时不需要排版就绪），**不走 quote 搜索**。
3. **阅读面与导出面同一口径**：边界沿用 `toRenderedRange`（起点越过该处纯插入、终点不越过），与阅读面的 `renderedRange` 完全一致——在批注末尾补的字不算进旧批注，导出里也停在补字之前，不会出现「App 里高亮到 A、导出里多出一字」。
4. **`quote` 只做兜底**：外来文件（Calibre 或别处改过的 EPUB）、导出后又被别的工具改动的文件，才用 quote 重定位；自己导出的修订版必须由确定性换算命中。
5. **审阅空间（`toReview` / `¶` 痕迹）绝不出现在导出产物里**；修订重放仍只走 `RevisedChapterReplay.apply` 一条路（与阅读非审阅路径同源），导出路径不许另写修订规则。

**导出修订版时的换算规则**

- 对每条批注（原书区间 `[s, e)`）在已重放修订的章上求 `renderedRange = ChapterRevisionMap(revs).toRenderedRange(s, e)`，得到产物文本坐标；弹注锚点、自有附件里的 `charStart / charEnd`、Calibre 附件的 CFI 全部从这份产物坐标派生，保证三处一致。
- 批注整体落在被删除且无替换文字的区间里（`renderedRange` 退化为空）→ 该条在产物里没有可挂的原文：弹注与 Calibre 附件跳过并计数提示，自有附件也不写（`Annotation` 要求 `charEnd > charStart`，写进去读回会直接抛错）。只是部分被改的按边界规则贴到替换后的文字上。
- **插入弹注标记后的坐标**：`noteref` 标记（含可见的 `[N]`）插在某条批注终点，之后的文本整体后移；`aside` 统一追加在章末，只影响章尾之后。写进附件的产物坐标必须是在**插完标记后的章文本**上算出的：按坐标从后往前插（或插完统一重建），把标记长度累计平移到其后的批注。要有一条单测锁住「同章两条批注 + 带修订」导出后附件偏移仍落在各自原文上。
- **导出产物再读回自己**：产物就是一份新书，章文本投影本来就包含标记文字，附件偏移与投影同尺，打开即可直接命中，不需要特殊剥离标记；只有文件又被别的工具改过才走 quote 兜底。

**同步回书库的约束**

- 从服务器/附件导入的批注一律以**原书空间**入库。外来 CFI/偏移描述的是「原书文件」，映射时要把 CFI 落到**原书章树**（从 EPUB 文件重新解析，不套修订重放）上直接得到原书偏移；若位置是从已重放修订的树或渲染文本上算出来的，必须先经 `ChapterRevisionMap.toOriginalRange` 换回原书空间。不得把渲染空间偏移直接写进表——否则一改排版或开审阅视图就整章漂。
- 修订被删除或调整后，批注原书偏移不变、阅读面换算自动跟着变：这是既有行为，导出与同步的新代码必须复用它，不能绕开 `ChapterRevisionMap` 自己按文本猜位置。

### 3.4 EPUB 内附件（书内保存批注，与书自带脚注区分）

- **扩 `EpubZipWriter.write`**：增加 `additions: Map<normalizedName, ByteArray>` 参数，写包时在原条目之后追加新条目（`mimetype` 仍钉第一且 STORE）；同名条目不重复添加。纯数据层改动，Android/桌面共用。
- **自有正典附件 `META-INF/orilumn.json`**（UTF-8 JSON，不登记 OPF manifest；`META-INF/` 不属于发布资源清单，Calibre 自己也是把文件放在 `META-INF/` 下）。旧文件名 `META-INF/orilumn-annotations.json` 仍兼容读取：找不到新文件时回退旧名，两者并存以新文件为准。
  - 顶层装配四类内容：`annotations` / `removed`（笔记与笔记墓碑）、`bookmarks` / `bookmarkRemoved`（书签与书签墓碑）、`settings`（本书私有设置覆盖层的稀疏 JSON，空则省略）、`revisions` / `revisionRemoved`（正文修订与修订墓碑）。新类别键只在非空时输出，缺失按空读，旧附件保持可读。
  - `book` 仍为 `{"uid", "title", "author", "spineCount"}`，`version` 仍为 1（2026-12-28 起可选字段可缺省，见下）。书签条目带 `uuid / chapter / chapterHref / charStart / charEnd / fileFingerprint / quote / createdAt / updatedAt`；修订条目带 `uuid / chapter / chapterHref / charStart / charEnd / fileFingerprint / text / originalText / editedText / styles / delta / groupId / createdAt / updatedAt`；`settings` 用 `BookSettings` 的稀疏 JSON 形状。笔记/书签/修订不再写 `chapterFingerprint`；笔记不再写 `prefix` / `suffix`。解析器对缺失的可选字段按空值默认，旧附件里的这三个字段仍读取。
  - 不带 CFI：`charStart / charEnd` 一律是**原书（导出产物正文）文本坐标**——导出不再重放或烘焙修订，章节正文与 OPF 一个字节不动，修订只外挂在附件里。导出只写库内已有的 `quote`（缺则 `null`，不再从投影现切），不从章节文本现算上下文或章指纹；P3 插弹注标记后还需计入标记位移。读章时按 `quote` 核对/重定位（规则见 §3.2.1），旧附件带章指纹时仍可走指纹一致快路径；`book.uid` + `spineCount` 用于判同版本。`fileFingerprint` 流式哈希源文件，只作同源信息。
  - 与书原本的脚注（`epub:type="footnote"`）物理分离、互不干扰。
  - **墓碑**（§0.1 第 8 条）：已删除的笔记、书签、修订分别记入 `removed` / `bookmarkRemoved` / `revisionRemoved`（uuid + 删除时间），读回时按时间戳传播删除并阻止旧条目复活。
  - **导出开关**：书架设置「书籍导出」子页四项开关（导出书籍设置 / 导出笔记 / 导出书签 / 导出修订）默认全开，登记全局区，互相独立；书架导出、局域网与网页下载按同一组开关选取类别写入附件。选中类别全空（含设置为空）时不生成新副本，沿用原书路径。
- **Calibre 兼容附件不写**（2026-12-21 决定，§0.1 第 4 条）：不主动适配 Calibre 格式。读入 Calibre 写过的批注（解析 `META-INF/calibre_bookmarks.txt`、CFI → 偏移换算落成普通笔记，可看/改/删、不回写）归 P4，设计要素见 §2.1～§2.3 与 §3.2 读入侧。
- **读回（P2，合并语义，§0.1 第 2 条）**：开书时检查自有附件——按 uuid 对账合并（A 方案）：笔记/书签/修订同 uuid 以 `updatedAt` 新者整条胜出，目标端独有记录保留，本地墓碑阻止旧附件条目复活，附件墓碑按时间戳删本地记录并记入本地墓碑，无 uuid 条目按新条目插入；合并阶段不计算章指纹、不做章投影，书签也不再按章指纹整章跳过；修订维护同章区间互不重叠，任何会重叠的插入或更新跳过并保留本地；本书设置本地非空字段优先，附件只补空值，合并结果过归一化。首次导入后在书里记一笔（四类全部应用成功才记），附件字节指纹一致则跳过对账。笔记的进章懒核对（按 `quote` 比对/重定位/标「位置待确认」，旧章指纹快路径保留）沿用 §3.2.1；读 Calibre 附件归 P4。

### 3.5 导出为弹注 EPUB

> 2026-12-21 决定（§0.1 第 3 条）：弹注标记**放 P3**，与 Orilumn 自家弹窗式脚注显示一并落地；P1 导出不插任何标记、只写附件。以下为 P3 保留的设计。

**标记文法**（EPUB 3 规范 + 苹果 Books 资源指南的写法，也是各阅读器事实上的识别依据）：

- 在批注区间终点插入引用锚点（在最近的文本节点内、不拆坏行内标签）：
  `<a class="orilumn-note-ref" id="orilumn-ref-<uuid>" epub:type="noteref" role="doc-noteref" href="#orilumn-note-<uuid>"><sup>[N]</sup></a>`
- 在处理后的块级容器末尾（或本章末尾）追加注释：
  `<aside class="orilumn-note" id="orilumn-note-<uuid>" epub:type="footnote" role="doc-footnote"><p><a class="orilumn-note-back" href="#orilumn-ref-<uuid>" role="doc-backlink">↩</a>…（可带 `<q>摘录</q>`）批注文字…</p></aside>`
- id 全章用 uuid 派生，天然全局唯一；`<head>` 末尾追加一段生成样式（仅局域网版面作用，属导出产物的书本层，不涉及阅读器级联）。`<body>` 原有属性保留（`replaceBody` 现有实现已保留 `<body ...>` 开标签）。
- 仅有高亮/划线、无批注文字的标注：可选用 `<span class="orilumn-hl" style="background-color:…">` / `text-decoration` 包裹区间标记出来（不影响弹注，是否默认开做成选项）。行内区间拆分与包裹复用 `engine/revision/InlineMarkup.kt` 已有能力。
- **修订与批注同时导出**：先重放修订（现状），再把批注原书区间经 `ChapterRevisionMap.toRenderedRange` 确定性换算到重放后的章文本（§3.3），据此插标记、写附件；严禁按「原书偏移硬套」或拿 quote 搜索当主路径。整段被删且无替换文字的批注跳过并计数提示。
- **锚点定位的顺序与坐标**：先算出全部批注的产物区间，再插 `noteref` 标记（从后往前插，或插完按累计位移重算附件里的偏移）；`aside` 统一放在章末（只影响章尾之后，且保证与标记同文档、兼容 Apple Books 的弹窗要求）。插入标记会改变章文本，附件偏移一律按插完后的文本坐标落盘（§3.3）。

**各阅读器表现（2026-11 及当次检索到的公开资料，实测前不要当承诺）**：

| 阅读器 | 表现 |
|---|---|
| Apple Books | `noteref` + `aside`/`footnote`：弹窗显示，`aside` 从正文隐藏 |
| Calibre 查看器 | 识别 EPUB 3 脚注标记并弹窗；**默认不在正文隐藏 `aside`**（可在查看器自定义 CSS 隐藏，但用书内 CSS `display:none` 会把弹窗内容也藏掉——社区帖已证实） |
| Moon+ Reader | 自动隐藏 `aside` 脚注并弹窗 |
| Kobo（eInk 多数机型）/ Kindle（增强排版） | 支持基于该标记的弹注 |
| Thorium Reader | 公开资料对弹窗支持说法不一（有选项关闭弹窗、按普通链接跟随），按普通链接也能用 |
| Orilumn 自己 | 目前会走 `openLinkTarget` 跳到脚注（没有弹窗）；等 README 已规划的「弹窗式脚注」落地后才弹 |

### 3.6 与现有导出入口的接线

- `FileManagerRequest`（`shared-ui/.../filemanager/FileManagerModels.kt`）已有 `applyTextRevisions`；按同风格加 `embedAnnotations`（或 `annotationExport: Off / Sidecar / Popup`），书架「导出」设置与 `TransferServer` / 两个平台壳的 `sourcePath()` 透传。
- 更自然的做法是把 `RevisedEpubExporter` 往上抽一个 `BookEpubExporter`：选项 =「重放修订」「写批注附件（自有 / Calibre）」「把批注写成弹注」，共用同一份章解析+`prepareLight` 循环，一次重打包写完，避免对同一章解析/排版两遍。
- 批注面板（`ReaderAnnotationPanel`）可加「导出带批注的 EPUB」单书动作，复用同一导出器并走现有的临时文件/分享通路。（2026-12-21 未列入 P1：拍板的入口是导出设置里的「导出笔记」开关；单书动作以后再说。）

### 3.7 内容服务器对接（OPDS + 批注同步）

> 分期（2026-12-21）：本节属 **P5 内容服务器**（原 P3 顺延）。OPDS 浏览与下载已提前落地（并入 main）；本节剩余部分（HTTP 批注拉/推、书目绑定、墓碑推送）都归 P5，**已于 2026-12-21 在 `feat/epub-annotations` 分支落地**。「服务器用户库的批注」释义见 §0.1 第 10 条。

单独一条线，建议放到导出之后。服务器配置、OPDS 浏览与书目绑定的统一承接见 `docs/OPDS与媒体服务器-承接方案.md`：批注同步复用同一套「书库源」配置与本地书↔远端书绑定，不另建服务器配置。技术要点：

1. **HTTP 客户端**：common 目前没有客户端；最小方案是给 common 引入 Ktor Client（CIO 引擎在 JVM/Android 通用）或定义 `HttpFetcher` 接口由平台壳用 `HttpURLConnection`/`URLSession` 实现。Basic 认证即可（`Authorization: Basic`）；只做局域网明文 HTTP 时设置页提示风险。
2. **书来源**：OPDS 1（Atom）解析 `/opds` 与条目里的 acquisition link，下载 `/get/EPUB/{book_id}/{library_id}`；拿到的书走现有导入流程，同时在 `remote_books` 记下绑定（libraryId/bookId/format）。绑定校验：标题/作者 + `EpubBook.uid`（若都有）+ 章节数，版本不一致时拒绝同步并提示「需同一版本」。
3. **批注同步**（**手动触发**，不做后台轮询；入口已定：阅读页批注面板「同步批注」，仅身份齐备的书显示——书架级同步需后台开书、成本高，未做）：
   - 拉：`GET /book-get-annotations/{library_id}/{book_id}-EPUB` → `annotations_map`。逐条按 uuid 对到本地；对端时间更新则应用（图：highlight ↔ 本地批注/高亮；bookmark 不同步；墓碑则删本地）；位置经 §3.2 的 CFI→偏移表换算，有修订的章再按 §3.3 换回原书空间入库，失败用 quote 兜底。
   - 推：本地全量记录（含墓碑）组装成数组，POST `/book-update-annotations/{library_id}/{book_id}/EPUB`（无增量游标；服务端按 uuid 时间合并、幂等自愈，全量推不重复不冲突）。只推有 uuid 的条目、时间戳用 `updatedAt` 转 ISO-8601 UTC；删除推墓碑。
   - 触发形态：**先拉后推一把梭**——拉把服务器新变化并进本地库，推把本地现状（含刚并入的记录与本地墓碑）发回；拉失败即止不推（网络/认证问题大概率同样挡住推）。
   - 冲突：沿用 Calibre 规则（同 uuid 时间新者整条胜出）。注意设备时钟偏差会左右胜负，设置里可显示最近同步时间。
   - `user_type='web'` 与桌面查看器 `local` 是两套用户数据（用户帖与手册都强调要用查看器偏好里「Sync bookmarks/highlights with Content server user」才互通）；我们的同步目标固定是 `web` + 登录用户名（匿名则是 `*`）。
4. **离线替代**：`calibredb annotations import/export` 的 JSON 集合可以不写网络代码先支持（导出文件 → 用户手工导入 Calibre）；与服务器收集合同构，实现成本低。

---

## 4. 分层归属（对照架构约束 §3）

| 职责 | 层 | 位置建议 |
|---|---|---|
| Calibre JSON 记录编解码、集合文件格式 | 数据层 | `common/.../data/calibre/` 或 `data/annotation/` |
| 自有附件 `META-INF/orilumn.json` 编解码（兼容旧名） | 数据层 | 同上 |
| 附件合并与读章懒校验（按 `quote` 比对/重定位） | 数据层 | `common/.../data/annotation/AnnotationReadback.kt`、`BookmarkMerge.kt`（不做章投影；接缝偏移由宿主作为数据传入） |
| `EpubZipWriter` 新增条目 | 数据层 | `common/.../data/epub/EpubZipWriter.kt` |
| uuid 列、迁移、合并纯函数 | 数据层 | `Annotations.sq` + `19.sqm` + `LibraryDb` |
| 字符偏移 ↔ DOM/节点偏移 ↔ CFI 映射 | 排版层（上/下，取引擎现有位置） | 与 `ChapterText.kt`/`LeafText` 同源，如 `engine-skia/.../epub/ChapterAnchorMap.kt` |
| 原书空间 ↔ 渲染空间换算（修订/导出复用） | 引擎既有实现 | `common/.../engine/revision/ChapterRevisionMap.kt`，导出与同步直接调用，不另写映射、不进渲染层 |
| 弹注标记插入（包裹区间、插 `aside`、生成样式） | 排版层（上）的树操作 | 复用 `InlineMarkup` / `RevisedChapterReplay` 的树遍历约定 |
| 导出编排（附件只读库 + 包目录 + 流式重打包；弹注才需树操作） | 排版层（上）+ 数据层衔接 | `BookEpubExporter`（`engine-skia/.../epub/`）；附件导出不再依赖章投影 |
| 导出选项 UI、服务器设置、同步触发 | 用户层 / 平台壳 | `FileManagerModels.kt`、`ShelfScreen.kt`、`ReaderAnnotationPanel.kt`、`NetworkServiceHost` 旁 |

对级联三问的回答（导出产物里注入的 `<style>`）：它只进导出 EPUB 的 `<head>`，是给外部阅读器的书本侧样式，不进入 Orilumn 自己的层叠，也不改写书内元素已有声明；读者没配任何东西，未违反 §4。

---

## 5. 建议分期（2026-12-21 重排：原 P1～P4 改为五期）

1. **P1｜笔记导出（写侧）**——不碰网络、不插弹注、**不需要 DOM 映射、也不需要章投影**（2026-12-28 修订：附件只写库内原始偏移/摘录/样式/修订/设置/墓碑 + spine 的 `chapterHref` + 整书 `fileFingerprint`；DOM/CFI 映射只在 P3 插标记与 P4 生成 CFI 时才用）：
   - 导出设置加「导出笔记」开关（默认开，与「导出修订后的 EPUB」同全局区、同面板位置，两开关独立）；
   - uuid 迁移 `22.sqm`→v23 + 存量回填（设备本地确定性派生，§0.1 第 7 条）；新增已删笔记记录表（§0.1 第 8 条）；
   - `EpubZipWriter` 支持新增条目；
   - `BookEpubExporter`：只读库 + 章节 href + 流式源码哈希，写自有附件（全量笔记/书签/修订/设置原样、含墓碑；**不插弹注标记、不重放修订、不写章指纹与上下文**）；
   - 测试：导出不触发章投影、附件不含 `chapterFingerprint`/`prefix`/`suffix`、章节正文读不出仍能导出、`quote` 只取库值、墓碑与时间戳原样。
2. **P2｜笔记读回**：
   - 开书查附件 → 不计算章指纹直接按 uuid+时间戳合并（新胜旧、墓碑删、不覆盖本地更新；书签不再整章跳过）→ 记已导入防重复比对；
   - 前置修复：摘录回填不碰 `updatedAt`（§1.1 缺口）；
   - 读到该章时按 §3.2.1 懒核对：摘录一致直接确认，不一致重定位，低置信度标「位置待确认」；旧附件保留章指纹一致快路径；无摘录不误标；
   - 测试：合并矩阵（同 uuid 新旧、墓碑对本地、本地独有保留、无指纹合并）、进章核对（摘录命中/重定位/待确认/本地更新不覆盖/接缝与 200 字截断）。
3. **P3｜弹注**（原 P4 并入）：
   - `ChapterAnchorMap`（§3.2 导出侧：投影偏移 → DOM 文本节点反查表）——插标记要定位到节点；P4 生成 CFI 也复用这张表；
   - 按 §3.5 文法插 `noteref`/`aside` 标记（插入位移产物坐标，附件偏移按插完标记后的文本算）；
   - Orilumn 自家弹窗式脚注显示（README 已规划项）：点标记弹出批注、`aside` 不混进正文；
   - 测试：同章两条批注 + 带修订导出后，弹注标记插入仍使附件偏移落各自原文。
4. **P4｜Calibre 互通**（原 P2 顺延）：
   - 读 `META-INF/calibre_bookmarks.txt`（CFI 解析 → 偏移换算，§3.2 读入侧，quote 兜底），Calibre 批注落成普通笔记（可看/改/删、不回写）；
   - `calibredb annotations` 集合文件导入/导出（离线路径，§2.5）。
5. **P5｜内容服务器**（原 P3 顺延）——**已落地（2026-12-21，`feat/epub-annotations` 分支）**：
   - HTTP 批注拉/推（`/book-get-annotations`、`/book-update-annotations`，§2.5 接口、§3.7），复用远程书库的书库源与 `book_source_links` 绑定；绑定表补库号/书号两列（下载时从 acquisition 链接解析，老绑定同步入口不可用、提示重新下载）；
   - 入口在阅读页批注面板（「同步批注」，仅身份齐备的书显示）：先拉后推一把梭，拉走与书内附件/离线集合同一条对账核心，推为全量记录+墓碑（服务端按 uuid 时间合并、幂等自愈）；
   - 阅读进度同步（`/book-set-last-read-position`）**推迟后续迭代**：语义不同（进度是单点覆盖、不是按条合并）、需登录用户桶，非批注互通核心；书签/阅读位置不同步（沿用 P4 先例，只做 highlight）。

---

## 6. 风险与未决问题（动手前需要拍板或验证）

1. **映射保真度**：`::before/::after` 生成内容、`display:none` 元素、脚注区的 `aside` 里文本、表格行/替换叶在投影里的占格——`ChapterAnchorMap` 必须与 `leafStreamText` 逐值对齐，否则偏移整体漂；需要一组真书样本做「任意偏移↔CFI 往返」测试。映射失败的批注宁可不写 Calibre 附件，也要写自有附件和弹注。重定位侧则相反：置信度不足宁可标「位置待确认」，不自动改锚点、不猜位置。
2. **Calibre 自定义样式在查看器里的实际渲染**：Python 侧确认 `style` 字典接受 `custom` + `text-decoration-*` / `background-color`；2026-12-21 进一步核对随 9.21 发行版附带的查看器前端 `/opt/calibre/resources/viewer.js`（此前以为不在主仓、实际随包发布）：书内高亮样式器 `highlight_style_as_css` 产出的 `styler(node)` 被调用于正文高亮包裹元素，对自定义色走 `bg || s["background-color"] || default_color`（宽松或——我们只写 `background-color`、不带 `light`/`dark` 也取得到）、对自定义划线走 `keys = s` 直读 `text-decoration-line/style/color`。**自定义任意色与实线/虚线/波浪下划线在查看器正文都会渲染**，不必退化到「内置最近色 + wavy/strikeout」。残留两点（均不阻断）：① 颜色选块 `make_swatch` 用严格 `=== null` 判回退，自定义色-only 的选块预览不显色——仅样式选择 UI 的色块、非正文高亮；② 真机可视化截图确认未做（代码路径已定，属锦上添花）。
3. **Calibre 不隐藏书内 `aside`**：弹注里的注释在 Calibre 正文里会跟着显示（社区证实只能靠查看器自定义 CSS 隐藏）。这是行为差异，不是缺陷；是否额外提供「弹注版/纯附件版」两个导出选项可再定。
4. **附件偏移的坐标系**：按 §3.3，附件永远记录**导出产物自身文本坐标**（未修订 = 原书偏移，修订版 = 经 `ChapterRevisionMap` 换算并计入弹注标记位移），这样产物自洽、读回自己不用猜；它不保证能反向对回书库原件（原件仍以 DB 里的原书偏移为准，导出不改 DB）。quote 仅作产物被外部工具改动后的兜底。若需要「把修订版 EPUB 的批注合回原件书库条目」，必须显式做一次坐标逆换算，不在本轮范围。
5. **时间戳与时钟**：Calibre 用客户端时间比较整条记录的新旧；两端时钟偏差大会出现「旧覆盖新」。可接受（与 Calibre 自身行为一致），不额外做向量时钟。
6. **权限**：Calibre `<9.12` 的 `/book-update-annotations` 无写权限检查；提示用户升级，且设置页限制只连可信网络。
7. **同版本要求**：Calibre 明确要求「同一版本的书位置才对得上」；我们的 quote 兜底能容忍轻微差异，但改版 EPUB 的章节错位仍可能误配，绑定校验不通过时不要自动写远端。
8. **已拍板（2026-12-21，见 §0.1）**：
   - 弹注导出范围 → 弹注放 P3；P1 导出只写附件（全量笔记原样、含纯高亮）；纯高亮 span 标色这轮不做；
   - 书内是否默认写 Calibre 兼容文件 → 不写；读 Calibre 批注归 P4；
   - 是否同步书签/阅读进度 → **已定（P5 落地时）**：书签/阅读位置不同步（沿用 P4「只做 highlight」先例）；阅读进度同步推迟后续迭代（语义不同、需登录，非批注互通核心）。
9. **落地验证记录（2026-12-21，`feat/epub-annotations` 分支，P1～P5 全部完成、未推送）**：
   - 已验证：common + shared-ui + 桌面全量测试 2909 项全绿；common / shared-ui / engine-skia（JVM）、桌面、安卓 debug 五处编译通过；engine-skia 导出器测试在本分支早前全量跑绿（P5-3 未动引擎代码，其后只重跑了编译）。
   - 验证缺口（如实记录；2026-12-21 Calibre 升级 9.21 后更新）：① 离线集合**已本机端到端验证**——本机 `calibredb annotations`（9.21）五子命令齐备，用真代码产出集合 + 同一本书入临时库：`annotations import` 收下半落对（CFI/摘录/notes/style/时间戳/uuid 原样保留、`book_id` 改写为目标书号），重复导入幂等（0 新增、2 不变），真机导出 JSON 喂回我们解析器逐字段读对（含 `user`/`user_type` 多余键、notes 缺失、自定义装饰无装饰色）；已固化回归测试 `realCalibreExportIsReadBack`。原「9.13 无此命令、只能按 v9.21.0 源码核对」的缺口已闭合；② P5 服务器已对真 calibre-server 9.21 端到端验证——拉取端点 `/book-get-annotations/{library_id}/{book_id}-{fmt}` 应答形状与客户端契约逐字吻合（`{book_id:fmt → last_read_positions + annotations_map}`）；写权限强制生效（匿名 POST 被 403「Anonymous users are not allowed to make changes」拒，印证 ≥9.12 写校验）；**push→pull 回环已跑通**（经 `--enable-local-write` 本地免鉴权写：POST 200、GET 原样拉回，uuid/时间戳/CFI/摘录/notes/style 全保留）；合并语义实测合于 §2.4——同 uuid 新时间戳整条胜出（旧字段被替换）、旧时间戳不冲新、多记录共存、墓碑删除（极简墓碑整条替换只剩 type/uuid/timestamp）；固化回归测试 `realServerResponseIsParsed`（真服务器原样应答字节→真解析器逐字段还原，含中文 notes、极简与带余字段墓碑）。残余：经登录用户（非本地）的鉴权回环未做（需配用户库、交互式建用户别扭），但本地写与登录用户走同一服务端合并代码，覆盖等价；匿名拉取 `annotations_map` 为空属预期（calibredb 导入落 `local:viewer` 桶、匿名/网页用户读另一桶，§3.7）；③ 第 2 条查看器渲染已做代码路径取证（自定义色/划线在正文渲染，见第 2 条），真机可视化截图与第 6 条（<9.12 写权限提示，属设置页工作）仍未做。

---

## 7. 代码审查结论（2026-12-21，`feat/epub-annotations` 相对 `main`）

> 审查范围：`main`（`dd19b808`）→ `HEAD`（`e9df700d`），29 个提交、111 个文件（+10474/-544）；只读审查，未修改业务代码。结论：未发现阻断主线的高严重度缺陷；确认 1 项中等问题、2 项低等问题，另有 3 项低风险观察。
> 说明：以下为 2026-12-21 当时状态的审查记录，保留作历史存档；其中涉及的章投影、章指纹与修订重放导出路径已随业务调整及 2026-12-28 去投影整改方案变更，不再代表当前设计。

### 7.1 已确认问题

1. **[中等] 修订重放后 `replaceBody` 失败时，附件仍按重放空间生成，产物章节却仍是原内容**
   - 位置：`engine-skia/src/commonMain/kotlin/orilumn/reader/engine/epub/BookEpubExporter.kt:138-145, 149-179, 186-239, 258-268, 379-384`。
   - 依据：`replayed != null` 时先计算 `replaceBody(xhtml, inner)`，但返回 `null` 只跳过写入 `replacements`，没有把 `replayed` 置回 `null`；后续 `revMap`、`productTree`/`productLight`/`productText`、笔记坐标与章指纹仍按重放空间计算，最终打包时该章没有 replacement，输出仍是原 XHTML。
   - 触发条件：章节有本地正文修订且同时需要写笔记附件，而原始 XHTML 中找不到字面 `<body ...>` / `</body>`（片段式、自闭合 `<body/>` 或畸形章节——Ksoup 容错解析仍可产出 body 树并成功重放，但正则替换失败）。
   - 影响：产物正文未变而附件偏移与章指纹按重放文本计算，读回时笔记错位或触发重定位；弹注标记路径同样依赖 `replaceBody`，失败时未在坐标层整体退回原书空间。
   - 建议：`out == null` 时把 `replayed = null` 退回原书空间，或整章跳过定位并计数，确保“是否重放”与实际写入产物的字节一致。

2. **[低] 导出后临时文件清理仍只匹配旧前缀 `revised-`，新前缀 `export-` / `annotations-` 清理失效**
   - 位置：`app/src/main/java/orilumn/reader/host/AndroidFileManagerHost.kt:556-565`（创建与过期清理见 `:468-491`）、`desktopApp/src/main/kotlin/orilumn/reader/desktop/DesktopFileManagerHost.kt:550-559`（创建与过期清理见 `:462-485`）。
   - 依据：复制完成后的清理块仍判断 `file.name.startsWith("revised-")`，而临时文件现用 `export-` 与 `annotations-` 前缀；且该块整体被 `if (request.applyTextRevisions)` 包住，仅开「导出笔记」或仅导出批注集合时不会进入。过期清理 `cleanExpiredTempArtifacts()` 已包含三种前缀，但只在下一次创建导出/集合临时文件时触发且超过 1 小时 TTL。
   - 影响：本地导出后的临时副本与批注集合 JSON 在 `transferTempDir()` 残留至下一次导出且超过 1 小时；属于临时文件/隐私清理缺陷，不影响导出内容正确性。
   - 建议：复制后按 `export-` / `annotations-` 前缀删除本次临时源，并移除外层 `applyTextRevisions` 门控（或按实际请求类型判断）。

3. **[低] EPUB CFI 解析把谓词内冒号当偏移分隔符，且未校验谓词 `]` 闭合**
   - 位置：`common/src/commonMain/kotlin/orilumn/reader/data/epub/EpubCfi.kt:48-63`。
   - 依据：第 50 行先对完整 part 做 `indexOf(':')`，之后才寻找 `[` 跳过谓词；谓词中含冒号（如 `/2[epub:type=note]/4/2`）会被误当偏移分隔符而拒绝。第 59-60 行只截取 `[` 前数字，未校验后续存在闭合 `]`，`/2[foo` 这类畸形串会被接受。
   - 影响：带冒号谓词的合法 CFI 被拒（当前多数调用方退摘要兜底）；未闭合谓词的畸形 CFI 未被拒绝，可能让结构定位走错路径，摘录校验通常能兜住。
   - 建议：先定位谓词区间并验证闭合后再找冒号，补充含冒号谓词与未闭合 `[` 的测试。

### 7.2 低风险观察（尚不构成已确认缺陷）

1. **`NoteMarkup.withAsides` 未重链旧子节点的 `parent`**（`engine-skia/src/commonMain/kotlin/orilumn/reader/engine/epub/NoteMarkup.kt:83-88`）：`root.copyNode(children = root.children + asides)` 只给新增 `aside` 设置 `parent`，原 children 的 `parent` 仍指向旧 root。当前唯一调用点是导出序列化（`BookEpubExporter.kt:342`），不读取 `parent`；若后续把该树交给依赖 `parent` 链的排版/样式代码，可能出现祖先链断裂。
2. **`EpubZipWriter` 仅对 additions 与原条目去重，不对 additions 内部归一化去重**（`common/src/commonMain/kotlin/orilumn/reader/data/epub/EpubZipWriter.kt:34-38, 56-66`）：当前唯一调用方只追加一个附件条目，现实不可达，属接口级潜在风险。
3. **`importAnnotationsFromAttachment` 注释承诺失败返回 null，但函数内部无 try/catch**（`common/src/commonMain/kotlin/orilumn/reader/data/annotation/AnnotationReadback.kt:16-18, 29-49`）：异常依赖两端宿主 `runCatching` 包裹才满足“不阻塞开书”；当前调用链安全，新增调用方若按注释直接调用可能中断开书。

### 7.3 已核对未发现问题的重点区域

- 数据层合并/读回/重定位：`AnnotationMerge.kt`、`AnnotationReadback.kt`、`AnnotationRelocation.kt`、`LibraryDb` 的 uuid/墓碑/读回步骤、`CalibreImport.kt`、`CalibreServer.kt`、`CalibreSync.kt`；先拉后推、拉失败即止、墓碑推送、防复活与时间戳仲裁与文档口径一致。
- 引擎导出与定位核心：`CalibreCollectionExporter.kt`、`CalibreCfiGenerator.kt`、`CalibrePositionResolver.kt`、`ChapterAnchorMap.kt`、`NoteMarkup.kt`、`TextNodeOrder.kt`；标记插入位移、aside 隐藏、章指纹与读回口径一致；`HtmlTreeConverter` CFI 分歧守卫与测试口径一致。
- 迁移与持久化：`22.sqm`–`25.sqm`、`Annotations.sq`、`DeletedAnnotations.sq`、`ImportedAnnotations.sq`、`BookSourceLinks.sq`、`ShelfStore` 补列登记、`STRUCTURE_VERSION = 6` 与 aside 隐藏语义同步。
- 设置与入口接线：`ReaderSettings.exportNotes` 默认 `true`、持久化、`SettingsScope` 全局登记、书架/文件管理器/网络服务透传、两端导出与同步入口接线，以及非版式字段归一化处理均一致。
- 层级与样式规则：新逻辑以 `CalibreChapterSource` 接口隔离数据层与排版层，弹注 aside 隐藏规则通过 `HiddenCheck` 注入，未发现越层直接依赖或新的读者层 CSS 优先级冲突。
- 文档与版本：两份设计文档、CHANGELOG 描述一致；本分支未做发版 bump，版本号/tag/README 下载链接规则未被破坏。

### 7.4 实际运行验证结果

- `./gradlew :common:jvmTest :shared-ui:jvmTest :desktopApp:test --rerun-tasks --console=plain`：BUILD SUCCESSFUL；common 1841 项、shared-ui 970 项、桌面 98 项，合计 **2909 项，0 失败**（7 项 skipped：shared-ui 3、桌面 4）。
- `./gradlew :engine-skia:jvmTest --tests BookEpubExporterTest --tests NoteMarkupTest --tests ChapterAnchorMapTest`：BUILD SUCCESSFUL，33 项全通过（16 + 6 + 11）。
- `./gradlew :app:compileDebugKotlin --console=plain`：BUILD SUCCESSFUL（任务 `UP-TO-DATE`，非从零重新编译）。

未验证项：未重跑 `engine-skia` 全量测试，未在本轮复核既有 25 项字体环境性失败基线；未执行完整 `assembleDebug`/真机安装验证；未对真实 Calibre 内容服务器或 `calibredb annotations` 做端到端联调；上述缺陷未编写复现测试（只读审查，未改代码）。
