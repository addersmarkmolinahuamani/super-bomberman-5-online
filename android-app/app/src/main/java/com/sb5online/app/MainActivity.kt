package com.sb5online.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var romStatusText: TextView
    private lateinit var ipStatusText: TextView
    private lateinit var playSoloBtn: Button
    private lateinit var hostBtn: Button
    private lateinit var joinBtn: Button

    private var savedRomFile: File? = null
    private var savedRomName: String = "BOMBER5.SMC"
    private var savedRomCrc: String = ""

    private val romPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importRom(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadCachedRom()
        refreshLocalIp()
    }

    override fun onResume() {
        super.onResume()
        refreshLocalIp()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, stroke: Int = Color.parseColor("#2A3656"), radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    private fun makeActionButton(title: String, fill: Int, stroke: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = roundedBg(fill, stroke, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { onClick() }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#080C18"))
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(32), dp(20), dp(28))
        }

        val badge = TextView(this).apply {
            text = "SNES NATIVO · 0 LAG · MULTITAP 5 JUGADORES"
            setTextColor(Color.parseColor("#FDBA74"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.parseColor("#29F97316"), Color.parseColor("#77F97316"), 99)
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        container.addView(badge)

        val title = TextView(this).apply {
            text = "Super Bomberman 5\nHotspot 0-Lag"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(12), 0, dp(6))
        }
        container.addView(title)

        val subtitle = TextView(this).apply {
            text = "Juega sin datos móviles por Hotspot con joystick estilo Free Fire y controles editables"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, 0, 0, dp(18))
        }
        container.addView(subtitle)

        // ROM Card
        val romCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#11182E"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        romStatusText = TextView(this).apply {
            text = "Ninguna ROM cargada todavía"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        romCard.addView(romStatusText)

        val pickBtn = makeActionButton(
            "📂 Seleccionar archivo BOMBER5.SMC",
            Color.parseColor("#1E293B"),
            Color.parseColor("#475569")
        ) {
            romPicker.launch(arrayOf("*/*"))
        }
        romCard.addView(pickBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        container.addView(romCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        // Network IP Status Card
        ipStatusText = TextView(this).apply {
            text = "Buscando IP local..."
            setTextColor(Color.parseColor("#86EFAC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundedBg(Color.parseColor("#14223B"), Color.parseColor("#22C55E"), 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        container.addView(ipStatusText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // Primary Mode Buttons
        hostBtn = makeActionButton(
            "📡 Crear Sala (Host · Sin Datos)",
            Color.parseColor("#EA580C"),
            Color.parseColor("#FACC15")
        ) {
            launchGame("host", "Sala Bomberman", "")
        }
        container.addView(hostBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        joinBtn = makeActionButton(
            "🔗 Unirse a Sala por Hotspot / Wi-Fi",
            Color.parseColor("#2563EB"),
            Color.parseColor("#60A5FA")
        ) {
            openJoinLanDialog()
        }
        container.addView(joinBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        playSoloBtn = makeActionButton(
            "🎮 Jugar Solo (o probar controles)",
            Color.parseColor("#1E293B"),
            Color.parseColor("#475569")
        ) {
            launchGame("solo", "", "")
        }
        container.addView(playSoloBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(18)
        })

        // Quick Guide Card
        val guideCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#0D1426"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val guideTitle = TextView(this).apply {
            text = "Cómo jugar sin datos por Hotspot (0 lag):"
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        val guideBody = TextView(this).apply {
            text = "1. En el celular Host: apaga Datos Móviles y enciende Zona Wi-Fi (Hotspot).\n" +
                "2. Tus amigos se conectan a tu Hotspot (si avisa sin internet, tocar 'Mantener').\n" +
                "3. Host toca 'Crear Sala'. Amigos tocan 'Unirse a Sala'.\n" +
                "4. En el juego: BATTLE GAME → cambia 2PLAYER..5PLAYER de COM a MAN.\n" +
                "5. Toca '⚙ Controles' dentro del juego para mover y agrandar tus botones."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        guideCard.addView(guideTitle)
        guideCard.addView(guideBody)
        container.addView(guideCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        scroll.addView(container)
        setContentView(scroll)
    }

    private fun refreshLocalIp() {
        val ips = LanUtils.getLocalIpv4Addresses()
        val gw = LanUtils.getWifiGatewayIp(this)
        ipStatusText.text = when {
            ips.isNotEmpty() -> "📶 Tu IP local: ${ips.first()}" + (if (gw != null && gw != ips.first()) "  ·  Host probable: $gw" else "")
            else -> "📶 Activa tu Hotspot o conéctate al Wi-Fi del Host"
        }
    }

    private fun loadCachedRom() {
        val prefs = getSharedPreferences("sb5_app", MODE_PRIVATE)
        val f = File(filesDir, "cached_rom.smc")
        if (f.exists() && f.length() > 0) {
            savedRomFile = f
            savedRomName = prefs.getString("rom_name", "BOMBER5.SMC") ?: "BOMBER5.SMC"
            savedRomCrc = prefs.getString("rom_crc", "") ?: ""
            romStatusText.text = "✅ ROM lista: $savedRomName (CRC: $savedRomCrc)"
            setPlayButtonsEnabled(true)
        } else {
            romStatusText.text = "⚠️ Primero selecciona tu archivo BOMBER5.SMC"
            setPlayButtonsEnabled(false)
        }
    }

    private fun setPlayButtonsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.45f
        hostBtn.isEnabled = enabled; hostBtn.alpha = alpha
        joinBtn.isEnabled = enabled; joinBtn.alpha = alpha
        playSoloBtn.isEnabled = enabled; playSoloBtn.alpha = alpha
    }

    private fun importRom(uri: Uri) {
        try {
            var displayName = "BOMBER5.SMC"
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    displayName = c.getString(idx) ?: displayName
                }
            }
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.size < 32768) {
                Toast.makeText(this, "Archivo inválido o vacío", Toast.LENGTH_LONG).show()
                return
            }
            val outFile = File(filesDir, "cached_rom.smc")
            outFile.writeBytes(bytes)
            val crc = SnesEngine.crc32Hex(bytes)

            getSharedPreferences("sb5_app", MODE_PRIVATE).edit()
                .putString("rom_name", displayName)
                .putString("rom_crc", crc)
                .apply()

            savedRomFile = outFile
            savedRomName = displayName
            savedRomCrc = crc
            romStatusText.text = "✅ ROM guardada: $displayName (CRC: $crc)"
            setPlayButtonsEnabled(true)
            Toast.makeText(this, "ROM guardada en la app", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Error leyendo ROM: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openJoinLanDialog() {
        val rom = savedRomFile ?: return
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }

        val discoveredTitle = TextView(this).apply {
            text = "Buscando salas en Hotspot / Wi-Fi..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }
        layout.addView(discoveredTitle)

        val roomsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        layout.addView(roomsBox)

        val manualLabel = TextView(this).apply {
            text = "O ingresa la IP del celular Host:"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(12), 0, dp(4))
        }
        layout.addView(manualLabel)

        val suggestedIp = LanUtils.getWifiGatewayIp(this) ?: "192.168.43.1"
        val ipInput = EditText(this).apply {
            setText(suggestedIp)
            hint = "Ej. 192.168.43.1"
            isSingleLine = true
        }
        layout.addView(ipInput)

        var dialog: AlertDialog? = null
        val discoverer = LanRoomDiscoverer { list ->
            runOnUiThread {
                roomsBox.removeAllViews()
                if (list.isEmpty()) {
                    discoveredTitle.text = "Buscando salas LAN... (o conéctate directo con la IP abajo)"
                } else {
                    discoveredTitle.text = "Salas encontradas (toca para entrar):"
                    for (r in list) {
                        val b = Button(this).apply {
                            text = "🎮 ${r.roomName} · ${r.players}/${r.maxPlayers} (${r.hostIp})"
                            isAllCaps = false
                            setOnClickListener {
                                dialog?.dismiss()
                                launchGame("guest", r.roomName, r.hostIp)
                            }
                        }
                        roomsBox.addView(b)
                    }
                }
            }
        }
        discoverer.start()

        dialog = AlertDialog.Builder(this)
            .setTitle("🔗 Unirse a Sala (0-Lag LAN)")
            .setView(layout)
            .setPositiveButton("Conectar por IP") { _, _ ->
                val ip = ipInput.text.toString().trim()
                if (ip.isNotEmpty() && rom.exists()) {
                    launchGame("guest", "", ip)
                }
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { discoverer.stop() }
            .show()
    }

    private fun launchGame(mode: String, roomName: String, hostIp: String) {
        val rom = savedRomFile
        if (rom == null || !rom.exists()) {
            Toast.makeText(this, "Primero selecciona BOMBER5.SMC", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, GameActivity::class.java).apply {
            putExtra(GameActivity.EXTRA_MODE, mode)
            putExtra(GameActivity.EXTRA_ROM_PATH, rom.absolutePath)
            putExtra(GameActivity.EXTRA_ROOM_NAME, roomName)
            putExtra(GameActivity.EXTRA_HOST_IP, hostIp)
        }
        startActivity(intent)
    }
}
