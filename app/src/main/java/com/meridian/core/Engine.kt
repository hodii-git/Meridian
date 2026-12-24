package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

interface Store {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

val DEFAULT_SYMBOLS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT", "XRPUSDT", "TRXUSDT", "DOGEUSDT", "ZECUSDT", "ADAUSDT", "BCHUSDT")

data class Config(
    val symbols: List<String> = DEFAULT_SYMBOLS,
    val risk: Risk = Risk(),
)

/**
 * The exchange is the source of truth. Every cycle reconciles from it, so a restart, crash or lost
 * reply cannot leave the bot with a wrong picture. Invariant: no open position without a stop.
 * The engine manages ANY position on its configured symbols.
 */
class Engine(private val ex: Exchange, private val store: Store, private val cfg: Config, private val log: (String) -> Unit) {
    private val prepared = HashSet<String>()
    private val cache = HashMap<String, List<Candle>>()

    val halted: String? get() = store.get("halted")

    @Synchronized
    fun cycle(): String {
        val equity = ex.equity()
        val day = (ex.now() / 86_400_000).toString()
        if (store.get("day") != day) { store.put("day", day); store.put("dayStart", "$equity") }
        val peak = max(store.get("peak")?.toDouble() ?: equity, equity)
        store.put("peak", "$peak")
        val dayStart = store.get("dayStart")?.toDouble() ?: equity
        cfg.risk.breach(equity, dayStart, peak)?.let { if (halted == null) { log(it); kill(it) } }
        // While halted, keep retrying the flatten until nothing is left open
        halted?.let { flatten(); return "HALTED: $it | equity %.2f".format(equity) }

        for (symbol in cfg.symbols) {
            try { manage(symbol, equity) }
            catch (e: Exception) { log("$symbol: ${e.message}") }
        }
        return "Running | equity %.2f | today %+.2f%% | open %d".format(equity, (equity / dayStart - 1) * 100, ex.positions().size)
    }

    private fun manage(symbol: String, equity: Double) {
        if (symbol !in prepared) {
            // Do not change margin settings under an existing position
            if (ex.positions().none { it.symbol == symbol }) {
                ex.prepare(symbol, kotlin.math.ceil(cfg.risk.maxLeverage).toInt())
                prepared.add(symbol)
            }
        }
        val trend = trend(symbol) ?: return
        val i = trend.candles.lastIndex
        val day = "${trend.candles[i].closeTime}"
        if (store.get("$symbol.day") != day) rebalance(symbol, trend, i, equity, day)
        val pos = ex.positions().firstOrNull { it.symbol == symbol }
        if (pos != null) protect(symbol, pos, trend.stop[i], trend.strength[i])
        else if (ex.stops(symbol).isNotEmpty()) ex.cancelAll(symbol) // leftovers
    }

    /** Daily candles only change once a day, so they are fetched once a day. */
    private fun candles(symbol: String): List<Candle> {
        val old = cache[symbol]
        if (old != null && ex.now() < old.last().closeTime + Trend.DAY) return old
        return ex.candles(symbol, "1d", 500).also { if (it.isNotEmpty()) cache[symbol] = it }
    }

    private fun trend(symbol: String): Trend? {
        val own = candles(symbol)
        if (own.size <= Trend.WARMUP) { log("$symbol: not enough history"); return null }
        return Trend(own, Trend.downtrend(candles(Trend.MARKET)))
    }

    /** Once per daily close: move the position to its target. */
    private fun rebalance(symbol: String, trend: Trend, i: Int, equity: Double, day: String) {
        val price = ex.price(symbol)
        var pos = ex.positions().firstOrNull { it.symbol == symbol }
        var held = pos?.amount ?: 0.0
        val exposure = ex.positions().filter { it.symbol != symbol }.sumOf { abs(it.amount) * it.mark }
        val room = max(0.0, equity * cfg.risk.maxLeverage - exposure)
        val weight = cfg.risk.weight(trend.strength[i], trend.vol[i], cfg.symbols.size)
        var target = sign(weight) * min(abs(weight) * equity, room) / price
        val stop = trend.stop[i]
        if ((target > 0 && price <= stop) || (target < 0 && price >= stop)) target = 0.0
        // Reducing is always allowed. Adding only soon after the close, as the backtest does.
        val adding = target != 0.0 && (held * target <= 0 || abs(target) > abs(held))
        if (adding && ex.now() - trend.candles[i].closeTime > ADD_WINDOW) target = if (held * target > 0) held else 0.0
        if (!cfg.risk.worthTrading(held, target)) { store.put("$symbol.day", day); return }

        // Out first when the direction ends or flips. Marked only on success, so a failed exit is retried.
        if (pos != null && held * target <= 0) {
            close(symbol, pos)
            log("$symbol: closed, trend ended")
            held = 0.0
        }
        if (target == 0.0) { store.put("$symbol.day", day); return }

        val f = ex.filters(symbol)
        val grow = abs(target) > abs(held)
        val buy = target > held
        val qtyText = floorTo(abs(target - held), f.step)
        val qty = qtyText.toDouble()
        // Recorded BEFORE sending, so a timeout can never cause a second order
        store.put("$symbol.day", day)
        if (qty < f.minQty || (grow && qty * price < f.minNotional)) {
            if (grow) log("$symbol: position of %.0f USDT is under Binance's minimum, skipped".format(qty * price))
            return
        }
        var failure: Exception? = null
        try { ex.market(symbol, buy, qtyText, !grow) } catch (e: Exception) { failure = e }
        log("$symbol: ${if (buy) "bought" else "sold"} $qtyText" + (failure?.let { " (reply lost or rejected: ${it.message})" } ?: ""))
        store.put("$symbol.stop", null) // size changed, so the stop must be replaced
    }

    private fun protect(symbol: String, pos: Position, level: Double, strength: Double) {
        val side = if (pos.amount > 0) Side.LONG else Side.SHORT
        val f = ex.filters(symbol)
        val all = ex.stops(symbol)
        val mine = all.filter { it.side == side }.map { it.trigger }
        val current = if (side == Side.LONG) mine.maxOrNull() else mine.minOrNull()
        // A position the trend does not back (opened by hand) still gets a stop
        val wantedRaw = if (level > 0 && strength * side.sign > 0) level else current ?: (pos.entry * (1 - side.sign * 0.1))
        val wanted = floorTo(wantedRaw, f.tick)
        val qty = floorTo(abs(pos.amount), f.step)
        val tag = "$qty@$wanted"
        if (current != null && store.get("$symbol.stop") == tag) return

        if ((pos.mark - wanted.toDouble()) * side.sign <= 0) { log("$symbol: price is past the stop, closing"); close(symbol, pos); return }
        try {
            // New stop goes on before the old one comes off
            ex.placeStop(symbol, side, qty, wanted)
            log("$symbol: stop set at $wanted")
        } catch (e: Exception) {
            log("$symbol: stop rejected (${e.message})")
            if (ex.stops(symbol).none { it.side == side }) { log("$symbol: unprotected, closing"); close(symbol, pos) }
            return
        }
        all.forEach { ex.cancelStop(it.id) }
        store.put("$symbol.stop", tag)
    }

    private fun close(symbol: String, pos: Position) {
        ex.market(symbol, pos.amount < 0, floorTo(abs(pos.amount), ex.filters(symbol).step), true)
        ex.cancelAll(symbol)
    }

    /** Manual close of one position from the app. */
    @Synchronized
    fun closeSymbol(symbol: String) {
        val pos = ex.positions().firstOrNull { it.symbol == symbol } ?: return
        close(symbol, pos)
        log("$symbol: closed by you")
    }

    /** Emergency stop: halt first, then close everything on the configured symbols. */
    @Synchronized
    fun kill(reason: String = "Kill switch") {
        store.put("halted", reason)
        flatten()
    }

    private fun flatten() {
        for (symbol in cfg.symbols) {
            try {
                val pos = ex.positions().firstOrNull { it.symbol == symbol }
                if (pos != null) { close(symbol, pos); log("$symbol: closed") }
                else if (ex.stops(symbol).isNotEmpty()) ex.cancelAll(symbol)
            } catch (e: Exception) { log("$symbol: CLOSE FAILED, check Binance now. ${e.message}") }
        }
    }

    fun resume() {
        store.put("halted", null)
        store.put("peak", null)
        store.put("day", null)
    }

    private companion object { const val ADD_WINDOW = 6 * 3_600_000L }
}
