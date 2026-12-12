package com.example.stocktracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverviewCostTest {
    @Test fun costIsSecondAndWeeklyTrendIsLast() {
        assertEquals(
            listOf("浮盈", "成本", "已触发", "已实现", "交易", "市值", "股数", null),
            overviewTabs.map { it?.label }
        )
    }

    @Test fun costUsesRemainingLotsWithoutFeesOrMarketPrices() {
        val first = StockAccount(
            Stock("000001", "甲", "sz"),
            holdings = listOf(
                BuyLot(1, 10.0, 200, 50, fee = 5.0),
                BuyLot(2, 12.5, 100, 100, fee = 6.0)
            ),
            currentPrice = 35.0
        )
        val second = StockAccount(
            Stock("000002", "乙", "sz"),
            holdings = listOf(BuyLot(3, 7.5, 100, 100, fee = 5.0))
        )
        val closed = StockAccount(
            Stock("000003", "丙", "sz"),
            holdings = listOf(BuyLot(4, 40.0, 100, 0, fee = 5.0))
        )
        val entries = overviewEntries(listOf(first, closed, second), OverviewTab.COST)
        assertEquals(listOf(OverviewEntry("甲", 1750.0, 0), OverviewEntry("乙", 750.0, 2)), entries)
        assertEquals(2500.0, entries.sumOf { it.value }, 0.001)
    }

    @Test fun noOpenPositionsProduceNoCostEntries() {
        val empty = StockAccount(Stock("000001", "甲", "sz"))
        assertTrue(overviewEntries(listOf(empty), OverviewTab.COST).isEmpty())
        assertTrue(overviewEntries(emptyList(), OverviewTab.COST).isEmpty())
    }
}
