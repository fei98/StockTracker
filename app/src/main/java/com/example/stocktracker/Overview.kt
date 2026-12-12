package com.example.stocktracker

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Calendar

/** Overview metrics in display order. */
enum class OverviewTab(val label: String) {
    FLOAT("浮盈"),
    COST("成本"),
    TRIGGERED("已触发"),
    REALIZED("已实现"),
    TRADES("交易"),
    VALUE("市值"),
    SHARES("股数")
}

// The view model uses null for the weekly trend panel.
internal val overviewTabs: List<OverviewTab?> = OverviewTab.entries + listOf(null)

/** Clickable rows retain the source account index through filtering and sorting. */
data class OverviewEntry(val name: String, val value: Double, val accountIndex: Int? = null)

/** 按口径聚合各股票数据（纯函数，可单测） */
fun overviewEntries(accounts: List<StockAccount>, tab: OverviewTab): List<OverviewEntry> = when (tab) {
    OverviewTab.FLOAT -> accounts.mapIndexed { index, account ->
        OverviewEntry(account.stock.name, account.floatingPnlFee, index)
    }
    OverviewTab.COST -> accounts.mapIndexedNotNull { index, account ->
        if (account.totalQty > 0) OverviewEntry(account.stock.name, account.totalCost, index) else null
    }
    OverviewTab.VALUE -> accounts.map { OverviewEntry(it.stock.name, it.marketValue) }
    OverviewTab.REALIZED -> accounts.map { OverviewEntry(it.stock.name, it.realizedPnlFee) }
    OverviewTab.SHARES -> accounts.map { OverviewEntry(it.stock.name, it.totalQty.toDouble()) }
    OverviewTab.TRADES, OverviewTab.TRIGGERED -> emptyList()
}

/** 全部股票交易记录合并，按时间倒序（最新在前），每项 (股票, 交易) */
fun allTradesSorted(accounts: List<StockAccount>): List<Pair<Stock, TradeRecord>> =
    accounts.flatMap { acc -> acc.trades.map { acc.stock to it } }
        .sortedByDescending { it.second.time }

private data class RealizedCashflow(val time: Long, val amount: Double)

/** Keep corporate cash income separate from actual buy and sell records. */
private fun realizedCashflows(account: StockAccount): List<RealizedCashflow> =
    account.trades.filter { it.type == TradeType.SELL }.map { RealizedCashflow(it.time, it.netProfit) } +
        account.planAdjustments.map { RealizedCashflow(it.time, it.input.netCash) }

private fun accountingTimes(account: StockAccount): List<Long> =
    account.trades.map { it.time } + account.planAdjustments.map { it.time }

/**
 * 浮盈为正时是否可卖的提示（T+1 冻结角度）：
 * - 全部可卖 → null（不标记）
 * - 部分可卖 → "部分可卖"
 * - 都不可卖 → "不可卖"
 * - 无持仓 → null
 */
fun sellableNote(acc: StockAccount): String? {
    val total = acc.totalQty
    if (total <= 0) return null
    val sellable = acc.sellableQty
    return when {
        sellable >= total -> null
        sellable <= 0 -> "不可卖"
        else -> "部分可卖"
    }
}

/** 已实现盈亏的统计时间段 */
sealed interface RealizedRange {
    object ThisMonth : RealizedRange
    data class Month(val year: Int, val month: Int) : RealizedRange
    data class Day(val dateMillis: Long) : RealizedRange
    data class Year(val year: Int) : RealizedRange
}

internal enum class RealizedGranularity { DAY, MONTH, YEAR }

internal fun latestWeekday(today: LocalDate): LocalDate = when (today.dayOfWeek) {
    DayOfWeek.SATURDAY -> today.minusDays(1)
    DayOfWeek.SUNDAY -> today.minusDays(2)
    else -> today
}

/** Unset periods follow the local date until the user makes an explicit choice. */
internal data class RealizedSelection(
    val granularity: RealizedGranularity = RealizedGranularity.DAY,
    val day: LocalDate? = null,
    val calendarMonth: YearMonth? = null,
    val month: RealizedRange.Month? = null,
    val year: RealizedRange.Year? = null
) {
    fun selectedDay(today: LocalDate) = day ?: latestWeekday(today)

    fun selectDay(date: LocalDate) = copy(day = date, calendarMonth = YearMonth.from(date))

    fun range(today: LocalDate): RealizedRange = when (granularity) {
        RealizedGranularity.DAY -> RealizedRange.Day(
            selectedDay(today).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        )
        RealizedGranularity.MONTH -> month ?: RealizedRange.ThisMonth
        RealizedGranularity.YEAR -> year ?: RealizedRange.Year(today.year)
    }
}

/** Monday-to-Friday rows with blanks outside the visible dates. */
internal fun realizedCalendarWeeks(month: YearMonth, today: LocalDate): List<List<LocalDate?>> {
    val cells = buildList<LocalDate?> {
        for (day in 1..month.lengthOfMonth()) {
            val date = month.atDay(day)
            if (date > today) break
            if (date.dayOfWeek.value > 5) continue
            if (isEmpty()) repeat(date.dayOfWeek.value - 1) { add(null) }
            add(date)
        }
        while (size % 5 != 0) add(null)
    }
    return cells.chunked(5)
}

/** 该时间段对应的 [开始毫秒, 结束毫秒)（与 isSameDay 同用默认时区，纯函数可单测） */
fun realizedRangeBounds(range: RealizedRange, now: Long = System.currentTimeMillis()): Pair<Long, Long> = when (range) {
    is RealizedRange.ThisMonth -> {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        start to cal.timeInMillis
    }
    is RealizedRange.Month -> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.YEAR, range.year)
        cal.set(Calendar.MONTH, range.month - 1)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        start to cal.timeInMillis
    }
    is RealizedRange.Day -> {
        val cal = Calendar.getInstance().apply { timeInMillis = range.dateMillis }
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_MONTH, 1)
        start to cal.timeInMillis
    }
    is RealizedRange.Year -> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.YEAR, range.year)
        cal.set(Calendar.MONTH, Calendar.JANUARY)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.YEAR, 1)
        start to cal.timeInMillis
    }
}

/** 时间段的中文标题（紧凑格式；纯函数，可单测） */
fun realizedRangeLabel(range: RealizedRange, now: Long = System.currentTimeMillis()): String = when (range) {
    is RealizedRange.ThisMonth -> "本月"
    is RealizedRange.Month -> "${range.year}年${range.month}月"
    is RealizedRange.Day -> {
        val cal = Calendar.getInstance().apply { timeInMillis = range.dateMillis }
        val nowCal = Calendar.getInstance().apply { timeInMillis = now }
        val sameDay = cal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
            cal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) "今日"
        else "%04d-%02d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }
    is RealizedRange.Year -> {
        val nowCal = Calendar.getInstance().apply { timeInMillis = now }
        if (range.year == nowCal.get(Calendar.YEAR)) "今年" else "${range.year}年"
    }
}

/** Aggregate realized sales and actual corporate cash flows inside the requested interval. */
fun realizedEntriesInRange(accounts: List<StockAccount>, range: RealizedRange, now: Long = System.currentTimeMillis()): List<OverviewEntry> {
    val (from, to) = realizedRangeBounds(range, now)
    return accounts.map { acc ->
        val realized = realizedCashflows(acc).filter { it.time in from until to }.sumOf { it.amount }
        OverviewEntry(acc.stock.name, realized)
    }
}

/** 某年某月的天数（纯函数，可单测；Calendar 已处理闰年） */
fun daysInMonth(year: Int, month: Int): Int {
    val cal = Calendar.getInstance()
    cal.set(Calendar.YEAR, year)
    cal.set(Calendar.MONTH, month - 1)
    cal.set(Calendar.DAY_OF_MONTH, 1)
    return cal.getActualMaximum(Calendar.DAY_OF_MONTH)
}

/** Return each day's realized sale profit plus actual corporate cash income. */
fun realizedDayTotalsInMonth(accounts: List<StockAccount>, year: Int, month: Int): List<Double> {
    val n = daysInMonth(year, month)
    val totals = DoubleArray(n)
    accounts.forEach { acc ->
        realizedCashflows(acc).forEach { flow ->
            val cal = Calendar.getInstance().apply { timeInMillis = flow.time }
            if (cal.get(Calendar.YEAR) == year && cal.get(Calendar.MONTH) + 1 == month) {
                totals[cal.get(Calendar.DAY_OF_MONTH) - 1] += flow.amount
            }
        }
    }
    return totals.toList()
}

/**
 * 从数据最老月份到当前月的连续月份收益，倒序（最新在前），每项 (年, 月, 已实现总收益)。
 * 无交易数据时只含当前月；数据早于 2000 年时截到 2000 年（纯函数，可单测）。
 */
fun realizedMonthTotals(accounts: List<StockAccount>, now: Long = System.currentTimeMillis()): List<Triple<Int, Int, Double>> {
    val nowCal = Calendar.getInstance().apply { timeInMillis = now }
    val curY = nowCal.get(Calendar.YEAR)
    val curM = nowCal.get(Calendar.MONTH) + 1
    var oldestY = curY
    var oldestM = curM
    accounts.forEach { acc ->
        accountingTimes(acc).forEach { time ->
            val cal = Calendar.getInstance().apply { timeInMillis = time }
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH) + 1
            if (y < oldestY || (y == oldestY && m < oldestM)) {
                oldestY = y
                oldestM = m
            }
        }
    }
    if (oldestY < 2000) oldestY = 2000
    val result = mutableListOf<Triple<Int, Int, Double>>()
    var y = curY
    var m = curM
    while (y > oldestY || (y == oldestY && m >= oldestM)) {
        val total = accounts.sumOf { acc ->
            realizedCashflows(acc).filter { dayOf(it.time) == (y to m) }.sumOf { it.amount }
        }
        result.add(Triple(y, m, total))
        m--
        if (m == 0) {
            m = 12
            y--
        }
    }
    return result
}

/** 从第一笔交易年份到今年的逐年收益，倒序（今年在前），每项 (年, 已实现总收益)（纯函数，可单测） */
fun realizedYearTotals(accounts: List<StockAccount>, now: Long = System.currentTimeMillis()): List<Pair<Int, Double>> {
    val nowCal = Calendar.getInstance().apply { timeInMillis = now }
    val curY = nowCal.get(Calendar.YEAR)
    // Corporate cash flows also establish the oldest accounting year.
    val oldestY = accounts.flatMap { acc -> accountingTimes(acc).map { time -> Calendar.getInstance().apply { timeInMillis = time }.get(Calendar.YEAR) } }
        .minOrNull() ?: curY
    return (oldestY..curY).reversed().map { y ->
        val total = accounts.sumOf { acc ->
            realizedCashflows(acc)
                .filter { Calendar.getInstance().apply { timeInMillis = it.time }.get(Calendar.YEAR) == y }
                .sumOf { it.amount }
        }
        y to total
    }
}

/** 时间戳 → (年, 月)（用于按月份聚合） */
private fun dayOf(time: Long): Pair<Int, Int> {
    val cal = Calendar.getInstance().apply { timeInMillis = time }
    return cal.get(Calendar.YEAR) to (cal.get(Calendar.MONTH) + 1)
}
