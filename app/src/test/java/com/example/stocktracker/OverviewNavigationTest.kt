package com.example.stocktracker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class OverviewNavigationTest {
    @get:Rule val main = MainDispatcherRule()
    private fun storage() = FakeStorage().apply {
        loaded = StockState(listOf(
            StockAccount(Stock("000001", "Example", "sz")),
            StockAccount(Stock("000002", "Example", "sz"))
        ), 0)
    }

    @Test fun changingOverviewTabsDoesNotPersistOrChangeAccountingState() {
        val storage = storage()
        val vm = StockViewModel(storage)
        val writes = storage.saved.size
        val accounting = buildState(vm.state.value)
        assertEquals(OverviewTab.FLOAT, vm.overviewTab.value)
        for (tab in OverviewTab.entries) vm.selectOverviewTab(tab)
        vm.selectOverviewTab(null)
        assertNull(vm.overviewTab.value)
        assertEquals(writes, storage.saved.size)
        assertEquals(accounting, buildState(vm.state.value))
    }

    @Test fun sortedCostRowsOpenTheRightStockAndKeepTheCostTab() {
        val accounts = listOf(
            StockAccount(Stock("000001", "Example", "sz")),
            StockAccount(Stock("000002", "Example", "sz"), listOf(BuyLot(1, 5.0, 100, 100))),
            StockAccount(Stock("000003", "Example", "sz"), listOf(BuyLot(2, 9.0, 100, 100)))
        )
        val vm = StockViewModel(FakeStorage().apply { loaded = StockState(accounts, 0) })
        vm.selectOverviewTab(OverviewTab.COST)
        val rows = overviewEntries(vm.state.value.accounts, OverviewTab.COST).sortedByDescending { it.value }
        assertEquals(2, rows.size)
        vm.selectStock(requireNotNull(rows.first().accountIndex))
        assertEquals("sz000003", vm.state.value.selected!!.stock.marketCode)
        vm.selectStock(requireNotNull(rows.last().accountIndex))
        assertEquals("sz000002", vm.state.value.selected!!.stock.marketCode)
        assertEquals(OverviewTab.COST, vm.overviewTab.value)
    }

    @Test fun stockNavigationDoesNotResetTheRememberedOverviewTab() {
        val vm = StockViewModel(storage())
        vm.selectOverviewTab(OverviewTab.TRADES)
        vm.selectStock(1)
        assertEquals("sz000002", vm.state.value.selected!!.stock.marketCode)
        assertEquals(OverviewTab.TRADES, vm.overviewTab.value)
        vm.selectOverviewTab(null)
        vm.selectStock(0)
        assertNull(vm.overviewTab.value)
    }

    @Test fun aNewViewModelStartsAtFloatEvenAfterAccountStateWasSaved() {
        val store = storage()
        val vm = StockViewModel(store)
        vm.selectOverviewTab(OverviewTab.TRADES)
        vm.selectStock(1)
        val newStore = FakeStorage().apply { loaded = parseState(buildState(store.saved.last())) }
        val restarted = StockViewModel(newStore)
        assertEquals(1, restarted.state.value.selectedIndex)
        assertEquals(OverviewTab.FLOAT, restarted.overviewTab.value)
    }

    @Test fun realizedSelectionSurvivesNavigationWithoutWritingToStorage() {
        val store = storage()
        val vm = StockViewModel(store)
        val writes = store.saved.size
        val selection = RealizedSelection(
            granularity = RealizedGranularity.MONTH,
            day = LocalDate.of(2026, 2, 27),
            calendarMonth = YearMonth.of(2026, 1),
            month = RealizedRange.Month(2025, 12),
            year = RealizedRange.Year(2024)
        )
        vm.selectOverviewTab(OverviewTab.REALIZED)
        vm.selectRealizedPeriod(selection)
        vm.selectOverviewTab(OverviewTab.COST)
        vm.selectOverviewTab(OverviewTab.REALIZED)
        assertEquals(selection, vm.realizedSelection.value)
        assertEquals(writes, store.saved.size)
        vm.selectStock(1)
        assertEquals(selection, vm.realizedSelection.value)
    }

    @Test fun restartResetsRealizedSelectionEvenAfterSavingAccountChanges() {
        val store = storage()
        val vm = StockViewModel(store)
        vm.selectRealizedPeriod(RealizedSelection(RealizedGranularity.YEAR, year = RealizedRange.Year(2025)))
        vm.selectStock(1)
        val restarted = StockViewModel(FakeStorage().apply { loaded = parseState(buildState(store.saved.last())) })
        restarted.selectOverviewTab(OverviewTab.REALIZED)
        assertEquals(RealizedGranularity.DAY, restarted.realizedSelection.value.granularity)
        assertEquals(RealizedSelection(), restarted.realizedSelection.value)
    }
}
