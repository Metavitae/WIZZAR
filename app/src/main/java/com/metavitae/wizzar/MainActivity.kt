package com.metavitae.wizzar

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.Locale
import java.util.concurrent.Executors

/**
 * WIZZAR 0.1 "Spellbook practice" (one phone, solo). FRONT camera reads held hand signs; after a spell's last sign the
 * phone flips by itself to the BACK camera and the spell flies to the middle of the view (or onto a face it finds),
 * then flips back. Test buttons measure what the Chat's note asks for; every number goes to the diary.
 * Offline: this build has no internet permission.
 */
class MainActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    private lateinit var stage: Stage
    private lateinit var row: LinearLayout
    private lateinit var diary: Diary
    private var tutorial: View? = null
    private var provider: ProcessCameraProvider? = null
    private var hands: HandLandmarker? = null
    private var faces: FaceDetector? = null
    private var engine = "?"
    private val beep by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }

    private val holder = Holder()
    private val book = Spellbook()

    // camera state
    @Volatile private var front = true
    @Volatile private var gen = 0
    private var flipStart = 0L
    private var flipFirstFrame = -1L
    private var flipStreaming = -1L
    private var flipDone: ((Long, Long) -> Unit)? = null
    private var lastTs = 0L
    // heat (0.1.1): read hands 15/s while a hand is up, 5/s when none for 1.5 s (was every frame, ~20/s, 41 C in 9 min)
    private var lastFed = 0L
    @Volatile private var lastHandAt = 0L
    private var upW = 1; private var upH = 1

    // counters for the measuring line
    @Volatile private var handReads = 0
    @Volatile private var faceReads = 0
    private var handRate = 0
    private var faceRate = 0
    private val startedAt = SystemClock.uptimeMillis()

    // tests
    private enum class Test { NONE, FLIP, FACE, SIGNS }
    @Volatile private var test = Test.NONE
    private var signWanted: Sign? = null
    private var lastShapeNote = 0L
    @Volatile private var faceWinFull = false
    @Volatile private var faceWinCrop = false
    private var pendingCast: Spell? = null

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else stage.say("WIZZAR needs the camera to read your signs")
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        diary = Diary(this)
        diary.add("start", "${Build.MODEL}, v${packageManager.getPackageInfo(packageName, 0).versionName}, ${diary.tempC()} C")

        val root = FrameLayout(this).apply { setBackgroundColor(Stage.INK) }
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        stage = Stage(this)
        stage.onCastEnd = { main.postDelayed({ if (test == Test.NONE) flip(toFront = true) { _, _ -> } }, 350) }
        row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        root.addView(stage, FrameLayout.LayoutParams(-1, -1))
        val m = dp(16)
        root.addView(row, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(m, 0, m, dp(28)) })
        setContentView(root)
        homeRow()

        preview.previewStreamState.observe(this) { st ->
            if (st == PreviewView.StreamState.STREAMING && flipStart > 0 && flipStreaming < 0) {
                flipStreaming = SystemClock.uptimeMillis() - flipStart; maybeFlipDone()
            }
        }

        exec.execute { makeModels() }
        main.post(ticker)
        if (getSharedPreferences("app", MODE_PRIVATE).getBoolean("tutorial_seen", false).not()) showTutorial()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- models and camera

    private fun makeModels() {
        fun handOpts(d: Delegate) = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(d).build())
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.6f).setMinHandPresenceConfidence(0.6f).setMinTrackingConfidence(0.5f)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setResultListener { r, _ -> onHands(r) }
            .setErrorListener { e -> diary.add("error", "hands: ${e.message}") }
            .build()
        hands = try { HandLandmarker.createFromOptions(this, handOpts(Delegate.GPU)).also { engine = "GPU" } }
                catch (e: Exception) { engine = "CPU"; HandLandmarker.createFromOptions(this, handOpts(Delegate.CPU)) }
        faces = FaceDetector.createFromOptions(this, FaceDetector.FaceDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_detector.tflite").build())
            .setRunningMode(RunningMode.IMAGE).setMinDetectionConfidence(0.5f).build())
        diary.add("models", "hand reader on $engine")
    }

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({ provider = fut.get(); bind() }, mainExecutor)
    }

    /** Binds the camera for the current side. Front: 640x480 for the hand reader (Handloft). Back: 1280x720 (HDYD: doubled the rate). */
    @Suppress("DEPRECATION")
    private fun bind() {
        val pr = provider ?: return
        val myGen = ++gen
        val isFront = front
        pr.unbindAll()
        val pv = Preview.Builder().setTargetAspectRatio(if (isFront) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9).build()
        pv.setSurfaceProvider(preview.surfaceProvider)
        val an = ImageAnalysis.Builder()
            .setTargetResolution(if (isFront) Size(640, 480) else Size(1280, 720))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        an.setAnalyzer(exec) { proxy ->
            if (myGen != gen) { proxy.close(); return@setAnalyzer }
            val t = SystemClock.uptimeMillis()
            val measuringFlip = flipStart > 0 && flipFirstFrame < 0
            val gapMs = if (!isFront) 0L else if (t - lastHandAt < 1500) 66L else 200L
            if (!measuringFlip && t - lastFed < gapMs) { proxy.close(); return@setAnalyzer }
            lastFed = t
            val bmp = proxy.toBitmap(); val rot = proxy.imageInfo.rotationDegrees
            proxy.close()
            val up = if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, false)
            upW = up.width; upH = up.height
            if (flipStart > 0 && flipFirstFrame < 0) { flipFirstFrame = SystemClock.uptimeMillis() - flipStart; main.post { maybeFlipDone() } }
            if (isFront) {
                val ts = maxOf(lastTs + 1, SystemClock.uptimeMillis()); lastTs = ts
                try { hands?.detectAsync(BitmapImageBuilder(up).build(), ts) } catch (e: Exception) { diary.add("error", "hands: ${e.message}") }
            } else readFaces(up)
        }
        try { pr.bindToLifecycle(this, if (isFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA, pv, an) }
        catch (e: Exception) { diary.add("error", "camera: ${e.message}"); stage.say("camera problem: ${e.message}") }
    }

    /**
     * Flips to the other camera and calls [done] with (ms to the first picture the app can read, ms until the screen
     * shows the new camera); -1 = did not arrive within 3 s.
     */
    private fun flip(toFront: Boolean, done: (Long, Long) -> Unit) {
        if (front == toFront && flipStart == 0L) { done(0, 0); return }
        front = toFront
        stage.back = !toFront; stage.faces = emptyList()
        holder.reset(); stage.sign = null; stage.hold = 0f
        flipStart = SystemClock.uptimeMillis(); flipFirstFrame = -1; flipStreaming = -1; flipDone = done
        bind()
        val myStart = flipStart
        main.postDelayed({ if (flipStart == myStart) finishFlip() }, 3000)
    }

    private fun maybeFlipDone() { if (flipStart > 0 && flipFirstFrame >= 0 && flipStreaming >= 0) finishFlip() }

    private fun finishFlip() {
        val d = flipDone ?: return
        val a = flipFirstFrame; val b = flipStreaming
        flipStart = 0; flipDone = null
        diary.add("flip", "${if (front) "back->front" else "front->back"}, first picture $a ms, on screen $b ms")
        d(a, b)
    }

    // ---------------------------------------------------------------- reading

    private fun onHands(r: HandLandmarkerResult) {
        handReads++
        val now = SystemClock.uptimeMillis()
        val lm = r.landmarks().firstOrNull()?.map { P(it.x(), it.y(), it.z()) }
        val s = lm?.let { Hand.classify(it) }
        if (lm != null) lastHandAt = now
        if (test == Test.SIGNS && signWanted == Sign.WAVE && lm != null && s != Sign.WAVE && s != null && now - lastShapeNote > 1000) {
            lastShapeNote = now
            diary.add("wave shape", String.format(Locale.US, "read %s; fingers %s; thumb %.2f; spread %.2f (Wave from %.2f)",
                s.wizardName, Hand.ratios(lm).joinToString(" ") { String.format(Locale.US, "%.2f", it) },
                Hand.thumbRatio(lm), Hand.spread(lm), Hand.WAVE_SPREAD))
        }
        val got = holder.feed(s, now)
        main.post {
            if (!front) return@post
            stage.sign = holder.current; stage.hold = holder.progress(now)
            if (got != null) stage.lockedFace = now
            when (test) {
                Test.SIGNS -> if (got != null) signCheckSeen(got)
                Test.NONE -> {
                    book.tick(now)?.let { onBook(it) }
                    if (got != null && !stage.casting && pendingCast == null) book.sign(got, now)?.let { onBook(it) }
                }
                else -> {}
            }
            stage.invalidate()
        }
    }

    private fun onBook(ev: Spellbook.Ev) {
        when (ev) {
            is Spellbook.Ev.Step -> { stage.spell = ev.spell; stage.done = ev.done; beep.startTone(ToneGenerator.TONE_PROP_BEEP, 60) }
            is Spellbook.Ev.Fizzle -> { stage.spell = null; stage.done = 0; stage.say("fizzle — ${ev.reason}"); diary.add("fizzle", ev.reason) }
            is Spellbook.Ev.Cast -> {
                stage.spell = ev.spell; stage.done = ev.spell.signs.size
                diary.add("cast", ev.spell.title)
                castAfterFlip(ev.spell)
            }
        }
    }

    /** The signature move: the phone flips by itself, then the spell flies once the back camera is really showing. */
    private fun castAfterFlip(sp: Spell) {
        pendingCast = sp
        beep.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        val t0 = SystemClock.uptimeMillis()
        flip(toFront = false) { first, onScreen ->
            pendingCast = null
            stage.spell = null; stage.done = 0
            val clean = first >= 0 && onScreen >= 0
            val f = stage.faces.firstOrNull()
            val target = if (f != null) floatArrayOf(f.centerX(), f.centerY()) else floatArrayOf(0.5f, 0.45f)
            diary.add("spell start", "${sp.title}: ${SystemClock.uptimeMillis() - t0} ms after the last sign, " +
                (if (clean) "camera showing first (clean)" else "camera NOT ready (first $first, screen $onScreen)") +
                (if (f != null) ", onto a face" else ", to the middle"))
            stage.cast(sp, target)
        }
    }

    private fun readFaces(up: Bitmap) {
        val det = faces ?: return
        val w = up.width; val h = up.height
        val full = runCatching { det.detect(BitmapImageBuilder(up).build()).detections().map { it.boundingBox() } }.getOrDefault(emptyList())
        // the middle half, so a far face is twice as big for the small face model
        val cx = w / 4; val cy = h / 4
        val crop = Bitmap.createBitmap(up, cx, cy, w / 2, h / 2)
        val inner = runCatching { det.detect(BitmapImageBuilder(crop).build()).detections().map { RectF(it.boundingBox()).apply { offset(cx.toFloat(), cy.toFloat()) } } }
            .getOrDefault(emptyList())
        faceReads++
        if (full.isNotEmpty()) faceWinFull = true
        if (inner.isNotEmpty()) faceWinCrop = true
        val boxes = (full.ifEmpty { inner }).map { toView(it, w, h) }
        main.post { stage.faces = boxes; stage.invalidate() }
    }

    /** A box in the upright camera picture to 0..1 of the screen (the preview fills and crops the middle). */
    private fun toView(r: RectF, w: Int, h: Int): RectF {
        val vw = stage.width.toFloat(); val vh = stage.height.toFloat()
        if (vw == 0f) return RectF()
        val s = maxOf(vw / w, vh / h); val ox = (vw - w * s) / 2; val oy = (vh - h * s) / 2
        return RectF((r.left * s + ox) / vw, (r.top * s + oy) / vh, (r.right * s + ox) / vw, (r.bottom * s + oy) / vh)
    }

    // ---------------------------------------------------------------- measuring line + heat, every second

    private var lastTemp = 0L
    private val ticker = object : Runnable {
        override fun run() {
            handRate = handReads; handReads = 0; faceRate = faceReads; faceReads = 0
            val temp = diary.tempC()
            val mins = (SystemClock.uptimeMillis() - startedAt) / 60000
            stage.stats = String.format(Locale.US, "%s · %d %s/s · %.1f °C · %d min", engine,
                if (front) handRate else faceRate, if (front) "hand reads" else "face reads", temp, mins)
            if (SystemClock.uptimeMillis() - lastTemp >= 30_000) {
                lastTemp = SystemClock.uptimeMillis()
                diary.add("heat", String.format(Locale.US, "%.1f C after %d min, %s camera, %d %s/s", temp, mins,
                    if (front) "front" else "back", if (front) handRate else faceRate, if (front) "hand reads" else "face reads"))
            }
            stage.invalidate()
            main.postDelayed(this, 1000)
        }
    }

    // ---------------------------------------------------------------- buttons

    private fun button(text: String, primary: Boolean = false, onTap: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) Stage.INK else Stage.GOLD)
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (primary) Stage.GOLD else Color.argb(225, 27, 20, 64))
        }
        stateListAnimator = null
        setOnClickListener { onTap() }
        minHeight = dp(52); minimumHeight = dp(52)
    }

    private fun setRow(vararg bs: Button) {
        row.removeAllViews()
        bs.forEachIndexed { i, b ->
            row.addView(b, LinearLayout.LayoutParams(0, -2, if (b.text == "?") 0.5f else 1f).apply { if (i > 0) marginStart = dp(10) })
        }
    }

    private fun homeRow(): Unit = setRow(
        button("Flip test") { flipTest() },
        button("Face test") { setRow(button("1 m") { faceTest(1) }, button("2 m") { faceTest(2) }, button("3 m") { faceTest(3) }, button("Back") { homeRow() }) },
        button("Sign check") { signCheck() },
        button("?") { showTutorial() })

    private fun stopRow(): Unit = setRow(button("Stop", primary = true) { stopTest() })

    private fun stopTest() {
        if (test != Test.NONE) diary.add("test", "${test.name.lowercase()} stopped by hand")
        test = Test.NONE; testSteps.forEach { main.removeCallbacks(it) }; testSteps.clear()
        stage.big1 = ""; stage.big2 = ""
        beep.startTone(ToneGenerator.TONE_PROP_NACK, 300)
        homeRow()
        if (!front) flip(toFront = true) { _, _ -> }
    }

    private val testSteps = mutableListOf<Runnable>()
    private fun later(ms: Long, f: () -> Unit) { val r = Runnable { if (test != Test.NONE) f() }; testSteps += r; main.postDelayed(r, ms) }

    /** Start + end signals the founder can hear from a metre away. */
    private fun startSignal() = beep.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 400)
    private fun endSignal() = beep.startTone(ToneGenerator.TONE_CDMA_ABBR_ALERT, 900)

    private fun beginTest(t: Test) {
        book.reset(); stage.spell = null; stage.done = 0
        test = t; stopRow()
    }

    // 1. FLIP: 10 front->back and 10 back->front, timed, no hands needed
    private fun flipTest() {
        beginTest(Test.FLIP)
        val fb = mutableListOf<Long>(); val bf = mutableListOf<Long>()
        val fbS = mutableListOf<Long>(); val bfS = mutableListOf<Long>()
        startSignal()
        fun round(i: Int) {
            if (test != Test.FLIP) return
            if (i == 10) {
                fun sum(a: List<Long>) = if (a.isEmpty()) "none" else "avg ${a.average().toInt()} ms (${a.min()}-${a.max()})"
                stage.big1 = "${fb.average().toInt()} / ${bf.average().toInt()} ms"
                stage.big2 = "front→back / back→front, on screen"
                diary.add("flip test", "front->back first picture ${sum(fb)}, on screen ${sum(fbS)}; back->front first picture ${sum(bf)}, on screen ${sum(bfS)}")
                endSignal(); test = Test.NONE; homeRow()
                main.postDelayed({ if (test == Test.NONE) { stage.big1 = ""; stage.big2 = "" } }, 8000)
                return
            }
            stage.big1 = "${i + 1}/10"; stage.big2 = "flipping by itself…"
            flip(toFront = false) { a, b ->
                if (a >= 0) fb += a; if (b >= 0) fbS += b
                later(500) {
                    flip(toFront = true) { c, d ->
                        if (c >= 0) bf += c; if (d >= 0) bfS += d
                        later(500) { round(i + 1) }
                    }
                }
            }
        }
        later(800) { round(0) }
    }

    // 6. FACE at 1, 2, 3 m: 10 one-second tries on the back camera; a try counts when a face is found in that second
    private fun faceTest(metres: Int) {
        beginTest(Test.FACE)
        flip(toFront = false) { _, _ -> }
        var full = 0; var crop = 0
        val rates = mutableListOf<Int>()
        val t0 = diary.tempC()
        lateinit var tryAt: (Int) -> Unit
        tryAt = { i ->
            if (i == 10) {
                stage.big1 = "$full/10 · $crop/10"; stage.big2 = "whole picture · middle half, at ${metres} m"
                diary.add("face test", String.format(Locale.US, "%d m: whole picture %d/10, middle half %d/10, %.1f face reads/s, %.1f -> %.1f C",
                    metres, full, crop, rates.average(), t0, diary.tempC()))
                endSignal(); test = Test.NONE; homeRow()
                main.postDelayed({ if (test == Test.NONE) { stage.big1 = ""; stage.big2 = ""; flip(toFront = true) { _, _ -> } } }, 8000)
            } else {
                faceWinFull = false; faceWinCrop = false
                val before = faceReads
                stage.big1 = "${i + 1}/10"; stage.big2 = "found so far: $full whole · $crop middle"
                later(1000) {
                    if (faceWinFull) full++; if (faceWinCrop) crop++
                    rates += faceRate.coerceAtLeast(faceReads - before)
                    tryAt(i + 1)
                }
            }
        }
        fun count(n: Int) {
            if (n == 0) { stage.big1 = "GO"; stage.big2 = "aim at the face, ${metres} m away"; startSignal(); later(1000) { tryAt(0) }; return }
            stage.big1 = "$n"; stage.big2 = "rival stands ${metres} m away"
            beep.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            later(1000) { count(n - 1) }
        }
        later(1200) { count(3) }
    }

    // 3. SIGN CHECK: every sign 10 times; a try counts when that sign is held within 3 s
    private val signScore = mutableMapOf<Sign, Int>()
    private val signMiss = mutableMapOf<Sign, MutableList<String>>()
    private var signTry = 0
    private var signTryOpen = false

    private fun signCheck() {
        if (!front) flip(toFront = true) { _, _ -> }
        beginTest(Test.SIGNS)
        signScore.clear(); signMiss.clear()
        startSignal()
        later(1000) { nextSign(0, 0) }
    }

    private fun nextSign(si: Int, t: Int) {
        val all = Sign.values()
        if (si == all.size) {
            val line = all.joinToString(", ") { "${it.wizardName} ${signScore[it] ?: 0}/10" }
            diary.add("sign check", line)
            signMiss.forEach { (s, l) -> if (l.isNotEmpty()) diary.add("sign check misses", "${s.wizardName}: ${l.joinToString(" ")}") }
            stage.big1 = "${signScore.values.sum()}/${all.size * 10}"; stage.big2 = "signs read right — see the diary"
            endSignal(); test = Test.NONE; signWanted = null; homeRow()
            main.postDelayed({ if (test == Test.NONE) { stage.big1 = ""; stage.big2 = "" } }, 8000)
            return
        }
        if (t == 10) { nextSign(si + 1, 0); return }
        val s = all[si]
        stage.big1 = s.glyph; stage.big2 = "relax your hand…"
        signWanted = null
        later(1200) {
            holder.reset(); signWanted = s; signTry = t; signTryOpen = true
            stage.big2 = "${s.wizardName}: ${s.how} (${t + 1}/10)"
            beep.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
            later(3000) {
                if (signTryOpen) {
                    signTryOpen = false
                    signMiss.getOrPut(s) { mutableListOf() } += "[${holder.current?.wizardName ?: "nothing"}]"
                }
                nextSign(si, t + 1)
            }
        }
    }

    private fun signCheckSeen(got: Sign) {
        val want = signWanted ?: return
        if (!signTryOpen) return
        if (got == want) {
            signTryOpen = false
            signScore[want] = (signScore[want] ?: 0) + 1
            stage.big2 = "✓ ${want.wizardName}"
            beep.startTone(ToneGenerator.TONE_PROP_ACK, 100)
        } else signMiss.getOrPut(want) { mutableListOf() } += got.wizardName
    }

    // ---------------------------------------------------------------- tutorial (opens once after install; "?" reopens)

    @SuppressLint("SetTextI18n")
    private fun showTutorial() {
        if (tutorial != null) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(24); setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.argb(245, 27, 20, 64)) }
        }
        fun tv(t: String, size: Float, color: Int, top: Int) = TextView(this).apply {
            text = t; textSize = size; setTextColor(color); setLineSpacing(0f, 1.2f)
        }.also { card.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }) }
        tv("HOW TO CAST", 20f, Stage.GOLD, 0)
        tv("1  Hold the phone in one hand. Make signs with the other, where the selfie camera can see them.", 16f, Color.WHITE, 16)
        tv("2  Hold each sign still until the ring fills. Follow a spell from the spellbook — longer spells hit harder.", 16f, Color.WHITE, 12)
        tv("3  After the last sign the phone flips to the back camera by itself. Point it at your rival and the spell flies.", 16f, Color.WHITE, 12)
        tv("No picture ever leaves this phone.", 13f, Color.argb(190, 255, 255, 255), 16)
        val ok = button("Got it", primary = true) {
            (tutorial?.parent as? FrameLayout)?.removeView(tutorial); tutorial = null
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("tutorial_seen", true).apply()
        }
        card.addView(ok, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        val wrap = FrameLayout(this).apply { setBackgroundColor(Color.argb(120, 0, 0, 0)); isClickable = true }
        wrap.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { setMargins(dp(20), 0, dp(20), 0) })
        wrap.alpha = 0f; wrap.scaleX = 0.96f; wrap.scaleY = 0.96f
        (window.decorView.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout).addView(wrap, FrameLayout.LayoutParams(-1, -1))
        wrap.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.view.animation.PathInterpolator(0.23f, 1f, 0.32f, 1f)).start()
        tutorial = wrap
    }

    override fun onPause() {
        super.onPause()
        if (test != Test.NONE) stopTest()
        diary.add("pause", String.format(Locale.US, "%.1f C", diary.tempC()))
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        exec.execute { runCatching { hands?.close() }; runCatching { faces?.close() } }
        exec.shutdown()
        super.onDestroy()
    }
}
