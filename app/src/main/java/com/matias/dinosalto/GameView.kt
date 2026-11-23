package com.matias.dinosalto

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Dino Salto, versión 3.
 *
 * Controles (todo con toques en la pantalla):
 *  - 1er toque: salto
 *  - 2do toque en el aire: doble salto aleteando
 *  - 3er toque después del doble salto: picada (cierra las alas y baja rápido)
 *
 * Reglas:
 *  - Cada estrella suma puntos (el doble si la agarra en picada).
 *  - Cada 10 estrellas gana una vida y el contador vuelve a 0 (tope: 10 vidas).
 *  - Al chocar pierde una vida y todas las estrellas juntadas.
 *  - Desde los 150 puntos aparecen pterodáctilos: altos (no hacer doble salto)
 *    o a media altura (quedarse en el piso), siempre con un aviso "!" antes.
 *
 * Todas las medidas se expresan en "unidades" (u = alto de pantalla / 100),
 * así el juego se ve igual en cualquier celular o tablet.
 */
class GameView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    // ---------- Ajustes del juego (en unidades) ----------
    private companion object {
        const val GRAVITY = 270f              // unidades / s²
        const val JUMP_VELOCITY = -100f       // primer salto
        const val DOUBLE_JUMP_VELOCITY = -85f // segundo salto (aleteo)
        const val DIVE_VELOCITY = 170f        // velocidad de la picada (hacia abajo)
        const val DIVE_LOCK = 0.25f           // segundos tras el doble salto antes de poder picar
        const val START_SPEED = 55f           // velocidad inicial
        const val MAX_SPEED = 120f            // velocidad máxima
        const val ACCELERATION = 1.8f         // cuánto acelera por segundo
        const val RESTART_DELAY_MS = 700L     // evita reiniciar sin querer al perder
        const val START_LIVES = 3             // vidas al empezar
        const val MAX_LIVES = 10              // tope de vidas
        const val INVULNERABLE_TIME = 1.5f    // segundos de parpadeo después de chocar
        const val STAR_POINTS = 10            // puntos por estrella
        const val STARS_FOR_LIFE = 10         // estrellas necesarias para una vida
        const val FLYER_FROM_SCORE = 150      // puntaje desde el que aparecen pterodáctilos
        const val FLYER_CHANCE = 0.3f         // probabilidad de pterodáctilo en vez de cactus
        const val MILESTONE = 100             // cada cuántos puntos hay festejo
        const val MUSIC_VOLUME = 0.45f        // volumen de la música (0 a 1)

        // Alturas (desde el piso) del centro de los pterodáctilos
        const val FLYER_HIGH = 36f            // solo choca si hace doble salto
        const val FLYER_MID = 20f             // choca si salta: hay que quedarse en el piso

        // Texto que se ve de fondo en el cielo (dejalo en "" para no mostrar nada)
        const val BACKGROUND_TEXT = "¡Vayate puta!"
    }

    private enum class State { READY, PLAYING, PAUSED, GAME_OVER }

    private class Obstacle(var x: Float, val w: Float, val h: Float)
    private class Flyer(var x: Float, val y: Float, var phase: Float)
    private class Cloud(var x: Float, var y: Float, val size: Float)
    private class Pickup(var x: Float, var y: Float, var taken: Boolean = false)
    private class Particle(var x: Float, var y: Float, var vx: Float, var vy: Float, var life: Float, val color: Int)
    private class Popup(var x: Float, var y: Float, val text: String, var life: Float)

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
    private var time = 0f

    private val dinoW: Float get() = 12 * u
    private val dinoH: Float get() = 14 * u
    private var dinoX = 0f
    private var dinoY = 0f
    private var dinoVy = 0f
    private var onGround = true
    private var jumpsUsed = 0
    private var diving = false
    private var doubleJumpAt = 0f
    private var legPhase = 0f
    private var wingPhase = 0f
    private var wingFlap = 0f
    private var lives = START_LIVES
    private var stars = 0
    private var invulnerable = 0f

    private val obstacles = mutableListOf<Obstacle>()
    private val flyers = mutableListOf<Flyer>()
    private val clouds = mutableListOf<Cloud>()
    private val pickups = mutableListOf<Pickup>()
    private val particles = mutableListOf<Particle>()
    private val popups = mutableListOf<Popup>()
    private var distanceSinceSpawn = 0f
    private var nextGap = 0f
    private var distanceSinceStar = 0f
    private var nextStarGap = 0f
    private var groundOffset = 0f
    private var speed = 0f
    private var score = 0f
    private var nextMilestone = MILESTONE
    private var celebrateTimer = 0f
    private var gameOverAt = 0L
    private var newRecord = false

    private val prefs = context.getSharedPreferences("dino_salto", Context.MODE_PRIVATE)
    private var highScore = prefs.getInt("record", 0)

    // ---------- Sonido ----------
    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(5)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()
    private val sndJump = soundPool.load(context, R.raw.salto, 1)
    private val sndStar = soundPool.load(context, R.raw.estrella, 1)
    private val sndHit = soundPool.load(context, R.raw.choque, 1)
    private val sndCheer = soundPool.load(context, R.raw.festejo, 1)
    private val sndDive = soundPool.load(context, R.raw.picada, 1)
    private val sndLand = soundPool.load(context, R.raw.aterrizaje, 1)
    private val sndLife = soundPool.load(context, R.raw.vida, 1)
    private var music: MediaPlayer? = null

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
    private val wingPaint = paint(0xFFE1BEE7.toInt())
    private val wingLinePaint = paint(0xFFAB47BC.toInt()).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
    }
    private val flyerBodyPaint = paint(0xFF9575CD.toInt())
    private val flyerWingPaint = paint(0xFFB39DDB.toInt())
    private val flyerCrestPaint = paint(0xFF7E57C2.toInt())
    private val beakPaint = paint(0xFFFFB74D.toInt())
    private val warnCirclePaint = paint(0xEEFFFFFF.toInt())
    private val starPaint = paint(0xFFFFD600.toInt())
    private val starLinePaint = paint(0xFFFF8F00.toInt()).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
    }
    private val heartPaint = paint(0xFFE53935.toInt())
    private val heartEmptyPaint = paint(0x55546E7A)
    private val particlePaint = paint(0xFFFFFFFF.toInt())
    private val linePaint = paint(0xFF212121.toInt()).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val skyTextPaint = textPaint(0xE60D47A1.toInt(), Paint.Align.CENTER)
    private val hudPaint = textPaint(0xFF37474F.toInt(), Paint.Align.RIGHT)
    private val hudSmallPaint = textPaint(0xFF607D8B.toInt(), Paint.Align.RIGHT)
    private val hudLeftPaint = textPaint(0xFF37474F.toInt(), Paint.Align.LEFT)
    private val titlePaint = textPaint(0xFF37474F.toInt(), Paint.Align.CENTER)
    private val subtitlePaint = textPaint(0xFF546E7A.toInt(), Paint.Align.CENTER)
    private val recordPaint = textPaint(0xFFE65100.toInt(), Paint.Align.CENTER)
    private val popupPaint = textPaint(0xFFFF6F00.toInt(), Paint.Align.CENTER)
    private val celebratePaint = textPaint(0xFFFF4FA3.toInt(), Paint.Align.CENTER)
    private val warnPaint = textPaint(0xFFE53935.toInt(), Paint.Align.CENTER)

    private val confettiColors = intArrayOf(
        0xFFFF4FA3.toInt(), 0xFFFFD600.toInt(), 0xFF42A5F5.toInt(),
        0xFF66BB6A.toInt(), 0xFFAB47BC.toInt(), 0xFFFF7043.toInt()
    )

    private val rect = RectF()
    private val path = Path()
    private val dinoBox = RectF()
    private val obstacleBox = RectF()
    private val pickupBox = RectF()

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    // =====================================================================
    // Ciclo de vida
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
            skyTextPaint.textSize = 8 * u
            hudPaint.textSize = 6 * u
            hudSmallPaint.textSize = 4.5f * u
            hudLeftPaint.textSize = 4.5f * u
            titlePaint.textSize = 10 * u
            subtitlePaint.textSize = 5.5f * u
            recordPaint.textSize = 6 * u
            popupPaint.textSize = 5 * u
            celebratePaint.textSize = 11 * u
            warnPaint.textSize = 6 * u
            linePaint.strokeWidth = 0.5f * u
            cactusLinePaint.strokeWidth = 0.4f * u
            wingLinePaint.strokeWidth = 0.35f * u
            starLinePaint.strokeWidth = 0.4f * u

            clouds.clear()
            repeat(4) { i ->
                clouds.add(Cloud(screenW * i / 4f + Random.nextFloat() * 20 * u, randomCloudY(), (5 + Random.nextFloat() * 4) * u))
            }
            resetGame()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startMusic()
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
        pauseMusic()
        // Si la app pasa a segundo plano en medio de una partida, queda en pausa.
        synchronized(lock) { if (state == State.PLAYING) state = State.PAUSED }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        music?.release()
        music = null
        soundPool.release()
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
    // Sonido
    // =====================================================================

    /** Música de fondo: usa res/raw/musica (wav, mp3 u ogg). Si no existe, el juego sigue sin música. */
    @SuppressLint("DiscouragedApi")
    private fun startMusic() {
        if (music == null) {
            val id = resources.getIdentifier("musica", "raw", context.packageName)
            if (id == 0) return
            music = MediaPlayer.create(context, id)?.apply {
                isLooping = true
                setVolume(MUSIC_VOLUME, MUSIC_VOLUME)
            }
        }
        music?.start()
    }

    private fun pauseMusic() {
        music?.let { if (it.isPlaying) it.pause() }
    }

    private fun play(sound: Int, rate: Float = 1f) {
        if (sound != 0) soundPool.play(sound, 0.8f, 0.8f, 1, 0, rate)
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
        when {
            onGround -> {
                dinoVy = JUMP_VELOCITY * u
                onGround = false
                jumpsUsed = 1
                play(sndJump)
            }
            jumpsUsed < 2 -> {
                // Doble salto: aletea con las alitas
                dinoVy = DOUBLE_JUMP_VELOCITY * u
                jumpsUsed = 2
                doubleJumpAt = time
                wingFlap = 0.35f
                play(sndJump, 1.35f)
                burst(dinoX + 3 * u, dinoY + 8 * u, 6, 0xFFFFFFFF.toInt())
            }
            !diving && time - doubleJumpAt > DIVE_LOCK -> {
                // Picada: cierra las alas y baja rápido
                diving = true
                dinoVy = DIVE_VELOCITY * u
                play(sndDive)
            }
        }
    }

    // =====================================================================
    // Lógica
    // =====================================================================

    private fun resetGame() {
        obstacles.clear()
        flyers.clear()
        pickups.clear()
        particles.clear()
        popups.clear()
        dinoY = groundY - dinoH
        dinoVy = 0f
        onGround = true
        jumpsUsed = 0
        diving = false
        lives = START_LIVES
        stars = 0
        invulnerable = 0f
        speed = START_SPEED * u
        score = 0f
        nextMilestone = MILESTONE
        celebrateTimer = 0f
        newRecord = false
        distanceSinceSpawn = 0f
        nextGap = screenW * 0.6f
        distanceSinceStar = 0f
        nextStarGap = screenW * 0.35f
    }

    private fun update(dt: Float) {
        if (screenW == 0f) return
        time += dt
        if (tapRequested) {
            tapRequested = false
            onTap()
        }

        // Las nubes, partículas y textos flotantes se mueven siempre.
        val cloudSpeed = if (state == State.PLAYING) speed * 0.15f else 4 * u
        for (c in clouds) {
            c.x -= cloudSpeed * dt
            if (c.x + c.size * 3 < 0) {
                c.x = screenW + Random.nextFloat() * 20 * u
                c.y = randomCloudY()
            }
        }
        updateEffects(dt)

        if (state != State.PLAYING) return

        speed = (speed + ACCELERATION * u * dt).coerceAtMost(MAX_SPEED * u)
        val dx = speed * dt
        score += dx / u / 5f
        groundOffset = (groundOffset + dx) % (25 * u)
        if (invulnerable > 0f) invulnerable -= dt
        if (wingFlap > 0f) wingFlap -= dt
        if (celebrateTimer > 0f) celebrateTimer -= dt
        wingPhase += dt * when {
            wingFlap > 0f -> 40f
            !onGround -> 14f
            else -> 4f
        }

        // Dinosaurio
        if (!onGround) {
            dinoVy += GRAVITY * u * dt
            dinoY += dinoVy * dt
            if (diving) {
                // Estela de la picada
                particles.add(Particle(dinoX + 4 * u, dinoY + 3 * u, -speed * 0.3f, -8 * u, 0.25f, 0xCCFFFFFF.toInt()))
            }
            if (dinoY >= groundY - dinoH) {
                dinoY = groundY - dinoH
                dinoVy = 0f
                onGround = true
                jumpsUsed = 0
                if (diving) {
                    diving = false
                    play(sndLand)
                    burst(dinoX + dinoW / 2, groundY - u, 14, 0xFFC9A55C.toInt())
                }
            }
        } else {
            legPhase += dt * (speed / u) / 7f
        }

        // Cactus y pterodáctilos
        for (o in obstacles) o.x -= dx
        obstacles.removeAll { it.x + it.w < 0 }
        for (f in flyers) {
            f.x -= dx * 1.1f
            f.phase += dt * 10f
        }
        flyers.removeAll { it.x < -15 * u }
        distanceSinceSpawn += dx
        if (distanceSinceSpawn >= nextGap) {
            val width = if (score >= FLYER_FROM_SCORE && Random.nextFloat() < FLYER_CHANCE) {
                spawnFlyer()
            } else {
                spawnObstacleGroup()
            }
            distanceSinceSpawn = 0f
            // Entre 0,9 y 1,8 segundos de espacio libre después de cada obstáculo.
            nextGap = speed * (0.9f + Random.nextFloat() * 0.9f) + width
        }

        // Estrellas
        for (p in pickups) p.x -= dx
        pickups.removeAll { it.taken || it.x < -5 * u }
        distanceSinceStar += dx
        if (distanceSinceStar >= nextStarGap) {
            spawnPickup()
            distanceSinceStar = 0f
            nextStarGap = speed * (0.7f + Random.nextFloat() * 1.2f)
        }

        dinoBox.set(dinoX + 2.5f * u, dinoY + 1.5f * u, dinoX + dinoW - 1.5f * u, dinoY + dinoH - 1f * u)

        for (p in pickups) {
            pickupBox.set(p.x - 3 * u, p.y - 3 * u, p.x + 3 * u, p.y + 3 * u)
            if (!p.taken && RectF.intersects(dinoBox, pickupBox)) collect(p)
        }

        if (score >= nextMilestone) {
            celebrate()
            nextMilestone += MILESTONE
        }

        // Choques (las cajas son un poco más chicas que el dibujo: más fácil para chicos)
        if (invulnerable <= 0f) {
            var crashed = false
            for (o in obstacles) {
                obstacleBox.set(o.x + o.w * 0.2f, groundY - o.h + 1f * u, o.x + o.w * 0.8f, groundY)
                if (RectF.intersects(dinoBox, obstacleBox)) { crashed = true; break }
            }
            if (!crashed) {
                for (f in flyers) {
                    obstacleBox.set(f.x + 1 * u, f.y - 2 * u, f.x + 9 * u, f.y + 1.5f * u)
                    if (RectF.intersects(dinoBox, obstacleBox)) { crashed = true; break }
                }
            }
            if (crashed) hit()
        }
    }

    /** Crea 1, 2 o 3 cactus juntos y devuelve el ancho total del grupo. */
    private fun spawnObstacleGroup(): Float {
        val r = Random.nextFloat()
        val count = when {
            score > 300 && r < 0.15f -> 3
            score > 60 && r < 0.40f -> 2
            else -> 1
        }
        val startX = screenW + 2 * u
        var x = startX
        repeat(count) {
            val big = Random.nextFloat() < 0.35f
            val h = if (big) (13 + Random.nextFloat() * 2) * u else (9 + Random.nextFloat() * 3) * u
            val w = if (big) 8 * u else 6.5f * u
            obstacles.add(Obstacle(x, w, h))
            x += w * 0.9f
        }
        // Si había una estrella baja justo ahí, la subimos para que no quede adentro del cactus.
        for (p in pickups) {
            if (p.y > groundY - 10 * u && p.x > startX - 6 * u && p.x < x + 6 * u) p.y = groundY - 24 * u
        }
        return x - startX
    }

    /** Crea un pterodáctilo (alto o a media altura) que entra después de un aviso. */
    private fun spawnFlyer(): Float {
        val height = if (Random.nextFloat() < 0.5f) FLYER_HIGH else FLYER_MID
        // Arranca fuera de pantalla para que el "!" se vea un ratito antes.
        val startOffset = 40 * u
        flyers.add(Flyer(screenW + startOffset, groundY - height * u, Random.nextFloat() * 6f))
        // Sacamos estrellas que quedarían en su camino.
        pickups.removeAll { it.x > screenW - 10 * u }
        return startOffset + 12 * u
    }

    private fun spawnPickup() {
        val flyerNear = flyers.any { it.x > screenW - 40 * u }
        val cactusNear = obstacles.any { it.x > screenW - 25 * u }
        if (flyerNear && cactusNear) return
        val r = Random.nextFloat()
        // Baja: se agarra corriendo. Media: con un salto. Alta: con doble salto.
        var level = when {
            r < 0.4f -> 5f
            r < 0.8f -> 24f
            else -> 38f
        }
        if (flyerNear) level = 5f
        else if (level == 5f && cactusNear) level = 24f
        pickups.add(Pickup(screenW + 4 * u, groundY - level * u))
    }

    private fun collect(p: Pickup) {
        p.taken = true
        val points = if (diving) STAR_POINTS * 2 else STAR_POINTS
        score += points
        stars++
        popups.add(Popup(p.x, p.y, "+$points", 1f))
        burst(p.x, p.y, 10, 0xFFFFD600.toInt())

        if (stars >= STARS_FOR_LIFE) {
            stars = 0
            if (lives < MAX_LIVES) {
                lives++
                popups.add(Popup(dinoX + dinoW / 2, dinoY - 2 * u, "+1 ❤", 1.4f))
            } else {
                score += 50
                popups.add(Popup(dinoX + dinoW / 2, dinoY - 2 * u, "+50", 1.4f))
            }
            play(sndLife)
            burst(dinoX + dinoW / 2, dinoY + dinoH / 2, 16, 0xFFE53935.toInt())
        } else {
            play(sndStar)
        }
    }

    private fun hit() {
        lives--
        val lostStars = stars
        stars = 0
        play(sndHit)
        burst(dinoX + dinoW / 2, dinoY + dinoH / 2, 12, 0xFF66BB6A.toInt())
        val text = if (lostStars > 0) "-1 ❤  -$lostStars ⭐" else "-1 ❤"
        popups.add(Popup(dinoX + dinoW / 2, dinoY - 2 * u, text, 1.2f))
        if (lives <= 0) gameOver() else invulnerable = INVULNERABLE_TIME
    }

    private fun celebrate() {
        celebrateTimer = 1.6f
        play(sndCheer)
        repeat(45) {
            particles.add(
                Particle(
                    x = Random.nextFloat() * screenW,
                    y = -2 * u,
                    vx = (Random.nextFloat() - 0.5f) * 20 * u,
                    vy = (10 + Random.nextFloat() * 25) * u,
                    life = 2.5f,
                    color = confettiColors[Random.nextInt(confettiColors.size)]
                )
            )
        }
    }

    private fun burst(x: Float, y: Float, n: Int, color: Int) {
        repeat(n) {
            val a = Random.nextFloat() * 2 * Math.PI.toFloat()
            val v = (10 + Random.nextFloat() * 20) * u
            particles.add(Particle(x, y, cos(a) * v, sin(a) * v, 0.6f, color))
        }
    }

    private fun updateEffects(dt: Float) {
        for (p in particles) {
            p.vy += 60 * u * dt
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.life -= dt
        }
        particles.removeAll { it.life <= 0f || it.y > screenH }
        for (p in popups) {
            p.y -= 10 * u * dt
            p.life -= dt
        }
        popups.removeAll { it.life <= 0f }
    }

    private fun gameOver() {
        state = State.GAME_OVER
        diving = false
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

        // Cielo, sol, frase y nubes
        c.drawRect(0f, 0f, screenW, groundY, skyPaint)
        c.drawCircle(52 * u, 14 * u, 8 * u, sunPaint)
        if (BACKGROUND_TEXT.isNotBlank()) {
            c.drawText(BACKGROUND_TEXT, screenW / 2, 20 * u, skyTextPaint)
        }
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
        for (p in pickups) drawPickup(c, p)
        for (f in flyers) drawFlyer(c, f)

        // Aviso "!" en el borde derecho antes de que entre un pterodáctilo
        for (f in flyers) {
            if (f.x > screenW - 2 * u && (time * 6).toInt() % 2 == 0) {
                c.drawCircle(screenW - 6 * u, f.y, 3.8f * u, warnCirclePaint)
                c.drawText("!", screenW - 6 * u, f.y + 2.2f * u, warnPaint)
            }
        }

        // La dina parpadea mientras es invulnerable
        val visible = invulnerable <= 0f || ((invulnerable * 12).toInt() % 2 == 0)
        if (visible) drawDino(c)

        // Partículas y textos flotantes
        for (p in particles) {
            particlePaint.color = p.color
            c.drawCircle(p.x, p.y, 0.8f * u, particlePaint)
        }
        for (p in popups) c.drawText(p.text, p.x, p.y, popupPaint)

        // Vidas, estrellas y puntaje
        // Corazones en dos filas de 5. Siempre se ven al menos las 3 vidas iniciales
        // (vacías si las perdió); las extra aparecen a medida que las gana.
        val slots = maxOf(lives, START_LIVES)
        for (i in 0 until slots) {
            val hx = (6 + (i % 5) * 6f) * u
            val hy = (6 + (i / 5) * 6.5f) * u
            drawHeart(c, hx, hy, 2.4f * u, if (i < lives) heartPaint else heartEmptyPaint)
        }
        drawStar(c, 7 * u, 19.5f * u, 2.4f * u, 1f * u)
        c.drawText("$stars/$STARS_FOR_LIFE", 11 * u, 21.3f * u, hudLeftPaint)
        c.drawText("Puntos: ${score.toInt()}", screenW - 4 * u, 9 * u, hudPaint)
        c.drawText("Récord: $highScore", screenW - 4 * u, 15 * u, hudSmallPaint)

        // Mensajes
        val cx = screenW / 2
        when (state) {
            State.READY -> {
                c.drawText("¡Tocá para saltar!", cx, screenH * 0.40f, titlePaint)
                c.drawText("Tocá otra vez en el aire para volar ✨", cx, screenH * 0.50f, subtitlePaint)
                c.drawText("Y otra vez más para bajar en picada ⚡", cx, screenH * 0.58f, subtitlePaint)
            }
            State.PAUSED -> {
                c.drawText("Pausa", cx, screenH * 0.42f, titlePaint)
                c.drawText("Tocá para seguir", cx, screenH * 0.52f, subtitlePaint)
            }
            State.GAME_OVER -> {
                c.drawText("¡Hdp!", cx, screenH * 0.38f, titlePaint)
                if (newRecord) c.drawText("¡Nuevo récord!", cx, screenH * 0.48f, recordPaint)
                c.drawText("Tocá para jugar otra vez", cx, screenH * 0.58f, subtitlePaint)
            }
            State.PLAYING -> {
                if (celebrateTimer > 0f) c.drawText("¡Muy bien mi osezno!", cx, screenH * 0.45f, celebratePaint)
            }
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

    /** Pterodáctilo simpático que vuela hacia la izquierda. */
    private fun drawFlyer(c: Canvas, f: Flyer) {
        val x = f.x
        val y = f.y
        val flap = sin(f.phase)

        // Ala de atrás (más clara)
        path.reset()
        path.moveTo(x + 4.5f * u, y - 0.3f * u)
        path.lineTo(x + 8.5f * u, y - 0.3f * u)
        path.lineTo(x + 7.2f * u, y - 0.3f * u + flap * 5 * u)
        path.close()
        c.drawPath(path, flyerWingPaint)

        // Cola
        path.reset()
        path.moveTo(x + 8.5f * u, y)
        path.lineTo(x + 12f * u, y - 0.8f * u)
        path.lineTo(x + 9f * u, y + 1f * u)
        path.close()
        c.drawPath(path, flyerBodyPaint)

        // Cuerpo
        rect.set(x + 3f * u, y - 1.5f * u, x + 9.5f * u, y + 1.5f * u)
        c.drawOval(rect, flyerBodyPaint)

        // Cresta
        path.reset()
        path.moveTo(x + 3.2f * u, y - 2.4f * u)
        path.lineTo(x + 6.5f * u, y - 3.6f * u)
        path.lineTo(x + 4.2f * u, y - 1f * u)
        path.close()
        c.drawPath(path, flyerCrestPaint)

        // Pico
        path.reset()
        path.moveTo(x + 1.5f * u, y - 1.6f * u)
        path.lineTo(x - 2f * u, y - 0.4f * u)
        path.lineTo(x + 1.5f * u, y + 0.1f * u)
        path.close()
        c.drawPath(path, beakPaint)

        // Cabeza y ojo grande
        c.drawCircle(x + 2.8f * u, y - 1f * u, 2f * u, flyerBodyPaint)
        c.drawCircle(x + 2.3f * u, y - 1.4f * u, 0.95f * u, whitePaint)
        c.drawCircle(x + 2f * u, y - 1.4f * u, 0.5f * u, blackPaint)

        // Ala de adelante
        path.reset()
        path.moveTo(x + 4f * u, y)
        path.lineTo(x + 8f * u, y)
        path.lineTo(x + 6.2f * u, y + flap * 5.5f * u)
        path.close()
        c.drawPath(path, flyerWingPaint)
    }

    private fun drawPickup(c: Canvas, p: Pickup) {
        val bob = sin(time * 4 + p.x * 0.05f) * 0.8f * u
        drawStar(c, p.x, p.y + bob, 2.8f * u, 1.2f * u)
    }

    private fun drawStar(c: Canvas, cx: Float, cy: Float, outer: Float, inner: Float) {
        path.reset()
        for (i in 0 until 10) {
            val radius = if (i % 2 == 0) outer else inner
            val a = Math.toRadians((-90 + i * 36).toDouble())
            val x = cx + (radius * cos(a)).toFloat()
            val y = cy + (radius * sin(a)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        c.drawPath(path, starPaint)
        c.drawPath(path, starLinePaint)
    }

    private fun drawHeart(c: Canvas, cx: Float, cy: Float, s: Float, p: Paint) {
        path.reset()
        path.moveTo(cx, cy + s)
        path.cubicTo(cx - 1.4f * s, cy + 0.1f * s, cx - 0.9f * s, cy - 0.9f * s, cx, cy - 0.35f * s)
        path.cubicTo(cx + 0.9f * s, cy - 0.9f * s, cx + 1.4f * s, cy + 0.1f * s, cx, cy + s)
        path.close()
        c.drawPath(path, p)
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

        // Alitas: quietas al correr, aletean en el aire, cerradas en la picada
        val wingAngle = when {
            diving -> 40f
            state != State.PLAYING -> -10f
            onGround -> -10f + sin(wingPhase) * 6f
            else -> -25f + sin(wingPhase) * 30f
        }
        c.save()
        c.translate(x + 4.8f * u, y + 6.5f * u)
        c.rotate(wingAngle)
        if (diving) c.scale(0.75f, 0.75f)
        path.reset()
        path.moveTo(0f, 0f)
        path.quadTo(-1.5f * u, -4.5f * u, -5f * u, -4f * u)
        path.quadTo(-3.8f * u, -2.6f * u, -4.6f * u, -1.6f * u)
        path.quadTo(-2.6f * u, -1f * u, 0f, 0f)
        path.close()
        c.drawPath(path, wingPaint)
        c.drawPath(path, wingLinePaint)
        c.restore()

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

        // Ojo (una X cuando pierde)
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
