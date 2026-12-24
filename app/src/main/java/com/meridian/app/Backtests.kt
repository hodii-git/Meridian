package com.meridian.app

import com.meridian.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Real market history, paced to stay inside Binance's public rate limits. */
private class BinanceHistory(private val cache: CandleCache, private val cancelled: () -> Boolean) : History {
    private val api = Binance("", "", testnet = false)

    private fun <T> paced(wait: Long, f: () -> T): T {
        var tries = 0
        while (true) {
            check(!cancelled()) { "Stopped" }
            Thread.sleep(wait)
            try { return f() }
            catch (e: ApiException) {
                if (e.code == 418 || ++tries > 3 || (e.code != 429 && e.code != -1003)) throw e
                Thread.sleep(60_000)
            } catch (e: java.io.IOException) {
                if (++tries > 3) throw e
                Thread.sleep(3_000)
            }
        }
    }

    override fun universe() = paced(100) { api.universe() }
    override fun daily(symbol: String, start: Long, end: Long) = cache.candles(symbol, "1d", start, end) { a, b -> paced(150) { api.range(symbol, "1d", a, b, 500) } }
    override fun funding(symbol: String, start: Long, end: Long) = cache.funding(symbol, start, end) { a, b ->
        val all = ArrayList<Pair<Long, Double>>()
        var from = a
        while (true) {
            val page = paced(650) { api.funding(symbol, from, b) }
            all.addAll(page)
            if (page.size < 1000) break
            from = page.last().first + 1
        }
        all
    }
}

/** Runs one backtest in the background and keeps what the screen shows. */
class Backtests(private val settings: Settings, private val cache: CandleCache, private val done: () -> Unit) {
    @Volatile private var cancel = false
    @Volatile private var running = false
    private var status = ""
    private var percent = 0
    private var step = ""
    private var startBalance = 0.0
    private var last: Progress? = null
    private val curve = ArrayList<Double>()
    private var warning = ""
    private val events = ArrayDeque<String>()

    private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }

    fun stop() { cancel = true }

    @Synchronized
    fun start(a: JSONObject) {
        require(!running) { "A backtest is already running" }
        val day = utc("yyyy-MM-dd")
        val from = day.parse(a.getString("from"))!!.time / DAY
        val typed = a.optString("to")
        // Day d needs the open of d+2
        val newest = System.currentTimeMillis() / DAY - 2
        val to = if (typed.isEmpty()) newest else minOf(day.parse(typed)!!.time / DAY, newest)
        require(from >= day.parse("2020-03-01")!!.time / DAY) { "Start on or after 1 March 2020" }
        require(from <= to) { "The From date must be before the To date" }
        val balance = a.getString("balance").toDouble()
        require(balance >= 100) { "Start with at least 100 USDT" }
        val risk = settings.risk.copy(leverage = a.getString("lev").toInt())
        val halts = a.getBoolean("halts")
        warning = "Coins Binance has delisted are missing. Liquidation price is approximate. The strategy was picked using 2021-2025, so those years look better than they should."
        events.clear()
        startBalance = balance; status = "Loading market data"; last = null; percent = 0; step = "Getting the coin list"; curve.clear()
        cancel = false; running = true
        Thread {
            try {
                Backtest(BinanceHistory(cache) { cancel }, risk, balance, { cancel },
                    { p -> update(p, "Running: ${day.format(Date(p.time))}") }, ::loading, halts = halts,
                    event = { t, line -> add("${day.format(Date(t))}  $line") }).run(from, to)
                finish(when { cancel -> "Stopped early"; last?.halted == true -> "Halted at the 30% drawdown limit"; else -> "Done" })
            } catch (e: Exception) { finish(if (cancel) "Stopped early" else "Failed: ${e.message}") }
            finally { done() }
        }.start()
    }

    @Synchronized private fun add(line: String) { events.addFirst(line); if (events.size > 300) events.removeLast() }
    @Synchronized private fun update(p: Progress, text: String) {
        last = p; status = text; curve.add(p.equity)
        if (curve.size > 600) { val half = curve.filterIndexed { i, _ -> i % 2 == 0 }; curve.clear(); curve.addAll(half) }
    }
    @Synchronized private fun loading(done: Int, text: String) { percent = done; step = text }
    @Synchronized private fun finish(text: String) { status = text; running = false }

    @Synchronized
    fun state(): JSONObject {
        val p = last
        return JSONObject().put("running", running).put("status", status).put("percent", percent).put("step", step).put("start", startBalance)
            .put("equity", p?.equity ?: startBalance).put("open", p?.open ?: 0).put("drawdown", p?.drawdown ?: 0.0).put("curve", JSONArray(curve))
            .put("warning", warning).put("events", JSONArray(events.toList())).put("wallet", p?.wallet ?: startBalance)
            .put("trades", p?.trades ?: 0).put("wins", p?.wins ?: 0).put("liquidations", p?.liquidations ?: 0)
            .put("coins", JSONArray(p?.coins?.map { JSONObject().put("symbol", it.symbol).put("pnl", it.pnl).put("trades", it.trades).put("wins", it.wins) } ?: emptyList<JSONObject>()))
    }
}
