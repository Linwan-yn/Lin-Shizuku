package moe.shizuku.privileged.api.ui.battery

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Calendar
import moe.shizuku.privileged.api.core.AppTriggerService
import moe.shizuku.privileged.api.core.BatterySample
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.ui.apps.AppsScreen
import moe.shizuku.privileged.api.ui.widget.GlassCard

/**
 * 电池页宿主：顶栏双子 Tab。
 *  - 电量概览：电量/充电状态/运行时长/温度、本机采样电量曲线、今日应用使用时长排行；
 *  - 优化管理：电池优化白名单全应用管理（[AppsScreen]，特权通道读写，原样嵌入）。
 */
@Composable
fun BatteryScreen() {
    var tab by remember { mutableIntStateOf(0) }
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        // 顶栏分段胶囊 Tab（与模块页同一套口径：浅色轨道 + 选中主题色胶囊）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SegmentTab(Modifier.weight(1f), "电量概览", tab == 0) { tab = 0 }
            SegmentTab(Modifier.weight(1f), "优化管理", tab == 1) { tab = 1 }
        }

        Spacer(modifier = Modifier.height(14.dp))

        when (tab) {
            0 -> BatteryOverviewTab(scrollState)
            else -> AppsScreen()
        }
    }
}

// ===================== 电量概览 =====================

/** 本机可读到的电池快照。 */
private data class BatteryInfo(
    val percent: Int,
    val status: Int,
    val plugged: Int,
    val temperatureC: Float?
)

/** 应用使用时长排行行（按前台使用时长，非系统耗电百分比——后者不对外开放）。 */
private data class UsageRow(val label: String, val pkg: String, val fgMs: Long, val icon: Drawable?)

private const val POLL_INTERVAL_MS = 5_000L
private const val MAX_SAMPLES = 200

/** 充电强调亮绿；放电沿用主题主色蓝；高耗电真橘黄。 */
private val ChargeGreen = Color(0xFF34C759)
private val DrainBlue = Color(0xFFA8C7FA)
private val HighDrainOrange = Color(0xFFFF9800)

/** 单采样窗口（5s）电量降幅达到该百分点即判为高耗电段。 */
private const val HIGH_DRAIN_DROP = 2f

private fun isCharging(info: BatteryInfo): Boolean =
    info.status == BatteryManager.BATTERY_STATUS_CHARGING ||
        info.status == BatteryManager.BATTERY_STATUS_FULL

@Composable
private fun BatteryOverviewTab(scrollState: androidx.compose.foundation.ScrollState) {
    val ctx = LocalContext.current
    var info by remember { mutableStateOf(readBattery(ctx)) }
    // 采样点持久化到 Prefs：切走页面 / 重进应用后历史曲线不丢，进入即回填续画。
    val samples = remember { mutableStateListOf<BatterySample>().apply { addAll(Prefs.batterySamples) } }
    var uptimeMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }

    // 前台可见期间轻量轮询：刷新快照并往曲线追加采样点；离开组合协程随 LaunchedEffect 取消，
    // 已追加的点已落盘，下次进入直接回填。
    LaunchedEffect(Unit) {
        while (true) {
            info = readBattery(ctx)
            uptimeMs = SystemClock.elapsedRealtime()
            if (info.percent in 0..100) {
                samples.add(BatterySample(System.currentTimeMillis(), info.percent.toFloat()))
                while (samples.size > MAX_SAMPLES) samples.removeAt(0)
                Prefs.batterySamples = samples.toList()
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(bottom = 72.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
    ) {
        // 大卡片：剩余电量 + 充电状态
        val charging = isCharging(info)
        val accent = if (charging) ChargeGreen else DrainBlue
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            "${info.percent}",
                            fontSize = 40.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "%",
                            fontSize = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (charging) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier
                                    .size(18.dp)
                                    .padding(end = 6.dp)
                            )
                        }
                        Text(
                            statusText(info),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = accent
                        )
                    }
                    Text(
                        if (info.plugged != 0) "已接电源 · 剩余电量 ${info.percent}%"
                        else "未接电源 · 剩余电量 ${info.percent}%",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (charging) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryFull,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(40.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 三小格：充电状态 / 运行时长 / 温度
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "充电状态",
                value = statusText(info)
            )
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "运行时长",
                value = formatElapsed(uptimeMs)
            )
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "温度",
                value = info.temperatureC?.let { "%.1f℃".format(it) } ?: "—"
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 电量曲线：本机打开面板期间采样记录
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.ShowChart,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(18.dp)
                        .padding(end = 8.dp)
                )
                Text("使用时长（电量曲线）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            BatteryCurveChart(samples, samples.firstOrNull()?.epoch ?: 0L)
            Spacer(modifier = Modifier.height(8.dp))
            // 图例：蓝=耗电，橘黄=高耗电，绿=充电；圆点/文字本色常显，当前状态实心高亮
            val highDrain = isHighDrain(samples)
            Row(verticalAlignment = Alignment.CenterVertically) {
                LegendDot(DrainBlue, active = !charging && !highDrain)
                Spacer(Modifier.width(6.dp))
                Text("耗电", fontSize = 12.sp, color = DrainBlue)
                Spacer(Modifier.width(16.dp))
                LegendDot(HighDrainOrange, active = !charging && highDrain)
                Spacer(Modifier.width(6.dp))
                Text("高耗电", fontSize = 12.sp, color = HighDrainOrange)
                Spacer(Modifier.width(16.dp))
                LegendDot(ChargeGreen, active = charging)
                Spacer(Modifier.width(6.dp))
                Text("充电", fontSize = 12.sp, color = ChargeGreen)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "固件不返回历史电量曲线；面板打开期间每 5 秒采样一次，最近 $MAX_SAMPLES 个点跨页面 / 重启保留，超过 24 小时自动清理。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        UsageRankingCard(ctx)
    }
}

@Composable
private fun MiniStat(modifier: Modifier = Modifier, title: String, value: String) {
    GlassCard(modifier = modifier) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                value,
                fontSize = if (value.length >= 8) 13.sp else 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

/** 应用使用时长排行：需「使用情况访问权限」；未授权给引导入口，不伪造耗电占比。 */
@Composable
private fun UsageRankingCard(ctx: Context) {
    val hasUsage = AppTriggerService.hasUsageAccess(ctx)
    var rows by remember { mutableStateOf<List<UsageRow>>(emptyList()) }

    LaunchedEffect(hasUsage) {
        rows = if (hasUsage) withContext(Dispatchers.Default) { loadUsageRows(ctx) } else emptyList()
    }

    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("应用使用时长（今日）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            Text(
                "按前台时长排序",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (!hasUsage) {
            Text(
                "需要「使用情况访问权限」才能统计各应用使用时长；系统级耗电占比不对外开放。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    runCatching { ctx.startActivity(AppTriggerService.usageAccessSettingsIntent(ctx)) }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("前往授权使用情况访问") }
            return@GlassCard
        }

        if (rows.isEmpty()) {
            Text(
                "今日暂无前台使用记录",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@GlassCard
        }

        val total = rows.sumOf { it.fgMs }.coerceAtLeast(1L)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { row ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center
                    ) {
                        val bitmap = row.icon?.toFixedBitmap(96)
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(28.dp)
                            )
                        } else {
                            Text(
                                row.label.firstOrNull()?.toString() ?: "?",
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(row.label, fontSize = 14.sp, maxLines = 1, fontWeight = FontWeight.Medium)
                        Text(row.pkg, fontSize = 11.sp, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        formatDuration(row.fgMs),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // 时长占比细条
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(row.fgMs.toFloat() / total.toFloat().coerceAtLeast(1f))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
}

// ===================== 数据读取与工具 =====================

private fun readBattery(ctx: Context): BatteryInfo {
    var percent = -1
    var status = BatteryManager.BATTERY_STATUS_UNKNOWN
    var plugged = 0
    var temperatureC: Float? = null
    runCatching {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        intent?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                percent = (level * 100f / scale).toInt().coerceIn(0, 100)
            }
            status = it.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            plugged = it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val t = it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (t != Int.MIN_VALUE) temperatureC = t / 10f
        }
    }
    return BatteryInfo(percent, status, plugged, temperatureC)
}

private fun statusText(info: BatteryInfo): String = when (info.status) {
    BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
    BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
    BatteryManager.BATTERY_STATUS_FULL -> "已充满"
    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
    else -> if (info.plugged != 0) "已接电源" else "未知"
}

private fun loadUsageRows(ctx: Context): List<UsageRow> {
    val pm = ctx.packageManager
    val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val start = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val stats = runCatching {
        um.queryUsageStats(UsageStatsManager.INTERVAL_BEST, start, System.currentTimeMillis())
    }.getOrNull() ?: return emptyList()
    return stats.filter { it.totalTimeInForeground > 0 }
        .sortedByDescending { it.totalTimeInForeground }
        .take(8)
        .map { us ->
            val appInfo = runCatching { pm.getApplicationInfo(us.packageName, 0) }.getOrNull()
            val label = runCatching { appInfo?.loadLabel(pm)?.toString() }.getOrNull() ?: us.packageName
            val icon = runCatching { appInfo?.loadIcon(pm) }.getOrNull()
            UsageRow(label, us.packageName, us.totalTimeInForeground, icon)
        }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = (ms / 1_000).coerceAtLeast(0L)
    val h = totalSec / 3_600
    val m = (totalSec % 3_600) / 60
    val s = totalSec % 60
    return "%d:%02d:%02d".format(h, m, s)
}

private fun formatDuration(ms: Long): String {
    val h = ms / 3_600_000
    val m = (ms % 3_600_000) / 60_000
    return when {
        h > 0 -> "%d时%02d分".format(h, m)
        m > 0 -> "%d分".format(m)
        else -> "1分钟以内"
    }
}

/** 应用图标 Drawable 转 Bitmap：固有尺寸为 0 时回退固定尺寸；失败返回 null。 */
private fun Drawable.toFixedBitmap(sizePx: Int): Bitmap? {
    return runCatching {
        val width = if (intrinsicWidth > 0) intrinsicWidth else sizePx
        val height = if (intrinsicHeight > 0) intrinsicHeight else sizePx
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        setBounds(0, 0, width, height)
        draw(canvas)
        bitmap
    }.getOrNull()
}

/** 分段 Tab 项（与模块页同口径：选中主题色胶囊 + 加粗主题色文字）。 */
@Composable
private fun SegmentTab(
    modifier: Modifier = Modifier,
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                else androidx.compose.ui.graphics.Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.sp,
            maxLines = 1,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 图例圆点：当前状态高亮，另一项降透明。 */
@Composable
private fun LegendDot(color: Color, active: Boolean) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (active) color else color.copy(alpha = 0.55f))
    )
}

private fun startLabel(epoch: Long): String {
    if (epoch == 0L) return "—"
    val cal = Calendar.getInstance().apply { timeInMillis = epoch }
    return "%02d:%02d".format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
}

/** 单段电量趋势配色：回升=充电亮绿，降幅超阈值=高耗电橘黄，其余=普通耗电蓝。 */
private fun segmentColor(prev: Float, cur: Float): Color = when {
    cur > prev -> ChargeGreen
    prev - cur >= HIGH_DRAIN_DROP -> HighDrainOrange
    else -> DrainBlue
}

/** 最近一个采样窗口是否高耗电（末段降幅达到阈值）。 */
private fun isHighDrain(samples: List<BatterySample>): Boolean {
    if (samples.size < 2) return false
    return samples[samples.size - 2].percent - samples.last().percent >= HIGH_DRAIN_DROP
}

/** 电量曲线：纵轴按采样区间自适应放大，逐段按充电/普通耗电/高耗电着色。 */
@Composable
private fun BatteryCurveChart(samples: List<BatterySample>, startEpoch: Long) {
    val gridColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f)
    // 自适应纵轴区间：电量集中高位（如 90~100）时放大窗口，避免小降幅被压成一条水平直线。
    val (lo, hi) = if (samples.isEmpty()) {
        0f to 100f
    } else {
        var mn = samples[0].percent
        var mx = samples[0].percent
        for (v in samples) {
            if (v.percent < mn) mn = v.percent
            if (v.percent > mx) mx = v.percent
        }
        val pad = if (mx - mn > 0f) (mx - mn) * 0.2f else 5f
        var lo = (mn - pad).coerceIn(0f, 100f)
        var hi = (mx + pad).coerceIn(0f, 100f)
        if (hi - lo < 10f) {
            val mid = (lo + hi) / 2f
            lo = (mid - 5f).coerceIn(0f, 100f)
            hi = lo + 10f
            if (hi > 100f) { hi = 100f; lo = 90f }
        }
        lo to hi
    }
    val ticks = listOf(0f, 0.25f, 0.5f, 0.75f, 1f).map { lo + (hi - lo) * it }
    Row {
        // 纵轴百分比刻度（按自适应区间自上而下）
        Column(
            modifier = Modifier
                .width(34.dp)
                .height(140.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            ticks.sortedDescending().forEach { v ->
                Text("${v.toInt()}%", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Canvas(modifier = Modifier.weight(1f).height(140.dp)) {
            val w = size.width
            val h = size.height
            val span = if (hi - lo <= 0.01f) 1f else hi - lo
            fun yOf(v: Float): Float =
                h - ((v.coerceIn(lo, hi) - lo) / span) * h
            // 横向网格线（自适应区间五档）
            ticks.forEach { v ->
                drawLine(gridColor, Offset(0f, yOf(v)), Offset(w, yOf(v)), strokeWidth = 1.dp.toPx())
            }
            if (samples.isEmpty()) {
                drawLine(
                    DrainBlue.copy(alpha = 0.3f),
                    Offset(0f, h * 0.5f),
                    Offset(w, h * 0.5f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                return@Canvas
            }
            if (samples.size < 2) {
                val y = yOf(samples.last().percent)
                drawLine(
                    DrainBlue.copy(alpha = 0.4f),
                    Offset(0f, y),
                    Offset(w, y),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(DrainBlue, radius = 4.dp.toPx(), center = Offset(w, y))
                return@Canvas
            }
            val stepX = w / (samples.size - 1)
            // 逐段着色：回升绿 / 高耗电橘黄 / 普通耗电蓝
            for (i in 1 until samples.size) {
                val x1 = (i - 1) * stepX
                val y1 = yOf(samples[i - 1].percent)
                val x2 = i * stepX
                val y2 = yOf(samples[i].percent)
                drawLine(
                    segmentColor(samples[i - 1].percent, samples[i].percent),
                    Offset(x1, y1),
                    Offset(x2, y2),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
            val lastY = yOf(samples.last().percent)
            drawCircle(segmentColor(samples[samples.size - 2].percent, samples.last().percent), radius = 4.dp.toPx(), center = Offset(w, lastY))
        }
    }
    // 横轴起止时间
    Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(
            startLabel(startEpoch),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text("现在", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
