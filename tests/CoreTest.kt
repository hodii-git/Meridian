import com.meridian.core.*
import java.math.BigDecimal

class Mem : Store { val m = HashMap<String, String>()
    override fun get(key: String) = m[key]
    override fun put(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value } }

class Fake(var data: List<Candle>) : Exchange {
    var equity = 10_000.0
    var pos: Position? = null
    val stops = ArrayList<Stop>()
    var rejectStops = false
    var loseReply = false
    var orders = 0
    var lag = 1000L
    var prepares = 0
    private var id = 0
    override fun now() = data.last().closeTime + lag
    override fun candles(symbol: String, interval: String, limit: Int) = data.takeLast(limit)
    override fun price(symbol: String) = data.last().close
    override fun equity() = equity
    override fun positions() = listOfNotNull(pos)
    override fun filters(symbol: String) = Filters(BigDecimal("0.1"), BigDecimal("0.001"), 0.001, 5.0)
    override fun prepare(symbol: String, leverage: Int) { prepares++ }
    override fun market(symbol: String, buy: Boolean, qty: String, reduceOnly: Boolean) {
        orders++
        pos = if (reduceOnly) null else Position(symbol, qty.toDouble() * if (buy) 1 else -1, price(symbol), price(symbol))
        if (loseReply) throw RuntimeException("timeout")
    }
    override fun stops(symbol: String) = stops.toList()
    override fun placeStop(symbol: String, positionSide: Side, qty: String, trigger: String) {
        if (rejectStops) throw ApiException(-2021, "would trigger")
        stops.add(Stop("${id++}", positionSide, trigger.toDouble()))
    }
    override fun cancelStop(id: String) { stops.removeAll { it.id == id } }
    override fun cancelAll(symbol: String) { stops.clear() }
}

var passed = 0
fun t(name: String, f: () -> Unit) { f(); passed++; println("ok  $name") }
fun bar(i: Int, o: Double, c: Double) = Candle(i * 14_400_000L, o, maxOf(o, c) + 1, minOf(o, c) - 1, c, (i + 1) * 14_400_000L - 1)
/** Flat, then a breakout on the last bar. */
fun breakout() = List(260) { bar(it, 100.0, 100.0) } + bar(260, 100.0, 103.0)
val cfg = Config(symbols = listOf("BTCUSDT"))

fun main() {
    t("HMAC matches the RFC 4231 vector") { check(sign("Jefe", "what do ya want for nothing?") == "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843") }
    t("JSON parsing") { val v = Json.parse("""{"a":[1,"2\n",true,null],"b":{"c":-1.5e2}}""").obj(); check(v["a"].arr()[1] == "2\n" && v["b"].obj()["c"].num() == -150.0) }
    t("quantity floors to step") { check(floorTo(0.123456, BigDecimal("0.001")) == "0.123") }
    t("sizing respects risk and leverage") {
        val r = Risk()
        check(r.size(10_000.0, 100.0, 90.0) == 5.0)
        check(r.size(10_000.0, 100.0, 99.99) == 200.0)
        check(r.size(10_000.0, 100.0, 90.0, 20_000.0) == 0.0)
    }
    t("no lookahead: future bars do not change a signal") {
        val a = breakout()
        val b = a + List(20) { bar(261 + it, 500.0, 50.0) }
        check(Series(a, Params()).signal(260) == Side.LONG && Series(b, Params()).signal(260) == Side.LONG)
    }
    t("trail only tightens") { val s = Series(breakout(), Params()); check(s.trail(Side.LONG, 99.0, 90.0, 260) == 99.0 && s.trail(Side.SHORT, 101.0, 130.0, 260) == 101.0) }
    t("backtest loses on a failed breakout, including costs") {
        val d = breakout() + bar(261, 103.0, 103.0) + bar(262, 103.0, 80.0)
        val r = Backtest.run(d, Params(), Risk())
        check(r.trades.size >= 1 && r.trades[0].pnl < 0 && r.trades[0].r < -1.0) { r.toString() }
    }
    t("walk-forward runs on noisy data") {
        val rnd = java.util.Random(7); var px = 100.0
        val d = List(4000) { val o = px; px *= 1 + rnd.nextGaussian() * 0.012; bar(it, o, px) }
        val r = Backtest.walkForward(d, Risk()).first
        println("    random walk: $r")
        check(!r.passes)
    }
    t("entry places a stop") { val x = Fake(breakout()); Engine(x, Mem(), cfg) {}.cycle(); check(x.pos!!.amount > 0 && x.stops.size == 1 && x.stops[0].trigger < 103) }
    t("rejected stop closes the position") { val x = Fake(breakout()).apply { rejectStops = true }; Engine(x, Mem(), cfg) {}.cycle(); check(x.pos == null) }
    t("lost order reply: still protected, no duplicate") {
        val x = Fake(breakout()).apply { loseReply = true }; val e = Engine(x, Mem(), cfg) {}
        e.cycle(); check(x.pos != null && x.stops.size == 1); e.cycle(); check(x.orders == 1)
    }
    t("same candle is not re-entered after a stop-out") {
        val x = Fake(breakout()); val e = Engine(x, Mem(), cfg) {}
        e.cycle(); x.pos = null; x.stops.clear(); e.cycle(); check(x.orders == 1 && x.pos == null)
    }
    t("missing stop is restored") { val x = Fake(breakout()); val e = Engine(x, Mem(), cfg) {}; e.cycle(); x.stops.clear(); e.cycle(); check(x.stops.size == 1) }
    t("trailing replaces the stop") {
        val x = Fake(breakout()); val e = Engine(x, Mem(), cfg) {}
        e.cycle(); val first = x.stops[0].trigger
        x.data = x.data + bar(261, 103.0, 130.0); x.pos = x.pos!!.copy(mark = 130.0); e.cycle()
        check(x.stops.size == 1 && x.stops[0].trigger > first)
    }
    t("daily loss halts and flattens, and stays halted") {
        val x = Fake(breakout()); val e = Engine(x, Mem(), cfg) {}
        e.cycle(); x.equity = 9_600.0; e.cycle()
        check(e.halted != null && x.pos == null && x.stops.isEmpty())
        x.data = x.data + bar(261, 103.0, 110.0); e.cycle(); check(x.orders == 2)
    }
    t("stale signal is not traded") { val x = Fake(breakout()).apply { lag = 3_600_000 }; Engine(x, Mem(), cfg) {}.cycle(); check(x.orders == 0) }
    t("margin setup is applied after an inherited position closes") {
        val x = Fake(List(260) { bar(it, 100.0, 100.0) }).apply { pos = Position("BTCUSDT", 1.0, 100.0, 100.0) }
        val e = Engine(x, Mem(), cfg) {}; e.cycle(); check(x.prepares == 0); x.pos = null; e.cycle(); check(x.prepares == 1)
    }
    t("manual close flattens and removes the stop") { val x = Fake(breakout()); val e = Engine(x, Mem(), cfg) {}; e.cycle(); e.closeSymbol("BTCUSDT"); check(x.pos == null && x.stops.isEmpty()) }
    t("breakout levels match the next signal") {
        val d = List(260) { bar(it, 100.0, 100.0) }; val (hi, lo) = Series(d, Params()).breakoutLevels(259)
        check(hi == 101.0 && lo == 99.0)
        check(Series(d + bar(260, 100.0, hi + 0.5), Params()).signal(260) == Side.LONG)
    }
    t("walk-forward reports progress and reasons") {
        var last = 0 to 0; val d = List(4000) { bar(it, 100.0, 100.0) }
        val r = Backtest.walkForward(d, Risk()) { a, b -> last = a to b }.first
        check(last.first == last.second && last.first > 0 && r.failures.isNotEmpty())
    }
    println("$passed tests passed")
}
