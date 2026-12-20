package orilumn.reader.ui.shelf

import orilumn.reader.ui.icons.AppIcons
import orilumn.reader.ui.icons.pathIcon

/**
 * 书架底栏的图标：Material 图标官方路径（实心风格，与这一栏整体一致）。
 *
 * 浏览态四个：网格 `grid_view`、列表 `list`、导入 `add`、编辑 `layers`（多选整理书架）。
 * 编辑态四个：全选 `select_all`、反选（全选框改虚实边）、分类 `ad_group`、删除 `delete`；
 * 其中反选 / 分类 / 删除用**空心**版（内部不涂色），跟全选的选择框看起来是同一家人。
 */
internal object ShelfIcons {

    // ---- 浏览态 ----

    /** 网格视图：`grid_view`。 */
    val GridView = pathIcon("M3 11V3h8v8zm0 10v-8h8v8zm10-10V3h8v8zm0 10v-8h8v8z")

    /** 列表视图：`list`。 */
    val ListView = pathIcon("M3 13h2v-2H3zm0 4h2v-2H3zm0-8h2V7H3zm4 4h14v-2H7zm0 4h14v-2H7zM7 7v2h14V7z")

    /** 搜索：Material Symbols `search`（Outlined、填充 0、字重 400、等级 0、光学尺寸 24）；960 视口 ÷40、y 轴 +24 换算到 24 网格。 */
    val Search = pathIcon(
        "M19.6 21 13.3 14.7q-0.75 0.6-1.725 0.95t-2.075 0.35q-2.725 0-4.6125-1.8875T3 9.5" +
            "q0-2.725 1.8875-4.6125T9.5 3q2.725 0 4.6125 1.8875T16 9.5q0 1.1-0.35 2.075t-0.95 1.725" +
            "l6.3 6.3-1.4 1.4ZM9.5 14q1.875 0 3.1875-1.3125T14 9.5q0-1.875-1.3125-3.1875T9.5 5" +
            "q-1.875 0-3.1875 1.3125T5 9.5q0 1.875 1.3125 3.1875T9.5 14Z",
    )

    /** 上一页（目录内后退）：Material Symbols `arrow_back_ios`（Outlined、填充 0、字重 400、等级 0、光学尺寸 24）；960 视口 ÷40、y 轴 +24 换算到 24 网格。 */
    val ArrowBackIos = pathIcon("M10 22 0 12l10-10 1.4 1.425-8.575 8.575 8.575 8.575-1.4 1.425Z")

    /** 下一页（目录翻页）：Material Symbols `arrow_forward_ios`（与上同口径换算）。 */
    val ArrowForwardIos = pathIcon("m7.6 21.95-1.4-1.425 8.575-8.575-8.575-8.575 1.4-1.425 10 10L7.6 21.95Z")

    /** 导入：`add`（与字体面板的「本地导入」共用同一份路径）。 */
    val Import = AppIcons.Add

    /** 导出：`download`（编辑态把选中书写入用户选的目录）。 */
    val Export = AppIcons.Download

    /** 编辑（多选整理）：`layers`。 */
    val EditMode = pathIcon(
        "m11.99 18.54l-7.37-5.73L3 14.07l9 7l9-7l-1.63-1.27z" +
            "M12 16l7.36-5.73L21 9l-9-7l-9 7l1.63 1.27z",
    )

    // ---- 编辑态（多选） ----

    /** 全选：`select_all`。 */
    val SelectAll = pathIcon(
        "M7 17V7h10v10zm2-2h6V9H9zm-4 4v2q-.825 0-1.412-.587T3 19zm-2-2v-2h2v2zm0-4v-2h2v2z" +
            "m0-4V7h2v2zm2-4H3q0-.825.588-1.412T5 3zm2 16v-2h2v2zM7 5V3h2v2zm4 16v-2h2v2z" +
            "m0-16V3h2v2zm4 16v-2h2v2zm0-16V3h2v2zm4 16v-2h2q0 .825-.587 1.413T19 21" +
            "m0-4v-2h2v2zm0-4v-2h2v2zm0-4V7h2v2zm0-4V3q.825 0 1.413.588T21 5z",
    )

    /** 反选：以全选的选择框为底，外框上边和右边改成实线，内框上边和右边改成虚线。 */
    val Invert = pathIcon(
        "M3 3H21V21H19V5H3Z" + // 外框：上、右实线
            "M5 19V21q-.825 0-1.412-.587T3 19Z" + // 外框左下角
            "M3 17v-2h2v2zM3 13v-2h2v2zM3 9V7h2v2z" + // 外框左边虚线
            "M7 21v-2h2v2zM11 21v-2h2v2zM15 21v-2h2v2z" + // 外框下边虚线
            "M7 7H9V15H17V17H7Z" + // 内框：左、下实线
            "M11 7h2v2h-2zM15 7h2v2h-2z" + // 内框上边虚线
            "M15 11v2h2v-2z", // 内框右边虚线
    )

    /** 分类：`ad_group`（空心版）。 */
    val Group = pathIcon(
        "M8 16h12V6H8zm0 2q-.825 0-1.412-.587T6 16V4q0-.825.588-1.412T8 " +
            "2h12q.825 0 1.413.588T22 4v12q0 .825-.587 1.413T20 18zm-4 4q-.825 " +
            "0-1.412-.587T2 20V6h2v14h14v2zM8 4v12z"
    )

    /** 删除：`delete`（空心版，路径在通用图标库里单源）。 */
    val Delete = AppIcons.Delete

    // ---- 分类弹窗 ----

    /** 勾选框：`check_box`（框内带勾，Material 官方路径）。 */
    val CheckBox = pathIcon(
        "M10.6,16.2l7.05-7.05l-1.4-1.4L10.6,13.4L7.75,10.55l-1.4,1.4L10.6,16.2Z",
        "M5,21q-0.83,0-1.41-0.59T3,19V5Q3,4.17 3.59,3.59T5,3H19q0.83,0 1.41,0.59T21,5V19q0,0.82-0.59,1.41T19,21H5Zm0-2H19V5H5V19ZM5,5V19V5Z",
    )

    /** 空勾选框：`check_box_outline_blank`（从同一图标拆出的外框，和上面的勾同一家人）。 */
    val CheckBoxOutlineBlank = pathIcon(
        "M5,21q-0.83,0-1.41-0.59T3,19V5Q3,4.17 3.59,3.59T5,3H19q0.83,0 1.41,0.59T21,5V19q0,0.82-0.59,1.41T19,21H5Zm0-2H19V5H5V19ZM5,5V19V5Z",
    )

    /** 输入框里的取消：`close_small`。 */
    val CloseSmall = pathIcon(
        "M8.4,17L7,15.6L10.6,12L7,8.42l1.4-1.4l3.6,3.6l3.58-3.6l1.4,1.4L13.38,12l3.6,3.6L15.58,17L12,13.4L8.4,17Z",
    )

    /** 输入框里的保存：`check_small`。 */
    val CheckSmall = pathIcon("M10,16.4l-4-4L7.4,11L10,13.6L16.6,7L18,8.4l-8,8Z")

    /** 分类列表左滑改名：`edit`（项目根目录 SVG 官方路径）。 */
    val Edit = pathIcon(
        "M5,19H6.43L16.2,9.23L14.78,7.8L5,17.58V19ZM3,21V16.75L16.2,3.57q0.3-0.28 " +
            "0.66-0.43T17.63,3q0.4,0 0.78,0.15T19.05,3.6L20.43,5q0.3,0.27 0.44,0.65T21,6.4" +
            "q0,0.4-0.14,0.76T20.43,7.82L7.25,21H3ZM19,6.4L17.6,5L19,6.4Z" +
            "M15.48,8.52L14.78,7.8L16.2,9.23l-0.72-0.7Z",
    )
}
