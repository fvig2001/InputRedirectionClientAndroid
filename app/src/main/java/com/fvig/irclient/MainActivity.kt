package com.fvig.irclient

import android.app.Activity
import android.app.Presentation
import android.hardware.*
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.*
import android.widget.*
import kotlin.math.abs

private val AUDIO_OUTPUTS = arrayOf("System default", "Speaker", "Headphones / USB / Bluetooth", "HDMI")
private val AXES = arrayOf("+X", "-X", "+Y", "-Y", "+Z", "-Z")
private val AXIS_KEYS = arrayOf("ax", "ay", "az", "gx", "gy", "gz")
private val AXIS_LABELS = arrayOf("Accel X", "Accel Y", "Accel Z", "Gyro X (roll)", "Gyro Y (pitch)", "Gyro Z (yaw)")
private val AXIS_DEFAULTS = intArrayOf(1, 5, 2, 2, 0, 4)

@Suppress("DEPRECATION")
private const val FULLSCREEN = View.SYSTEM_UI_FLAG_FULLSCREEN or
    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

class MainActivity : Activity(), SensorEventListener {
    private val input = Input()
    private var session: Session? = null
    private var mic: MicSender? = null
    private val joyCon by lazy { JoyCon(input, prefs) }
    private var setup: JoyConSetup? = null
    private var closeSubScreen: (() -> Unit)? = null
    private var mirror: MirrorView? = null
    private var external: Presentation? = null
    @Volatile private var externalView: MirrorView? = null
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { if (session != null) showExternal() }
        override fun onDisplayRemoved(id: Int) { if (session != null) showExternal() }
        override fun onDisplayChanged(id: Int) {}
    }
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        displays.registerDisplayListener(displayListener, null)
        // Don't leave buttons stuck down if a controller drops out
        getSystemService(android.hardware.input.InputManager::class.java).registerInputDeviceListener(
            object : android.hardware.input.InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(id: Int) {}
                override fun onInputDeviceChanged(id: Int) {}
                override fun onInputDeviceRemoved(id: Int) {
                    joyCon.release()
                    input.lx = 0f; input.ly = 0f; input.rx = 0f; input.ry = 0f
                }
            }, null)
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
        val useBottom = check("mirror", "Consolizer (bottom)")
        val useTop = check("top", "Consolizer (top)")
        val useAudio = check("audio", "Consolizer (audio)")
        val pc = field("pc", "Consolizer IP")
        fun choice(key: String, label: String, options: Array<String>): Spinner {
            val row = LinearLayout(this)
            row.addView(TextView(this).apply { text = "$label  " })
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options)
                setSelection(prefs.getInt(key, 0))
            }
            row.addView(spinner)
            box.addView(row)
            return spinner
        }
        val mainScreen = choice("mainScreen", "Main screen", arrayOf("Bottom", "Top"))
        val extScreen = choice("extScreen", "External screen", arrayOf("Top", "Bottom"))
        val audioOutput = choice("audioOutput", "Audio output", AUDIO_OUTPUTS)
        val swap = check("swap", "Swap A/B and X/Y")
        val useMic = check("mic", "Send microphone to consolizer")
        val volumeLabel = TextView(this)
        val volume = SeekBar(this).apply { max = 400; progress = prefs.getInt("micVolume", 100) }
        fun showVolume() { volumeLabel.text = "Mic volume: ${volume.progress}%" }
        showVolume()
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) = showVolume()
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        box.addView(volumeLabel)
        box.addView(volume)
        useMic.setOnCheckedChangeListener { _, on -> if (on && !micAllowed()) askForMic() }
        box.addView(Button(this).apply {
            text = "Gyro / accelerometer settings"
            setOnClickListener { showMotionSettings(box.parent as View) }
        })
        box.addView(Button(this).apply {
            fun label() {
                val code = prefs.getInt("homeButton", 0)
                text = "Home button: " + if (code == 0) "not set" else KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
            }
            label()
            setOnClickListener {
                fun save(code: Int) { prefs.edit().putInt("homeButton", code).apply(); label() }
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Press the button to use as HOME")
                    .setNeutralButton("Clear") { _, _ -> save(0) }
                    .setNegativeButton("Cancel", null)
                    .setOnKeyListener { dialog, code, e ->
                        if (code == KeyEvent.KEYCODE_BACK || e.action != KeyEvent.ACTION_DOWN) false
                        else { save(code); dialog.dismiss(); true }
                    }.show()
            }
        })
        box.addView(Button(this).apply {
            text = "Graphics"
            setOnClickListener {
                val screen = box.parent as View
                closeSubScreen = { closeSubScreen = null; setContentView(screen) }
                showGraphics()
            }
        })
        box.addView(Button(this).apply {
            text = "Set up Joy-Cons"
            setOnClickListener {
                // Come back to this same screen, keeping what was typed
                val screen = box.parent as View
                closeSubScreen = { setup = null; closeSubScreen = null; setContentView(screen) }
                setup = JoyConSetup(this@MainActivity, prefs) { closeSubScreen?.invoke() }
                    .also { setContentView(it.view) }
            }
        })
        box.addView(Button(this).apply {
            text = "Connect"
            setOnClickListener {
                val a = ip.text.toString().trim()
                val b = pc.text.toString().trim()
                val usePc = useBottom.isChecked || useTop.isChecked || useAudio.isChecked
                if (!valid(a) || (usePc && !valid(b))) {
                    Toast.makeText(context, "Enter a valid IP address", Toast.LENGTH_SHORT).show()
                } else if (useMic.isChecked && !usePc) {
                    Toast.makeText(context, "The microphone needs the consolizer connection", Toast.LENGTH_SHORT).show()
                } else if (useMic.isChecked && !micAllowed()) {
                    askForMic()
                } else {
                    prefs.edit().putString("ip", a).putString("pc", b)
                        .putBoolean("mirror", useBottom.isChecked)
                        .putBoolean("top", useTop.isChecked)
                        .putBoolean("audio", useAudio.isChecked)
                        .putBoolean("swap", swap.isChecked)
                        .putInt("mainScreen", mainScreen.selectedItemPosition)
                        .putInt("extScreen", extScreen.selectedItemPosition)
                        .putInt("audioOutput", audioOutput.selectedItemPosition)
                        .putBoolean("mic", useMic.isChecked).putInt("micVolume", volume.progress)
                        .apply()
                    connect()
                }
            }
        })
        setContentView(ScrollView(this).apply { addView(box) })
    }

    /** Back or Cancel returns to [main] without saving. */
    private fun showMotionSettings(main: View) {
        closeSubScreen = { closeSubScreen = null; setContentView(main) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(64, 32, 64, 32) }
        val motion = CheckBox(this).apply {
            text = "Send motion (experimental)"; isChecked = prefs.getBoolean("motion", false)
        }
        box.addView(motion)
        val pickers = AXIS_KEYS.indices.map { i ->
            val row = LinearLayout(this)
            row.addView(TextView(this).apply { text = AXIS_LABELS[i] + "  uses device  " })
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, AXES)
                setSelection(prefs.getInt(AXIS_KEYS[i], AXIS_DEFAULTS[i]))
            }
            row.addView(spinner)
            box.addView(row)
            spinner
        }
        fun button(label: String, action: () -> Unit) =
            box.addView(Button(this).apply { text = label; setOnClickListener { action() } })
        button("Save") {
            val ed = prefs.edit().putBoolean("motion", motion.isChecked)
            pickers.forEachIndexed { i, s -> ed.putInt(AXIS_KEYS[i], s.selectedItemPosition) }
            ed.apply()
            closeSubScreen?.invoke()
        }
        button("Reset axes to default") { pickers.forEachIndexed { i, s -> s.setSelection(AXIS_DEFAULTS[i]) } }
        button("Cancel") { closeSubScreen?.invoke() }
        setContentView(ScrollView(this).apply { addView(box) })
    }

    private fun showGraphics() = setContentView(graphicsView(this, prefs) { closeSubScreen?.invoke() })

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: android.content.Intent?) {
        val tree = data?.data ?: return
        if (request != IMPORT_REQUEST || result != RESULT_OK) return
        Toast.makeText(this, "Importing...", Toast.LENGTH_SHORT).show()
        Thread {
            val ok = runCatching { importFolder(this, tree) }.isSuccess
            runOnUiThread {
                Toast.makeText(this, if (ok) "Import done" else "Import failed", Toast.LENGTH_SHORT).show()
                if (closeSubScreen != null) showGraphics()
            }
        }.start()
    }

    private fun micAllowed() =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun askForMic() = requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)

    private fun valid(s: String) =
        s.split(".").let { p -> p.size == 4 && p.all { (it.toIntOrNull() ?: -1) in 0..255 } }

    private fun connect() {
        input.reset()
        val view = MirrorView(this, input, prefs.getInt("mainScreen", 0) == 1).apply { keepScreenOn = true }
        mirror = view
        setContentView(view)
        fullscreen()
        start()
    }

    private fun start() {
        val view = mirror ?: return
        // The last reassignment cc3dsfs sent also applies before (or without) hearing from it again
        input.remap = Remap.parse(prefs.getString("remap", null))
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
        val usePc = listOf("mirror", "top", "audio").any { prefs.getBoolean(it, false) }
        val pc = if (usePc) prefs.getString("pc", "") else null
        session = Session(input, prefs.getString("ip", "")!!, pc, motion, prefs.getBoolean("audio", false),
            getSystemService(android.media.AudioManager::class.java), prefs.getInt("audioOutput", 0),
            { text -> runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_LONG).show() } },
            { map -> prefs.edit().putString("remap", Remap.format(map)).apply() }) { top, bmp, x, y ->
            for (v in listOfNotNull(view, externalView)) if (v.top == top) v.post { v.show(bmp, x, y) }
        }
        showExternal()   // before starting, so the first request asks for the right screens
        session?.start()
        // Android normally holds stick movement until the next screen refresh. Ask for it at once.
        if (android.os.Build.VERSION.SDK_INT >= 30)
            view.post { view.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_JOYSTICK) }
        if (pc != null && prefs.getBoolean("mic", false) && micAllowed())
            mic = MicSender(pc, prefs.getInt("micVolume", 100) / 100f).also { it.start() }
    }

    /** Puts the chosen screen on the second display, if there is one (the Thor's bottom screen, HDMI...). */
    @Suppress("DEPRECATION")
    private fun showExternal() {
        val own = windowManager.defaultDisplay.displayId
        val display = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { it.displayId != own }
        if (display == null || external?.display?.displayId != display.displayId || external?.isShowing != true) {
            hideExternal()
            if (display != null) {
                val shown = Presentation(this, display)
                // Never takes focus, so touching it doesn't take the controller away from the main window
                shown.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val view = MirrorView(shown.context, input, prefs.getInt("extScreen", 0) == 0)
                shown.setContentView(view)
                try {
                    shown.show()
                    shown.window?.decorView?.systemUiVisibility = FULLSCREEN
                    external = shown
                    externalView = view
                } catch (e: WindowManager.InvalidDisplayException) {
                    android.util.Log.w("irclient", "second display went away", e)
                }
            }
        }
        val views = listOfNotNull(mirror, externalView)
        session?.wantTop = prefs.getBoolean("top", false) && views.any { it.top }
        session?.wantBottom = prefs.getBoolean("mirror", false) && views.any { !it.top }
    }

    private fun hideExternal() {
        external?.dismiss()
        external = null
        externalView = null
        input.touch = -1
    }

    private fun stop() {
        joyCon.release()
        mic?.finish()
        mic = null
        session?.finish()
        session = null
        hideExternal()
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

    override fun onDestroy() { displays.unregisterDisplayListener(displayListener); super.onDestroy() }
    override fun onPause() { super.onPause(); stop() }
    override fun onResume() { super.onResume(); if (session == null) start() }
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && mirror != null) fullscreen()
    }

    @Suppress("DEPRECATION")
    private fun fullscreen() {
        window.decorView.systemUiVisibility = FULLSCREEN
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { closeSubScreen?.let { it(); return }; if (mirror != null) disconnect() else super.onBackPressed() }

    private fun checkStopCombo() {
        if ((input.keys or input.hat) and Input.STOP_COMBO == Input.STOP_COMBO) disconnect()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val side = JoyCon.side(e.device)
        if (side != null) {
            setup?.let { it.key(side, e); return true }
            if (mirror != null && joyCon.key(side, e)) {
                session?.poke()
                checkStopCombo()
                return true
            }
        }
        if (mirror == null) return super.dispatchKeyEvent(e)
        val down = e.action == KeyEvent.ACTION_DOWN
        if (down && e.repeatCount > 0 && e.keyCode != KeyEvent.KEYCODE_BACK) return true
        val swap = prefs.getBoolean("swap", false)
        if (e.keyCode == prefs.getInt("homeButton", 0)) { input.homeKey = down; return true }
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
            KeyEvent.KEYCODE_BUTTON_THUMBL -> { input.l3 = down; return true }
            KeyEvent.KEYCODE_BUTTON_THUMBR -> { input.r3 = down; return true }
            KeyEvent.KEYCODE_BUTTON_MODE -> { input.homeKey = down; return true }
            else -> return super.dispatchKeyEvent(e)
        }
        input.keys = if (down) input.keys or (1 shl bit) else input.keys and (1 shl bit).inv()
        if ((input.keys or input.hat) and Input.STOP_COMBO == Input.STOP_COMBO) disconnect()
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        val side = JoyCon.side(e.device)
        if (side != null && e.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            setup?.let { it.motion(side, e); return true }
            if (mirror != null) {
                joyCon.motion(side, e)
                session?.poke()
                checkStopCombo()
                return true
            }
        }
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
        val device = floatArrayOf(x, y, v[2])
        // Option order: +X -X +Y -Y +Z -Z
        fun pick(i: Int, scale: Float): Short {
            val c = prefs.getInt(AXIS_KEYS[i], AXIS_DEFAULTS[i])
            val f = device[c / 2] * (if (c % 2 == 0) scale else -scale)
            return f.toInt().coerceIn(-32767, 32767).toShort()
        }
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            for (i in 0..2) input.accel[i] = pick(i, 512 / 9.80665f)
        } else {
            for (i in 0..2) input.gyro[i] = pick(i + 3, 14.375f * 57.2958f)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
