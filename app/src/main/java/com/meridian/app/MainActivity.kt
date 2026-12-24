package com.meridian.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.WindowManager
import com.meridian.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.concurrent.thread
import kotlin.math.abs

/** The screens are a local page (assets/index.html). It only ever talks to this class. */
class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var web: WebView
    private val io = Executors.newFixedThreadPool(3)
    @Volatile private var unlocked = false
    private var client: Binance? = null
    private var leftAt = 0L
    private var wrong = 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Color.rgb(18, 18, 18)
        window.navigationBarColor = Color.rgb(18, 18, 18)
        settings = Settings(this)
        web = WebView(this)
        web.setBackgroundColor(Color.rgb(18, 18, 18))
        web.fitsSystemWindows = true
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true // never leave the local page
        }
        web.addJavascriptInterface(Bridge(), "Native")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
    }

    override fun onStop() { leftAt = SystemClock.elapsedRealtime(); super.onStop() }
    override fun onStart() {
        super.onStart()
        if (unlocked && SystemClock.elapsedRealtime() - leftAt > 60_000) { unlocked = false; web.evaluateJavascript("window.__lock && window.__lock()", null) }
    }
    override fun onDestroy() { io.shutdown(); super.onDestroy() }

    inner class Bridge {
        @JavascriptInterface
        fun call(id: Int, method: String, args: String) {
            io.execute {
                val reply = try { "true, ${handle(method, JSONObject(args))}" }
                catch (e: ApiException) {
                    val hint = if (e.code != -2015) e.message!! else if (settings.live)
                        "Binance rejected the key. Check Futures is enabled and your phone's current IP address is on the key."
                        else "Binance rejected the key. Testnet needs a Demo Trading key, not your real Binance key."
                    "false, ${JSONObject.quote(hint)}"
                }
                catch (e: Exception) { "false, ${JSONObject.quote(e.message ?: "Something went wrong")}" }
                runOnUiThread { web.evaluateJavascript("window.__reply($id, $reply)", null) }
            }
        }
    }

    private fun handle(method: String, a: JSONObject): JSONObject {
        val ok = JSONObject()
        when (method) {
            "lockState" -> return ok.put("hasPassword", settings.store.get("pw") != null).put("unlocked", unlocked)
            "unlock" -> { unlock(a.getString("password")); return ok }
        }
        require(unlocked) { "Locked" }
        when (method) {
            "lock" -> unlocked = false
            "bot" -> return botState()
            "snapshot" -> return snapshot()
            "history" -> return history()
            "market" -> return market()
            "trend" -> return trendMarket()
            "backtest" -> trendBacktest()
            "btStart" -> {
                WorkService.begin(this)
                try { backtests.start(a) } catch (e: Exception) { WorkService.end(); throw e }
                keepScreenOn(true); return ok
            }
            "btSave" -> settings.store.put("bt", a.toString())
            "btStop" -> { backtests.stop(); return ok }
            "bt" -> return backtests.state().also { if (!it.optBoolean("running")) keepScreenOn(false) }
            "start" -> {
                require(settings.store.get("key_${if (settings.live) "live" else "test"}") != null) { "Save your API key on the Bot tab first" }
                send("START")
            }
            "stop" -> send("STOP")
            "kill" -> send("KILL")
            "close" -> settings.engine(settings::log).closeSymbol(a.getString("symbol"))
            "save" -> save(a)
            "mode" -> {
                requireStopped()
                val live = a.getBoolean("live")
                if (live) require(a.optString("confirm") == "LIVE") { "Type LIVE to confirm" }
                settings.live = live
                client = null
            }
            "reset" -> { requireStopped(); settings.engine(settings::log).resume() }
            "battery" -> runOnUiThread {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
            else -> error("Unknown request")
        }
        return ok
    }

    private val backtests by lazy { WorkService.backtests(this) }
    private fun keepScreenOn(on: Boolean) = runOnUiThread {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun hash(password: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, 120_000, 256)).encoded

    @Synchronized
    private fun unlock(password: String) {
        val saved = settings.store.get("pw")
        if (saved == null) {
            require(password.length >= 6) { "Use at least 6 characters" }
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            settings.store.put("pw", Base64.encodeToString(salt + hash(password, salt), Base64.NO_WRAP))
        } else {
            val raw = Base64.decode(saved, Base64.NO_WRAP)
            if (!MessageDigest.isEqual(raw.copyOfRange(16, raw.size), hash(password, raw.copyOfRange(0, 16)))) {
                Thread.sleep(1000L * minOf(++wrong, 10))
                error("Wrong password")
            }
        }
        wrong = 0
        unlocked = true
    }

    @Synchronized
    private fun api(): Binance {
        require(settings.store.get("key_${if (settings.live) "live" else "test"}") != null) { "Add your API key on the Bot tab to see your wallet" }
        return client ?: settings.client().also { client = it }
    }

    private fun send(action: String) { startForegroundService(Intent(this, BotService::class.java).setAction(action)) }
    private fun requireStopped() = require(!settings.running) { "Stop the bot first" }

    private fun botState(): JSONObject {
        val result = settings.store.get("result.portfolio")?.let { JSONObject(it) }
        val mode = if (settings.live) "live" else "test"
        return JSONObject().put("live", settings.live).put("running", settings.running)
            .put("testing", WorkService.testing).put("progress", WorkService.progress).put("percent", WorkService.percent)
            .put("bt", settings.store.get("bt")?.let { JSONObject(it) } ?: JSONObject.NULL)
            .put("result", result ?: JSONObject.NULL).put("passed", settings.passed()).put("symbolText", settings.symbols.joinToString(","))
            .put("status", if (settings.running) settings.store.get("status") ?: "Starting" else "The bot is stopped")
            .put("risk", settings.store.get("risk7") ?: "0.5").put("lev", settings.store.get("leverage") ?: "10")
            .put("hasKey", settings.store.get("key_$mode") != null).put("log", settings.store.get("log") ?: "")
    }

    private fun snapshot(): JSONObject {
        val api = api()
        val account = api.account()
        val equity = account["totalMarginBalance"].num()
        val assets = JSONArray()
        account["assets"].arr().map { it.obj() }.filter { it["walletBalance"].num() != 0.0 }.forEach {
            assets.put(JSONObject().put("asset", it["asset"]).put("wallet", it["walletBalance"].num())
                .put("available", it["availableBalance"].num()).put("pnl", it["unrealizedProfit"].num()))
        }
        val positions = JSONArray()
        api.positionDetails().forEach { p ->
            val symbol = p["symbol"] as String
            val amount = p["positionAmt"].num()
            val side = if (amount > 0) Side.LONG else Side.SHORT
            val stops = api.stops(symbol).filter { it.side == side }.map { it.trigger }
            val stop = if (side == Side.LONG) stops.maxOrNull() else stops.minOrNull()
            positions.put(JSONObject().put("symbol", symbol).put("side", side.name).put("qty", abs(amount))
                .put("entry", p["entryPrice"].num()).put("mark", p["markPrice"].num()).put("pnl", p["unRealizedProfit"].num())
                .put("liq", p["liquidationPrice"].num()).put("notional", abs(p["notional"].num()))
                .put("stop", stop ?: JSONObject.NULL))
        }
        val state = settings.state()
        val dayStart = state.get("dayStart")?.toDouble()?.takeIf { state.get("day") == (api.now() / 86_400_000).toString() }
        return JSONObject().put("equity", equity).put("available", account["availableBalance"].num())
            .put("unrealized", account["totalUnrealizedProfit"].num()).put("assets", assets).put("positions", positions)
            .put("today", if (dayStart == null || dayStart <= 0) JSONObject.NULL else (equity / dayStart - 1) * 100)
            .put("lossLimit", settings.risk.dailyLossLimit * 100).put("at", System.currentTimeMillis())
    }

    /** The result of the bot's latest scan. */
    private fun market(): JSONObject {
        val state = settings.state()
        val rows = JSONArray()
        (state.get("signals") ?: "").split(";").filter { it.isNotEmpty() }.forEach {
            val p = it.split(",")
            rows.put(JSONObject().put("symbol", p[0]).put("change", p[1].toDouble() * 100).put("rank", p[3].toInt()))
        }
        return JSONObject().put("rows", rows).put("at", state.get("signalsAt")?.toLong() ?: 0L)
    }

    private val market = Binance("", "", testnet = false) // public prices, no keys

    /** Closed daily candles, reusing saved history. */
    private fun daily(symbol: String, days: Int): List<Candle> {
        val now = System.currentTimeMillis()
        return WorkService.cache(this).candles(symbol, "1d", now - days * Trend.DAY, now) { a, b ->
            market.range(symbol, "1d", a, b, 400)
        }.filter { it.closeTime < now }
    }

    /** What the strategy sees right now, whether or not the bot is running. */
    private fun trendMarket(): JSONObject {
        val rows = JSONArray()
        val bear = runCatching { Trend.downtrend(daily(Trend.MARKET, 500)) }.getOrDefault(emptySet())
        for (symbol in settings.symbols) {
            val row = JSONObject().put("symbol", symbol)
            try {
                val candles = daily(symbol, 500)
                val trend = Trend(candles, bear)
                val i = candles.lastIndex
                row.put("price", market.price(symbol)).put("strength", trend.strength[i]).put("trigger", trend.trigger[i])
                    .put("stop", trend.stop[i]).put("closes", candles[i].closeTime + Trend.DAY)
            } catch (e: Exception) { row.put("error", e.message ?: "No data") }
            rows.put(row)
        }
        return JSONObject().put("rows", rows)
    }

    @Synchronized
    private fun trendBacktest() {
        require(!WorkService.testing) { "Backtest already running" }
        WorkService.testing = true
        WorkService.begin(this)
        val symbols = settings.symbols
        val risk = settings.trendRisk
        val passKey = settings.passKey()
        WorkService.percent = 0
        WorkService.progress = "Starting"
        thread {
            val result = JSONObject().put("at", System.currentTimeMillis())
            try {
                // Every coin must load. A partial portfolio would be a different test.
                val data = symbols.mapIndexed { n, sym ->
                    WorkService.progress = "Downloading $sym"
                    WorkService.percent = n * 90 / symbols.size
                    sym to daily(sym, 1500)
                }.toMap() + (Trend.MARKET to daily(Trend.MARKET, 1500))
                WorkService.progress = "Testing the portfolio"
                WorkService.percent = 90
                val report = TrendBacktest.portfolio(data, risk, traded = symbols.toSet())
                require(report.days >= 700) { "Not enough price history to test" }
                settings.store.put("passed.portfolio", if (report.passes) "${System.currentTimeMillis()}|$passKey" else null)
                val coins = JSONArray()
                symbols.forEach { sym ->
                    val mine = report.trades.filter { it.symbol == sym }
                    coins.put(JSONObject().put("symbol", sym).put("trades", mine.size).put("pnl", mine.sumOf { it.pnl } / 100)) // % of the 10,000 start
                }
                result.put("ret", report.returnPct).put("year", report.lastYearPct).put("dd", report.maxDrawdownPct)
                    .put("trades", report.trades.size).put("win", report.winRate).put("pf", report.profitFactor)
                    .put("days", report.days).put("coins", coins).put("why", report.failures.joinToString(", "))
                settings.log("Backtest: ${if (report.passes) "PASS" else "FAIL"} | $report")
            } catch (e: Exception) {
                settings.store.put("passed.portfolio", null)
                result.put("error", e.message ?: "failed")
                settings.log("Backtest failed: ${e.message}")
            }
            settings.store.put("result.portfolio", result.toString())
            WorkService.percent = 100
            WorkService.progress = ""
            WorkService.testing = false
            WorkService.end()
        }
    }

    private fun history(): JSONObject {
        val api = api()
        val since = api.now() - 7 * 86_400_000L + 60_000
        val income = api.income(since)
        fun total(type: String) = income.filter { it["incomeType"] == type && (it["asset"] == "USDT" || it["asset"] == "USDC") }.sumOf { it["income"].num() }
        val symbols = (income.mapNotNull { (it["symbol"] as? String)?.takeIf { s -> s.isNotEmpty() } }).distinct().take(20)
        val trades = JSONArray()
        symbols.flatMap { api.userTrades(it) }.filter { it["time"].num() >= since }.sortedByDescending { it["time"].num() }.take(200).forEach {
            trades.put(JSONObject().put("symbol", it["symbol"]).put("side", it["side"]).put("qty", it["qty"].num())
                .put("price", it["price"].num()).put("pnl", it["realizedPnl"].num()).put("time", it["time"].num().toLong()))
        }
        return JSONObject().put("realized", total("REALIZED_PNL")).put("fees", total("COMMISSION")).put("funding", total("FUNDING_FEE")).put("trades", trades)
    }

    private fun save(a: JSONObject) {
        requireStopped()
        val r = a.getString("risk").toDouble()
        val l = a.getString("lev").toInt()
        Risk(riskPerTrade = r / 100, leverage = l) // validates
        val symbols = a.getString("symbols").trim()
        require(symbols.isNotEmpty()) { "Enter at least one symbol" }
        val key = a.getString("key").trim()
        val secret = a.getString("secret").trim()
        if (key.isNotEmpty() || secret.isNotEmpty()) { require(key.isNotEmpty() && secret.isNotEmpty()) { "Enter both key and secret" }; settings.saveKeys(key, secret); client = null }
        settings.store.put("risk7", "$r")
        settings.store.put("leverage", "$l")
        settings.store.put("symbols10", symbols)
    }
}
