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
        val amount = (pos?.amount ?: 0.0) + qty.toDouble() * if (buy) 1 else -1
        pos = if (kotlin.math.abs(amount) < 1e-9) null else Position(symbol, amount, price(symbol), price(symbol))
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
fun bar(i: Int, o: Double, c: Double) = Candle(i * 86_400_000L, o, maxOf(o, c) + 1, minOf(o, c) - 1, c, (i + 1) * 86_400_000L - 1)
/** Flat, then a breakout on the last day. */
fun flat(n: Int = 150) = List(n) { bar(it, 100.0, 100.0) }
fun breakout() = flat() + bar(150, 100.0, 103.0)
val cfg = Config(symbols = listOf("BTCUSDT"))
fun engine(x: Fake, m: Mem = Mem()) = Engine(x, m, cfg) {}
/** The day after: one more candle, price held by the fake. */
fun Fake.next(close: Double) { data = data + bar(data.size, data.last().close, close); pos = pos?.copy(mark = close) }

fun main() {
    t("HMAC matches the RFC 4231 vector") { check(sign("Jefe", "what do ya want for nothing?") == "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843") }
    t("JSON parsing") { val v = Json.parse("""{"a":[1,"2\n",true,null],"b":{"c":-1.5e2}}""").obj(); check(v["a"].arr()[1] == "2\n" && v["b"].obj()["c"].num() == -150.0) }
    t("quantity floors to step") { check(floorTo(0.123456, BigDecimal("0.001")) == "0.123") }
    t("all coins open use the chosen share of the balance, times leverage") {
        check(kotlin.math.abs((1..10).sumOf { Risk().weight(if (it % 2 == 0) 1.0 else -0.17, 0.3 * it, 10) * if (it % 2 == 0) 1 else -1 } - 0.75) < 1e-9)
        val r = Risk(size = 0.7, maxLeverage = 5.0)
        check(kotlin.math.abs(r.weight(0.17, 0.5, 10) - 0.35) < 1e-9 && r.weight(0.0, 0.5, 10) == 0.0)
        check(!r.worthTrading(1.0, 1.1) && r.worthTrading(1.0, 1.5) && r.worthTrading(1.0, 0.0))
    }
    t("no lookahead: future days do not change a signal") {
        val a = breakout(); val b = a + List(20) { bar(151 + it, 500.0, 50.0) }
        check(Trend(a).strength[150] == 1.0 && Trend(b).strength[150] == 1.0 && Trend(a).stop[150] == Trend(b).stop[150])
    }
    t("flat market stays out") { check(Trend(flat()).strength.all { it == 0.0 }) }
    t("backtest loses on a failed breakout, including costs") {
        val d = breakout() + bar(151, 103.0, 103.0) + bar(152, 103.0, 80.0)
        val r = Backtest.portfolio(mapOf("A" to d), Risk())
        check(r.returnPct < 0 && r.trades.size == 1 && r.trades[0].pnl < 0 && !r.passes) { r.toString() }
    }
    t("backtest does not profit from noise") {
        val data = (1..10).associate { s ->
            val rnd = java.util.Random(s.toLong()); var px = 100.0
            "S$s" to List(1300) { val o = px; px *= 1 + rnd.nextGaussian() * 0.035; bar(it, o, px) }
        }
        val r = Backtest.portfolio(data, Risk())
        println("    random walk: $r")
        check(!r.passes)
    }
    t("entry buys and places a stop") { val x = Fake(breakout()); engine(x).cycle(); check(x.pos!!.amount > 0 && x.stops.size == 1 && x.stops[0].trigger < 103) }
    t("rejected stop closes the position") { val x = Fake(breakout()).apply { rejectStops = true }; engine(x).cycle(); check(x.pos == null) }
    t("lost order reply: still protected, no duplicate") {
        val x = Fake(breakout()).apply { loseReply = true }; val e = engine(x)
        e.cycle(); check(x.pos != null && x.stops.size == 1); e.cycle(); check(x.orders == 1)
    }
    t("same day is not re-entered after a stop-out") {
        val x = Fake(breakout()); val e = engine(x)
        e.cycle(); x.pos = null; x.stops.clear(); e.cycle(); check(x.orders == 1 && x.pos == null)
    }
    t("missing stop is restored") { val x = Fake(breakout()); val e = engine(x); e.cycle(); x.stops.clear(); e.cycle(); check(x.stops.size == 1) }
    t("stop rises as the trend runs") {
        val x = Fake(breakout()); val e = engine(x)
        e.cycle(); val first = x.stops[0].trigger
        for (c in listOf(108.0, 112.0, 116.0, 120.0, 124.0, 128.0)) { x.next(c); e.cycle() }
        check(x.stops.size == 1 && x.stops[0].trigger > first) { x.stops.toString() }
    }
    t("trend end sells and removes the stop") {
        val x = Fake(breakout()); val e = engine(x); e.cycle()
        x.next(70.0); x.stops.clear(); e.cycle(); check(x.pos == null && x.stops.isEmpty())
    }
    t("daily loss halts and flattens, and stays halted") {
        val x = Fake(breakout()); val e = engine(x)
        e.cycle(); x.equity = 9_600.0; e.cycle()
        check(e.halted != null && x.pos == null && x.stops.isEmpty())
        x.next(110.0); e.cycle(); check(x.orders == 2)
    }
    t("late start does not chase") { val x = Fake(breakout()).apply { lag = 7 * 3_600_000 }; engine(x).cycle(); check(x.orders == 0) }
    t("a short the trend does not back is closed") {
        val x = Fake(flat()).apply { pos = Position("BTCUSDT", -1.0, 100.0, 100.0) }; engine(x).cycle(); check(x.pos == null)
    }
    t("margin setup is applied after an inherited position closes") {
        val x = Fake(flat()).apply { pos = Position("BTCUSDT", 1.0, 100.0, 100.0) }
        val e = engine(x); e.cycle(); check(x.prepares == 0); x.pos = null; e.cycle(); check(x.prepares == 1)
    }
    t("manual close flattens and removes the stop") { val x = Fake(breakout()); val e = engine(x); e.cycle(); e.closeSymbol("BTCUSDT"); check(x.pos == null && x.stops.isEmpty()) }
    t("shorts only in a market downtrend, with the stop above") {
        val d = flat(250) + bar(250, 100.0, 95.0)
        check(Trend(d).strength[250] == 0.0)
        val x = Fake(d); engine(x).cycle()
        check(x.pos!!.amount < 0 && x.stops.size == 1 && x.stops[0].side == Side.SHORT && x.stops[0].trigger > 95)
        val r = Backtest.portfolio(mapOf("BTCUSDT" to d + bar(251, 95.0, 90.0) + bar(252, 90.0, 80.0)), Risk())
        check(r.returnPct > 0 && r.trades.size == 1) { r.toString() }
    }
    t("ten symbols by default") { check(Config().symbols.size == 10 && Config().symbols.distinct().size == 10) }
    fun market(seed: Long, n: Int = 1300) = (listOf("BTCUSDT") + (1..9).map { "S$it" }).mapIndexed { k, name ->
        val rnd = java.util.Random(seed * 100 + k); var px = 100.0; var drift = 0.0
        name to List(n) { if (it % 120 == 0) drift = rnd.nextGaussian() * 0.006; val o = px; px *= maxOf(0.5, 1 + drift + rnd.nextGaussian() * 0.035); bar(it, o, px) }
    }.toMap()
    t("replay reports every trade and its totals add up") {
        val data = market(7); val seen = ArrayList<String>(); val steps = ArrayList<Progress>()
        val r = Backtest.portfolio(data, Risk(), from = 600, to = 900, event = { _, l -> seen.add(l) }, progress = { steps.add(it) })
        check(r.days == 301 && steps.size == 301 && steps.first().time == 601 * Trend.DAY)
        val end = steps.last()
        check(end.open == 0 && end.trades == r.trades.size && seen.count { " closed at " in it } == r.trades.size)
        check(seen.count { " bought " in it || " sold short " in it } == r.trades.size)
        check(kotlin.math.abs(end.equity - 10_000 * (1 + r.returnPct / 100)) < 1e-6)
        check(kotlin.math.abs(end.coins.sumOf { it.pnl } - r.returnPct) < 1e-6) { "${end.coins.sumOf { it.pnl }} ${r.returnPct}" }
        check(kotlin.math.abs(end.wallet - end.equity) < 1e-6)
    }
    t("safety halt stops the replay") {
        val steps = ArrayList<Progress>()
        Backtest.portfolio(market(7), Risk(maxLeverage = 3.0, maxDrawdown = 0.02), halts = true, progress = { steps.add(it) })
        check(steps.last().halted != null && steps.last().open == 0 && steps.size < 1095)
    }
    println("$passed tests passed")
}
