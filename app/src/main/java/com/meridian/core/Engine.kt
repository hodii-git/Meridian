package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

interface Store {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

data class Config(val risk: Risk = Risk())

/** Public market data. Signals always come from the real market, also when orders go to testnet. */
interface Market {
    fun now(): Long
    /** Tradable USDT perpetuals and when each was listed. */
    fun universe(): Map<String, Long>
    /** Closed 2 hour candles, oldest first. */
    fun bars(symbol: String, count: Int): List<Candle>
}

/**
 * Shorts tired top gainers. The exchange is the source of truth for positions.
 * The bot manages ONLY the positions it opened itself; anything else on the account is left alone.
 * Invariant: none of its positions is ever left without a stop.
 */
class Engine(
    private val ex: Exchange, private val market: Market, private val model: Model,
    private val store: Store, private val cfg: Config, private val log: (String) -> Unit,
) {
    val halted: String? get() = store.get("halted")

    /** symbol -> time opened */
    private fun book(): MutableMap<String, Long> = (store.get("book") ?: "").split(",").filter { it.contains(':') }
        .associate { it.substringBefore(':') to it.substringAfter(':').toLong() }.toMutableMap()
    private fun save(b: Map<String, Long>) = store.put("book", b.entries.joinToString(",") { "${it.key}:${it.value}" })
    private fun forget(symbol: String) = save(book().apply { remove(symbol) })

    @Synchronized
    fun cycle(): String {
        val equity = ex.equity()
        val day = (ex.now() / 86_400_000).toString()
        if (store.get("day") != day) { store.put("day", day); store.put("dayStart", "$equity") }
        val peak = max(store.get("peak")?.toDouble() ?: equity, equity)
        store.put("peak", "$peak")
        val dayStart = store.get("dayStart")?.toDouble() ?: equity
        cfg.risk.breach(equity, dayStart, peak)?.let { if (halted == null) { log(it); kill(it) } }
        halted?.let { flatten(); return "HALTED: $it | equity %.2f".format(equity) }

        manage()
        val bar = market.now() / BAR
        val late = market.now() - bar * BAR
        if (store.get("scanned") != "$bar" && late <= ENTRY_WINDOW) {
            // Marked first: a failure part way through must never cause a second round of orders
            store.put("scanned", "$bar")
            scan(equity)
        }
        return "Running | equity %.2f | today %+.2f%% | shorts %d".format(equity, (equity / dayStart - 1) * 100, book().size)
    }

    private fun manage() {
        val open = ex.positions().associateBy { it.symbol }
        for ((symbol, since) in book()) {
            try {
                val pos = open[symbol]
                if (pos == null || pos.amount >= 0) {
                    // Closed by its stop or target, or by you
                    ex.cancelAll(symbol); forget(symbol); log("$symbol: trade ended")
                } else if (ex.now() - since >= HOLD) { close(symbol, pos); log("$symbol: closed, 48 hours up") }
                else protect(symbol, pos)
            } catch (e: Exception) { log("$symbol: ${e.message}") }
        }
    }

    private fun scan(equity: Double) {
        val listed = market.universe()
        var failed = 0
        val data = HashMap<String, List<Candle>>()
        for (symbol in listed.keys) {
            try { data[symbol] = market.bars(symbol, Exhaustion.BARS) }
            catch (e: ApiException) { if (e.code == 429 || e.code == 418 || e.code == -1003) throw e; failed++ }
            catch (e: Exception) { failed++ }
        }
        // A thin scan would rank the wrong coins
        if (failed > listed.size / 10) { log("Scan skipped: $failed of ${listed.size} coins did not load"); return }
        val signals = Exhaustion.scan(model, data, market.bars(MARKET, Exhaustion.BTC_BARS), listed)
        store.put("signals", signals.joinToString(";") { "${it.symbol},${it.change24h},${it.score},${it.rank}" })
        store.put("signalsAt", "${market.now()}")
        for (s in signals) {
            if (book().size >= MAX_OPEN || halted != null) break
            try { open(s, equity) } catch (e: Exception) { log("${s.symbol}: ${e.message}") }
        }
    }

    private fun open(s: Signal, equity: Double) {
        val symbol = s.symbol
        if (symbol in book() || ex.positions().any { it.symbol == symbol }) return
        val notional = equity * cfg.risk.size
        val used = ex.positions().sumOf { abs(it.amount) * it.mark }
        if (used + notional > equity * cfg.risk.maxExposure) { log("$symbol: no room left, skipped"); return }
        val f = ex.filters(symbol)
        ex.prepare(symbol, cfg.risk.leverage)
        val price = ex.price(symbol)
        val qtyText = floorTo(notional / price, f.step)
        val qty = qtyText.toDouble()
        if (qty < f.minQty || qty * price < f.minNotional) { log("$symbol: under Binance's minimum, skipped"); return }
        // Recorded BEFORE sending, so a lost reply still leaves the position managed
        save(book().apply { put(symbol, ex.now()) })
        try { ex.market(symbol, false, qtyText, false) }
        catch (e: Exception) { log("$symbol: order reply lost or rejected (${e.message})") }
        val pos = ex.positions().firstOrNull { it.symbol == symbol }
        if (pos == null) { forget(symbol); return }
        log("$symbol: shorted $qtyText, up %.0f%% in 24h".format(s.change24h * 100))
        protect(symbol, pos)
    }

    /** Stop 20% above the entry and target 15% below it, both resting on Binance. */
    private fun protect(symbol: String, pos: Position) {
        val f = ex.filters(symbol)
        val qty = floorTo(abs(pos.amount), f.step)
        var stop = pos.entry * (1 + STOP)
        // Liquidation must stay well beyond the stop
        val liq = ex.liquidation(symbol)?.takeIf { it > pos.entry } ?: cfg.risk.liquidation(pos.entry)
        stop = min(stop, pos.entry + (liq - pos.entry) * 0.8)
        val target = pos.entry * (1 - TARGET)
        if (pos.mark >= stop) { close(symbol, pos); log("$symbol: price is past the stop, closed"); return }
        if (pos.mark <= target) { close(symbol, pos); log("$symbol: target reached, closed"); return }
        if (ex.stops(symbol).none { it.side == Side.SHORT }) {
            try { ex.placeStop(symbol, Side.SHORT, qty, floorTo(stop, f.tick)); log("$symbol: stop set at ${floorTo(stop, f.tick)}") }
            catch (e: Exception) {
                log("$symbol: stop rejected (${e.message})")
                if (ex.stops(symbol).none { it.side == Side.SHORT }) { close(symbol, pos); log("$symbol: unprotected, closed") }
                return
            }
        }
        if (!ex.hasTarget(symbol)) {
            // The bot also watches the target itself, so a rejected order is not dangerous
            try { ex.placeTarget(symbol, Side.SHORT, qty, floorTo(target, f.tick)) }
            catch (e: Exception) { log("$symbol: target order rejected (${e.message})") }
        }
    }

    private fun close(symbol: String, pos: Position) {
        ex.market(symbol, true, floorTo(abs(pos.amount), ex.filters(symbol).step), true)
        ex.cancelAll(symbol)
        forget(symbol)
    }

    @Synchronized
    fun closeSymbol(symbol: String) {
        val pos = ex.positions().firstOrNull { it.symbol == symbol } ?: return
        ex.market(symbol, pos.amount < 0, floorTo(abs(pos.amount), ex.filters(symbol).step), true)
        ex.cancelAll(symbol)
        forget(symbol)
        log("$symbol: closed by you")
    }

    /** Emergency stop: halt first, then close everything the bot opened. */
    @Synchronized
    fun kill(reason: String = "Kill switch") {
        store.put("halted", reason)
        flatten()
    }

    private fun flatten() {
        for (symbol in book().keys) {
            try {
                val pos = ex.positions().firstOrNull { it.symbol == symbol }
                if (pos != null && pos.amount < 0) { close(symbol, pos); log("$symbol: closed") }
                else { ex.cancelAll(symbol); forget(symbol) }
            } catch (e: Exception) { log("$symbol: CLOSE FAILED, check Binance now. ${e.message}") }
        }
    }

    fun resume() {
        store.put("halted", null)
        store.put("peak", null)
        store.put("day", null)
    }

    companion object {
        const val STOP = 0.20
        const val TARGET = 0.15
        const val HOLD = 48 * 3_600_000L
        const val MAX_OPEN = 10
        const val ENTRY_WINDOW = 15 * 60_000L
    }
}
