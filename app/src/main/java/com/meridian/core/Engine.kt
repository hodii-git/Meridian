package com.meridian.core

import kotlin.math.abs
import kotlin.math.max

interface Store {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

data class Config(val risk: Risk = Risk())

/** Public market data. Signals always come from the real market, also when orders go to testnet. */
interface Market {
    fun now(): Long
    /** Tradable USDT perpetuals. */
    fun universe(): Set<String>
    /** Finished UTC days, keyed by day number. */
    fun days(symbol: String, count: Int): Map<Long, DayBar>
    /** Funding rates summed per day number. */
    fun dailyFunding(symbol: String, fromDay: Long): Map<Long, Double>
    /** Finished 2 hour candles, oldest first. */
    fun recent(symbol: String, count: Int): List<Candle>
}

/**
 * Rebalances once a day to the strategy's long and short weights.
 * The bot manages ONLY positions it opened itself; anything else on the account is left alone.
 * Between rebalances the safety net (see Guard) watches each coin; the drawdown halt covers the whole account.
 * No stop orders rest on the exchange, so both work only while the bot is running.
 */
class Engine(
    private val ex: Exchange, private val market: Market,
    private val store: Store, private val cfg: Config, private val log: (String) -> Unit,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    val halted: String? get() = store.get("halted")

    private fun book(): MutableSet<String> = (store.get("book") ?: "").split(",").filter { it.isNotEmpty() }.toMutableSet()
    private fun save(b: Set<String>) = store.put("book", b.joinToString(","))

    @Synchronized
    fun cycle(): String {
        val equity = ex.equity()
        val day = ex.now() / DAY
        if (store.get("day") != "$day") { store.put("day", "$day"); store.put("dayStart", "$equity") }
        val peak = max(store.get("peak")?.toDouble() ?: equity, equity)
        store.put("peak", "$peak")
        val dayStart = store.get("dayStart")?.toDouble() ?: equity
        cfg.risk.breach(equity, peak)?.let { if (halted == null) { log(it); kill(it) } }
        halted?.let { flatten(); return "HALTED: $it | equity %.2f".format(equity) }

        val retryDue = ex.now() - (store.get("tried")?.toLong() ?: 0L) >= RETRY
        // A few minutes after midnight, so the last daily candle is final
        // The safety net first looks at the candle that closed, on the positions that were open during it
        watch(day, equity)
        if (store.get("done") != "$day" && ex.now() % DAY >= SETTLE && retryDue) {
            store.put("tried", "${ex.now()}")
            val targets = targets(day - 1)
            if (targets != null && rebalance(targets, equity)) store.put("done", "$day")
            watch(day, equity)
        }
        return "Running | equity %.2f | today %+.2f%% | positions %d".format(equity, (equity / dayStart - 1) * 100, book().size)
    }

    private fun guards(): MutableMap<String, Guard.State> = (store.get("guard") ?: "").split(";").filter { it.isNotEmpty() }
        .associateTo(HashMap()) { line ->
            val p = line.split(",")
            p[0] to Guard.State(p[1].toInt(), p[2].toDouble(), p[3].toDouble(), p[4].toBoolean(), p[5].toLong())
        }

    private fun saveGuards(g: Map<String, Guard.State>) = store.put("guard",
        g.entries.joinToString(";") { (s, v) -> "$s,${v.side},${v.peak},${v.entry},${v.out},${v.bar}" })

    /** Starts afresh every coin that is new or has changed side; forgets coins no longer wanted. */
    private fun guards(targets: Map<String, Double>): MutableMap<String, Guard.State> {
        val old = guards()
        return targets.filterValues { it != 0.0 }.entries.associateTo(HashMap()) { (s, w) ->
            val side = if (w > 0) 1 else -1
            s to (old[s]?.takeIf { it.side == side } ?: Guard.State(side))
        }
    }

    /** Runs the safety net: closes coins that reversed badly and reopens those that recovered. */
    private fun watch(day: Long, equity: Double) {
        if (store.get("targetDay65") != "${day - 1}" && store.get("targetDay65") != "${day - 2}") return
        val targets = decode(store.get("targets"))
        val states = guards(targets)
        val bar = (ex.now() - SETTLE) / BAR
        for ((s, state) in states.entries.toList()) {
            if (halted != null) break
            try {
                var next = state
                if (state.bar != bar) {
                    next = Guard.step(state, market.recent(s, Guard.CANDLES)).copy(bar = bar)
                    pause(60)
                }
                if (next.out && s in book()) {
                    if (!state.out) log("$s: safety exit, price reversed")
                    move(s, 0.0)
                } else if (state.out && !next.out && ex.positions().none { it.symbol == s && s !in book() }) {
                    log("$s: recovered, reopening")
                    // Stays marked out until the order goes through, so a failure is tried again
                    states[s] = state
                    saveGuards(states)
                    move(s, targets.getValue(s) * equity * cfg.risk.scale)
                }
                states[s] = next
            } catch (e: Exception) {
                log("$s: ${e.message}")
                if (e is ApiException && (e.code == 429 || e.code == 418 || e.code == -1003)) break
            }
            saveGuards(states)
        }
        saveGuards(states)
    }

    /** Weights decided on the close of [day], cached so a retry does not reload the market. */
    private fun targets(day: Long): Map<String, Double>? {
        if (store.get("targetDay65") == "$day") return decode(store.get("targets"))
        val symbols = market.universe().filter(Strategy::tradable)
        val data = HashMap<String, Map<Long, DayBar>>()
        var failed = 0
        for (s in symbols) {
            try { data[s] = market.days(s, Strategy.HISTORY); pause(60) }
            catch (e: ApiException) { if (e.code == 429 || e.code == 418 || e.code == -1003) throw e; failed++ }
            catch (e: Exception) { failed++ }
        }
        // A thin load would rank the wrong coins
        if (failed > symbols.size / 10 || data.values.none { day in it }) { log("Rebalance delayed: market data incomplete"); return null }
        for (s in Strategy.fundingNeeded(data, day)) {
            val funding = market.dailyFunding(s, day - Strategy.FUNDING_DAYS)
            data[s] = data.getValue(s).mapValues { (d, b) -> b.copy(funding = funding[d] ?: 0.0) }
            pause(700) // Binance limits funding history requests
        }
        val confidence = HashMap<String, Int>()
        val targets = Strategy.weights(data, day, confidence = confidence)
        store.put("confidence", confidence.entries.joinToString(";") { "${it.key},${it.value}" })
        store.put("targets", targets.entries.joinToString(";") { "${it.key},${it.value}" })
        store.put("targetDay65", "$day")
        store.put("signalsAt", "${market.now()}")
        return targets
    }

    private fun decode(s: String?) = (s ?: "").split(";").filter { it.isNotEmpty() }
        .associate { it.substringBefore(',') to it.substringAfter(',').toDouble() }

    /** Reductions go first to free margin. Returns false if anything should be retried. */
    private fun rebalance(targets: Map<String, Double>, equity: Double): Boolean {
        var ok = true
        val held = ex.positions().associateBy { it.symbol }
        val ours = book()
        val symbols = (ours + targets.keys).filter { it in ours || it !in held }
        fun value(s: String) = held[s]?.let { it.amount * it.mark } ?: 0.0
        val states = guards(targets)
        saveGuards(states)
        fun want(s: String) = if (states[s]?.out == true) 0.0 else (targets[s] ?: 0.0) * equity * cfg.risk.scale
        val ordered = symbols.sortedBy { if (abs(want(it)) < abs(value(it)) || want(it) * value(it) < 0) 0 else 1 }
        for (s in ordered) {
            if (halted != null) return false
            try { move(s, want(s)) } catch (e: Exception) { ok = false; log("$s: ${e.message}") }
        }
        if (ok) log("Rebalanced to ${targets.count { it.value > 0 }} longs and ${targets.count { it.value < 0 }} shorts")
        return ok
    }

    private fun position(symbol: String) = ex.positions().firstOrNull { it.symbol == symbol }

    private fun move(symbol: String, target: Double) {
        var pos = position(symbol)
        if (pos != null && (target == 0.0 || pos.amount * target < 0)) { close(symbol, pos); pos = null }
        if (target == 0.0) { save(book().apply { remove(symbol) }); return }
        // Testnet does not list every real coin
        val f = try { ex.filters(symbol) } catch (e: IllegalStateException) { log("$symbol: not on this exchange, skipped"); return }
        val price = ex.price(symbol)
        val change = abs(target) - abs(pos?.amount ?: 0.0) * price
        val qtyText = floorTo(abs(change) / price, f.step)
        val qty = qtyText.toDouble()
        val reduce = change < 0
        // Too small to trade: leave as is. Reducing orders have no minimum value.
        if (qty < f.minQty || (!reduce && qty * price < f.minNotional)) return
        if (!reduce) ex.prepare(symbol, cfg.risk.leverage)
        // Recorded BEFORE sending, so a lost reply still leaves the position managed
        save(book().apply { add(symbol) })
        ex.market(symbol, (target > 0) != reduce, qtyText, reduce)
        val score = (store.get("confidence") ?: "").split(";").firstOrNull { it.substringBefore(',') == symbol }?.substringAfter(',')
        log("$symbol: ${if (reduce) "reduced" else if (target > 0) "bought" else "shorted"} $qtyText" + (score?.let { " (confidence $it)" } ?: ""))
    }

    private fun close(symbol: String, pos: Position) {
        ex.market(symbol, pos.amount < 0, floorTo(abs(pos.amount), ex.filters(symbol).step), true)
        log("$symbol: closed")
    }

    @Synchronized
    fun closeSymbol(symbol: String) {
        position(symbol)?.let { close(symbol, it) }
        ex.cancelAll(symbol)
        save(book().apply { remove(symbol) })
    }

    /** Emergency stop: halt first, then close everything the bot opened. */
    @Synchronized
    fun kill(reason: String = "Kill switch") {
        store.put("halted", reason)
        flatten()
    }

    private fun flatten() {
        for (symbol in book()) {
            try { closeSymbol(symbol) }
            catch (e: Exception) { log("$symbol: CLOSE FAILED, check Binance now. ${e.message}") }
        }
    }

    fun resume() {
        store.put("halted", null)
        store.put("peak", null)
        store.put("done", null)
        store.put("tried", null)
    }

    companion object {
        const val SETTLE = 2 * 60_000L
        const val RETRY = 5 * 60_000L
    }
}
