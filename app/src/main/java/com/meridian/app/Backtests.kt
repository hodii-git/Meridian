package com.meridian.app

import com.meridian.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val DAY = Trend.DAY
/** The test the live lock asks for: three years, ending within the last week. */
private const val PASS_DAYS = 1095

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
    private val api = Binance("", "", testnet = false) // public prices, no keys

    private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }

    fun stop() { cancel = true }

    @Synchronized
    fun start(a: JSONObject) {
        require(!running) { "A backtest is already running" }
        val day = utc("yyyy-MM-dd")
        val from = day.parse(a.getString("from"))!!.time / DAY
        val typed = a.optString("to")
        val newest = System.currentTimeMillis() / DAY - 1 // the last finished day
        val to = if (typed.isEmpty()) newest else minOf(day.parse(typed)!!.time / DAY, newest)
        require(from >= day.parse("2020-04-01")!!.time / DAY) { "Start on or after 1 April 2020" }
        require(from <= to) { "The From date must be before the To date" }
        val balance = a.getString("balance").toDouble()
        require(balance >= 100) { "Start with at least 100 USDT" }
        val lev = a.getString("lev").toDouble()
        require(lev >= 1 && lev <= 3) { "Leverage must be 1 to 3 for this strategy" }
        val risk = settings.risk.copy(maxLeverage = lev)
        val halts = a.getBoolean("halts")
        val symbols = settings.symbols
        val passKey = settings.passKey()
        val countsForLive = !halts && to - from + 1 >= PASS_DAYS && newest - to <= 7 && lev == settings.risk.maxLeverage
        warning = "The coins are ones that are large today, which flatters past results. The short rule was chosen after seeing 2025-2026. Positions under Binance's minimum order are not skipped here."
        events.clear()
        startBalance = balance; status = "Loading market data"; last = null; percent = 0; step = "Starting"; curve.clear()
        cancel = false; running = true
        Thread {
            try {
                // The same 500 days of history the live bot reads, before the first tested day
                val data = (symbols + Trend.MARKET).distinct().let { all ->
                    all.mapIndexed { n, s ->
                        check(!cancel) { "Stopped" }
                        loading(n * 100 / all.size, "Prices: $s")
                        val c = cache.candles(s, "1d", (from - 500) * DAY, (to + 1) * DAY - 1) { x, y -> paced { api.range(s, "1d", x, y) } }
                        require(c.isNotEmpty()) { "No price history for $s in these dates" }
                        s to c
                    }.toMap()
                }
                loading(0, "Testing")
                val total = (to - from + 1).toInt()
                // Slowed down so each day and trade can be watched: about half a minute for long tests
                val pause = (30_000L / total).coerceIn(5L, 250L)
                var count = 0
                val report = Backtest.portfolio(data, risk, window = total, start = balance, traded = symbols.toSet(), from = from, to = to, halts = halts,
                    event = { t, line -> add("${day.format(Date(t))}  $line") },
                    progress = { p ->
                        check(!cancel) { "Stopped" }
                        update(p, "Running: ${day.format(Date(p.time - DAY))}")
                        loading(minOf(100, ++count * 100 / total), "Testing ${day.format(Date(p.time - DAY))}")
                        Thread.sleep(pause)
                    })
                val halted = last?.halted
                verdict(report, countsForLive && halted == null, passKey)
                finish(halted?.let { "Halted: $it" } ?: "Done")
            } catch (e: Exception) {
                finish(if (cancel) "Stopped early" else "Failed: ${e.message}")
                if (!cancel) settings.log("Backtest failed: ${e.message}")
            } finally { done() }
        }.start()
    }

    private fun <T> paced(f: () -> T): T {
        var tries = 0
        while (true) {
            check(!cancel) { "Stopped" }
            Thread.sleep(150)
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

    private fun verdict(r: Report, counts: Boolean, passKey: String) {
        if (counts) settings.store.put("passed16", if (r.passes) "${System.currentTimeMillis()}|$passKey" else null)
        settings.store.put("result16", JSONObject().put("at", System.currentTimeMillis()).put("ret", r.returnPct)
            .put("year", r.lastYearPct).put("dd", r.maxDrawdownPct).put("trades", r.trades.size).put("win", r.winRate)
            .put("pf", r.profitFactor).put("days", r.days).put("why", r.failures.joinToString(", ")).put("counts", counts).toString())
        settings.log("Backtest: $r")
    }

    @Synchronized private fun add(line: String) { events.addFirst(line); if (events.size > 500) events.removeLast() }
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
