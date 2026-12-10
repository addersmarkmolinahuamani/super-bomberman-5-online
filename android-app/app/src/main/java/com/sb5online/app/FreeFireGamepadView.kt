package com.sb5online.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Native multi-touch SNES Gamepad with:
 * - True Free Fire Adaptive Floating Circular Joystick (spawns where your thumb lands + follows drag!)
 * - Full visual Control Editor mode (drag, resize, opacity, floating/fixed toggle, separate Portrait & Landscape layouts)
 */
class FreeFireGamepadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class ControlItem(
        val id: String,
        val label: String,
        val bitMask: Int, // 0 for joystick
        var nx: Float,    // normalized center X (0..1)
        var ny: Float,    // normalized center Y (0..1)
        var scale: Float = 1.0f,
        val isPill: Boolean = false,
        val baseRadiusDp: Float = 28f,
        val accentColor: Int = Color.parseColor("#E2E8F0")
    )

    companion object {
        private const val PREFS = "sb5_gamepad_prefs"
        const val ID_JOYSTICK = "joystick"
    }

    private val density = resources.displayMetrics.density
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val controls = mutableListOf<ControlItem>()
    var floatingJoystick: Boolean = prefs.getBoolean("floating_joystick", true)
    var controlAlpha: Float = prefs.getFloat("control_alpha", 0.82f).coerceIn(0.25f, 1.0f)

    var editMode: Boolean = false
        set(value) {
            field = value
            if (value) {
                resetActiveTouches()
                if (selectedId == null) selectedId = ID_JOYSTICK
            } else {
                saveLayout()
            }
            onSelectionChanged?.invoke(getSelectedControl())
            invalidate()
        }

    var selectedId: String? = null
        private set

    var onSelectionChanged: ((ControlItem?) -> Unit)? = null

    // Live button state read by 60Hz emulation loop (lock-free volatile Int!)
    @Volatile
    var currentBitmask: Int = 0
        private set

    private var isLandscapeLayout = false

    // Active touch tracking
    private var joyPointerId: Int = -1
    private var joyOriginX: Float = 0f
    private var joyOriginY: Float = 0f
    private var joyKnobX: Float = 0f
    private var joyKnobY: Float = 0f
    private var joyDirMask: Int = 0

    // pointerId -> button bitMask
    private val activeButtons = mutableMapOf<Int, Int>()

    // Editor drag tracking
    private var dragPointerId: Int = -1
    private var dragOffsetX: Float = 0f
    private var dragOffsetY: Float = 0f

    // Reusable paints
    private val ringFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val knobFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val btnFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val editHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FACC15")
        strokeWidth = 3f * density
    }
    private val tmpRect = RectF()

    init {
        isFocusable = false
        loadLayout(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val nowLand = w > h
        if (controls.isEmpty() || nowLand != isLandscapeLayout) {
            isLandscapeLayout = nowLand
            loadLayout(nowLand)
            resetActiveTouches()
        }
    }

    private fun layoutKey(landscape: Boolean) = if (landscape) "layout_land_v1" else "layout_port_v1"

    private fun buildDefaultControls(landscape: Boolean): List<ControlItem> {
        return if (landscape) {
            listOf(
                ControlItem(ID_JOYSTICK, "JOY", 0, 0.14f, 0.68f, 1.0f, false, 58f, Color.parseColor("#F97316")),
                ControlItem("a", "A", SnesButtons.A, 0.92f, 0.64f, 1.0f, false, 29f, Color.parseColor("#EF4444")),
                ControlItem("b", "B", SnesButtons.B, 0.83f, 0.79f, 1.0f, false, 29f, Color.parseColor("#FACC15")),
                ControlItem("x", "X", SnesButtons.X, 0.83f, 0.49f, 1.0f, false, 29f, Color.parseColor("#3B82F6")),
                ControlItem("y", "Y", SnesButtons.Y, 0.74f, 0.64f, 1.0f, false, 29f, Color.parseColor("#22C55E")),
                ControlItem("l", "L", SnesButtons.L, 0.09f, 0.24f, 1.0f, true, 24f),
                ControlItem("r", "R", SnesButtons.R, 0.91f, 0.24f, 1.0f, true, 24f),
                ControlItem("select", "SELECT", SnesButtons.SELECT, 0.41f, 0.91f, 0.9f, true, 20f),
                ControlItem("start", "START", SnesButtons.START, 0.59f, 0.91f, 0.9f, true, 20f)
            )
        } else {
            // Portrait: top ~45% is 4:3 SNES video, bottom ~55% is ergonomic Free Fire gamepad!
            listOf(
                ControlItem(ID_JOYSTICK, "JOY", 0, 0.23f, 0.72f, 1.05f, false, 58f, Color.parseColor("#F97316")),
                ControlItem("a", "A", SnesButtons.A, 0.88f, 0.70f, 1.05f, false, 28f, Color.parseColor("#EF4444")),
                ControlItem("b", "B", SnesButtons.B, 0.74f, 0.79f, 1.05f, false, 28f, Color.parseColor("#FACC15")),
                ControlItem("x", "X", SnesButtons.X, 0.74f, 0.61f, 1.05f, false, 28f, Color.parseColor("#3B82F6")),
                ControlItem("y", "Y", SnesButtons.Y, 0.60f, 0.70f, 1.05f, false, 28f, Color.parseColor("#22C55E")),
                ControlItem("l", "L", SnesButtons.L, 0.14f, 0.52f, 1.0f, true, 24f),
                ControlItem("r", "R", SnesButtons.R, 0.86f, 0.52f, 1.0f, true, 24f),
                ControlItem("select", "SELECT", SnesButtons.SELECT, 0.37f, 0.91f, 0.95f, true, 20f),
                ControlItem("start", "START", SnesButtons.START, 0.63f, 0.91f, 0.95f, true, 20f)
            )
        }
    }

    fun loadLayout(landscape: Boolean) {
        val defaults = buildDefaultControls(landscape)
        val raw = prefs.getString(layoutKey(landscape), null)
        controls.clear()
        if (raw != null) {
            try {
                val root = JSONObject(raw)
                for (def in defaults) {
                    val obj = root.optJSONObject(def.id)
                    if (obj != null) {
                        controls.add(
                            def.copy(
                                nx = obj.optDouble("nx", def.nx.toDouble()).toFloat().coerceIn(0.05f, 0.95f),
                                ny = obj.optDouble("ny", def.ny.toDouble()).toFloat().coerceIn(0.12f, 0.95f),
                                scale = obj.optDouble("scale", def.scale.toDouble()).toFloat().coerceIn(0.6f, 1.6f)
                            )
                        )
                    } else {
                        controls.add(def)
                    }
                }
                return
            } catch (_: Exception) {}
        }
        controls.addAll(defaults)
    }

    fun saveLayout() {
        val root = JSONObject()
        for (c in controls) {
            val obj = JSONObject()
            obj.put("nx", c.nx.toDouble())
            obj.put("ny", c.ny.toDouble())
            obj.put("scale", c.scale.toDouble())
            root.put(c.id, obj)
        }
        prefs.edit()
            .putString(layoutKey(isLandscapeLayout), root.toString())
            .putBoolean("floating_joystick", floatingJoystick)
            .putFloat("control_alpha", controlAlpha)
            .apply()
    }

    fun resetLayoutToDefault() {
        prefs.edit().remove(layoutKey(isLandscapeLayout)).apply()
        floatingJoystick = true
        controlAlpha = 0.82f
        loadLayout(isLandscapeLayout)
        saveLayout()
        onSelectionChanged?.invoke(getSelectedControl())
        invalidate()
    }

    fun getSelectedControl(): ControlItem? = controls.find { it.id == selectedId }

    fun setSelectedScale(scale: Float) {
        val item = getSelectedControl() ?: return
        item.scale = scale.coerceIn(0.6f, 1.6f)
        invalidate()
    }

    fun setGlobalAlpha(alpha: Float) {
        controlAlpha = alpha.coerceIn(0.25f, 1.0f)
        invalidate()
    }

    private fun resetActiveTouches() {
        joyPointerId = -1
        joyDirMask = 0
        activeButtons.clear()
        dragPointerId = -1
        recomputeBitmask()
    }

    private fun recomputeBitmask() {
        var mask = joyDirMask
        for (b in activeButtons.values) {
            mask = mask or b
        }
        currentBitmask = mask
    }

    private fun getJoystickItem(): ControlItem =
        controls.firstOrNull { it.id == ID_JOYSTICK } ?: buildDefaultControls(isLandscapeLayout).first()

    private fun itemCenterX(item: ControlItem): Float = item.nx * width
    private fun itemCenterY(item: ControlItem): Float = item.ny * height
    private fun itemRadiusPx(item: ControlItem): Float = item.baseRadiusDp * density * item.scale

    private fun hitTestButton(x: Float, y: Float, includeJoystick: Boolean): ControlItem? {
        var best: ControlItem? = null
        var bestDist = Float.MAX_VALUE
        for (item in controls) {
            if (!includeJoystick && item.id == ID_JOYSTICK) continue
            val cx = itemCenterX(item)
            val cy = itemCenterY(item)
            val r = itemRadiusPx(item)
            if (item.isPill) {
                val halfW = r * 1.65f
                val halfH = r * 0.85f
                if (x >= cx - halfW && x <= cx + halfW && y >= cy - halfH && y <= cy + halfH) {
                    val d = hypot(x - cx, y - cy)
                    if (d < bestDist) {
                        bestDist = d
                        best = item
                    }
                }
            } else {
                val d = hypot(x - cx, y - cy)
                val hitR = r * if (includeJoystick) 1.15f else 1.28f
                if (d <= hitR && d < bestDist) {
                    bestDist = d
                    best = item
                }
            }
        }
        return best
    }

    private fun isInLeftJoystickZone(x: Float, y: Float): Boolean {
        if (width <= 0 || height <= 0) return false
        val minY = if (isLandscapeLayout) height * 0.28f else height * 0.47f
        return x <= width * 0.49f && y >= minY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return false
        if (editMode) return handleEditorTouch(event)
        return handlePlayTouch(event)
    }

    private fun handleEditorTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = hitTestButton(x, y, includeJoystick = true)
                if (hit != null) {
                    selectedId = hit.id
                    dragPointerId = pid
                    dragOffsetX = itemCenterX(hit) - x
                    dragOffsetY = itemCenterY(hit) - y
                    onSelectionChanged?.invoke(hit)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragPointerId != -1) {
                    val pIdx = event.findPointerIndex(dragPointerId)
                    val item = getSelectedControl()
                    if (pIdx != -1 && item != null) {
                        val nx = ((event.getX(pIdx) + dragOffsetX) / width).coerceIn(0.06f, 0.94f)
                        val ny = ((event.getY(pIdx) + dragOffsetY) / height).coerceIn(0.12f, 0.95f)
                        item.nx = nx
                        item.ny = ny
                        invalidate()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pid == dragPointerId) {
                    dragPointerId = -1
                    saveLayout()
                }
            }
        }
        return true
    }

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIdx = event.actionIndex
        val actionPid = event.getPointerId(actionIdx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(actionIdx)
                val y = event.getY(actionIdx)

                // Check action buttons first (L, Select, Start, A, B, X, Y, R)
                val hitBtn = hitTestButton(x, y, includeJoystick = false)
                if (hitBtn != null) {
                    activeButtons[actionPid] = hitBtn.bitMask
                    recomputeBitmask()
                    invalidate()
                    return true
                }

                // Otherwise check Joystick (floating anywhere in left zone OR fixed near joystick ring)
                if (joyPointerId == -1) {
                    val joy = getJoystickItem()
                    val cx = itemCenterX(joy)
                    val cy = itemCenterY(joy)
                    val joyR = itemRadiusPx(joy)
                    val canGrab = if (floatingJoystick) {
                        isInLeftJoystickZone(x, y)
                    } else {
                        hypot(x - cx, y - cy) <= joyR * 1.5f
                    }
                    if (canGrab) {
                        joyPointerId = actionPid
                        if (floatingJoystick) {
                            joyOriginX = x.coerceIn(joyR * 0.7f, width * 0.46f)
                            joyOriginY = y.coerceIn(if (isLandscapeLayout) joyR else height * 0.50f, height - joyR * 0.6f)
                        } else {
                            joyOriginX = cx
                            joyOriginY = cy
                        }
                        updateJoystick(x, y)
                        invalidate()
                        return true
                    }
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                var changed = false
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (pid == joyPointerId) {
                        updateJoystick(x, y)
                        changed = true
                    } else if (activeButtons.containsKey(pid)) {
                        // Allow sliding smoothly across face buttons (e.g., Y -> B or B -> A)
                        val hit = hitTestButton(x, y, includeJoystick = false)
                        val nextMask = hit?.bitMask ?: 0
                        if (activeButtons[pid] != nextMask) {
                            activeButtons[pid] = nextMask
                            changed = true
                        }
                    }
                }
                if (changed) {
                    recomputeBitmask()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (action == MotionEvent.ACTION_CANCEL) {
                    resetActiveTouches()
                    invalidate()
                    return true
                }
                if (actionPid == joyPointerId) {
                    joyPointerId = -1
                    joyDirMask = 0
                    recomputeBitmask()
                    invalidate()
                    return true
                }
                if (activeButtons.remove(actionPid) != null) {
                    recomputeBitmask()
                    invalidate()
                    return true
                }
            }
        }
        return false
    }

    private fun updateJoystick(tx: Float, ty: Float) {
        val joy = getJoystickItem()
        val maxR = itemRadiusPx(joy) * 0.78f
        val followThreshold = maxR * 1.15f
        val deadzone = max(7f * density, maxR * 0.16f)

        var dx = tx - joyOriginX
        var dy = ty - joyOriginY
        var dist = hypot(dx, dy)

        // Free Fire adaptive follow: if thumb drags beyond outer ring, ring follows smoothly!
        if (floatingJoystick && dist > followThreshold) {
            val excess = dist - maxR
            val pad = itemRadiusPx(joy) * 0.55f
            val minY = if (isLandscapeLayout) pad else height * 0.48f
            joyOriginX = (joyOriginX + (dx / dist) * excess).coerceIn(pad, width * 0.48f)
            joyOriginY = (joyOriginY + (dy / dist) * excess).coerceIn(minY, height - pad)
            dx = tx - joyOriginX
            dy = ty - joyOriginY
            dist = hypot(dx, dy)
        }

        val clamped = min(dist, maxR)
        joyKnobX = joyOriginX + if (dist > 0f) (dx / dist) * clamped else 0f
        joyKnobY = joyOriginY + if (dist > 0f) (dy / dist) * clamped else 0f

        if (dist < deadzone) {
            joyDirMask = 0
            return
        }

        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        var mask = 0
        // Crisp 4-way primary sectors with slight diagonal corner-assist for Super Bomberman 5
        if (deg in -56f..56f) mask = mask or SnesButtons.RIGHT
        if (deg in 34f..146f) mask = mask or SnesButtons.DOWN
        if (deg >= 124f || deg <= -124f) mask = mask or SnesButtons.LEFT
        if (deg in -146f..-34f) mask = mask or SnesButtons.UP
        joyDirMask = mask
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val baseAlphaInt = (controlAlpha * 255).toInt().coerceIn(50, 255)
        val pressedMask = currentBitmask

        // 1. Draw Joystick (Free Fire circular style)
        val joy = getJoystickItem()
        val joyActive = joyPointerId != -1 && !editMode
        val jx = if (joyActive) joyOriginX else itemCenterX(joy)
        val jy = if (joyActive) joyOriginY else itemCenterY(joy)
        val jr = itemRadiusPx(joy)
        val knobX = if (joyActive) joyKnobX else jx
        val knobY = if (joyActive) joyKnobY else jy
        val knobR = jr * 0.42f

        ringFillPaint.color = Color.argb((baseAlphaInt * 0.32f).toInt(), 15, 23, 42)
        canvas.drawCircle(jx, jy, jr, ringFillPaint)

        ringStrokePaint.strokeWidth = (if (joyActive) 3f else 2f) * density
        ringStrokePaint.color = if (joyActive) {
            Color.argb(baseAlphaInt, 249, 115, 22)
        } else {
            Color.argb((baseAlphaInt * 0.55f).toInt(), 226, 232, 240)
        }
        canvas.drawCircle(jx, jy, jr, ringStrokePaint)

        // Directional arrows inside ring
        arrowPaint.textSize = 11f * density * joy.scale
        val arrowOffset = jr * 0.76f
        fun drawArrow(symbol: String, ax: Float, ay: Float, lit: Boolean) {
            arrowPaint.color = if (lit) Color.parseColor("#FACC15") else Color.argb((baseAlphaInt * 0.45f).toInt(), 255, 255, 255)
            val fm = arrowPaint.fontMetrics
            canvas.drawText(symbol, ax, ay - (fm.ascent + fm.descent) / 2f, arrowPaint)
        }
        drawArrow("▲", jx, jy - arrowOffset, (joyDirMask and SnesButtons.UP) != 0)
        drawArrow("▼", jx, jy + arrowOffset, (joyDirMask and SnesButtons.DOWN) != 0)
        drawArrow("◀", jx - arrowOffset, jy, (joyDirMask and SnesButtons.LEFT) != 0)
        drawArrow("▶", jx + arrowOffset, jy, (joyDirMask and SnesButtons.RIGHT) != 0)

        // Inner thumb knob
        knobFillPaint.color = if (joyActive) {
            Color.argb(baseAlphaInt, 249, 115, 22)
        } else {
            Color.argb((baseAlphaInt * 0.78f).toInt(), 234, 88, 12)
        }
        canvas.drawCircle(knobX, knobY, knobR, knobFillPaint)
        ringStrokePaint.strokeWidth = 2f * density
        ringStrokePaint.color = Color.argb(baseAlphaInt, 254, 240, 138)
        canvas.drawCircle(knobX, knobY, knobR, ringStrokePaint)

        if (editMode && selectedId == joy.id) {
            canvas.drawCircle(jx, jy, jr + 6f * density, editHighlightPaint)
        }

        // 2. Draw Action Buttons (A, B, X, Y, L, R, Select, Start)
        for (item in controls) {
            if (item.id == ID_JOYSTICK) continue
            val cx = itemCenterX(item)
            val cy = itemCenterY(item)
            val r = itemRadiusPx(item)
            val isPressed = !editMode && (pressedMask and item.bitMask) != 0

            val rCol = Color.red(item.accentColor)
            val gCol = Color.green(item.accentColor)
            val bCol = Color.blue(item.accentColor)

            btnFillPaint.color = if (isPressed) {
                Color.argb(baseAlphaInt, rCol, gCol, bCol)
            } else {
                Color.argb((baseAlphaInt * 0.34f).toInt(), 15, 23, 42)
            }
            btnStrokePaint.strokeWidth = (if (isPressed) 3f else 2f) * density
            btnStrokePaint.color = Color.argb(baseAlphaInt, rCol, gCol, bCol)

            if (item.isPill) {
                val halfW = r * 1.55f
                val halfH = r * 0.72f
                tmpRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                val corner = halfH
                canvas.drawRoundRect(tmpRect, corner, corner, btnFillPaint)
                canvas.drawRoundRect(tmpRect, corner, corner, btnStrokePaint)
                if (editMode && selectedId == item.id) {
                    tmpRect.inset(-5f * density, -5f * density)
                    canvas.drawRoundRect(tmpRect, corner + 4f * density, corner + 4f * density, editHighlightPaint)
                }
                textPaint.textSize = 11.5f * density * item.scale
            } else {
                canvas.drawCircle(cx, cy, r, btnFillPaint)
                canvas.drawCircle(cx, cy, r, btnStrokePaint)
                if (editMode && selectedId == item.id) {
                    canvas.drawCircle(cx, cy, r + 5f * density, editHighlightPaint)
                }
                textPaint.textSize = 17f * density * item.scale
            }

            textPaint.color = if (isPressed) Color.BLACK else Color.argb(baseAlphaInt, 248, 250, 252)
            val fm = textPaint.fontMetrics
            canvas.drawText(item.label, cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
        }
    }
}
