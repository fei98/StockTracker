package com.example.stocktracker

import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 单笔买入持仓（按买入批次记录，便于按价格高低抵扣）
 * @param time 买入时间戳；0 表示历史/未知时间（视为可卖）
 * @param fee 该批买入手续费（佣金+过户费，含最低佣金）
 */
data class BuyLot(
    val id: Long,
    val price: Double,        // 买入单价
    val originalQty: Int,     // 原始买入数量
    val remainingQty: Int,    // 剩余未卖出数量
    val time: Long = 0L,
    val fee: Double = 0.0
)

/** 判断两个时间戳是否同一天（用于 T+1 判断） */
fun isSameDay(a: Long, b: Long): Boolean {
    val ca = Calendar.getInstance().apply { timeInMillis = a }
    val cb = Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
        ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
}

/** 交易时间相对"今天"的相对标记：今天 / 昨天 / 其他返回 null（纯函数，可单测） */
fun dayLabel(time: Long, now: Long = System.currentTimeMillis()): String? {
    if (isSameDay(time, now)) return "今天"
    val yesterday = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, -1)
    }
    return if (isSameDay(time, yesterday.timeInMillis)) "昨天" else null
}

/**
 * 交易记录（用于历史展示）
 * @param fee 本次手续费：买入 = 买入费；卖出 = 卖出费（佣金+印花税+过户费）
 * @param costFee 仅卖出有意义：被卖出批次分摊的买入手续费
 * @param lotId 仅买入有意义：该笔买入对应的持仓批次 id（撤销买入用）
 * @param soldLots 仅卖出有意义：被抵扣的批次明细快照（撤销卖出用，含批次属性以便完全卖出批次可重建）
 */
data class TradeRecord(
    val id: Long,
    val type: TradeType,
    val price: Double,
    val qty: Int,
    val profit: Double = 0.0, // 仅卖出时有意义：本次卖出实现盈亏（裸价，不含任何费用）
    val time: Long = System.currentTimeMillis(),
    val fee: Double = 0.0,
    val costFee: Double = 0.0,
    val lotId: Long? = null,
    val soldLots: List<SoldLot> = emptyList(),
    val planBefore: TradePlanRuntime? = null
) {
    /** 本次交易成本：买入 = 成交金额；卖出 = 被卖出持仓对应的裸成本（成交金额 - 盈亏） */
    val cost: Double get() = if (type == TradeType.BUY) price * qty else price * qty - profit

    /** 卖出净盈亏（扣本笔卖出费 + 被卖批次分摊的买入费）；买入为 0 */
    val netProfit: Double get() = if (type == TradeType.SELL) profit - fee - costFee else 0.0
}

/** 卖出匹配策略：最低价优先（默认，先卖最便宜的批次）/ 最高价优先（先卖最贵的批次） */
enum class SellMatch(val label: String) {
    LOWEST("最低价优先"), HIGHEST("最高价优先")
}

/** 卖出被抵扣的批次明细快照（撤销卖出用）：含批次属性，便于已完全卖出的批次可原样重建 */
data class SoldLot(
    val lotId: Long,
    val qty: Int,
    val price: Double,
    val originalQty: Int,
    val time: Long,
    val fee: Double
)

/** 卖出匹配结果 */
data class SellMatchResult(
    val remaining: List<BuyLot>,   // 卖出后的持仓
    val profit: Double,            // 裸价盈亏
    val costFee: Double,           // 被卖批次分摊的买入费
    val soldLots: List<SoldLot>    // 被抵扣批次明细（撤销用）
)

/**
 * 按策略匹配卖出批次（纯函数）：
 * - LOWEST：持仓按单价从低到高抵扣（先卖最便宜的）
 * - HIGHEST：持仓按单价从高到低抵扣（先卖最贵的）
 */
fun matchSellLots(holdings: List<BuyLot>, qty: Int, price: Double, strategy: SellMatch): SellMatchResult {
    val ordered = when (strategy) {
        SellMatch.LOWEST -> holdings.sortedBy { it.price }
        SellMatch.HIGHEST -> holdings.sortedByDescending { it.price }
    }
    var toSell = qty
    var profit = 0.0
    var costFee = 0.0
    val soldLots = mutableListOf<SoldLot>()
    val remaining = mutableListOf<BuyLot>()
    for (lot in ordered) {
        if (toSell <= 0) {
            remaining.add(lot)
            continue
        }
        val take = minOf(lot.remainingQty, toSell)
        profit += (price - lot.price) * take
        if (lot.originalQty > 0) costFee += lot.fee * take / lot.originalQty
        soldLots += SoldLot(lot.id, take, lot.price, lot.originalQty, lot.time, lot.fee)
        toSell -= take
        val left = lot.remainingQty - take
        if (left > 0) remaining.add(lot.copy(remainingQty = left))
    }
    return SellMatchResult(remaining, profit, costFee, soldLots)
}

/**
 * Replays trades using the broker's T+1 rules, consuming mature lots before same-day buys.
 *
 * Broker and accounting lots can differ after intraday trading or a different sell strategy.
 * Sum broker balances independently, including lots no longer present in accounting holdings.
 * Holdings without a matching buy record retain their date-based fallback. The result is
 * capped at the current position size so incomplete history cannot overstate availability.
 * Each sale uses its own timestamp to determine which lots were mature at that point.
 */
fun brokerSellableQty(holdings: List<BuyLot>, trades: List<TradeRecord>, now: Long): Int {
    class Lot(val id: Long, val price: Double, val time: Long, var remaining: Int)
    val lots = mutableListOf<Lot>()
    trades.sortedBy { it.time }.forEach { t ->
        when (t.type) {
            TradeType.BUY -> {
                // 优先用 lotId 关联持仓批次；旧数据无 lotId 时退回 trade id
                val lotId = t.lotId ?: t.id
                lots += Lot(lotId, t.price, t.time, t.qty)
            }
            TradeType.SELL -> {
                var toSell = t.qty
                // 先抵"当时可卖"批次（非 t.time 当日买入），按价格从低到高
                for (lot in lots.filter { !isSameDay(it.time, t.time) }.sortedBy { it.price }) {
                    if (toSell <= 0) break
                    val take = minOf(lot.remaining, toSell)
                    lot.remaining -= take
                    toSell -= take
                }
                // 可卖不足时抵"当时冻结"批次（当日买入；App 记账允许突破 T+1）
                for (lot in lots.filter { isSameDay(it.time, t.time) }.sortedBy { it.price }) {
                    if (toSell <= 0) break
                    val take = minOf(lot.remaining, toSell)
                    lot.remaining -= take
                    toSell -= take
                }
            }
        }
    }
    val replayedLotIds = lots.mapTo(mutableSetOf()) { it.id }
    val brokerSellable = lots.sumOf { lot ->
        if (!isSameDay(lot.time, now)) lot.remaining else 0
    }
    val unrecordedSellable = holdings.sumOf { lot ->
        if (lot.id !in replayedLotIds && !isSameDay(lot.time, now)) lot.remainingQty else 0
    }
    val totalQty = holdings.sumOf { it.remainingQty }.coerceAtLeast(0)
    return (brokerSellable + unrecordedSellable).coerceIn(0, totalQty)
}

/**
 * 交易费率配置（A 股常见口径；买入/卖出统一适用）
 * 买入费 = max(金额×佣金率, 最低佣金) + 金额×过户费率
 * 卖出费 = max(金额×佣金率, 最低佣金) + 金额×印花税率 + 金额×过户费率
 */
data class FeeConfig(
    val commissionRate: Double = 0.00025,  // 佣金率（万2.5）
    val minCommission: Double = 5.0,       // 最低佣金（元）
    val stampTaxRate: Double = 0.0005,     // 印花税（卖出，0.05%）
    val transferRate: Double = 0.00001     // 过户费（万0.1，双边）
) {
    fun buyFee(amount: Double): Double =
        maxOf(amount * commissionRate, minCommission) + amount * transferRate

    fun sellFee(amount: Double): Double =
        maxOf(amount * commissionRate, minCommission) + amount * stampTaxRate + amount * transferRate
}

enum class TradeType { BUY, SELL }

/**
 * 单笔持仓的盈亏信息（输入现价后计算）
 */
data class LotPnl(
    val lot: BuyLot,
    val pnl: Double,          // 该批次浮动盈亏 = (现价 - 买入价) * 剩余数量
    val pnlPercent: Double    // 盈亏百分比
)

/**
 * 一只股票
 * @param market 市场前缀：sh 沪 / sz 深 / bj 北交所 / hk 港股 / us 美股
 */
data class Stock(
    val code: String,
    val name: String,
    val market: String
) {
    /** 接口用的完整代码，如 sz000001 */
    val marketCode: String get() = "$market$code"

    /** 展示用，如 平安银行 (sz000001) */
    val displayName: String get() = "$name ($marketCode)"
}

/** 单只股票的全部记账数据 */
data class StockAccount(
    val stock: Stock,
    val holdings: List<BuyLot> = emptyList(),
    val trades: List<TradeRecord> = emptyList(),
    val currentPrice: Double? = null,
    val prevClose: Double? = null,      // 昨收（刷新行情时记录，用于涨跌幅）
    val totalBuyFee: Double = 0.0,      // Accumulated buy fees, including closed lots.
    val tradePlan: TradePlanConfig? = null,
    val tradePlanState: TradePlanRuntime? = null,
    val planAdjustments: List<PlanAdjustmentRecord> = emptyList(),
    val planRecoveryData: List<String> = emptyList()
) {
    /** 总持仓数量 */
    val totalQty: Int get() = holdings.sumOf { it.remainingQty }

    /** 今日涨跌幅%（(现价-昨收)/昨收），缺昨收返回 null */
    val dayChangePct: Double? get() {
        val cp = currentPrice ?: return null
        val pc = prevClose ?: return null
        return if (pc > 0) (cp - pc) / pc * 100 else null
    }

    /**
     * 可卖数量：港美股 T+0 = 全部持仓；A 股按券商 T+1 视角重算（卖出只抵"当时可卖"批次，
     * 与 App 记账"最低价优先/不限 T+1"解耦，避免当日补仓低价被抵用后可卖数虚高）。
     */
    val sellableQty: Int get() = tradePlanSellableQty(this, System.currentTimeMillis())

    /** 持仓总成本（裸价，不含手续费） */
    val totalCost: Double get() = holdings.sumOf { it.price * it.remainingQty }

    /** 持仓均价（裸价，不含手续费），无持仓返回 0 */
    val avgPrice: Double get() = if (totalQty == 0) 0.0 else totalCost / totalQty

    /** 当前持有批次分摊的买入手续费 */
    val heldBuyFee: Double
        get() = holdings.sumOf { lot -> if (lot.originalQty > 0) lot.fee * lot.remainingQty / lot.originalQty else 0.0 }

    /** 持仓成本（含持有批次分摊的买入手续费） */
    val totalCostWithFee: Double get() = totalCost + heldBuyFee

    /** 现价下的总市值 */
    val marketValue: Double get() = (currentPrice ?: 0.0) * totalQty

    /** 现价下的总浮动盈亏（含手续费） */
    val totalPnl: Double get() = marketValue - totalCostWithFee

    /** 现价相对含费成本的收益率（%），无现价或无成本时为 0 */
    val totalPnlPercent: Double
        get() = if (currentPrice != null && totalCostWithFee > 0) totalPnl / totalCostWithFee * 100 else 0.0

    /** 已实现盈亏（含费）：卖盈 − 卖出费 − 被卖批次分摊的买入费 */
    val realizedPnlFee: Double
        get() {
            val sells = trades.filter { it.type == TradeType.SELL }
            return sells.sumOf { it.profit } - sells.sumOf { it.fee } - sells.sumOf { it.costFee } +
                planAdjustments.sumOf { it.input.netCash }
        }

    /** 浮动盈亏（含费） */
    val floatingPnlFee: Double get() = totalPnl

    /** 每批持仓的盈亏明细（含该批分摊的买入手续费） */
    val lotPnls: List<LotPnl>
        get() = holdings.map {
            val cp = currentPrice ?: 0.0
            val lotFee = if (it.originalQty > 0) it.fee * it.remainingQty / it.originalQty else 0.0
            val costWithFee = it.price * it.remainingQty + lotFee
            val pnl = (cp - it.price) * it.remainingQty - lotFee
            val pct = if (costWithFee > 0) pnl / costWithFee * 100 else 0.0
            LotPnl(it, pnl, pct)
        }
}

/** 行情查询结果（输入代码后从接口返回） */
data class QuoteResult(
    val code: String,
    val name: String,
    val price: Double?,
    val market: String,
    val prevClose: Double? = null
)

/**
 * 今日分时点（腾讯 minute/query）：累计量单位为"手"（1手=100股）。
 * @param minute 分钟索引（0 = 9:30，每分钟 +1；午休不连续）
 * @param price 该分钟价格
 * @param cumVolume 累计成交量（手）
 * @param cumAmount 累计成交额
 */
data class MinutePoint(
    val minute: Int,
    val price: Double,
    val cumVolume: Long,
    val cumAmount: Double,
    val hhmm: String
) {
    /** 到该分钟的均价 = 累计额 / 累计股数（累计量×100），累计量为 0 时退回现价 */
    val avgPrice: Double get() = if (cumVolume > 0) cumAmount / (cumVolume * 100.0) else price
}

/** Keep exchange time because 11:30 and 13:00 share the same chart coordinate. */
data class IntradaySnapshot(val date: LocalDate, val points: List<MinutePoint>) {
    val lastTime: String get() = points.last().hhmm
    val timeLabel: String get() = "$date ${lastTime.take(2)}:${lastTime.takeLast(2)}"

    fun isOlderThan(other: IntradaySnapshot): Boolean =
        date < other.date || (date == other.date && lastTime < other.lastTime)
}

/** 交易时间戳 → 分时分钟索引（0=9:30，午休跳过，越界收敛到 [0,239]） */
fun minuteIndexOf(time: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = time }
    val h = cal.get(Calendar.HOUR_OF_DAY)
    val m = cal.get(Calendar.MINUTE)
    val idx = if (h <= 11) (h - 9) * 60 + m - 30 else 120 + (h - 13) * 60 + m
    return idx.coerceIn(0, 240)
}

data class StockState(
    val accounts: List<StockAccount> = emptyList(),
    val selectedIndex: Int = -1,
    val searchResult: QuoteResult? = null,
    val isSearching: Boolean = false,
    /** 最近一次已完成查询的代码（用于判断"未找到"提示是否属于当前输入） */
    val searchedCode: String? = null,
    /** 查询结果提示：未找到 / 已在列表中（查询成功时为 null） */
    val searchHint: String? = null,
    val message: String? = null,
    /** 卖出匹配策略（全局偏好，默认最低价优先） */
    val sellMatch: SellMatch = SellMatch.LOWEST
) {
    /** 当前选中的股票账户 */
    val selected: StockAccount? get() = accounts.getOrNull(selectedIndex)

    /** 账户已实现盈亏（含费）：各股票已实现盈亏之和 */
    val realizedPnl: Double get() = accounts.sumOf { it.realizedPnlFee }

    /** 账户浮动盈亏（含费）：各股票现价浮动盈亏之和（未设现价的股票按 0 计） */
    val floatingPnl: Double get() = accounts.sumOf { it.floatingPnlFee }

    /** 账户总盈亏 = 浮动盈亏 + 已实现盈亏 */
    val totalPnl: Double get() = floatingPnl + realizedPnl

    /** 是否已为任意股票设置现价（用于浮动盈亏展示） */
    val hasAnyPrice: Boolean get() = accounts.any { it.currentPrice != null }
}

private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
fun formatTime(t: Long): String = timeFormat.format(Date(t))

/** 把金额格式化成带符号、两位小数的字符串 */
fun formatMoney(v: Double): String {
    val s = String.format(Locale.US, "%,.2f", kotlin.math.abs(v))
    return if (v < 0) "-$s" else s
}

/** 价格显示：最多保留 3 位小数，自动去掉末尾多余的 0（如 10.5、3.415、10） */
fun formatPrice(v: Double): String {
    val s = String.format(Locale.US, "%.3f", v)
    return if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
}

/** 重放用的批次状态（可变剩余量） */
private class LotState(
    val id: Long,
    val price: Double,
    val originalQty: Int,
    var remainingQty: Int,
    val time: Long,
    val fee: Double
)

/**
 * 用当前费率重算全部历史手续费（一次性迁移，覆盖旧数据 fee=0）。
 * 按交易时间序重放：买入建批次（带费），卖出按最低价优先匹配（T+1 冻结批次不参与），
 * 计算每笔卖出的 costFee（被卖批次分摊的买入费）；最后用重放结果重建持仓与累计买入费。
 */
fun recalcHistoricalFees(s: StockState, feeConfig: FeeConfig): StockState {
    val newAccounts = s.accounts.map { acc ->
        val lots = mutableListOf<LotState>()
        val newTrades = acc.trades.map { t ->
            if (t.type == TradeType.BUY) {
                val fee = feeConfig.buyFee(t.price * t.qty)
                lots += LotState(t.id, t.price, t.qty, t.qty, t.time, fee)
                t.copy(fee = fee, lotId = t.id)
            } else {
                // 最低价优先匹配全部批次（不区分买入日期）
                var toSell = t.qty
                var costFee = 0.0
                val soldLots = mutableListOf<SoldLot>()
                val sellable = lots.sortedBy { it.price }
                for (lot in sellable) {
                    if (toSell <= 0) break
                    val take = minOf(lot.remainingQty, toSell)
                    if (lot.originalQty > 0) costFee += lot.fee * take / lot.originalQty
                    soldLots += SoldLot(lot.id, take, lot.price, lot.originalQty, lot.time, lot.fee)
                    lot.remainingQty -= take
                    toSell -= take
                }
                t.copy(fee = feeConfig.sellFee(t.price * t.qty), costFee = costFee, soldLots = soldLots)
            }
        }
        val holdings = lots.filter { it.remainingQty > 0 }
            .map { BuyLot(it.id, it.price, it.originalQty, it.remainingQty, it.time, it.fee) }
        val totalBuyFee = newTrades.filter { it.type == TradeType.BUY }.sumOf { it.fee }
        acc.copy(holdings = holdings, trades = newTrades, totalBuyFee = totalBuyFee)
    }
    return s.copy(accounts = newAccounts)
}

/**
 * 目标盈利额反推期望现价 = (含费总成本 + 目标盈利) / 总持仓数；无持仓返回 0。
 * 目标盈利可为负（对应目标亏损）。
 */
fun expectedPriceForProfit(totalCostWithFee: Double, totalQty: Int, targetProfit: Double): Double =
    if (totalQty > 0) (totalCostWithFee + targetProfit) / totalQty else 0.0

/** 相对持仓均价的上涨比例% = (现价 − 均价) / 均价 × 100；均价 ≤ 0 返回 0 */
fun pctChangeFromAvgPrice(avgPrice: Double, price: Double): Double =
    if (avgPrice > 0) (price - avgPrice) / avgPrice * 100 else 0.0

/**
 * Replays actual sold-lot snapshots to determine which trade rows are fully closed.
 * Legacy sales without snapshots retain lowest-price matching as a fallback.
 * Buy rows close when their lot is empty; sale rows close only when all lots they
 * actually consumed are now empty. Unmatched snapshots never consume unrelated lots.
 */
fun clearedTradeIds(trades: List<TradeRecord>): Set<Long> {
    class Lot(val id: Long, val buyTradeId: Long, val price: Double, var remaining: Int)
    data class Sale(val tradeId: Long, val consumed: List<Lot>, val fullyMatched: Boolean)
    val lots = mutableListOf<Lot>()
    val sales = mutableListOf<Sale>()
    for (t in trades) {
        when (t.type) {
            TradeType.BUY -> lots += Lot(t.lotId ?: t.id, t.id, t.price, t.qty)
            TradeType.SELL -> {
                val consumed = mutableListOf<Lot>()
                var matchedQty = 0L
                var fullyMatched = t.qty > 0
                if (t.soldLots.isNotEmpty()) {
                    for (snapshot in t.soldLots) {
                        val lot = lots.firstOrNull { it.id == snapshot.lotId }
                        if (lot == null || snapshot.qty <= 0) {
                            fullyMatched = false
                            continue
                        }
                        val take = minOf(lot.remaining, snapshot.qty)
                        lot.remaining -= take
                        matchedQty += take
                        if (take > 0) consumed += lot
                        if (take != snapshot.qty) fullyMatched = false
                    }
                } else {
                    var toSell = t.qty
                    for (lot in lots.sortedBy { it.price }) {
                        if (toSell <= 0) break
                        val take = minOf(lot.remaining, toSell)
                        lot.remaining -= take
                        toSell -= take
                        matchedQty += take
                        if (take > 0) consumed += lot
                    }
                }
                sales += Sale(t.id, consumed, fullyMatched && matchedQty == t.qty.toLong())
            }
        }
    }
    val cleared = lots.filter { it.remaining == 0 }.mapTo(mutableSetOf()) { it.buyTradeId }
    sales.filter { it.fullyMatched && it.consumed.isNotEmpty() && it.consumed.all { lot -> lot.remaining == 0 } }
        .forEach { cleared += it.tradeId }
    return cleared
}

/** Current inventory remains authoritative after bonus shares or mixed matching strategies. */
fun clearedBuyTradeIds(account: StockAccount): Set<Long> {
    val openLots = account.holdings.filter { it.remainingQty > 0 }.mapTo(mutableSetOf()) { it.id }
    return account.trades.filter { it.type == TradeType.BUY && (it.lotId ?: it.id) !in openLots }
        .mapTo(mutableSetOf()) { it.id }
}
