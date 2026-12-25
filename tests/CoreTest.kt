import com.meridian.core.*
import java.math.BigDecimal

class Mem : Store { val m = HashMap<String, String>()
    override fun get(key: String) = m[key]
    override fun put(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value } }

const val TODAY = 21_000L

class Fake : Exchange, Market {
    var time = TODAY * DAY + 600_000
    var equity = 10_000.0
    val pos = HashMap<String, Position>()
    var loseReply = false
    var orders = 0
    val coins = (0 until 60).map { "C${it}USDT" }
    override fun now() = time
    override fun universe() = coins.toSet()
    override fun days(symbol: String, count: Int): Map<Long, DayBar> {
        val k = coins.indexOf(symbol)
        return (TODAY - count until TODAY).associateWith { d -> DayBar(200.0 + (d - TODAY + count) * (k - 29.5) * 0.02 + (d % 3), 1e6 + k * 37 % 60, buyers = 0.4 + (k * 17 % 60) * 0.003) }
    }
    override fun dailyFunding(symbol: String, fromDay: Long) = (fromDay until TODAY).associateWith { (coins.indexOf(symbol) * 23 % 60) * 1e-6 }
    /** Coins whose 2 hour price has crashed (longs) since the steady candles before. */
    var crash = emptyMap<String, Double>()
    override fun recent(symbol: String, count: Int): List<Candle> = (count downTo 1).map { i ->
        val p = if (i <= 6) crash[symbol] ?: 100.0 else 100.0
        Candle(time - i * BAR, p, p * 1.01, p * 0.99, p, time - (i - 1) * BAR - 1)
    }
    override fun price(symbol: String) = 100.0
    override fun equity() = equity
    override fun positions() = pos.values.toList()
    override fun filters(symbol: String) = Filters(BigDecimal("0.01"), BigDecimal("0.001"), 0.001, 5.0)
    override fun prepare(symbol: String, leverage: Int) { check(leverage == 1) }
    override fun market(symbol: String, buy: Boolean, qty: String, reduceOnly: Boolean) {
        orders++
        val amount = (pos[symbol]?.amount ?: 0.0) + qty.toDouble() * if (buy) 1 else -1
        if (kotlin.math.abs(amount) < 1e-9) pos.remove(symbol) else pos[symbol] = Position(symbol, amount, 100.0, 100.0)
        if (loseReply) throw RuntimeException("timeout")
    }
    override fun stops(symbol: String) = emptyList<Stop>()
    override fun placeStop(symbol: String, positionSide: Side, qty: String, trigger: String) {}
    override fun placeTarget(symbol: String, positionSide: Side, qty: String, trigger: String) {}
    override fun hasTarget(symbol: String) = false
    override fun liquidation(symbol: String): Double? = null
    override fun cancelAll(symbol: String) {}
}

var passed = 0
fun t(name: String, f: () -> Unit) { f(); passed++; println("ok  $name") }
fun engine(x: Fake, s: Store = Mem()) = Engine(x, x, s, Config(), {}, {})

fun main() {
    t("backtest replays the bot's strategy") {
        val f = Fake()
        val h = object : History {
            override fun universe() = f.universe()
            override fun daily(symbol: String, start: Long, end: Long) = (start / DAY..end / DAY).map { d ->
                val p = 100.0 + f.coins.indexOf(symbol) * (d % 50) * 0.1 + d % 3
                Candle(d * DAY, p, p, p, p, d * DAY + DAY - 1, 1e6)
            }
            override fun funding(symbol: String, start: Long, end: Long) = emptyList<Pair<Long, Double>>()
        }
        val out = ArrayList<Progress>()
        Backtest(h, Risk(), 10_000.0, { false }, { out.add(it) }, { _, _ -> }).run(TODAY - 20, TODAY)
        check(out.isNotEmpty() && out.all { it.equity > 0 } && out.first().open > 0)
        check(out.last().coins.isNotEmpty() && out.last().trades >= out.last().wins)
    }
    t("opens longs and shorts once a day, within 1x") {
        val x = Fake(); val e = engine(x); e.cycle()
        check(x.pos.values.any { it.amount > 0 } && x.pos.values.any { it.amount < 0 })
        check(x.pos.values.sumOf { kotlin.math.abs(it.amount) * it.mark } <= x.equity)
        val n = x.orders; x.time += 3_600_000; e.cycle(); check(x.orders == n)
    }
    t("only confident coins open, stronger ones bigger") {
        val all = (1..100).associate { "S$it" to (if (it % 2 == 0) it else -it) / 10000.0 }
        val kept = Strategy.confident(all)
        check(kept.size == 35 && "S66" in kept && "S65" !in kept)
        check(kotlin.math.abs(kept.getValue("S100")) > kotlin.math.abs(kept.getValue("S66")))
        check(kept.values.all { kotlin.math.abs(it) <= 0.15 })
        check(kotlin.math.abs(kept.values.sumOf { kotlin.math.abs(it) } - all.values.sumOf { kotlin.math.abs(it) }) < 1e-9)
    }
    t("safety net closes a crashed coin and reopens it on recovery") {
        val x = Fake(); val s = Mem(); val e = engine(x, s); e.cycle()
        val long = x.pos.values.first { it.amount > 0 }.symbol
        val others = x.pos.keys - long
        x.crash = mapOf(long to 60.0); x.time += BAR; e.cycle()
        check(long !in x.pos && x.pos.keys == others)
        x.time += 600_000; e.cycle(); check(long !in x.pos)
        x.crash = mapOf(long to 100.0); x.time += 6 * BAR; e.cycle()
        check(long !in x.pos) // back to flat is not yet a turn upwards
        x.crash = mapOf(long to 110.0); x.time += 6 * BAR; e.cycle()
        check(x.pos[long]!!.amount > 0)
    }
    t("a lost reply does not double a position") {
        val x = Fake().apply { loseReply = true }; val e = engine(x); e.cycle()
        val before = x.pos.mapValues { it.value.amount }; val n = x.orders
        x.loseReply = false; x.time += 600_000; e.cycle()
        check(x.orders == n && x.pos.mapValues { it.value.amount } == before)
    }
    t("leaves your own positions alone, also on kill") {
        val x = Fake(); x.pos["C9USDT"] = Position("C9USDT", -3.0, 100.0, 100.0)
        val e = engine(x); e.cycle(); check(x.pos["C9USDT"]!!.amount == -3.0)
        e.kill(); check(x.pos.keys == setOf("C9USDT"))
    }
    t("30% drawdown closes everything and halts") {
        val x = Fake(); val e = engine(x); e.cycle()
        x.equity = 6_900.0; e.cycle(); check(x.pos.isEmpty() && e.halted != null)
    }
    println("$passed passed")
}
