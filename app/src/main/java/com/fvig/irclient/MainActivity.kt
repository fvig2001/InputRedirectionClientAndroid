package com.fvig.irclient

import android.app.Activity
import android.hardware.*
import android.os.Bundle
import android.view.*
import android.widget.*
import kotlin.math.abs

class MainActivity : Activity(), SensorEventListener {
    private val input = Input()
    private var session: Session? = null
    private var mirror: MirrorView? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showSetup()
    }

    private fun showSetup() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(64, 32, 64, 32) }
        fun field(key: String, hint: String) = EditText(this).apply {
            this.hint = hint; isSingleLine = true; setText(prefs.getString(key, "")); box.addView(this)
        }
        fun check(key: String, label: String) = CheckBox(this).apply {
            text = label; isChecked = prefs.getBoolean(key, false); box.addView(this)
        }
        val ip = field("ip", "Target 3DS IP")
        val useMirror = check("mirror", "Consolizer (cc3dsfs) bottom screen")
        val pc = field("pc", "Consolizer IP")
        val motion = check("motion", "Send motion (experimental)")
        val swap = check("swap", "Swap A/B and X/Y")
        box.addView(Button(this).apply {
            text = "Connect"
            setOnClickListener {
                val a = ip.text.toString().trim()
                val b = pc.text.toString().trim()
                if (!valid(a) || (useMirror.isChecked && !valid(b))) {
                    Toast.makeText(context, "Enter a valid IP address", Toast.LENGTH_SHORT).show()
                } else {
                    prefs.edit().putString("ip", a).putString("pc", b)
                        .putBoolean("mirror", useMirror.isChecked).putBoolean("motion", motion.isChecked)
                        .putBoolean("swap", swap.isChecked).apply()
                    connect()
                }
            }
        })
        setContentView(ScrollView(this).apply { addView(box) })
    }

    private fun valid(s: String) =
        s.split(".").let { p -> p.size == 4 && p.all { (it.toIntOrNull() ?: -1) in 0..255 } }

    private fun connect() {
        input.reset()
        val view = MirrorView(this, input).apply { keepScreenOn = true }
        mirror = view
        setContentView(view)
        fullscreen()
        start()
    }

    private fun start() {
        val view = mirror ?: return
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val mode = if (android.os.Build.VERSION.SDK_INT >= 29)
            android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi.createWifiLock(mode, "irclient").apply { acquire() }
        val motion = prefs.getBoolean("motion", false)
        if (motion) {
            val sm = getSystemService(SensorManager::class.java)
            for (type in intArrayOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE))
                sm.getDefaultSensor(type)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        val pc = if (prefs.getBoolean("mirror", false)) prefs.getString("pc", "") else null
        session = Session(input, prefs.getString("ip", "")!!, pc, motion) { bmp ->
            view.post { view.frame = bmp }
        }.also { it.start() }
    }

    private fun stop() {
        session?.finish()
        session = null
        wifiLock?.release()
        wifiLock = null
        getSystemService(SensorManager::class.java).unregisterListener(this)
        input.reset()
    }

    private fun disconnect() {
        stop()
        mirror = null
        window.decorView.systemUiVisibility = 0
        showSetup()
    }

    override fun onPause() { super.onPause(); stop() }
    override fun onResume() { super.onResume(); if (session == null) start() }
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && mirror != null) fullscreen()
    }

    @Suppress("DEPRECATION")
    private fun fullscreen() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { if (mirror != null) disconnect() else super.onBackPressed() }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (mirror == null) return super.dispatchKeyEvent(e)
        val down = e.action == KeyEvent.ACTION_DOWN
        if (down && e.repeatCount > 0 && e.keyCode != KeyEvent.KEYCODE_BACK) return true
        val swap = prefs.getBoolean("swap", false)
        val bit = when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> if (swap) 1 else 0
            KeyEvent.KEYCODE_BUTTON_B -> if (swap) 0 else 1
            KeyEvent.KEYCODE_BUTTON_X -> if (swap) 11 else 10
            KeyEvent.KEYCODE_BUTTON_Y -> if (swap) 10 else 11
            KeyEvent.KEYCODE_BUTTON_SELECT -> 2
            KeyEvent.KEYCODE_BUTTON_START -> 3
            KeyEvent.KEYCODE_DPAD_RIGHT -> 4
            KeyEvent.KEYCODE_DPAD_LEFT -> 5
            KeyEvent.KEYCODE_DPAD_UP -> 6
            KeyEvent.KEYCODE_DPAD_DOWN -> 7
            KeyEvent.KEYCODE_BUTTON_R1 -> 8
            KeyEvent.KEYCODE_BUTTON_L1 -> 9
            KeyEvent.KEYCODE_BUTTON_L2 -> { input.zlKey = down; return true }
            KeyEvent.KEYCODE_BUTTON_R2 -> { input.zrKey = down; return true }
            KeyEvent.KEYCODE_BUTTON_MODE -> { input.homeKey = down; return true }
            else -> return super.dispatchKeyEvent(e)
        }
        input.keys = if (down) input.keys or (1 shl bit) else input.keys and (1 shl bit).inv()
        if ((input.keys or input.hat) and Input.STOP_COMBO == Input.STOP_COMBO) disconnect()
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (mirror == null || !e.isFromSource(InputDevice.SOURCE_JOYSTICK))
            return super.dispatchGenericMotionEvent(e)
        fun axis(a: Int) = e.getAxisValue(a).let { if (abs(it) < 0.1f) 0f else it }
        input.lx = axis(MotionEvent.AXIS_X); input.ly = -axis(MotionEvent.AXIS_Y)
        input.rx = axis(MotionEvent.AXIS_Z); input.ry = -axis(MotionEvent.AXIS_RZ)
        input.zlAxis = maxOf(axis(MotionEvent.AXIS_LTRIGGER), axis(MotionEvent.AXIS_BRAKE)) > 0.3f
        input.zrAxis = maxOf(axis(MotionEvent.AXIS_RTRIGGER), axis(MotionEvent.AXIS_GAS)) > 0.3f
        val hx = axis(MotionEvent.AXIS_HAT_X); val hy = axis(MotionEvent.AXIS_HAT_Y)
        input.hat = (if (hx > 0.5f) 0x10 else 0) or (if (hx < -0.5f) 0x20 else 0) or
            (if (hy < -0.5f) 0x40 else 0) or (if (hy > 0.5f) 0x80 else 0)
        if ((input.keys or input.hat) and Input.STOP_COMBO == Input.STOP_COMBO) disconnect()
        return true
    }

    // Axis signs are a best guess at 3DS raw units (about 512 per g, 14.375 per deg/s).
    @Suppress("DEPRECATION")
    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val (x, y) = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> -v[1] to v[0]
            Surface.ROTATION_180 -> -v[0] to -v[1]
            Surface.ROTATION_270 -> v[1] to -v[0]
            else -> v[0] to v[1]
        }
        fun s(f: Float) = f.toInt().coerceIn(-32767, 32767).toShort()
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val k = 512 / 9.80665f
            input.accel[0] = s(-x * k); input.accel[1] = s(-v[2] * k); input.accel[2] = s(y * k)
        } else {
            val k = 14.375f * 57.2958f
            input.gyro[0] = s(y * k); input.gyro[1] = s(x * k); input.gyro[2] = s(v[2] * k)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
