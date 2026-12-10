package com.sb5online.app

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class GameActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_MODE = "mode" // "solo" | "host" | "guest" | "online_host" | "online_guest"
        const val EXTRA_ROM_PATH = "rom_path"
        const val EXTRA_ROOM_NAME = "room_name"
        const val EXTRA_HOST_IP = "host_ip"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_ROOM_CODE = "room_code"
    }

    private lateinit var engine: SnesEngine
    private lateinit var surfaceView: SurfaceView
    private lateinit var gamepadView: FreeFireGamepadView
    private lateinit var statusPill: TextView
    private lateinit var editorPanel: LinearLayout
    private lateinit var scaleSeek: SeekBar
    private lateinit var alphaSeek: SeekBar
    private lateinit var selectedLabel: TextView
    private lateinit var floatingCheck: CheckBox
    private lateinit var muteBtn: Button

    private var netplay: NetplaySession? = null
    private val emuRunning = AtomicBoolean(false)
    private var emuThread: Thread? = null
    private var isMuted = false
    private var mode = "solo"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        mode = intent.getStringExtra(EXTRA_MODE) ?: "solo"
        val romPath = intent.getStringExtra(EXTRA_ROM_PATH)
        val roomName = intent.getStringExtra(EXTRA_ROOM_NAME) ?: "Sala Bomberman"
        val hostIp = intent.getStringExtra(EXTRA_HOST_IP) ?: "192.168.43.1"
        val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: OnlineApi.DEFAULT_SERVER_URL
        val roomCode = intent.getStringExtra(EXTRA_ROOM_CODE) ?: ""

        if (romPath.isNullOrBlank() || !File(romPath).exists()) {
            Toast.makeText(this, "No se encontró el archivo ROM", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val romFile = File(romPath)
        val romBytes = romFile.readBytes()
        val romCrc = SnesEngine.crc32Hex(romBytes)

        buildUi()
        enableImmersiveFullscreen()

        engine = SnesEngine()
        if (!engine.initAndLoad(this, romFile, romBytes)) {
            Toast.makeText(this, "Error al iniciar Snes9x con este archivo ROM", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        when (mode) {
            "host", "guest" -> {
                netplay = LanNetplaySession(
                    isHost = (mode == "host"),
                    roomName = roomName,
                    romCrc = romCrc,
                    hostIp = hostIp,
                    onStatus = { text -> runOnUiThread { statusPill.text = text } },
                    onError = { err ->
                        runOnUiThread {
                            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                            statusPill.text = "Error LAN"
                        }
                    }
                ).also { it.start() }
            }
            "online_host", "online_guest" -> {
                netplay = OnlineNetplaySession(
                    isHost = (mode == "online_host"),
                    serverUrl = serverUrl,
                    roomName = roomName,
                    joinCode = roomCode,
                    romCrc = romCrc,
                    onStatus = { text -> runOnUiThread { statusPill.text = text } },
                    onError = { err ->
                        runOnUiThread {
                            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                            statusPill.text = "Error Online"
                        }
                    }
                ).also { it.start() }
            }
            else -> {
                statusPill.text = "Solo · 60 FPS"
            }
        }

        startEmulationLoop()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pillDrawable(fill: Int, stroke: Int = Color.parseColor("#334155")): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    private fun makeHudBtn(text: String, fill: Int = Color.parseColor("#CC0F172A"), onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isAllCaps = false
            background = pillDrawable(fill)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(34)
            minimumHeight = dp(34)
            setOnClickListener { onClick() }
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. 4:3 SNES SurfaceView (positioned cleanly for Portrait or Landscape)
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@GameActivity)
        }
        root.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 2. Native Free Fire Floating Joystick + Editable Gamepad overlay
        gamepadView = FreeFireGamepadView(this)
        root.addView(gamepadView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 3. Top Minimal HUD Bar
        val hudBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.parseColor("#99080C18"))
        }

        val exitBtn = makeHudBtn("← Salir") { finish() }
        hudBar.addView(exitBtn)

        statusPill = TextView(this).apply {
            text = "Iniciando..."
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        hudBar.addView(statusPill, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (mode != "solo") {
            val syncBtn = makeHudBtn("🔄 Sync", Color.parseColor("#CCEA580C")) {
                netplay?.requestResync()
                Toast.makeText(this, "Sincronizando partida...", Toast.LENGTH_SHORT).show()
            }
            hudBar.addView(syncBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }

        muteBtn = makeHudBtn("🔊") {
            isMuted = !isMuted
            engine.setMuted(isMuted)
            muteBtn.text = if (isMuted) "🔇" else "🔊"
        }
        hudBar.addView(muteBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        })

        val editBtn = makeHudBtn("⚙ Controles", Color.parseColor("#CC2563EB")) {
            toggleControlEditor()
        }
        hudBar.addView(editBtn)

        root.addView(hudBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // 4. Floating Visual Control Editor Panel (visible only when editing controls)
        editorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(Color.parseColor("#E60F172A"), Color.parseColor("#F97316"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }

        selectedLabel = TextView(this).apply {
            text = "Arrastra cualquier botón · Seleccionado: JOYSTICK"
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        editorPanel.addView(selectedLabel)

        val scaleLabel = TextView(this).apply {
            text = "Tamaño del botón seleccionado:"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, 0)
        }
        editorPanel.addView(scaleLabel)

        scaleSeek = SeekBar(this).apply {
            max = 100 // 0.60 .. 1.60
            progress = 40
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) gamepadView.setSelectedScale(0.6f + p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { gamepadView.saveLayout() }
            })
        }
        editorPanel.addView(scaleSeek)

        val alphaLabel = TextView(this).apply {
            text = "Transparencia:"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        editorPanel.addView(alphaLabel)

        alphaSeek = SeekBar(this).apply {
            max = 75 // 0.25 .. 1.00
            progress = ((gamepadView.controlAlpha - 0.25f) * 100f).toInt().coerceIn(0, 75)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) gamepadView.setGlobalAlpha(0.25f + p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { gamepadView.saveLayout() }
            })
        }
        editorPanel.addView(alphaSeek)

        floatingCheck = CheckBox(this).apply {
            text = "Joystick flotante inteligente (estilo Free Fire)"
            setTextColor(Color.WHITE)
            isChecked = gamepadView.floatingJoystick
            setOnCheckedChangeListener { _, checked ->
                gamepadView.floatingJoystick = checked
                gamepadView.saveLayout()
            }
        }
        editorPanel.addView(floatingCheck)

        val editorBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        val resetBtn = makeHudBtn("Restaurar", Color.parseColor("#334155")) {
            gamepadView.resetLayoutToDefault()
            floatingCheck.isChecked = gamepadView.floatingJoystick
            alphaSeek.progress = ((gamepadView.controlAlpha - 0.25f) * 100f).toInt().coerceIn(0, 75)
        }
        val doneBtn = makeHudBtn("✓ Guardar y Jugar", Color.parseColor("#16A34A")) {
            toggleControlEditor()
        }
        editorBtns.addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        editorBtns.addView(doneBtn)
        editorPanel.addView(editorBtns)

        root.addView(
            editorPanel,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                topMargin = dp(48)
                leftMargin = dp(10)
                rightMargin = dp(10)
            }
        )

        gamepadView.onSelectionChanged = { item ->
            if (item != null) {
                selectedLabel.text = "Arrastra para mover · Editando: ${item.label}"
                scaleSeek.progress = ((item.scale - 0.6f) * 100f).toInt().coerceIn(0, 100)
            }
        }

        setContentView(root)
        root.post { positionSurfaceView() }
    }

    private fun toggleControlEditor() {
        val next = !gamepadView.editMode
        gamepadView.editMode = next
        editorPanel.visibility = if (next) View.VISIBLE else View.GONE
    }

    private fun positionSurfaceView() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val landscape = w > h
        val lp = FrameLayout.LayoutParams(0, 0)

        if (landscape) {
            // Centered full-height 4:3 SNES screen!
            val targetH = h
            val targetW = ((targetH * 4f) / 3f).toInt().coerceAtMost(w)
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
        } else {
            // Full-width 4:3 SNES screen sitting cleanly below top HUD bar!
            val topOffset = dp(46)
            val targetW = w
            val targetH = ((targetW * 3f) / 4f).toInt().coerceAtMost((h * 0.44f).toInt())
            lp.width = targetW
            lp.height = targetH
            lp.topMargin = topOffset
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        surfaceView.layoutParams = lp
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        surfaceView.post { positionSurfaceView() }
    }

    private fun startEmulationLoop() {
        if (!emuRunning.compareAndSet(false, true)) return
        val fps = engine.getFps().takeIf { it in 30.0..75.0 } ?: 60.0988
        val frameNs = (1_000_000_000.0 / fps).toLong()

        emuThread = thread(name = "SB5-EmuLoop", priority = Thread.MAX_PRIORITY) {
            var nextTick = System.nanoTime()
            var hudCounter = 0

            while (emuRunning.get()) {
                val localMask = gamepadView.currentBitmask
                val session = netplay
                val extraPaceMs = if (session != null) {
                    session.tickFrame(engine, localMask)
                } else {
                    engine.stepFrame(localMask, 0, 0, 0, 0, true)
                    0L
                }

                // Refresh live HUD ping, room code & player count every ~30 frames (0.5s)
                if (session != null && (++hudCounter % 30 == 0)) {
                    val label = session.statusLabel
                    runOnUiThread { statusPill.text = label }
                }

                nextTick += frameNs + extraPaceMs * 1_000_000L
                val now = System.nanoTime()
                val sleepNs = nextTick - now
                if (sleepNs > 1_000_000L) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepNs < -frameNs * 4) {
                    // Resync clock if thread was paused/backgrounded
                    nextTick = System.nanoTime()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun enableImmersiveFullscreen() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        engine.setSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        engine.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        engine.setSurface(null)
    }

    override fun onDestroy() {
        emuRunning.set(false)
        try { emuThread?.join(800) } catch (_: Exception) {}
        netplay?.stop()
        engine.shutdown()
        super.onDestroy()
    }
}
