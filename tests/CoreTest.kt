import com.meridian.core.*
import java.io.File
import java.math.BigDecimal

class Mem : Store { val m = HashMap<String, String>()
    override fun get(key: String) = m[key]
    override fun put(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value } }

const val T0 = 1_790_000_000_000L / BAR * BAR

class Fake : Exchange, Market {
    var time = T0 + 60_000
    var equity = 10_000.0
    var px = 100.0
    val pos = HashMap<String, Position>()
    val stops = HashMap<String, MutableList<Stop>>()
    val targets = HashSet<String>()
    var rejectStops = false
    var loseReply = false
    var orders = 0
    override fun now() = time
    override fun universe() = mapOf("BTCUSDT" to 0L, "PUMPUSDT" to 0L, "FLATUSDT" to 0L)
    override fun bars(symbol: String, count: Int): List<Candle> {
        val end = time / BAR * BAR
        return List(count) { i ->
            val open = end - (count - i) * BAR
            val c = if (symbol == "PUMPUSDT" && i > count - 6) 130.0 else 100.0
            Candle(open, 100.0, c + 1, 99.0, c, open + BAR - 1, 2_000_000.0, 1000.0, 900_000.0)
        }
    }
    override fun price(symbol: String) = px
    override fun equity() = equity
    override fun positions() = pos.values.toList()
    override fun filters(symbol: String) = Filters(BigDecimal("0.01"), BigDecimal("0.001"), 0.001, 5.0)
    override fun prepare(symbol: String, leverage: Int) { check(leverage == 10) }
    override fun market(symbol: String, buy: Boolean, qty: String, reduceOnly: Boolean) {
        orders++
        val amount = (pos[symbol]?.amount ?: 0.0) + qty.toDouble() * if (buy) 1 else -1
        if (kotlin.math.abs(amount) < 1e-9) pos.remove(symbol) else pos[symbol] = Position(symbol, amount, px, px)
        if (loseReply) throw RuntimeException("timeout")
    }
    override fun stops(symbol: String) = stops[symbol]?.toList() ?: emptyList()
    override fun placeStop(symbol: String, positionSide: Side, qty: String, trigger: String) {
        if (rejectStops) throw ApiException(-2021, "would trigger")
        stops.getOrPut(symbol) { mutableListOf() }.add(Stop("1", positionSide, trigger.toDouble()))
    }
    override fun placeTarget(symbol: String, positionSide: Side, qty: String, trigger: String) { targets.add(symbol) }
    override fun hasTarget(symbol: String) = symbol in targets
    override fun liquidation(symbol: String): Double? = null
    override fun cancelAll(symbol: String) { stops.remove(symbol); targets.remove(symbol) }
}

var passed = 0
fun t(name: String, f: () -> Unit) { f(); passed++; println("ok  $name") }
/** A model that always gives the same score, so the engine can be tested on its own. */
val yes = Model("""{"features":["r24"],"base":0.05,"threshold":0.01,"trees":[]}""")
fun engine(x: Fake, m: Model = yes, s: Store = Mem()) = Engine(x, x, m, s, Config(), {})

fun main() {
    t("shorts the pumped coin only, 5% margin at 10x, stop inside liquidation") {
        val x = Fake(); engine(x).cycle()
        val p = x.pos.getValue("PUMPUSDT")
        check(x.pos.size == 1 && p.amount == -50.0) { x.pos.toString() }
        check(x.stops("PUMPUSDT").single().trigger in 107.0..107.2 && "PUMPUSDT" in x.targets)
    }
    t("one scan per candle") { val x = Fake(); val e = engine(x); e.cycle(); x.pos.clear(); e.cycle(); e.cycle(); check(x.orders == 1) }
    t("late start does not chase") { val x = Fake().apply { time = T0 + 20 * 60_000 }; engine(x).cycle(); check(x.orders == 0) }
    t("low score means no trade") {
        val x = Fake(); engine(x, Model("""{"features":["r24"],"base":0.0,"threshold":0.01,"trees":[]}""")).cycle(); check(x.orders == 0)
    }
    t("rejected stop closes the position") { val x = Fake().apply { rejectStops = true }; engine(x).cycle(); check(x.pos.isEmpty()) }
    t("lost order reply: still protected, no duplicate") {
        val x = Fake().apply { loseReply = true }; val e = engine(x); e.cycle(); e.cycle()
        check(x.orders == 1 && x.stops("PUMPUSDT").size == 1)
    }
    t("target and time exits") {
        val x = Fake(); var e = engine(x); e.cycle(); x.pos["PUMPUSDT"] = x.pos.getValue("PUMPUSDT").copy(mark = 84.0); e.cycle(); check(x.pos.isEmpty())
        val y = Fake(); e = engine(y); e.cycle(); y.time += 48 * 3_600_000L + 30 * 60_000; e.cycle(); check(y.pos.isEmpty() && y.stops("PUMPUSDT").isEmpty())
    }
    t("positions the bot did not open are left alone") {
        val x = Fake().apply { pos["FLATUSDT"] = Position("FLATUSDT", 1.0, 100.0, 100.0) }; val e = engine(x); e.cycle(); e.kill()
        check(x.pos.keys == setOf("FLATUSDT")) { x.pos.toString() }
    }
    t("daily loss halts and closes") {
        val x = Fake(); val e = engine(x); e.cycle(); x.equity = 9_600.0; e.cycle()
        check(e.halted != null && x.pos.isEmpty() && x.stops("PUMPUSDT").isEmpty())
    }
    t("the model matches the research model") {
        val model = Model(File("app/src/main/assets/model.json").readText())
        val f = File("tests/parity.csv").readLines()
        val head = f[0].split(",")
        var n = 0
        for (line in f.drop(1)) {
            val v = line.split(",")
            val x = head.indices.drop(2).associate { head[it] to (v[it].toDoubleOrNull() ?: Double.NaN) }
            check(kotlin.math.abs(model.predict(x) - x.getValue("pred")) < 1e-9) { line }
            n++
        }
        check(n == 300)
    }
    for ((name, high, low) in listOf(Triple("LIQUIDATED", 115.0, 99.0), Triple("stop", 108.0, 99.0), Triple("target", 101.0, 80.0))) {
        t("backtest $name changes the balance") {
            val x = Fake()
            val h = object : History {
                override fun universe() = x.universe()
                override fun twoHour(symbol: String, start: Long, end: Long): List<Candle> {
                    x.time = end + BAR
                    return x.bars(symbol, ((end - start) / BAR + 1).toInt())
                }
                override fun oneMinute(symbol: String, start: Long, end: Long) =
                    listOf(Candle(start, 100.0, 100.0, 100.0, 100.0, start + 59_999), Candle(start + 120_000, 100.0, high, low, 100.0, start + 179_999))
                override fun funding(symbol: String, start: Long, end: Long) = emptyList<Pair<Long, Double>>()
            }
            // Candle 2h before the end of each load is pumped, so enter once at T0
            val log = ArrayList<String>(); var last: Progress? = null
            Backtest(h, yes, Risk(), 10_000.0, false, { false }, { _, l -> log.add(l) }, { last = it }).run(T0, T0 + BAR)
            val p = last!!
            check(log.size == 2 && name in log[1]) { log.toString() }
            when (name) {
                "LIQUIDATED" -> check(p.liquidations == 1 && kotlin.math.abs(p.equity - 9_497.5) < 0.01) { p.toString() }
                "stop" -> check(p.equity in 9_600.0..9_640.0) { p.toString() }
                else -> check(p.equity > 10_700) { p.toString() }
            }
        }
    }
    println("$passed tests passed")
}
