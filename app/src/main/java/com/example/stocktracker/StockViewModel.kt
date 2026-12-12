package com.example.stocktracker

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class StockViewModel(
    private val storage: Storage? = null,
    private val api: StockApi = StockApi(),
    private val feeStore: FeeConfigStore? = null,
    initialFeeConfig: FeeConfig? = null
) : ViewModel() {

    private val _state = MutableStateFlow(StockState())
    val state: StateFlow<StockState> = _state.asStateFlow()

    // Session-only navigation state; intentionally excluded from Storage and saved instance state.
    private val _overviewTab = MutableStateFlow<OverviewTab?>(OverviewTab.FLOAT)
    val overviewTab: StateFlow<OverviewTab?> = _overviewTab.asStateFlow()

    fun selectOverviewTab(tab: OverviewTab?) {
        _overviewTab.value = tab
    }

    private val _realizedSelection = MutableStateFlow(RealizedSelection())
    internal val realizedSelection = _realizedSelection.asStateFlow()

    internal fun selectRealizedPeriod(selection: RealizedSelection) {
        _realizedSelection.value = selection
    }

    /** 当前费率配置（内存态；feeStore 非空时持久化） */
    var feeConfig: FeeConfig = initialFeeConfig ?: feeStore?.load() ?: FeeConfig()
        private set

    internal data class IntradayResult(val snapshot: IntradaySnapshot?, val warning: String? = null)

    private val intradayCache = mutableMapOf<String, IntradaySnapshot>()

    /** Each visible dialog starts a fresh request, then polls without overlapping calls. */
    internal fun intraday(stock: Stock) = flow {
        while (true) {
            emit(loadIntraday(stock))
            delay(10_000)
        }
    }

    private suspend fun loadIntraday(stock: Stock): IntradayResult {
        val incoming = api.fetchIntraday(stock)
        currentCoroutineContext().ensureActive()
        val cached = intradayCache[stock.marketCode]
        if (incoming == null) return IntradayResult(cached, "分时刷新失败")
        if (cached != null && incoming.isOlderThan(cached)) {
            return IntradayResult(cached, "行情源返回了较早的数据")
        }
        intradayCache[stock.marketCode] = incoming
        return IntradayResult(incoming)
    }

    private var nextId = 1L
    private var searchSeq = 0
    private val saveMutex = Mutex()
    private var quoteRequestSequence = 0L
    private val latestQuoteRequests = mutableMapOf<String, Long>()

    private fun newQuoteRequest(key: String): Long = (++quoteRequestSequence).also { latestQuoteRequests[key] = it }

    /** 更新费率设置 */
    fun updateFeeConfig(c: FeeConfig) {
        feeConfig = c
        feeStore?.save(c)
        notify("已更新费率设置（历史记录费用不回算，仅影响之后的操作）")
    }

    init {
        storage?.let { restore(it) }
    }

    /** 启动时从持久化存储恢复数据；并做一次性历史手续费重算迁移 */
    private fun restore(storage: Storage) {
        viewModelScope.launch {
            var s = storage.load()
            // 一次性迁移：旧数据（费用功能上线前）手续费为 0，用当前费率重算补齐
            if (feeStore != null && feeStore.needsFeeMigration()) {
                s = recalcHistoricalFees(s, feeConfig)
                feeStore.markFeeMigrated()
            }
            _state.value = s
            nextId = maxOf(
                s.accounts.flatMap { it.holdings.map { h -> h.id } }.maxOrNull() ?: 0L,
                s.accounts.flatMap { it.trades.map { t -> t.id } }.maxOrNull() ?: 0L,
                s.accounts.flatMap { it.planAdjustments.map { adjustment -> adjustment.id } }.maxOrNull() ?: 0L,
                s.accounts.mapNotNull { it.tradePlan?.activationId }.maxOrNull() ?: 0L
            ) + 1
            _state.update { it.copy(message = if (s.accounts.isNotEmpty()) "已恢复上次保存的数据" else null) }
            if (s.accounts.isNotEmpty()) persist()
        }
    }

    /** 每次数据变更后异步保存到本地 */
    private fun persist() {
        val snapshot = _state.value
        storage?.let { st -> viewModelScope.launch { saveMutex.withLock { st.save(snapshot) } } }
    }

    // ---------------- 股票管理 ----------------

    /** 输入代码时自动查询名称/现价（带过期保护：只接受最新一次查询的结果） */
    fun searchStock(input: String) {
        if (inferMarket(input.trim()) == null) {
            _state.update { it.copy(searchResult = null, isSearching = false, searchedCode = null, searchHint = null) }
            return
        }
        val token = ++searchSeq
        _state.update { it.copy(isSearching = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { api.searchStock(input.trim()) }
            if (token != searchSeq) return@launch
            _state.update { s ->
                when {
                    result == null -> s.copy(
                        isSearching = false, searchResult = null,
                        searchedCode = input.trim(), searchHint = "未找到该股票，请检查代码"
                    )
                    s.accounts.any { it.stock.code == result.code && it.stock.market == result.market }
                    -> s.copy(
                        isSearching = false, searchResult = null,
                        searchedCode = input.trim(), searchHint = "该股票已在列表中"
                    )
                    else -> s.copy(
                        isSearching = false, searchResult = result,
                        searchedCode = input.trim(), searchHint = null
                    )
                }
            }
        }
    }

    fun clearSearch() = _state.update {
        it.copy(searchResult = null, isSearching = false, searchedCode = null, searchHint = null)
    }

    /** 确认添加股票并自动选中（同时记录查询到的现价） */
    fun addStock(result: QuoteResult) {
        _state.update { s ->
            if (s.accounts.any { it.stock.code == result.code && it.stock.market == result.market }) {
                s.copy(searchResult = null, message = "该股票已在列表中")
            } else {
                val acc = StockAccount(
                    stock = Stock(result.code, result.name, result.market),
                    currentPrice = result.price,
                    prevClose = result.prevClose
                )
                s.copy(
                    accounts = s.accounts + acc,
                    selectedIndex = s.accounts.size,
                    searchResult = null,
                    searchedCode = null,
                    searchHint = null,
                    message = "已添加：${result.name} (${result.market}${result.code})"
                )
            }
        }
        persist()
    }

    fun selectStock(index: Int) {
        _state.update { it.copy(selectedIndex = index) }
        persist()
    }

    /** 删除某只股票（连同持仓/交易记录/行情），并修正选中索引 */
    fun removeStock(index: Int) {
        val s = _state.value
        val acc = s.accounts.getOrNull(index) ?: return
        val name = acc.stock.name
        newQuoteRequest(acc.stock.marketCode)
        val newAccounts = s.accounts.filterIndexed { i, _ -> i != index }
        val newIndex = when {
            newAccounts.isEmpty() -> -1
            s.selectedIndex == index -> minOf(index, newAccounts.size - 1) // 删选中 → 选后一只（没有则前一只）
            s.selectedIndex > index -> s.selectedIndex - 1                 // 删前面的 → 索引前移
            else -> s.selectedIndex
        }
        _state.update {
            it.copy(
                accounts = newAccounts,
                selectedIndex = newIndex,
                message = "已删除「$name」及其全部数据"
            )
        }
        persist()
    }

    /** 刷新选中股票的实时价格并作为现价 */
    fun refreshPrice() {
        val stock = _state.value.selected?.stock ?: return
        val token = newQuoteRequest(stock.marketCode)
        viewModelScope.launch {
            val quote = withContext(Dispatchers.IO) { api.fetchQuote(stock) }
            _state.update { s ->
                if (latestQuoteRequests[stock.marketCode] != token || s.accounts.none { it.stock.marketCode == stock.marketCode }) s
                else if (quote?.price == null || !quote.price.isFinite() || quote.price <= 0) s.copy(message = "行情刷新失败，请检查网络")
                else s.copy(
                    accounts = s.accounts.map { account ->
                        if (account.stock.marketCode == stock.marketCode) {
                            observeTradePlanQuote(account, quote.price).copy(prevClose = quote.prevClose)
                        } else account
                    },
                    message = "已刷新现价：${formatPrice(quote.price)} 元"
                )
            }
            persist()
        }
    }

    /** 一键刷新所有股票的现价（并行请求），用于计算准确的账户总盈亏 */
    fun refreshAll() {
        val stocks = _state.value.accounts.map { it.stock }
        if (stocks.isEmpty()) return
        val tokens = stocks.associate { it.marketCode to newQuoteRequest(it.marketCode) }
        viewModelScope.launch {
            val results = stocks.map { stock -> async { stock to api.fetchQuote(stock) } }.awaitAll()
            _state.update { s ->
                val current = results.filter { latestQuoteRequests[it.first.marketCode] == tokens[it.first.marketCode] }
                val fetched = current.filter { it.second?.price?.let { price -> price.isFinite() && price > 0 } == true }
                if (current.isEmpty()) s
                else if (fetched.isEmpty()) s.copy(message = "行情刷新失败，请检查网络")
                else {
                    val accounts = s.accounts.map { a ->
                        val quote = fetched.firstOrNull { it.first.code == a.stock.code && it.first.market == a.stock.market }?.second
                        if (quote?.price != null) observeTradePlanQuote(a, quote.price).copy(prevClose = quote.prevClose) else a
                    }
                    s.copy(
                        accounts = accounts,
                        message = "已刷新全部行情（${fetched.size}/${current.size} 只）"
                    )
                }
            }
            persist()
        }
    }

    // ---------------- 买入/卖出（作用于当前选中股票） ----------------

    fun buy(price: Double, qty: Int, time: Long = System.currentTimeMillis()): Boolean =
        recordTrade(TradeType.BUY, price, qty, SellMatch.LOWEST, time)

    fun sell(price: Double, qty: Int): Boolean =
        sellWithMatch(price, qty, _state.value.sellMatch)

    fun sellWithMatch(price: Double, qty: Int, strategy: SellMatch, time: Long = System.currentTimeMillis()): Boolean =
        recordTrade(TradeType.SELL, price, qty, strategy, time)

    fun recordPlanTrade(order: TradePlanOrder, price: Double, qty: Int, time: Long = System.currentTimeMillis()): Boolean {
        val account = _state.value.selected ?: run { notify("请先添加并选择股票"); return false }
        val error = validateTradePlanFill(account, order, price, qty, feeConfig, time)
        if (error != null) { notify(error); return false }
        val type = order.type ?: return false
        return recordTrade(type, price, qty, order.match ?: SellMatch.LOWEST, time, order)
    }

    /** Actual manual fills remain recordable even when they deviate from the suggested strategy. */
    private fun recordTrade(type: TradeType, price: Double, qty: Int, strategy: SellMatch, time: Long,
                            order: TradePlanOrder? = null): Boolean {
        if (!price.isFinite() || price <= 0 || qty <= 0 || !(price * qty).isFinite()) {
            notify("请输入正确的单价和数量"); return false
        }
        val account = _state.value.selected ?: run { notify("请先添加并选择股票"); return false }
        if (type == TradeType.BUY && account.totalQty.toLong() + qty > Int.MAX_VALUE) {
            notify("买入后股数超出支持范围"); return false
        }
        if (type == TradeType.SELL && qty > account.totalQty) {
            notify(if (account.totalQty <= 0) "当前无持仓，无法卖出" else "卖出数量超过持仓数量（${account.totalQty} 股）")
            return false
        }
        val fees = effectiveTradeFees(account.stock, feeConfig)
        val fee = if (type == TradeType.BUY) fees.buyFee(price * qty) else fees.sellFee(price * qty)
        if (!fee.isFinite() || fee < 0) { notify("费率配置异常，请检查设置"); return false }
        val trade: TradeRecord
        val after: StockAccount
        if (type == TradeType.BUY) {
            val lot = BuyLot(nextId++, price, qty, qty, time, fee)
            trade = TradeRecord(nextId++, type, price, qty, time = time, fee = fee, lotId = lot.id)
            after = account.copy(holdings = account.holdings + lot, trades = account.trades + trade,
                totalBuyFee = account.totalBuyFee + fee)
        } else {
            val sale = matchSellLots(account.holdings, qty, price, strategy)
            if (!sale.profit.isFinite() || !sale.costFee.isFinite()) { notify("持仓数据异常，请核对批次"); return false }
            trade = TradeRecord(nextId++, type, price, qty, sale.profit, time, fee, sale.costFee, soldLots = sale.soldLots)
            after = account.copy(holdings = sale.remaining, trades = account.trades + trade)
        }
        val updated = afterTradePlanFill(account, after, trade, order?.gridIndex)
        newQuoteRequest(account.stock.marketCode)
        _state.update { state ->
            state.copy(accounts = updateSelected(state) { updated }, message =
                if (type == TradeType.BUY) "买入成功：${formatPrice(price)} 元 × $qty 股（手续费 ${formatMoney(fee)} 元）"
                else "卖出成功：${formatPrice(price)} 元 × $qty 股，净盈亏 ${formatMoney(trade.netProfit)} 元")
        }
        persist()
        return true
    }

    fun configureTradePlan(config: TradePlanConfig?): Boolean {
        val account = _state.value.selected ?: return false
        if (config != null && !config.isValid) { notify("请检查策略参数与可用现金"); return false }
        val updated = if (config == null) account.copy(tradePlan = null, tradePlanState = null) else {
            val cutoff = account.trades.maxOfOrNull { it.id } ?: 0L
            val prepared = config.copy(startAfterTradeId = cutoff, legacyJson = null)
            runCatching { startTradePlan(account, prepared, nextId++) }.getOrElse {
                notify("无法按当前持仓启用策略，请核对参数与批次"); return false
            }
        }
        _state.update { s -> s.copy(accounts = updateSelected(s) { updated },
            message = if (config == null) "已关闭此股票策略" else "已按当前持仓和现金重新起算，阶段为正向") }
        newQuoteRequest(account.stock.marketCode)
        persist()
        return true
    }

    fun registerPlanAdjustment(input: PlanAdjustmentInput, time: Long = System.currentTimeMillis()): Boolean {
        val account = _state.value.selected ?: return false
        val error = validateTradePlanAdjustment(account, input)
        if (error != null) { notify(error); return false }
        val updated = runCatching { applyTradePlanAdjustment(account, input, time, nextId++) }.getOrElse {
            notify("登记失败，请核对到账现金、股数和除权参数"); return false
        }
        newQuoteRequest(account.stock.marketCode)
        _state.update { state -> state.copy(accounts = updateSelected(state) { updated }, message = "已登记权益变动并校准网格") }
        persist()
        return true
    }

    /** 切换卖出匹配策略（全局偏好，持久化；默认最低价优先） */
    fun setSellMatch(strategy: SellMatch) {
        _state.update { it.copy(sellMatch = strategy) }
        notify("卖出匹配已切换为：${strategy.label}")
        persist()
    }

    /** Undo the latest ledger operation and its same-epoch strategy snapshot together. */
    fun undoLastTrade() {
        val idx = _state.value.selectedIndex
        if (idx < 0) { notify("请先添加并选择股票"); return }
        val acc = _state.value.accounts.getOrNull(idx) ?: return
        val latestAdjustment = acc.planAdjustments.lastOrNull()
        val latestTrade = acc.trades.lastOrNull()
        val active = acc.tradePlanState != null && acc.tradePlan?.isValid == true
        if (latestAdjustment != null && (latestTrade == null || latestAdjustment.id > latestTrade.id)) {
            if (active && latestAdjustment.beforePlanState?.activationId != acc.tradePlan?.activationId) {
                notify("该操作早于本轮策略起点，请先关闭策略再撤销"); return
            }
            val restored = acc.copy(holdings = latestAdjustment.beforeHoldings,
                tradePlanState = if (active) latestAdjustment.beforePlanState else null,
                currentPrice = latestAdjustment.beforeCurrentPrice, prevClose = latestAdjustment.beforePrevClose,
                planAdjustments = acc.planAdjustments.dropLast(1))
            newQuoteRequest(acc.stock.marketCode)
            _state.update { state -> state.copy(accounts = updateSelected(state) { restored }, message = "已撤销权益登记，持仓与策略状态已恢复") }
            persist()
            return
        }
        val last = latestTrade ?: run { notify("没有可撤销的操作"); return }
        if (active && (last.id <= (acc.tradePlan?.startAfterTradeId ?: 0L) ||
                    last.planBefore?.activationId != acc.tradePlan?.activationId)) {
            notify("该交易早于本轮策略起点或缺少快照，请先关闭策略再撤销"); return
        }
        when (last.type) {
            TradeType.BUY -> {
                val lotId = last.lotId
                if (lotId == null) {
                    notify("该笔买入缺少批次信息（旧数据），无法撤销")
                    return
                }
                val lot = acc.holdings.firstOrNull { it.id == lotId }
                if (lot == null) { notify("该笔买入的批次已被卖出，无法撤销（请先撤销之后的卖出）"); return }
                if (lot.remainingQty != lot.originalQty) {
                    notify("该笔买入已被部分卖出，无法撤销（请先撤销之后的卖出）")
                    return
                }
                _state.update { s ->
                    s.copy(
                        accounts = updateSelected(s) { a ->
                            a.copy(
                                holdings = a.holdings.filterNot { it.id == lot.id },
                                trades = a.trades.dropLast(1),
                                totalBuyFee = a.totalBuyFee - last.fee,
                                tradePlanState = if (active) last.planBefore else null
                            )
                        },
                        message = "已撤销买入：${formatPrice(last.price)} 元 × ${last.qty} 股（退回手续费 ${formatMoney(last.fee)} 元）"
                    )
                }
            }
            TradeType.SELL -> {
                if (last.soldLots.isEmpty()) {
                    notify("该笔卖出缺少批次明细（旧数据），无法撤销")
                    return
                }
                _state.update { s ->
                    s.copy(
                        accounts = updateSelected(s) { a ->
                            val holdings = a.holdings.toMutableList()
                            last.soldLots.forEach { sl ->
                                val existing = holdings.firstOrNull { it.id == sl.lotId }
                                if (existing != null) {
                                    val i = holdings.indexOf(existing)
                                    holdings[i] = existing.copy(remainingQty = existing.remainingQty + sl.qty)
                                } else {
                                    holdings += BuyLot(sl.lotId, sl.price, sl.originalQty, sl.qty, sl.time, sl.fee)
                                }
                            }
                            a.copy(holdings = holdings, trades = a.trades.dropLast(1),
                                tradePlanState = if (active) last.planBefore else null)
                        },
                        message = "已撤销卖出：${formatPrice(last.price)} 元 × ${last.qty} 股，持仓已恢复"
                    )
                }
            }
        }
        _state.update { state -> state.copy(accounts = updateSelected(state) { restored ->
            restored.currentPrice?.takeIf { it.isFinite() && it > 0 }?.let { observeTradePlanQuote(restored, it) } ?: restored
        }) }
        newQuoteRequest(acc.stock.marketCode)
        persist()
    }

    /** 手动设置选中股票的现价，用于计算各批次浮动盈亏 */
    fun setCurrentPrice(price: Double?) {
        if (price != null && !price.isFinite()) { notify("请输入有效现价"); return }
        if (price != null && price < 0) { notify("现价不能为负"); return }
        val idx = _state.value.selectedIndex
        if (idx < 0) { notify("请先添加并选择股票"); return }
        _state.value.selected?.stock?.marketCode?.let(::newQuoteRequest)
        _state.update { s ->
            s.copy(
                accounts = updateSelected(s) { account ->
                    if (price != null && price > 0) observeTradePlanQuote(account, price) else account.copy(currentPrice = price)
                },
                message = if (price != null) "已更新现价 ${formatPrice(price)} 元" else "已清除现价"
            )
        }
        persist()
    }

    /** 清空当前选中股票的数据 */
    fun clearSelected() {
        val account = _state.value.selected ?: return
        val name = account.stock.name
        newQuoteRequest(account.stock.marketCode)
        _state.update { s ->
            s.copy(
                accounts = updateSelected(s) { StockAccount(it.stock) },
                message = "已清空「$name」的数据"
            )
        }
        persist()
    }

    /** 一键清空所有股票 */
    fun clearAll() {
        latestQuoteRequests.clear()
        _state.update { StockState(message = "已清空所有股票数据") }
        persist()
    }

    /** 清除提示消息 */
    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun notify(msg: String) = _state.update { it.copy(message = msg) }

    /** 对当前选中的账户应用变换，返回新账户列表 */
    private fun updateSelected(s: StockState, transform: (StockAccount) -> StockAccount): List<StockAccount> =
        s.accounts.mapIndexed { i, a -> if (i == s.selectedIndex) transform(a) else a }
}
