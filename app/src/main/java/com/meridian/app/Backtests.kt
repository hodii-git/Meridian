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

    private fun pages(symbol: String, interval: String, start: Long, end: Long, limit: Int, wait: Long): List<Candle> {
        val all = ArrayList<Candle>()
        var from = start
        while (from <= end) {
            val page = paced(wait) { api.range(symbol, interval, from, end, limit) }
            all.addAll(page)
            if (page.size < limit) break
            from = page.last().openTime + 1
        }
        return all
    }

    override fun universe() = paced(100) { api.universe() }
    override fun twoHour(symbol: String, start: Long, end: Long) = cache.candles(symbol, "2h", start, end) { a, b -> pages(symbol, "2h", a, b, 499, 60) }
    override fun oneMinute(symbol: String, start: Long, end: Long) = cache.candles(symbol, "1m", start, end) { a, b -> pages(symbol, "1m", a, b, 1500, 300) }
    override fun funding(symbol: String, start: Long, end: Long) = cache.funding(symbol, start, end) { a, b -> paced(650) { api.funding(symbol, a, b) } }
}

/** Runs one backtest in the background and keeps what the screen shows. */
class Backtests(private val settings: Settings, private val cache: CandleCache, private val done: () -> Unit) {
    @Volatile private var cancel = false
    @Volatile private var running = false
    private var status = ""
    private var warning = ""
    private var percent = 0
    private var step = ""
    private var startBalance = 0.0
    private var last: Progress? = null
    private val curve = ArrayList<Double>()
    private val events = ArrayDeque<String>()

    private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }

    fun stop() { cancel = true }

    @Synchronized
    fun start(a: JSONObject) {
        require(!running) { "A backtest is already running" }
        val day = utc("yyyy-MM-dd")
        val from = day.parse(a.getString("from"))!!.time
        val to = minOf(day.parse(a.getString("to"))!!.time + 86_400_000, System.currentTimeMillis() / BAR * BAR)
        require(from >= day.parse("2020-03-01")!!.time) { "Start on or after 1 March 2020" }
        require(from < to) { "The From date must be before the To date" }
        val balance = a.getString("balance").toDouble()
        require(balance >= 100) { "Start with at least 100 USDT" }
        val risk = settings.risk.copy(leverage = a.getString("lev").toInt())
        val halts = a.getBoolean("halts")
        warning = (if (from < day.parse("2026-01-01")!!.time) "The model was trained on data before 2026, so results for those dates are inflated and do not show what it would have done. " else "") +
            "Coins Binance has delisted are missing. Liquidation price is approximate."
        startBalance = balance; status = "Loading market data"; last = null; percent = 0; step = "Getting the coin list"; curve.clear(); events.clear()
        cancel = false; running = true
        Thread {
            try {
                val stamp = utc("dd MMM yy HH:mm")
                Backtest(BinanceHistory(cache) { cancel }, settings.model, risk, balance, halts, { cancel },
                    { t, line -> add("${stamp.format(Date(t))}  $line") },
                    { p -> update(p, "Running: ${day.format(Date(p.time))}") }, ::loading).run(from, to)
                finish(if (cancel) "Stopped early" else "Done")
            } catch (e: Exception) { finish(if (cancel) "Stopped early" else "Failed: ${e.message}") }
            finally { done() }
        }.start()
    }

    @Synchronized private fun add(line: String) { events.addFirst(line); if (events.size > 300) events.removeLast() }
    @Synchronized private fun update(p: Progress, text: String) {
        last = p; status = text; curve.add(p.equity)
        // Halve the resolution when the chart gets long
        if (curve.size > 600) { val half = curve.filterIndexed { i, _ -> i % 2 == 0 }; curve.clear(); curve.addAll(half) }
    }
    @Synchronized private fun loading(done: Int, text: String) { percent = done; step = text }
    @Synchronized private fun finish(text: String) { status = text; running = false }

    @Synchronized
    fun state(): JSONObject {
        val p = last
        return JSONObject().put("running", running).put("status", status).put("percent", percent).put("step", step).put("warning", warning).put("start", startBalance)
            .put("equity", p?.equity ?: startBalance).put("wallet", p?.wallet ?: startBalance).put("open", p?.open ?: 0)
            .put("trades", p?.trades ?: 0).put("wins", p?.wins ?: 0).put("liquidations", p?.liquidations ?: 0)
            .put("drawdown", p?.drawdown ?: 0.0).put("curve", JSONArray(curve)).put("events", JSONArray(events.toList()))
    }
}
