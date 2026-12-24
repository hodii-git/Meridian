package com.meridian.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.*
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.meridian.core.Backtest
import com.meridian.core.Risk
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var status: TextView
    private lateinit var log: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var testing = false

    private val refresh = object : Runnable {
        override fun run() {
            status.text = settings.store.get("status") ?: "Stopped"
            log.text = settings.store.get("log") ?: ""
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) // keys never appear in screenshots
        settings = Settings(this)
        build()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
    }
    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }

    private fun build() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 60, 40, 60) }
        fun add(v: View) = col.addView(v)
        fun note(s: String, size: Float = 14f, color: Int = Color.LTGRAY) = TextView(this).apply { this.text = s; textSize = size; setTextColor(color); setPadding(0, 16, 0, 8) }.also(::add)
        fun field(label: String, value: String, secret: Boolean = false): EditText {
            note(label)
            return EditText(this).apply { setText(value); setSingleLine(); setTextColor(Color.WHITE)
                if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }.also(::add)
        }
        fun button(label: String, color: Int? = null, action: () -> Unit) = Button(this).apply {
            this.text = label; color?.let { setBackgroundColor(it); setTextColor(Color.WHITE) }
            setOnClickListener { try { action() } catch (e: Exception) { toast(e.message ?: "Error") } }
        }.also(::add)

        note("MERIDIAN", 28f, Color.rgb(45, 212, 191)).typeface = Typeface.DEFAULT_BOLD
        status = note("", 16f, Color.WHITE)
        button("KILL: close everything", Color.rgb(185, 28, 28)) { send("KILL") }
        button("Start bot") { startBot() }
        button("Stop bot (keeps positions)") { send("STOP") }

        note(if (settings.live) "MODE: LIVE, REAL MONEY" else "MODE: TESTNET (fake money)", 18f, if (settings.live) Color.RED else Color.GREEN)
        button(if (settings.live) "Switch to testnet" else "Switch to LIVE") { switchMode() }

        val key = field("API key for this mode (leave blank to keep)", "")
        val secret = field("API secret", "", true)
        val symbols = field("Symbols (comma separated)", settings.symbols.joinToString(","))
        val risk = field("Risk per trade, % (max 2)", settings.store.get("risk") ?: "0.5")
        val lev = field("Max leverage (1 to 3)", settings.store.get("lev") ?: "2")
        button("Save settings") {
            requireStopped()
            val r = risk.text.toString().toDouble(); val l = lev.text.toString().toDouble()
            Risk(riskPerTrade = r / 100, maxLeverage = l) // validates
            settings.store.put("risk", "$r"); settings.store.put("lev", "$l")
            settings.store.put("symbols", symbols.text.toString())
            val k = key.text.toString().trim(); val s = secret.text.toString().trim()
            if (k.isNotEmpty() || s.isNotEmpty()) { require(k.isNotEmpty() && s.isNotEmpty()) { "Enter both key and secret" }; settings.saveKeys(k, s) }
            key.setText(""); secret.setText("")
            toast("Saved")
        }
        button("Run walk-forward backtest") { backtest() }
        button("Reset after a halt") { requireStopped(); settings.engine(settings::log).resume(); toast("Halt cleared") }
        button("Allow running in background") {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        note("Activity", 18f, Color.WHITE)
        log = note("", 12f).apply { typeface = Typeface.MONOSPACE }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; setBackgroundColor(Color.rgb(11, 18, 32)); addView(col) })
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun send(action: String) = startForegroundService(Intent(this, BotService::class.java).setAction(action))
    private fun requireStopped() = require(!settings.running) { "Stop the bot first" }

    private fun startBot() {
        require(settings.store.get("key_${if (settings.live) "live" else "test"}") != null) { "Save your API key first" }
        if (settings.live) require(settings.symbols.all { settings.passed(it) }) { "Live needs a passing backtest (last 7 days) on every symbol" }
        send("START")
    }

    private fun switchMode() {
        requireStopped()
        if (settings.live) { settings.live = false; build(); return }
        val input = EditText(this)
        AlertDialog.Builder(this).setTitle("Trade real money?")
            .setMessage("Futures with leverage can lose money fast. A backtest does not predict the future. Type LIVE to continue.")
            .setView(input)
            .setPositiveButton("Continue") { _, _ -> if (input.text.toString() == "LIVE") { settings.live = true; build() } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun backtest() {
        requireStopped()
        require(!testing) { "Backtest already running" }
        testing = true
        val symbols = settings.symbols
        val risk = settings.risk
        val passKey = settings.passKey()
        toast("Downloading 4 years of data...")
        thread {
            val api = com.meridian.core.Binance("", "", testnet = false) // public market data, no keys
            for (sym in symbols) try {
                val data = api.history(sym, "4h", 8760)
                val (report, best) = Backtest.walkForward(data, risk)
                settings.store.put("params.$sym", "${best.entryLen},${best.stopAtr},${best.trailAtr}")
                settings.store.put("passed.$sym", if (report.passes) "${System.currentTimeMillis()}|$passKey" else null)
                settings.log("$sym unseen-data result: ${if (report.passes) "PASS" else "FAIL"} | $report")
            } catch (e: Exception) { settings.log("$sym backtest failed: ${e.message}") }
            testing = false
        }
    }
}
