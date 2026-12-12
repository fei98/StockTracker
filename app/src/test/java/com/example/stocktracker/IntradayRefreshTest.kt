package com.example.stocktracker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class IntradayRefreshTest {
    @get:Rule val main = MainDispatcherRule()

    private val stock = Stock("000001", "First", "sz")
    private val other = Stock("600519", "Second", "sh")
    private val friday = LocalDate.of(2026, 12, 11)

    private fun snapshot(time: String, date: LocalDate = friday) =
        IntradaySnapshot(date, listOf(MinutePoint(requireNotNull(parseMinuteIndex(time)), 10.0, 1, 1000.0, time)))

    private fun model(fetch: suspend (Stock) -> IntradaySnapshot?) =
        StockViewModel(api = object : StockApi() {
            override suspend fun fetchIntraday(stock: Stock) = fetch(stock)
        })

    @Test fun reopeningFetchesImmediatelyAndPollingWaitsTenSeconds() = runTest {
        val replies = listOf(snapshot("1000"), snapshot("1100"), snapshot("1101"))
        var calls = 0
        val vm = model { replies[calls++] }
        val feed = vm.intraday(stock)
        assertEquals("1000", feed.first().snapshot!!.lastTime)
        val reopened = feed.take(2).toList()
        assertEquals("1100", reopened.first().snapshot!!.lastTime)
        assertEquals("1101", reopened.last().snapshot!!.lastTime)
        assertEquals(3, calls)
        assertEquals(10_000L, currentTime)
    }

    @Test fun earlierOrFailedResponsesKeepTheNewestChartUntilRecovery() = runTest {
        val replies = listOf(snapshot("1300"), snapshot("1130"), snapshot("1000"), null, snapshot("1310"))
        var calls = 0
        val vm = model { replies[calls++] }
        val results = vm.intraday(stock).take(replies.size).toList()
        for (i in 1..3) {
            assertEquals(replies.first(), results[i].snapshot)
            assertNotNull(results[i].warning)
        }
        assertEquals(replies.last(), results.last().snapshot)
        assertNull(results.last().warning)
    }

    @Test fun newTradingDayReplacesThePreviousCloseAndRejectsOlderDates() = runTest {
        val monday = snapshot("0931", friday.plusDays(3))
        val replies = listOf(snapshot("1500"), monday, snapshot("1500"))
        var calls = 0
        val vm = model { replies[calls++] }
        val results = vm.intraday(stock).take(3).toList()
        assertEquals(monday, results[1].snapshot)
        assertNull(results[1].warning)
        assertEquals(monday, results[2].snapshot)
        assertNotNull(results[2].warning)
    }

    @Test fun slowRequestCannotBlockAnotherStockOrOverwriteNewerData() = runTest {
        val slow = CompletableDeferred<IntradaySnapshot>()
        var calls = 0
        val vm = model {
            when {
                it == other -> null
                calls++ == 0 -> slow.await()
                else -> snapshot("1100")
            }
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { vm.intraday(stock).first() }
        assertNull(vm.intraday(other).first().snapshot)
        assertEquals("1100", vm.intraday(stock).first().snapshot!!.lastTime)
        slow.complete(snapshot("1000"))
        assertEquals("1100", first.await().snapshot!!.lastTime)
        assertNull(vm.intraday(other).first().snapshot)
    }
}
