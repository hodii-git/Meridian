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
    @Volatile private var testing = false
    private var client: Binance? = null
    private val market = Binance("", "", testnet = false) // public prices, no keys
    @Volatile private var progress = ""
    @Volatile private var percent = 0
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
            "start" -> {
                require(settings.store.get("key_${if (settings.live) "live" else "test"}") != null) { "Save your API key on the Bot tab first" }
                if (settings.live) require(settings.symbols.all { settings.passed(it) }) { "Live mode is locked until every symbol passes on the Backtest tab. Testnet does not need a pass." }
                send("START")
            }
            "stop" -> send("STOP")
            "kill" -> send("KILL")
            "close" -> settings.engine(settings::log).closeSymbol(a.getString("symbol"))
            "mode" -> {
                requireStopped()
                val live = a.getBoolean("live")
                if (live) require(a.optString("confirm") == "LIVE") { "Type LIVE to confirm" }
                settings.live = live
                client = null
            }
            "save" -> save(a)
            "backtest" -> backtest()
            "reset" -> { requireStopped(); settings.engine(settings::log).resume() }
            "battery" -> runOnUiThread {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
            else -> error("Unknown request")
        }
        return ok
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
        val symbols = JSONArray()
        settings.symbols.forEach {
            val result = settings.store.get("result.$it")?.let { json -> JSONObject(json) }
            symbols.put(JSONObject().put("symbol", it).put("passed", settings.passed(it)).put("result", result ?: JSONObject.NULL))
        }
        val mode = if (settings.live) "live" else "test"
        return JSONObject().put("live", settings.live).put("running", settings.running).put("testing", testing)
            .put("progress", progress).put("percent", percent)
            .put("status", if (settings.running) settings.store.get("status") ?: "Starting" else "The bot is stopped")
            .put("symbols", symbols).put("symbolText", settings.symbols.joinToString(","))
            .put("risk", settings.store.get("risk") ?: "0.5").put("lev", settings.store.get("lev") ?: "2")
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

    /** What the strategy sees right now, whether or not the bot is running. */
    private fun market(): JSONObject {
        val rows = JSONArray()
        for (symbol in settings.symbols) {
            val row = JSONObject().put("symbol", symbol)
            try {
                val p = settings.params(symbol)
                val candles = market.candles(symbol, "4h", 1000)
                val series = Series(candles, p)
                val (high, low) = series.breakoutLevels(candles.lastIndex)
                row.put("price", market.price(symbol)).put("high", high).put("low", low)
                    .put("ema", series.ema[candles.lastIndex]).put("closes", candles.last().closeTime + 4 * 3_600_000L)
            } catch (e: Exception) { row.put("error", e.message ?: "No data") }
            rows.put(row)
        }
        return JSONObject().put("rows", rows)
    }

    private fun history(): JSONObject {
        val api = api()
        val since = api.now() - 7 * 86_400_000L + 60_000
        val income = api.income(since)
        fun total(type: String) = income.filter { it["incomeType"] == type && (it["asset"] == "USDT" || it["asset"] == "USDC") }.sumOf { it["income"].num() }
        val symbols = (settings.symbols + income.mapNotNull { (it["symbol"] as? String)?.takeIf { s -> s.isNotEmpty() } }).distinct().take(10)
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
        val l = a.getString("lev").toDouble()
        Risk(riskPerTrade = r / 100, maxLeverage = l) // validates
        val symbols = a.getString("symbols").trim()
        require(symbols.isNotEmpty()) { "Enter at least one symbol" }
        val key = a.getString("key").trim()
        val secret = a.getString("secret").trim()
        if (key.isNotEmpty() || secret.isNotEmpty()) { require(key.isNotEmpty() && secret.isNotEmpty()) { "Enter both key and secret" }; settings.saveKeys(key, secret); client = null }
        settings.store.put("risk", "$r")
        settings.store.put("lev", "$l")
        settings.store.put("symbols", symbols)
    }

    @Synchronized
    private fun backtest() {
        requireStopped()
        require(!testing) { "Backtest already running" }
        testing = true
        val symbols = settings.symbols
        val risk = settings.risk
        val passKey = settings.passKey()
        percent = 0
        progress = "Starting"
        thread {
            symbols.forEachIndexed { n, sym ->
                fun step(text: String, part: Double) { progress = "$sym: $text"; percent = ((n + part) * 100 / symbols.size).toInt() }
                val result = JSONObject().put("at", System.currentTimeMillis())
                try {
                    step("downloading 4 years of prices", 0.0)
                    val data = market.history(sym, "4h", 8760) { step("downloaded $it of 8760 candles", it / 8760.0 * 0.5) }
                    val (report, best) = Backtest.walkForward(data, risk) { done, all -> step("testing period $done of $all", 0.5 + 0.5 * done / all) }
                    settings.store.put("params.$sym", "${best.entryLen},${best.stopAtr},${best.trailAtr}")
                    settings.store.put("passed.$sym", if (report.passes) "${System.currentTimeMillis()}|$passKey" else null)
                    result.put("ret", report.returnPct).put("dd", report.maxDrawdownPct).put("trades", report.trades.size)
                        .put("win", report.winRate).put("pf", report.profitFactor).put("why", report.failures.joinToString(", "))
                    settings.log("$sym backtest: ${if (report.passes) "PASS" else "FAIL"} | $report")
                } catch (e: Exception) {
                    result.put("error", e.message ?: "failed")
                    settings.log("$sym backtest failed: ${e.message}")
                }
                settings.store.put("result.$sym", result.toString())
            }
            percent = 100
            progress = ""
            testing = false
        }
    }
}
