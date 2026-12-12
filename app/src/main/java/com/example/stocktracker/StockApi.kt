package com.example.stocktracker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * 判断输入的代码属于哪个市场，返回市场前缀；非法输入返回 null
 * 6 位 A 股代码规则：
 *   0 深主板 / 1 深基金(ETF、LOF) / 2 深B股 / 3 创业板 → sz
 *   5 沪基金(ETF) / 6 沪主板 / 9 沪B股 → sh
 *   4、8 开头 → 北交所 bj
 * hk 前缀 → 港股；us 前缀 → 美股
 */
fun inferMarket(code: String): String? {
    val t = code.trim()
    if (t.startsWith("hk", true) && t.length >= 3) return "hk"
    if (t.startsWith("us", true) && t.length >= 3) return "us"
    if (t.length == 6 && t.all { it.isDigit() }) {
        return when (t[0]) {
            '0', '1', '2', '3' -> "sz"
            '5', '6', '9' -> "sh"
            '4', '8' -> "bj"
            else -> null
        }
    }
    return null
}

/** 输入是否已经完整、值得触发查询 */
fun isValidCodeInput(input: String): Boolean {
    val t = input.trim()
    return when {
        t.length == 6 && t.all { it.isDigit() } -> true
        (t.startsWith("hk", true) || t.startsWith("us", true)) && t.length >= 3 -> true
        else -> false
    }
}

/**
 * 解析腾讯行情接口返回的文本（GBK 解码后），格式：
 * v_sz000001="51~平安银行~000001~10.52~10.53~10.50~...";
 * 字段：市场标识~名称~代码~现价~昨收~今开~...
 */
fun parseTencentQuote(raw: String): QuoteResult? {
    val start = raw.indexOf('"')
    val end = raw.lastIndexOf('"')
    if (start < 0 || end <= start) return null
    val parts = raw.substring(start + 1, end).split("~")
    if (parts.size < 4) return null
    val name = parts[1].trim()
    val code = parts[2].trim()
    if (name.isEmpty() || code.isEmpty()) return null
    return QuoteResult(
        code = code,
        name = name,
        price = parts.getOrNull(3)?.trim()?.toDoubleOrNull(),
        market = "",
        prevClose = parts.getOrNull(4)?.trim()?.toDoubleOrNull()
    )
}

/**
 * 腾讯行情接口（https://qt.gtimg.cn/q=sz000001）
 * 无需 key、国内直连快；返回 GBK 编码
 */
open class StockApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {
    private val gbk: Charset = Charset.forName("GBK")

    private suspend fun fetch(query: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("https://qt.gtimg.cn/q=$query").build()
            client.newCall(req).execute().use { resp ->
                resp.body?.bytes()?.let { String(it, gbk) }
            }
        }.getOrNull()
    }

    /** 按用户输入（如 000001 / hk00700 / usAAPL）查询股票名称与现价 */
    open suspend fun searchStock(input: String): QuoteResult? {
        val market = inferMarket(input) ?: return null
        val t = input.trim()
        val rawCode = if (market == "hk" || market == "us") t.substring(2) else t
        val text = fetch("$market$rawCode") ?: return null
        return parseTencentQuote(text)?.copy(market = market)
    }

    /** 查询某只股票的实时价格 */
    open suspend fun fetchPrice(stock: Stock): Double? {
        val text = fetch(stock.marketCode) ?: return null
        return parseTencentQuote(text)?.price
    }

    /** 查询某只股票的完整行情（现价 + 昨收，用于涨跌幅显示） */
    open suspend fun fetchQuote(stock: Stock): QuoteFields? =
        fetchRaw(stock.marketCode)?.let(::parseQuoteFields)

    /** 按完整代码取原始行情文本（预测模块用），失败返回 null */
    open suspend fun fetchRaw(query: String): String? = fetch(query)

    /** Fetch a dated intraday series for the requested instrument. */
    open suspend fun fetchIntraday(stock: Stock): IntradaySnapshot? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=${stock.marketCode}")
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.let { parseMinuteData(it, stock.marketCode) }
            }
        }.getOrNull()
    }

    /**
     * 日K线（前复权 qfq），用于未来一周趋势预测与历史回测。
     * 端点：web.ifzq.gtimg.cn/appstock/app/fqkline/get?param={code},day,,,{count},qfq
     */
    open suspend fun fetchDailyKline(stock: Stock, count: Int = 300): List<DailyBar>? {
        val raw = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=${stock.marketCode},day,,,$count,qfq")
                    .build()
                client.newCall(req).execute().use { resp -> resp.body?.string() }
            }.getOrNull()
        } ?: return null
        return parseDailyKline(raw)
    }
}

/**
 * 解析日K线（腾讯 fqkline/get，纯字符串/正则，不依赖 org.json 便于单测）。
 * 结构：data.{code}.qfqday = [["2026-08-17","11.200","11.100","11.220","11.070","929043.000"],...]
 * 每行 = [日期, 开, 收, 高, 低, 量, ...]（日期升序，多余字段忽略，兼容 7 字段变体）。
 */
fun parseDailyKline(raw: String): List<DailyBar>? {
    // 定位 qfqday 数组（按括号深度取整段，避免匹配到 qt/market 等其它数组），无则退回 day
    val block = extractArray(raw, "qfqday") ?: extractArray(raw, "day") ?: return null
    // 匹配以日期开头的行（字段数不限），取前 6 个字符串字段
    val rows = Regex("\\[\"\\d{4}-\\d{2}-\\d{2}\"(?:\\s*,\\s*\"[^\"]*\"\\s*)*]")
        .findAll(block)
    val bars = rows.mapNotNull { m ->
        val tokens = Regex("\"([^\"]*)\"").findAll(m.value).map { it.groupValues[1] }.toList()
        if (tokens.size < 6) return@mapNotNull null
        val open = tokens[1].toDoubleOrNull() ?: return@mapNotNull null
        val close = tokens[2].toDoubleOrNull() ?: return@mapNotNull null
        val high = tokens[3].toDoubleOrNull() ?: return@mapNotNull null
        val low = tokens[4].toDoubleOrNull() ?: return@mapNotNull null
        val vol = tokens[5].toDoubleOrNull() ?: return@mapNotNull null
        DailyBar(tokens[0], open, close, high, low, vol.toLong())
    }.toList()
    return bars.takeIf { it.isNotEmpty() }
}

/** 取 JSON 对象里 key 对应的数组整段文本（按括号深度匹配外层闭合，兼容嵌套数组） */
private fun extractArray(raw: String, key: String): String? {
    val idx = raw.indexOf("\"$key\"")
    if (idx < 0) return null
    val start = raw.indexOf('[', idx)
    if (start < 0) return null
    var depth = 0
    for (i in start until raw.length) {
        when (raw[i]) {
            '[' -> depth++
            ']' -> {
                depth--
                if (depth == 0) return raw.substring(start, i + 1)
            }
        }
    }
    return null
}

/** Match the instrument and use the trading date supplied by the exchange feed. */
fun parseMinuteData(raw: String, marketCode: String): IntradaySnapshot? = runCatching {
    val response = JSONObject(raw)
    if (response.optInt("code", -1) != 0) return null
    val series = response.getJSONObject("data").getJSONObject(marketCode).getJSONObject("data")
    val date = LocalDate.parse(series.getString("date"), DateTimeFormatter.BASIC_ISO_DATE)
    val rows = series.getJSONArray("data")
    val whitespace = Regex("\\s+")
    val points = buildList {
        for (i in 0 until rows.length()) {
            val fields = rows.optString(i).trim().split(whitespace)
            if (fields.size < 4) continue
            val minute = parseMinuteIndex(fields[0]) ?: continue
            val price = fields[1].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: continue
            val volume = fields[2].toLongOrNull() ?: continue
            val amount = fields[3].toDoubleOrNull()?.takeIf { it.isFinite() } ?: continue
            add(MinutePoint(minute, price, volume, amount, fields[0]))
        }
    }.sortedBy { it.hhmm }
    if (points.isEmpty()) null else IntradaySnapshot(date, points)
}.getOrNull()

/** "0930" → 交易分钟索引（9:30=0；11:30=120；午休压缩：13:00 从 120 继续；15:00=240） */
fun parseMinuteIndex(hhmm: String): Int? {
    if (hhmm.length != 4 || hhmm.any { it !in '0'..'9' }) return null
    val h = hhmm.substring(0, 2).toIntOrNull() ?: return null
    val m = hhmm.substring(2, 4).toIntOrNull() ?: return null
    if (m !in 0..59) return null
    val minutes = h * 60 + m
    return when (minutes) {
        in 570..690 -> minutes - 570
        in 780..900 -> 120 + minutes - 780
        else -> null
    }
}
