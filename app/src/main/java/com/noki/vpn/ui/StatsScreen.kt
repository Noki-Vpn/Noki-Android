package com.noki.vpn.ui

import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noki.vpn.AppUiState
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DailyStats
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlinx.coroutines.delay

private val StatsBgBase = NokiBgBase
private val StatsTextPrimary = NokiTextPrimary
private val StatsTextSecondary = NokiTextSecondary
private val StatsAccent = NokiAccentPrimary
private val StatsNoFontPaddingTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

internal enum class StatsPeriod {
    TODAY,
    WEEK,
    MONTH,
    YEAR,
}

@Composable
fun StatsScreen(
    state: AppUiState,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    onRefreshStats: () -> Unit = {},
) {
    val language = state.personalizationSettings.language
    var selectedPeriod by rememberSaveable { androidx.compose.runtime.mutableStateOf(StatsPeriod.WEEK) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val refresh by rememberUpdatedState(onRefreshStats)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(60_000L)
            }
        }
    }

    CompositionLocalProvider(LocalTextStyle provides StatsNoFontPaddingTextStyle) {
        BoxWithConstraints(Modifier.fillMaxSize().then(if (showBackground) Modifier.background(StatsBgBase) else Modifier)) {
            val metrics = primaryMetrics(maxWidth)
            if (showBackground) HomeBackground(liveGlassEnabled)
            Column(
                Modifier.align(Alignment.TopCenter).width(if (isTelevision) maxWidth else metrics.contentWidth).fillMaxHeight().statusBarsPadding()
                    .verticalScroll(rememberScrollState()).navigationBarsPadding()
                    .padding(top = 8.dp, bottom = metrics.bottomNavigationSpace + 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                NokiHeader(tr(language, "Статистика", "Statistics"))
                StatsDateCard(state, selectedPeriod) {
                    StatsPeriodSelector(selectedPeriod, language, liveGlassEnabled) { selectedPeriod = it }
                }
            }
        }
    }
}

@Composable
private fun StatsPeriodSelector(
    selectedPeriod: StatsPeriod,
    language: AppLanguage,
    liveGlassEnabled: Boolean,
    onPeriodChanged: (StatsPeriod) -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(if (isTelevision) 412.dp else LocalConfiguration.current.screenWidthDp.dp)
    val periods = listOf(
        StatsPeriod.TODAY,
        StatsPeriod.WEEK,
        StatsPeriod.MONTH,
        StatsPeriod.YEAR,
    )
    GlassSegmentedControl(
        labelFontSize = metrics.sp(14f),
        labelLineHeight = metrics.sp(17f),
        capsulePadding = metrics.dp(5f),
        labels = listOf(
            tr(language, "Сегодня", "Today"),
            tr(language, "Неделя", "Week"),
            tr(language, "Месяц", "Month"),
            tr(language, "Год", "Year"),
        ),
        selectedIndex = periods.indexOf(selectedPeriod).coerceAtLeast(0),
        onSelectedIndexChanged = { index -> onPeriodChanged(periods[index.coerceIn(periods.indices)]) },
        modifier = Modifier.fillMaxWidth(),
        containerHeight = metrics.dp(48f).coerceIn(48.dp, 60.dp),
        activeBlur = 0.dp,
        lensRefractionHeight = metrics.dp(8f),
        lensRefractionAmount = metrics.dp(6f),
        chromaticAberration = false,
        depthEffectEnabled = true,
        maxPressedScaleX = 1.1f,
        liveGlassEnabled = liveGlassEnabled,
    )
}

@Composable
private fun StatsDateCard(
    state: AppUiState,
    period: StatsPeriod,
    selector: @Composable () -> Unit,
) {
    val language = state.personalizationSettings.language
    val today = LocalDate.now()
    val aggregate = remember(state.dailyStats, period, today, language) {
        aggregateDailyStats(state.dailyStats, period, today, language)
    }
    val trafficLabel = formatStatsBytes(aggregate.totalBytes, language)
    val avgPing = aggregate.averagePingLabel()
    val sessionsLabel = aggregate.sessions.toString()
    val onlineLabel = formatStatsDuration(aggregate.onlineSeconds, language)

    @Composable fun Summary() {
        NokiPanel() {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(tr(language, "Сводка использования", "Usage summary"), color = StatsTextSecondary, fontSize = 15.sp)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(trafficLabel, Modifier.weight(1f), color = StatsTextPrimary, fontSize = 30.sp,
                        fontWeight = FontWeight.Medium)
                    Text(statsPeriodLabel(period, language), color = StatsTextSecondary, fontSize = 13.sp)
                }
                HorizontalDivider(color = NokiStroke)
                StatsUsageChart(period, aggregate.bars, language, today)
            }
        }
    }
    @Composable fun Readings() {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatsMetricCard(tr(language, "Трафик", "Traffic"), trafficLabel, Modifier.weight(1f))
            StatsMetricCard(tr(language, "Сессии", "Sessions"), sessionsLabel, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatsMetricCard(tr(language, "Средний пинг", "Average ping"), avgPing, Modifier.weight(1f))
            StatsMetricCard(tr(language, "Онлайн", "Online"), onlineLabel, Modifier.weight(1f))
        }
    }
    if (isTelevision) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(Modifier.width(304.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                selector()
                Readings()
            }
            Column(Modifier.weight(1f)) { Summary() }
        }
    } else {
        selector()
        Summary()
        Readings()
    }
}

@Composable
private fun StatsMetricCard(title: String, value: String, modifier: Modifier) {
    NokiPanel(modifier) {
        Column(Modifier.fillMaxWidth().heightIn(min = if (isTelevision) 114.dp else 89.dp).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
            Text(title, color = StatsTextSecondary, fontSize = 13.sp)
            Text(value, color = StatsTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun StatsUsageChart(
    period: StatsPeriod,
    bars: List<StatsChartBar>,
    language: AppLanguage,
    today: LocalDate,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val maxValue = bars.maxOf { it.bytes }.coerceAtLeast(1L)
    var selectedBar by remember(period, bars) { mutableStateOf<StatsChartBar?>(null) }
    val dense = period == StatsPeriod.MONTH || period == StatsPeriod.YEAR
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(statsChartTitle(period, language), Modifier.weight(1f), color = StatsTextPrimary, fontSize = 14.sp)
        if (dense) selectedBar?.let {
            val label = if (period == StatsPeriod.MONTH) {
                val locale = if (language == AppLanguage.RU) Locale.forLanguageTag("ru") else Locale.ENGLISH
                val month = today.month.getDisplayName(java.time.format.TextStyle.SHORT, locale)
                tr(language, "${it.label} $month", "$month ${it.label}")
            } else it.label
            Text("$label · ${formatStatsBytes(it.bytes, language)}", color = StatsAccent, fontSize = 12.sp)
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth().height(if (isTelevision) 148.dp else metrics.dp(165f).coerceIn(135.dp, 191.dp))) {
        val compactYear = period == StatsPeriod.YEAR && maxWidth < metrics.dp(316f)
        val plotHeight = maxHeight - metrics.dp(15f) - 8.dp - if (dense) 4.dp else 20.dp
        Row(Modifier.fillMaxSize()) {
            bars.forEachIndexed { index, bar ->
                val value = formatStatsBytes(bar.bytes, language)
                val chosen = selectedBar == bar
                val active = chosen || (selectedBar == null && bar.current)
                val normalized = (bar.bytes.toFloat() / maxValue).coerceIn(0f, 1f)
                Column(
                    Modifier.weight(1f).fillMaxHeight()
                        .semantics {
                            contentDescription = "${bar.label}: $value"
                            selected = chosen
                        }
                        .nokiFocus().clickable(interactionSource = null, indication = null) {
                            selectedBar = if (chosen) null else bar
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.BottomCenter) {
                        val barHeight = (plotHeight * normalized).coerceAtLeast(5.dp)
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (!dense && (chosen || period == StatsPeriod.TODAY)) {
                                Text(value, Modifier.wrapContentWidth(unbounded = true).padding(bottom = 4.dp),
                                    color = if (active) StatsAccent else StatsTextPrimary,
                                    fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1)
                            }
                            Box(Modifier.widthIn(max = 60.dp).fillMaxWidth(.56f).height(barHeight)
                                .background(if (active) StatsAccent else StatsAccent.copy(alpha = .30f),
                                    RoundedCornerShape(8.dp)))
                        }
                    }
                    val axisLabel = when {
                        period == StatsPeriod.MONTH && index != 0 && (index + 1) % 5 != 0 -> ""
                        compactYear -> bar.label.take(1)
                        else -> bar.label
                    }
                    StatsText(text = axisLabel,
                        modifier = Modifier.wrapContentWidth(unbounded = true),
                        fontSize = if (dense) 10f else 12f, lineHeight = 15f,
                        color = if (chosen) StatsAccent else StatsTextSecondary, textAlign = TextAlign.Center,
                        maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun StatsText(
    text: String,
    fontSize: Float,
    lineHeight: Float,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Normal,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    Text(
        text = text,
        color = color,
        fontFamily = ManropeFontFamily,
        fontSize = metrics.sp(fontSize),
        lineHeight = metrics.sp(lineHeight),
        fontWeight = fontWeight,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

internal data class StatsAggregate(
    val bars: List<StatsChartBar>,
    val onlineSeconds: Long,
    val sessions: Int,
    val pingSumMs: Long,
    val pingSamples: Int,
) {
    val totalBytes: Long = bars.sumOf { it.bytes }

    fun averagePingLabel(): String {
        if (pingSamples <= 0) return "--"
        return "${(pingSumMs / pingSamples).coerceAtLeast(0L)} ms"
    }
}

internal data class StatsChartBar(
    val label: String,
    val bytes: Long,
    val current: Boolean,
)

private fun statsPeriodLabel(period: StatsPeriod, language: AppLanguage): String = when (period) {
    StatsPeriod.TODAY -> tr(language, "За сегодня", "Today")
    StatsPeriod.WEEK -> tr(language, "За неделю", "This week")
    StatsPeriod.MONTH -> tr(language, "За месяц", "This month")
    StatsPeriod.YEAR -> tr(language, "За год", "This year")
}

private fun statsChartTitle(period: StatsPeriod, language: AppLanguage): String = when (period) {
    StatsPeriod.TODAY -> tr(language, "Трафик за сегодня", "Traffic today")
    StatsPeriod.WEEK -> tr(language, "Трафик за неделю", "Weekly traffic")
    StatsPeriod.MONTH -> tr(language, "Трафик за месяц", "Monthly traffic")
    StatsPeriod.YEAR -> tr(language, "Трафик за год", "Yearly traffic")
}

internal fun aggregateDailyStats(
    stats: List<DailyStats>,
    period: StatsPeriod,
    today: LocalDate,
    language: AppLanguage,
): StatsAggregate {
    val start = when (period) {
        StatsPeriod.TODAY -> today
        StatsPeriod.WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        StatsPeriod.MONTH -> today.withDayOfMonth(1)
        StatsPeriod.YEAR -> today.withDayOfYear(1)
    }
    val labels = when (period) {
        StatsPeriod.TODAY -> listOf(tr(language, "Загрузка", "Download"), tr(language, "Отдача", "Upload"))
        StatsPeriod.WEEK -> DayOfWeek.values().map { weekdayLabel(it, language) }
        StatsPeriod.MONTH -> (1..today.lengthOfMonth()).map { it.toString() }
        StatsPeriod.YEAR -> if (language == AppLanguage.RU)
            listOf("Янв", "Фев", "Мар", "Апр", "Май", "Июн", "Июл", "Авг", "Сен", "Окт", "Ноя", "Дек")
        else listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    }
    fun index(date: LocalDate): Int = when (period) {
        StatsPeriod.TODAY -> 0
        StatsPeriod.WEEK -> date.dayOfWeek.value - 1
        StatsPeriod.MONTH -> date.dayOfMonth - 1
        StatsPeriod.YEAR -> date.monthValue - 1
    }
    val bytes = LongArray(labels.size)
    var online = 0L
    var sessions = 0
    var pingSum = 0L
    var samples = 0
    for (day in stats) {
        val date = parseDailyStatsDate(day) ?: continue
        if (date < start || date > today) continue
        // The repository stores daily totals, so today's only real breakdown is by direction.
        if (period == StatsPeriod.TODAY) {
            bytes[0] += day.rxBytes.coerceAtLeast(0L)
            bytes[1] += day.txBytes.coerceAtLeast(0L)
        } else {
            bytes[index(date)] += day.totalBytes
        }
        online += day.onlineSeconds
        sessions += day.sessions
        pingSum += day.pingSumMs
        samples += day.pingSamples
    }
    val current = index(today)
    val bars = labels.mapIndexed { i, label -> StatsChartBar(label, bytes[i], i == current) }
    return StatsAggregate(bars, online, sessions, pingSum, samples)
}

private fun weekdayLabel(dayOfWeek: DayOfWeek, language: AppLanguage): String {
    if (language == AppLanguage.EN) {
        return when (dayOfWeek) {
            DayOfWeek.MONDAY -> "Mon"
            DayOfWeek.TUESDAY -> "Tue"
            DayOfWeek.WEDNESDAY -> "Wed"
            DayOfWeek.THURSDAY -> "Thu"
            DayOfWeek.FRIDAY -> "Fri"
            DayOfWeek.SATURDAY -> "Sat"
            DayOfWeek.SUNDAY -> "Sun"
        }
    }
    return when (dayOfWeek) {
        DayOfWeek.MONDAY -> "Пн"
        DayOfWeek.TUESDAY -> "Вт"
        DayOfWeek.WEDNESDAY -> "Ср"
        DayOfWeek.THURSDAY -> "Чт"
        DayOfWeek.FRIDAY -> "Пт"
        DayOfWeek.SATURDAY -> "Сб"
        DayOfWeek.SUNDAY -> "Вс"
    }
}

private fun parseDailyStatsDate(stats: DailyStats): LocalDate? {
    return runCatching { LocalDate.parse(stats.date) }.getOrNull()
}

private fun formatStatsBytes(bytes: Long, language: AppLanguage): String =
    com.noki.vpn.data.TrafficFormat.bytes(bytes, language).label

fun formatStatsDuration(seconds: Long, language: AppLanguage): String {
    val totalSeconds = seconds.coerceAtLeast(0L)
    val totalMinutes = totalSeconds / 60L
    val totalHours = totalMinutes / 60L
    val secondsPart = totalSeconds % 60L
    val minutesPart = totalMinutes % 60L
    val totalDays = totalHours / 24L
    if (totalDays >= 30L) {
        val months = (totalDays / 30L).coerceAtLeast(1L)
        return if (language == AppLanguage.RU) "$months мес." else "$months mo"
    }
    if (totalDays >= 1L) {
        return if (language == AppLanguage.RU) "$totalDays д." else "$totalDays d"
    }
    if (totalHours >= 1L) {
        return "%02d:%02d".format(Locale.US, totalHours, minutesPart)
    }
    return "%02d:%02d".format(Locale.US, minutesPart, secondsPart)
}
