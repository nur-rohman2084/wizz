package com.wizlocal.control

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var btnPower: Button
    private lateinit var btnScanTop: Button
    private lateinit var btnRefresh: Button
    private lateinit var tvPowerState: TextView
    private lateinit var tvStatusPill: TextView
    private lateinit var tvDimVal: TextView
    private lateinit var tvTempVal: TextView
    private lateinit var seekDim: SeekBar
    private lateinit var seekTemp: SeekBar

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("wiz_prefs", Context.MODE_PRIVATE) }

    private var bulbIp: String? = null
    private var currentState = false
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        acquireMulticastLock()
        bindViews()

        bulbIp = prefs.getString("last_ip", "192.168.1.92")
        discoverAndRefresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        worker.shutdownNow()
    }

    private fun acquireMulticastLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("wiz_udp_lock")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun bindViews() {
        btnPower = findViewById(R.id.btnPower)
        btnScanTop = findViewById(R.id.btnScanTop)
        btnRefresh = findViewById(R.id.btnRefresh)
        tvPowerState = findViewById(R.id.tvPowerState)
        tvStatusPill = findViewById(R.id.tvStatusPill)
        tvDimVal = findViewById(R.id.tvDimVal)
        tvTempVal = findViewById(R.id.tvTempVal)
        seekDim = findViewById(R.id.seekDim)
        seekTemp = findViewById(R.id.seekTemp)

        btnPower.setOnClickListener {
            sendPilot(JSONObject().put("state", !currentState))
        }
        btnScanTop.setOnClickListener { discoverAndRefresh(forceFullScan = true) }
        btnRefresh.setOnClickListener { refreshStatus() }

        seekDim.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvDimVal.text = "${progress + 10}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val dim = (sb?.progress ?: 90) + 10
                sendPilot(JSONObject().put("state", true).put("dimming", dim))
            }
        })

        seekTemp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvTempVal.text = "${2700 + progress * 100}K"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val temp = 2700 + (sb?.progress ?: 13) * 100
                sendPilot(JSONObject().put("state", true).put("temp", temp))
            }
        })

        findViewById<Button>(R.id.btnSceneWarm).setOnClickListener { sendScene(11) }
        findViewById<Button>(R.id.btnSceneDay).setOnClickListener { sendScene(12) }
        findViewById<Button>(R.id.btnSceneCozy).setOnClickListener { sendScene(6) }
        findViewById<Button>(R.id.btnSceneNight).setOnClickListener { sendScene(14) }
        findViewById<Button>(R.id.btnSceneFocus).setOnClickListener { sendScene(15) }
        findViewById<Button>(R.id.btnSceneRelax).setOnClickListener { sendScene(16) }

        findViewById<Button>(R.id.btnRed).setOnClickListener { sendRgb(255, 0, 0) }
        findViewById<Button>(R.id.btnGreen).setOnClickListener { sendRgb(0, 255, 0) }
        findViewById<Button>(R.id.btnBlue).setOnClickListener { sendRgb(0, 0, 255) }
        findViewById<Button>(R.id.btnPurple).setOnClickListener { sendRgb(180, 0, 255) }
    }

    private fun sendScene(sceneId: Int) {
        sendPilot(JSONObject().put("state", true).put("sceneId", sceneId))
    }

    private fun sendRgb(r: Int, g: Int, b: Int) {
        sendPilot(JSONObject().put("state", true).put("r", r).put("g", g).put("b", b))
    }

    private fun discoverAndRefresh(forceFullScan: Boolean = false) {
        tvStatusPill.text = "Memindai jaringan Wi-Fi..."
        val saved = if (forceFullScan) null else bulbIp
        worker.submit {
            val status = WizUdpClient.discoverBulb(saved)
            mainHandler.post {
                if (status != null) {
                    bulbIp = status.ip
                    prefs.edit().putString("last_ip", status.ip).apply()
                    applyStatus(status)
                } else {
                    tvPowerState.text = "Bohlam Tidak Ditemukan"
                    tvStatusPill.text = "Pastikan HP di Wi-Fi ALHN-48AF lalu klik Scan"
                }
            }
        }
    }

    private fun refreshStatus() {
        val ip = bulbIp ?: return discoverAndRefresh()
        tvStatusPill.text = "Memeriksa $ip..."
        worker.submit {
            val reply = WizUdpClient.sendWithRetry(ip, """{"method":"getPilot","params":{}}""")
            mainHandler.post {
                if (reply != null) {
                    applyStatus(WizUdpClient.parseStatus(ip, reply))
                } else {
                    tvStatusPill.text = "Bohlam di $ip tidak merespons"
                }
            }
        }
    }

    private fun sendPilot(params: JSONObject) {
        val ip = bulbIp
        if (ip == null) {
            discoverAndRefresh()
            return
        }
        val payload = JSONObject()
            .put("method", "setPilot")
            .put("params", params)
            .toString()

        if (params.has("state")) {
            updatePowerUi(params.getBoolean("state"))
        }

        worker.submit {
            val reply = WizUdpClient.sendWithRetry(ip, payload)
            if (reply != null) {
                val statusReply = WizUdpClient.sendWithRetry(ip, """{"method":"getPilot","params":{}}""")
                mainHandler.post {
                    if (statusReply != null) {
                        applyStatus(WizUdpClient.parseStatus(ip, statusReply))
                    } else {
                        tvStatusPill.text = "Perintah terkirim ke $ip"
                    }
                }
            } else {
                mainHandler.post {
                    tvStatusPill.text = "Tidak ada balasan dari $ip (coba Scan)"
                }
            }
        }
    }

    private fun applyStatus(status: BulbStatus) {
        updatePowerUi(status.state)
        val dimClamped = status.dimming.coerceIn(10, 100)
        seekDim.progress = dimClamped - 10
        tvDimVal.text = "${dimClamped}%"

        val tempClamped = status.temp.coerceIn(2700, 6500)
        seekTemp.progress = (tempClamped - 2700) / 100
        tvTempVal.text = "${tempClamped}K"

        val rssiText = if (status.rssi != 0) " • RSSI ${status.rssi} dBm" else ""
        tvStatusPill.text = "Terkunci: ${status.ip}$rssiText"
    }

    private fun updatePowerUi(on: Boolean) {
        currentState = on
        btnPower.text = if (on) "ON" else "OFF"
        btnPower.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (on) "#22C55E" else "#334155")
        )
        tvPowerState.text = if (on) "Lampu MENYALA" else "Lampu MATI"
    }
}
