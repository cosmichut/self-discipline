package io.github.cosmichut

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process

/**
 * 前台应用真值检测（可选增强）。
 *
 * 背景：无障碍事件在折叠屏分屏/悬浮窗/手势切换等场景下会缺失或只携带
 * 系统窗口信息，前台归属可能失联（限额悬浮层被"绕过"、计时漏计）。
 * "使用情况访问"权限（PACKAGE_USAGE_STATS）允许查询系统使用事件，
 * 从 ACTIVITY_RESUMED 事件推断真实前台应用——这是同类限额应用的标准做法。
 *
 * 隐私边界：仅在本机查询"哪个应用在前台"这一事件，不读取屏幕内容，
 * 无网络权限，数据不可能离开设备。未授权时所有功能退回无障碍事件驱动。
 */
object UsageTracker {

    /** 用户是否已在系统设置中授予"使用情况访问"权限 */
    fun hasPermission(ctx: Context): Boolean {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            ctx.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * 前台探测结果。
     * @param pkg 最后一次 ACTIVITY_RESUMED 的包名；null = 前台应用已退到后台
     *            且尚无新的前台（此时调用方应清空缓存而非沿用旧值）
     * @param ts  该事件的时间戳
     */
    data class FgProbe(val pkg: String?, val ts: Long)

    /**
     * 增量扫描使用事件流，返回窗口内最新的事件判定。
     *
     * 注意：resume 事件只在应用切换时产生，应用长时间停留前台不再有新事件，
     * 因此调用方必须跨轮询缓存结果（见 LockAccessibilityService.statsFg）。
     */
    fun latestEvent(ctx: Context, since: Long, until: Long): FgProbe? {
        if (!hasPermission(ctx)) return null
        return try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val events = usm.queryEvents(since, until)
            val e = UsageEvents.Event()
            var resume: Pair<String, Long>? = null
            var pause: Pair<String, Long>? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                // ACTIVITY_RESUMED/PAUSED 与已废弃的 MOVE_TO_FOREGROUND/BACKGROUND
                // 同值(1/2)，用旧常量兼容 API 24-28
                when (e.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND ->
                        if (resume == null || e.timeStamp >= resume.second) {
                            resume = e.packageName to e.timeStamp
                        }
                    UsageEvents.Event.MOVE_TO_BACKGROUND ->
                        if (pause == null || e.timeStamp >= pause.second) {
                            pause = e.packageName to e.timeStamp
                        }
                }
            }
            when {
                resume == null -> null   // 窗口内无事件
                pause != null && pause.second > resume.second -> FgProbe(null, pause.second)
                else -> FgProbe(resume.first, resume.second)
            }
        } catch (_: Exception) {
            null
        }
    }
}
