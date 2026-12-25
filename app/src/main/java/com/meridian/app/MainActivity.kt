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
            "start" -> {
                require(settings.store.get("key_${if (settings.live) "live" else "test"}") != null) { "Save your API key on the Bot tab first" }
                if (settings.live) require(settings.passed()) { "Live mode is locked until a 3 year backtest ending today passes. Testnet does not need a pass." }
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
            "trend" -> return liveMarket()
            "btSave" -> settings.store.put("bt16", a.toString())
            "btStart" -> {
                WorkService.begin(this)
                try { backtests.start(a) } catch (e: Exception) { WorkService.end(); throw e }
                keepScreenOn(true); return ok
            }
            "btStop" -> { backtests.stop(); return ok }
            "bt" -> return backtests.state().also { if (!it.optBoolean("running")) keepScreenOn(false) }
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

    private val public = Binance("", "", testnet = false)

    /** What the strategy sees right now, whether or not the bot is running. */
    private fun liveMarket(): JSONObject {
        val rows = JSONArray()
        val bear = runCatching { Trend.downtrend(public.candles(Trend.MARKET, "1d", 500)) }.getOrDefault(emptySet())
        val symbols = settings.symbols
        for (symbol in symbols) {
            val row = JSONObject().put("symbol", symbol)
            try {
                val candles = public.candles(symbol, "1d", 500)
                require(candles.size > Trend.WARMUP) { "Not enough history" }
                val trend = Trend(candles, bear)
                val i = candles.lastIndex
                row.put("price", public.price(symbol)).put("strength", trend.strength[i]).put("trigger", trend.trigger[i])
                    .put("weight", settings.risk.weight(trend.strength[i], trend.vol[i], symbols.size) * 100)
                    .put("stop", trend.stop[i]).put("closes", candles[i].closeTime + Trend.DAY)
            } catch (e: Exception) { row.put("error", e.message ?: "No data") }
            rows.put(row)
        }
        return JSONObject().put("rows", rows).put("at", System.currentTimeMillis())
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
        val mode = if (settings.live) "live" else "test"
        return JSONObject().put("live", settings.live).put("running", settings.running)
            .put("bt", settings.store.get("bt16")?.let { JSONObject(it) } ?: JSONObject.NULL).put("symbolText", settings.symbols.joinToString(","))
            .put("risk", settings.store.get("risk") ?: "0.5").put("lev", settings.store.get("lev") ?: "2")
            .put("result", settings.store.get("result16")?.let { JSONObject(it) } ?: JSONObject.NULL).put("passed", settings.passed())
            .put("status", if (settings.running) settings.store.get("status") ?: "Starting" else "The bot is stopped")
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
            .put("drawdown", state.get("peak")?.toDouble()?.takeIf { it > 0 }?.let { maxOf(0.0, (1 - equity / it) * 100) } ?: 0.0)
            .put("today", if (dayStart == null || dayStart <= 0) JSONObject.NULL else (equity / dayStart - 1) * 100)
            .put("lossLimit", settings.risk.maxDrawdown * 100).put("at", System.currentTimeMillis())
    }

    private fun history(): JSONObject {
        val api = api()
        val since = api.now() - 7 * 86_400_000L + 60_000
        val income = api.income(since)
        fun total(type: String) = income.filter { it["incomeType"] == type && (it["asset"] == "USDT" || it["asset"] == "USDC") }.sumOf { it["income"].num() }
        val symbols = (settings.symbols + income.mapNotNull { (it["symbol"] as? String)?.takeIf { s -> s.isNotEmpty() } }).distinct().take(20)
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
        settings.store.put("symbols10", symbols)
    }
}
