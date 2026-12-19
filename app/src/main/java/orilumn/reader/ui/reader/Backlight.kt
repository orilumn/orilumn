package orilumn.reader.ui.reader

import orilumn.reader.data.settings.ReaderSettings

/**
 * 物理背光判定：哪些设置变更该动窗口 screenBrightness、该写多少。
 *
 * 「无重排」提交（批注偏好：上次类别 / 线型 / 默认色槽等）与亮度设置走同一条提交回调，
 * 但它们与背光无关：若每次都重写 window.screenBrightness，会拿 Settings.System 的一次性
 * 读数覆盖系统自动亮度的当前结果，屏幕突然变亮。
 */

/** 物理背光需要重算的字段：跟随系统开关 / 偏移 / 自定义亮度。 */
internal fun backlightChanged(prev: ReaderSettings, next: ReaderSettings): Boolean =
    prev.brightnessFollowSystem != next.brightnessFollowSystem ||
        prev.brightnessOffset != next.brightnessOffset ||
        (!next.brightnessFollowSystem && prev.brightness != next.brightness)

/**
 * 窗口该写的目标亮度百分比（0..100）；null = 交回系统自动亮度（不钉窗口）。
 *
 * 跟随系统且偏移为 0 必须交回：Settings.System 的一次性读数与当前自适应结果不一致，
 * 钉死窗口后环境变暗屏幕仍卡在旧亮度。
 */
internal fun backlightTargetPercent(s: ReaderSettings, systemPercent: Float): Float? =
    if (s.brightnessFollowSystem) {
        if (s.brightnessOffset == 0) {
            null
        } else {
            (systemPercent + s.brightnessOffset).coerceIn(0f, 100f)
        }
    } else {
        s.brightness.coerceIn(0, 100).toFloat()
    }