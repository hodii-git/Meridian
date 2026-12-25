package com.meridian.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ApiException(val code: Int, message: String) : Exception("Binance $code: $message")

data class Candle(val openTime: Long, val open: Double, val high: Double, val low: Double, val close: Double, val closeTime: Long,
    val quoteVolume: Double = 0.0, val trades: Double = 0.0, val takerBuy: Double = 0.0)

enum class Side(val sign: Int) { LONG(1), SHORT(-1) }

data class Filters(val tick: BigDecimal, val step: BigDecimal, val minQty: Double, val minNotional: Double)
data class Position(val symbol: String, val amount: Double, val entry: Double, val mark: Double)
data class Stop(val id: String, val side: Side, val trigger: Double)

/** The engine talks to this, so it can be tested against a fake exchange. */
interface Exchange {
    fun now(): Long
    fun price(symbol: String): Double
    fun equity(): Double
    fun positions(): List<Position>
    fun filters(symbol: String): Filters
    fun prepare(symbol: String, leverage: Int)
    fun market(symbol: String, buy: Boolean, qty: String, reduceOnly: Boolean)
    fun stops(symbol: String): List<Stop>
    fun placeStop(symbol: String, positionSide: Side, qty: String, trigger: String)
    fun placeTarget(symbol: String, positionSide: Side, qty: String, trigger: String)
    fun hasTarget(symbol: String): Boolean
    fun liquidation(symbol: String): Double?
    fun cancelAll(symbol: String)
}

fun floorTo(v: Double, step: BigDecimal): String =
    BigDecimal.valueOf(v).divide(step, 0, RoundingMode.DOWN).multiply(step).stripTrailingZeros().toPlainString()

fun sign(secret: String, payload: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    return mac.doFinal(payload.toByteArray()).joinToString("") { "%02x".format(it) }
}

class Binance(private val key: String, private val secret: String, testnet: Boolean) : Exchange, Market {
    private val base = if (testnet) "https://demo-fapi.binance.com" else "https://fapi.binance.com"
    private var offset: Long? = null
    private var info: Map<String, Filters>? = null

    override fun now(): Long = System.currentTimeMillis() + (offset ?: sync())

    private fun sync(): Long {
        val t0 = System.currentTimeMillis()
        val server = call("GET", "/fapi/v1/time").obj()["serverTime"].num().toLong()
        return (server - (t0 + System.currentTimeMillis()) / 2).also { offset = it }
    }

    /** No automatic retry: a lost reply to an order may still have executed. The engine reconciles instead. */
    private fun call(method: String, path: String, params: List<Pair<String, String>> = emptyList(), signed: Boolean = false): Any? {
        var query = params.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }
        if (signed) {
            val extra = "recvWindow=5000&timestamp=${now()}"
            query = if (query.isEmpty()) extra else "$query&$extra"
            query += "&signature=${sign(secret, query)}"
        }
        val conn = URL(base + path + if (query.isEmpty()) "" else "?$query").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            if (key.isNotEmpty()) conn.setRequestProperty("X-MBX-APIKEY", key)
            val status = conn.responseCode
            val body = (if (status < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (status >= 400) {
                val err = runCatching { Json.parse(body).obj() }.getOrNull()
                val code = err?.get("code")?.num()?.toInt() ?: status
                if (code == -1021) offset = null
                throw ApiException(code, err?.get("msg")?.toString() ?: "HTTP $status")
            }
            return Json.parse(body)
        } finally { conn.disconnect() }
    }

    private fun klines(symbol: String, interval: String, limit: Int, end: Long?): List<Candle> {
        val q = mutableListOf("symbol" to symbol, "interval" to interval, "limit" to "$limit")
        if (end != null) q += "endTime" to "$end"
        return call("GET", "/fapi/v1/klines", q).arr().map { candle(it.arr()) }
    }

    /** Candles opening in [start, end], for backtests. */
    fun range(symbol: String, interval: String, start: Long, end: Long, limit: Int): List<Candle> =
        call("GET", "/fapi/v1/klines", listOf("symbol" to symbol, "interval" to interval, "startTime" to "$start",
            "endTime" to "$end", "limit" to "$limit")).arr().map { candle(it.arr()) }

    /** Funding time to rate. */
    /** Binance returns at most 1000 rates at a time, oldest first, so longer spans are paged. */
    fun funding(symbol: String, start: Long, end: Long): List<Pair<Long, Double>> {
        val all = ArrayList<Pair<Long, Double>>()
        var from = start
        while (from <= end) {
            val page = call("GET", "/fapi/v1/fundingRate", listOf("symbol" to symbol, "startTime" to "$from", "endTime" to "$end", "limit" to "1000"))
                .arr().map { it.obj() }.map { it["fundingTime"].num().toLong() to it["fundingRate"].num() }
            all.addAll(page)
            if (page.size < 1000) break
            from = page.last().first + 1
        }
        return all
    }

    private fun candle(a: List<Any?>) = Candle(a[0].num().toLong(), a[1].num(), a[2].num(), a[3].num(), a[4].num(),
        a[6].num().toLong(), a[7].num(), a[8].num(), a[10].num())

    override fun universe(): Set<String> = call("GET", "/fapi/v1/exchangeInfo").obj()["symbols"].arr().map { it.obj() }
        .filter { it["contractType"] == "PERPETUAL" && it["quoteAsset"] == "USDT" && it["status"] == "TRADING" }
        .map { it["symbol"] as String }.toSet()

    override fun days(symbol: String, count: Int): Map<Long, DayBar> {
        val t = now()
        return klines(symbol, "1d", count + 1, null).filter { it.closeTime < t }
            .associate { it.openTime / DAY to DayBar(it.close, it.quoteVolume, buyers = it.takerBuy / it.quoteVolume) }
    }

    override fun dailyFunding(symbol: String, fromDay: Long): Map<Long, Double> =
        funding(symbol, fromDay * DAY, now()).groupBy { it.first / DAY }.mapValues { d -> d.value.sumOf { it.second } }

    override fun recent(symbol: String, count: Int): List<Candle> {
        val t = now()
        return klines(symbol, "2h", count + 1, null).filter { it.closeTime < t }
    }

    override fun price(symbol: String) = call("GET", "/fapi/v1/ticker/price", listOf("symbol" to symbol)).obj()["price"].num()

    override fun equity() = call("GET", "/fapi/v3/account", signed = true).obj()["totalMarginBalance"].num()

    override fun positions() = call("GET", "/fapi/v3/positionRisk", signed = true).arr().map { it.obj() }
        .map { Position(it["symbol"] as String, it["positionAmt"].num(), it["entryPrice"].num(), it["markPrice"].num()) }
        .filter { it.amount != 0.0 }

    fun account() = call("GET", "/fapi/v3/account", signed = true).obj()
    fun positionDetails() = call("GET", "/fapi/v3/positionRisk", signed = true).arr().map { it.obj() }.filter { it["positionAmt"].num() != 0.0 }
    fun userTrades(symbol: String) = call("GET", "/fapi/v1/userTrades", listOf("symbol" to symbol, "limit" to "200"), true).arr().map { it.obj() }
    fun income(since: Long) = call("GET", "/fapi/v1/income", listOf("startTime" to "$since", "limit" to "1000"), true).arr().map { it.obj() }

    override fun filters(symbol: String): Filters {
        val all = info ?: call("GET", "/fapi/v1/exchangeInfo").obj()["symbols"].arr().map { it.obj() }.associate { s ->
            val f = s["filters"].arr().map { it.obj() }.associateBy { it["filterType"] as String }
            (s["symbol"] as String) to Filters(
                BigDecimal(f["PRICE_FILTER"]?.get("tickSize")?.toString() ?: "0.01"),
                BigDecimal(f["LOT_SIZE"]?.get("stepSize")?.toString() ?: "0.001"),
                f["LOT_SIZE"]?.get("minQty")?.num() ?: 0.001,
                f["MIN_NOTIONAL"]?.get("notional")?.num() ?: 5.0)
        }.also { info = it }
        return all[symbol] ?: error("Unknown symbol $symbol")
    }

    override fun prepare(symbol: String, leverage: Int) {
        val hedge = call("GET", "/fapi/v1/positionSide/dual", signed = true).obj()["dualSidePosition"] as Boolean
        check(!hedge) { "Set Binance Futures to One-way position mode, then restart" }
        try { call("POST", "/fapi/v1/marginType", listOf("symbol" to symbol, "marginType" to "ISOLATED"), true) }
        catch (e: ApiException) { if (e.code != -4046) throw e } // already isolated
        call("POST", "/fapi/v1/leverage", listOf("symbol" to symbol, "leverage" to "$leverage"), true)
    }

    override fun market(symbol: String, buy: Boolean, qty: String, reduceOnly: Boolean) {
        call("POST", "/fapi/v1/order", listOf("symbol" to symbol, "side" to if (buy) "BUY" else "SELL", "type" to "MARKET",
            "quantity" to qty, "reduceOnly" to "$reduceOnly", "newOrderRespType" to "RESULT"), true)
    }

    override fun stops(symbol: String) = call("GET", "/fapi/v1/openAlgoOrders", listOf("symbol" to symbol), true).arr().map { it.obj() }
        .filter { it["orderType"] == "STOP_MARKET" }
        .map { Stop(it["algoId"].num().toLong().toString(), if (it["side"] == "SELL") Side.LONG else Side.SHORT, it["triggerPrice"].num()) }

    override fun placeStop(symbol: String, positionSide: Side, qty: String, trigger: String) {
        call("POST", "/fapi/v1/algoOrder", listOf("algoType" to "CONDITIONAL", "symbol" to symbol,
            "side" to if (positionSide == Side.LONG) "SELL" else "BUY", "type" to "STOP_MARKET",
            "triggerPrice" to trigger, "quantity" to qty, "reduceOnly" to "true", "workingType" to "MARK_PRICE"), true)
    }

    override fun placeTarget(symbol: String, positionSide: Side, qty: String, trigger: String) {
        call("POST", "/fapi/v1/algoOrder", listOf("algoType" to "CONDITIONAL", "symbol" to symbol,
            "side" to if (positionSide == Side.LONG) "SELL" else "BUY", "type" to "TAKE_PROFIT_MARKET",
            "triggerPrice" to trigger, "quantity" to qty, "reduceOnly" to "true", "workingType" to "MARK_PRICE"), true)
    }

    override fun hasTarget(symbol: String) = call("GET", "/fapi/v1/openAlgoOrders", listOf("symbol" to symbol), true).arr()
        .any { it.obj()["orderType"] == "TAKE_PROFIT_MARKET" }

    override fun liquidation(symbol: String): Double? = positionDetails().firstOrNull { it["symbol"] == symbol }
        ?.get("liquidationPrice")?.num()?.takeIf { it > 0 }

    override fun cancelAll(symbol: String) {
        call("DELETE", "/fapi/v1/algoOpenOrders", listOf("symbol" to symbol), true)
        call("DELETE", "/fapi/v1/allOpenOrders", listOf("symbol" to symbol), true)
    }
}
