package com.matias.dinosalto

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.random.Random

/**
 * Juego estilo "dinosaurio sin internet".
 *
 * Todas las medidas se expresan en "unidades" (u = alto de pantalla / 100),
 * así el juego se ve igual en cualquier celular o tablet.
 */
class GameView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    // ---------- Ajustes de dificultad (en unidades) ----------
    private companion object {
        const val GRAVITY = 270f          // unidades / s²
        const val JUMP_VELOCITY = -100f   // unidades / s  (salto de ~18 unidades)
        const val START_SPEED = 55f       // velocidad inicial
        const val MAX_SPEED = 115f        // velocidad máxima
        const val ACCELERATION = 1.2f     // cuánto acelera por segundo
        const val RESTART_DELAY_MS = 700L // evita reiniciar sin querer al chocar

        // Texto grande que se ve de fondo en el cielo
        const val BACKGROUND_TEXT = "¡VAYATE PUTA!"
    }

    private enum class State { READY, PLAYING, PAUSED, GAME_OVER }

    private class Obstacle(var x: Float, val w: Float, val h: Float)
    private class Cloud(var x: Float, var y: Float, val size: Float)

    // ---------- Hilo del juego ----------
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var tapRequested = false
    private val lock = Any()

    // ---------- Estado ----------
    private var state = State.READY
    private var screenW = 0f
    private var screenH = 0f
    private var u = 1f
    private var groundY = 0f

    private val dinoW: Float get() = 12 * u
    private val dinoH: Float get() = 14 * u
    private var dinoX = 0f
    private var dinoY = 0f
    private var dinoVy = 0f
    private var onGround = true
    private var legPhase = 0f

    private val obstacles = mutableListOf<Obstacle>()
    private val clouds = mutableListOf<Cloud>()
    private var distanceSinceSpawn = 0f
    private var nextGap = 0f
    private var groundOffset = 0f
    private var speed = 0f
    private var score = 0f
    private var gameOverAt = 0L
    private var newRecord = false

    private val prefs = context.getSharedPreferences("dino_salto", Context.MODE_PRIVATE)
    private var highScore = prefs.getInt("record", 0)

    // ---------- Pinturas (se crean una sola vez) ----------
    private val skyPaint = Paint()
    private val sunPaint = paint(0xFFFFD54F.toInt())
    private val cloudPaint = paint(0xFFFFFFFF.toInt())
    private val groundPaint = paint(0xFFF4D58D.toInt())
    private val groundLinePaint = paint(0xFFC9A55C.toInt())
    private val pebblePaint = paint(0xFFB8914A.toInt())
    private val cactusPaint = paint(0xFF2E7D32.toInt())
    private val cactusLinePaint = paint(0xFF1B5E20.toInt()).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val dinoPaint = paint(0xFF66BB6A.toInt())
    private val bellyPaint = paint(0xFFDCEDC8.toInt())
    private val spikePaint = paint(0xFFFF9800.toInt())
    private val whitePaint = paint(0xFFFFFFFF.toInt())
    private val blackPaint = paint(0xFF212121.toInt())
    private val blushPaint = paint(0x66FF5C8A)
    private val bowPaint = paint(0xFFFF4FA3.toInt())
    private val bowKnotPaint = paint(0xFFD81B60.toInt())
    private val skyTextPaint = textPaint(0xE60D47A1.toInt(), Paint.Align.CENTER)
    private val linePaint = paint(0xFF212121.toInt()).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val hudPaint = textPaint(0xFF37474F.toInt(), Paint.Align.RIGHT)
    private val hudSmallPaint = textPaint(0xFF607D8B.toInt(), Paint.Align.RIGHT)
    private val titlePaint = textPaint(0xFF37474F.toInt(), Paint.Align.CENTER)
    private val subtitlePaint = textPaint(0xFF546E7A.toInt(), Paint.Align.CENTER)
    private val recordPaint = textPaint(0xFFE65100.toInt(), Paint.Align.CENTER)

    private val rect = RectF()
    private val path = Path()
    private val dinoBox = RectF()
    private val obstacleBox = RectF()

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    // =====================================================================
    // Ciclo de vida de la superficie
    // =====================================================================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        synchronized(lock) {
            screenW = w.toFloat()
            screenH = h.toFloat()
            u = screenH / 100f
            groundY = screenH * 0.8f
            dinoX = 18 * u

            skyPaint.shader = LinearGradient(
                0f, 0f, 0f, groundY,
                0xFF81D4FA.toInt(), 0xFFE1F5FE.toInt(), Shader.TileMode.CLAMP
            )
            hudPaint.textSize = 6 * u
            hudSmallPaint.textSize = 4.5f * u
            titlePaint.textSize = 10 * u
            subtitlePaint.textSize = 5.5f * u
            recordPaint.textSize = 6 * u
            skyTextPaint.textSize = 11 * u
            linePaint.strokeWidth = 0.5f * u
            cactusLinePaint.strokeWidth = 0.4f * u

            clouds.clear()
            repeat(4) { i ->
                clouds.add(Cloud(screenW * i / 4f + Random.nextFloat() * 20 * u, randomCloudY(), (5 + Random.nextFloat() * 4) * u))
            }
            resetGame()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        thread = Thread(this, "GameLoop").also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        try {
            thread?.join()
        } catch (_: InterruptedException) {
        }
        thread = null
        // Si la app pasa a segundo plano en medio de una partida, queda en pausa.
        synchronized(lock) { if (state == State.PLAYING) state = State.PAUSED }
    }

    override fun run() {
        var last = System.nanoTime()
        while (running) {
            val now = System.nanoTime()
            val dt = ((now - last) / 1_000_000_000f).coerceAtMost(0.05f)
            last = now

            val canvas = try {
                holder.lockHardwareCanvas()
            } catch (_: Exception) {
                null
            }
            if (canvas == null) {
                Thread.sleep(16)
                continue
            }
            try {
                synchronized(lock) {
                    update(dt)
                    render(canvas)
                }
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    // =====================================================================
    // Entrada
    // =====================================================================

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            tapRequested = true
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun onTap() {
        when (state) {
            State.READY -> { state = State.PLAYING; jump() }
            State.PLAYING -> jump()
            State.PAUSED -> state = State.PLAYING
            State.GAME_OVER -> {
                if (SystemClock.uptimeMillis() - gameOverAt > RESTART_DELAY_MS) {
                    resetGame()
                    state = State.PLAYING
                }
            }
        }
    }

    private fun jump() {
        if (onGround) {
            dinoVy = JUMP_VELOCITY * u
            onGround = false
        }
    }

    // =====================================================================
    // Lógica
    // =====================================================================

    private fun resetGame() {
        obstacles.clear()
        dinoY = groundY - dinoH
        dinoVy = 0f
        onGround = true
        speed = START_SPEED * u
        score = 0f
        newRecord = false
        distanceSinceSpawn = 0f
        nextGap = screenW * 0.6f // el primer cactus tarda un poquito en aparecer
    }

    private fun update(dt: Float) {
        if (screenW == 0f) return
        if (tapRequested) {
            tapRequested = false
            onTap()
        }

        // Las nubes se mueven siempre, aunque el juego esté detenido.
        val cloudSpeed = if (state == State.PLAYING) speed * 0.15f else 4 * u
        for (c in clouds) {
            c.x -= cloudSpeed * dt
            if (c.x + c.size * 3 < 0) {
                c.x = screenW + Random.nextFloat() * 20 * u
                c.y = randomCloudY()
            }
        }

        if (state != State.PLAYING) return

        speed = (speed + ACCELERATION * u * dt).coerceAtMost(MAX_SPEED * u)
        val dx = speed * dt
        score += dx / u / 5f
        groundOffset = (groundOffset + dx) % (25 * u)

        // Dinosaurio
        if (!onGround) {
            dinoVy += GRAVITY * u * dt
            dinoY += dinoVy * dt
            if (dinoY >= groundY - dinoH) {
                dinoY = groundY - dinoH
                dinoVy = 0f
                onGround = true
            }
        } else {
            legPhase += dt * (speed / u) / 7f
        }

        // Obstáculos
        for (o in obstacles) o.x -= dx
        obstacles.removeAll { it.x + it.w < 0 }
        distanceSinceSpawn += dx
        if (distanceSinceSpawn >= nextGap) {
            spawnObstacle()
            distanceSinceSpawn = 0f
            // Entre 1,1 y 2,2 segundos hasta el próximo: siempre da tiempo a aterrizar.
            nextGap = speed * (1.1f + Random.nextFloat() * 1.1f)
        }

        // Colisiones (las cajas son un poco más chicas que el dibujo: más fácil para chicos)
        dinoBox.set(dinoX + 2.5f * u, dinoY + 1.5f * u, dinoX + dinoW - 1.5f * u, dinoY + dinoH - 1f * u)
        for (o in obstacles) {
            obstacleBox.set(o.x + o.w * 0.2f, groundY - o.h + 1f * u, o.x + o.w * 0.8f, groundY)
            if (RectF.intersects(dinoBox, obstacleBox)) {
                gameOver()
                break
            }
        }
    }

    private fun spawnObstacle() {
        val big = Random.nextFloat() < 0.35f
        val h = if (big) (13 + Random.nextFloat() * 2) * u else (9 + Random.nextFloat() * 3) * u
        val w = if (big) 8 * u else 6.5f * u
        val x = screenW + 2 * u
        obstacles.add(Obstacle(x, w, h))
        // A partir de 150 puntos a veces aparecen dos cactus juntos.
        if (score > 150 && Random.nextFloat() < 0.25f) {
            obstacles.add(Obstacle(x + w * 0.9f, 6 * u, 9 * u))
        }
    }

    private fun gameOver() {
        state = State.GAME_OVER
        gameOverAt = SystemClock.uptimeMillis()
        val finalScore = score.toInt()
        if (finalScore > highScore) {
            highScore = finalScore
            newRecord = true
            prefs.edit().putInt("record", highScore).apply()
        }
    }

    private fun randomCloudY() = (6 + Random.nextFloat() * 28) * u

    // =====================================================================
    // Dibujo
    // =====================================================================

    private fun render(c: Canvas) {
        if (screenW == 0f) return

        // Cielo, sol y nubes
        c.drawRect(0f, 0f, screenW, groundY, skyPaint)
        c.drawCircle(14 * u, 14 * u, 8 * u, sunPaint)
        c.drawText(BACKGROUND_TEXT, screenW / 2, 30 * u, skyTextPaint)
        for (cl in clouds) drawCloud(c, cl)

        // Suelo
        c.drawRect(0f, groundY, screenW, screenH, groundPaint)
        c.drawRect(0f, groundY, screenW, groundY + 1.2f * u, groundLinePaint)
        var px = -groundOffset
        while (px < screenW) {
            c.drawCircle(px + 5 * u, groundY + 6 * u, 0.9f * u, pebblePaint)
            c.drawCircle(px + 17 * u, groundY + 12 * u, 0.7f * u, pebblePaint)
            px += 25 * u
        }

        for (o in obstacles) drawCactus(c, o)
        drawDino(c)

        // Puntaje
        c.drawText("Puntos: ${score.toInt()}", screenW - 4 * u, 9 * u, hudPaint)
        c.drawText("Récord: $highScore", screenW - 4 * u, 15 * u, hudSmallPaint)

        // Mensajes
        val cx = screenW / 2
        when (state) {
            State.READY -> {
                c.drawText("¡Tocá para saltar!", cx, screenH * 0.42f, titlePaint)
                c.drawText("Esquivá los cactus", cx, screenH * 0.52f, subtitlePaint)
            }
            State.PAUSED -> {
                c.drawText("Pausa", cx, screenH * 0.42f, titlePaint)
                c.drawText("Tocá para seguir", cx, screenH * 0.52f, subtitlePaint)
            }
            State.GAME_OVER -> {
                c.drawText("¡Ups!", cx, screenH * 0.38f, titlePaint)
                if (newRecord) c.drawText("¡Nuevo récord!", cx, screenH * 0.48f, recordPaint)
                c.drawText("Tocá para jugar otra vez", cx, screenH * 0.58f, subtitlePaint)
            }
            State.PLAYING -> Unit
        }
    }

    private fun drawCloud(c: Canvas, cl: Cloud) {
        val s = cl.size
        c.drawCircle(cl.x, cl.y, s, cloudPaint)
        c.drawCircle(cl.x + s, cl.y - s * 0.5f, s * 1.2f, cloudPaint)
        c.drawCircle(cl.x + s * 2, cl.y, s, cloudPaint)
        rect.set(cl.x, cl.y, cl.x + s * 2, cl.y + s)
        c.drawRect(rect, cloudPaint)
    }

    private fun drawCactus(c: Canvas, o: Obstacle) {
        val top = groundY - o.h
        val trunkW = o.w * 0.45f
        val tx = o.x + (o.w - trunkW) / 2
        val armW = trunkW * 0.6f
        val r = armW / 2

        // Brazo izquierdo
        val ly = top + o.h * 0.45f
        rect.set(o.x, ly, tx + trunkW / 2, ly + armW); c.drawRoundRect(rect, r, r, cactusPaint)
        rect.set(o.x, ly - o.h * 0.25f, o.x + armW, ly + armW); c.drawRoundRect(rect, r, r, cactusPaint)

        // Brazo derecho
        val ry = top + o.h * 0.3f
        rect.set(tx + trunkW / 2, ry, o.x + o.w, ry + armW); c.drawRoundRect(rect, r, r, cactusPaint)
        rect.set(o.x + o.w - armW, ry - o.h * 0.2f, o.x + o.w, ry + armW); c.drawRoundRect(rect, r, r, cactusPaint)

        // Tronco
        rect.set(tx, top, tx + trunkW, groundY + u)
        c.drawRoundRect(rect, trunkW / 2, trunkW / 2, cactusPaint)
        c.drawLine(tx + trunkW / 2, top + trunkW * 0.6f, tx + trunkW / 2, groundY - u, cactusLinePaint)
    }

    private fun drawDino(c: Canvas) {
        val x = dinoX
        val y = dinoY

        // Cola
        path.reset()
        path.moveTo(x + 3 * u, y + 6 * u)
        path.lineTo(x, y + 9 * u)
        path.lineTo(x + 3.5f * u, y + 10.5f * u)
        path.close()
        c.drawPath(path, dinoPaint)

        // Pinches del lomo
        for (i in 0 until 2) {
            val sx = x + (3.2f + i * 1.8f) * u
            path.reset()
            path.moveTo(sx, y + 5.4f * u)
            path.lineTo(sx + 0.9f * u, y + 3.6f * u)
            path.lineTo(sx + 1.8f * u, y + 5.4f * u)
            path.close()
            c.drawPath(path, spikePaint)
        }

        // Patas (alternan mientras corre)
        val step = if (onGround && state == State.PLAYING) legPhase.toInt() % 2 else -1
        val backLift = if (step == 0) 1.2f * u else 0f
        val frontLift = if (step == 1) 1.2f * u else 0f
        rect.set(x + 3.5f * u, y + 10 * u, x + 5.5f * u, y + 14 * u - backLift)
        c.drawRoundRect(rect, 0.8f * u, 0.8f * u, dinoPaint)
        rect.set(x + 6.5f * u, y + 10 * u, x + 8.5f * u, y + 14 * u - frontLift)
        c.drawRoundRect(rect, 0.8f * u, 0.8f * u, dinoPaint)

        // Cuerpo y panza
        rect.set(x + 2 * u, y + 5 * u, x + 9.5f * u, y + 11.5f * u)
        c.drawRoundRect(rect, 3 * u, 3 * u, dinoPaint)
        rect.set(x + 4.5f * u, y + 7 * u, x + 9 * u, y + 11 * u)
        c.drawOval(rect, bellyPaint)

        // Cuello y cabeza
        rect.set(x + 6.5f * u, y + 3 * u, x + 9.5f * u, y + 7 * u)
        c.drawRect(rect, dinoPaint)
        rect.set(x + 6 * u, y, x + 12 * u, y + 5.5f * u)
        c.drawRoundRect(rect, 2.2f * u, 2.2f * u, dinoPaint)

        // Bracito
        rect.set(x + 8.8f * u, y + 7.5f * u, x + 10.8f * u, y + 8.6f * u)
        c.drawRoundRect(rect, 0.5f * u, 0.5f * u, dinoPaint)

        // Cachete
        c.drawCircle(x + 8.4f * u, y + 3.8f * u, 0.7f * u, blushPaint)

        // Ojo (una X cuando choca)
        val ex = x + 9.8f * u
        val ey = y + 2 * u
        if (state == State.GAME_OVER) {
            val d = 0.8f * u
            c.drawLine(ex - d, ey - d, ex + d, ey + d, linePaint)
            c.drawLine(ex - d, ey + d, ex + d, ey - d, linePaint)
        } else {
            c.drawCircle(ex, ey, 1.1f * u, whitePaint)
            c.drawCircle(ex + 0.3f * u, ey, 0.55f * u, blackPaint)
            // Pestañas
            c.drawLine(ex - 0.6f * u, ey - 0.9f * u, ex - 1.0f * u, ey - 1.8f * u, linePaint)
            c.drawLine(ex, ey - 1.1f * u, ex, ey - 2.0f * u, linePaint)
            c.drawLine(ex + 0.6f * u, ey - 0.9f * u, ex + 1.0f * u, ey - 1.8f * u, linePaint)
        }

        // Moño en la cabeza
        val bx = x + 7.2f * u
        val by = y + 0.2f * u
        path.reset()
        path.moveTo(bx, by)
        path.lineTo(bx - 2.6f * u, by - 1.8f * u)
        path.lineTo(bx - 2.6f * u, by + 1.8f * u)
        path.close()
        path.moveTo(bx, by)
        path.lineTo(bx + 2.6f * u, by - 1.8f * u)
        path.lineTo(bx + 2.6f * u, by + 1.8f * u)
        path.close()
        c.drawPath(path, bowPaint)
        c.drawCircle(bx, by, 0.9f * u, bowKnotPaint)

        // Sonrisa
        rect.set(x + 9.5f * u, y + 2.8f * u, x + 11.6f * u, y + 4.4f * u)
        c.drawArc(rect, 20f, 120f, false, linePaint)
    }

    // ---------- Utilidades ----------

    private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    private fun textPaint(color: Int, align: Paint.Align) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textAlign = align
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
}