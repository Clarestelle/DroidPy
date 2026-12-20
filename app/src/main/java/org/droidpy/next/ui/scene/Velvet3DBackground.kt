package org.droidpy.next.ui.scene

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.AttributeSet
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.Calendar
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*
import kotlin.random.Random

/**
 * 可直接嵌入 DroidPy-2.0 Activity / Fragment 的 3D 寫實背景元件
 */
open class Velvet3DGLSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs), SensorEventListener {

    private val renderer: Velvet3DRenderer
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private var lastSensorUpdateNs = 0L
    @Volatile private var appliedOverrideSeason: Int? = null
    @Volatile private var appliedOverrideHour: Float? = null

    init {
        setEGLContextClientVersion(3)
        // 開啟多重採樣抗鋸齒 (MSAA) 與完整色彩緩衝，確保花瓣與冰晶邊緣銳利寫實
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        renderer = Velvet3DRenderer(context)
        setRenderer(SafeVelvetRenderer(renderer))
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onResume() {
        super.onResume()
        rotationSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    fun releaseResources() {
        onPause()
        queueEvent { renderer.release() }
    }

    /**
     * 手動預覽指定季節與小時（傳入 null 則恢復跟隨系統真實時間）
     * @param season 0=春(酒紅玫瑰與粉櫻瓣), 1=夏(暮夜流螢), 2=秋(寫實五裂紅楓), 3=冬(六角冰晶雪花)
     * @param hour 0..23
     */
    fun setOverrideTimeAndSeason(season: Int?, hour: Float?) {
        if (appliedOverrideSeason == season && appliedOverrideHour == hour) return
        appliedOverrideSeason = season
        appliedOverrideHour = hour
        queueEvent {
            renderer.overrideSeason = season
            renderer.overrideHour = hour
            renderer.refreshSeason()
        }
    }

    fun handleTouch(event: MotionEvent) {
        if (event.action == MotionEvent.ACTION_MOVE || event.action == MotionEvent.ACTION_DOWN) {
            val nx = (event.x / width.coerceAtLeast(1)) * 2f - 1f
            val ny = -((event.y / height.coerceAtLeast(1)) * 2f - 1f)
            queueEvent {
                renderer.setTouchWind(nx, ny)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        handleTouch(event)
        return true
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            val now = System.nanoTime()
            if (now - lastSensorUpdateNs < 33_000_000L) return
            lastSensorUpdateNs = now
            val rotMatrix = FloatArray(9)
            val orientation = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
            SensorManager.getOrientation(rotMatrix, orientation)
            // orientation[2] 為左右傾斜(Roll), orientation[1] 為前後俯仰(Pitch)
            val tiltX = (orientation[2] / (PI.toFloat() / 4f)).coerceIn(-1f, 1f)
            val tiltY = ((orientation[1] + 0.5f) / (PI.toFloat() / 4f)).coerceIn(-1f, 1f)
            queueEvent {
                renderer.setParallaxTarget(tiltX, tiltY)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/**
 * 季節枚舉與真實色彩參數
 */
enum class SeasonType(val id: Int) {
    SPRING(0), // 春：絲絨酒紅玫瑰花瓣 + 柔霧櫻瓣
    SUMMER(1), // 夏：暗夜香檳金與翡翠微光流螢
    AUTUMN(2), // 秋：深緋紅、焦糖琥珀與暗銅五裂楓葉
    WINTER(3); // 冬：冷月銀藍與剔透六角冰晶雪花

    companion object {
        fun fromMonth(monthZeroBased: Int): SeasonType = when (monthZeroBased) {
            in 2..4 -> SPRING
            in 5..7 -> SUMMER
            in 8..10 -> AUTUMN
            else -> WINTER
        }
    }
}

/**
 * 單一 3D 寫實飄落物物理狀態
 */
private data class FallingParticle(
    var x: Float,
    var y: Float,
    var z: Float,
    var vx: Float,
    var vy: Float,
    var vz: Float,
    var rotX: Float,
    var rotY: Float,
    var rotZ: Float,
    var vRotX: Float,
    var vRotY: Float,
    var vRotZ: Float,
    var scale: Float,
    var flutterPhase: Float,
    var flutterFreq: Float,
    var baseColor: FloatArray, // RGBA
    var tipColor: FloatArray,  // 葉尖/花瓣邊緣漸層色，增加寫實度
    var translucency: Float    // 透光率 (花瓣與楓葉逆光時呈現半透明絲絨感)
)

/**
 * OpenGL ES 3.0 寫實渲染器
 */
private class Velvet3DRenderer(private val context: Context) : GLSurfaceView.Renderer {

    @Volatile var overrideSeason: Int? = null
    @Volatile var overrideHour: Float? = null

    private var bgProgram = 0
    private var meshProgram = 0
    private var quadVao = 0

    // 四種季節專屬 3D 幾何網格（非平面貼圖，而是真實帶弧度與裂葉的 3D 網格）
    private lateinit var petalMesh: RealisticMesh   // 春：曲面花瓣（含中心微凹與邊緣反捲）
    private lateinit var fireflyMesh: RealisticMesh // 夏：高光核心 + 柔光氣場結構
    private lateinit var mapleMesh: RealisticMesh   // 秋：五裂鋸齒楓葉 3D 曲面（含葉脈微隆起）
    private lateinit var snowMesh: RealisticMesh    // 冬：六角枝晶雪花 3D 稜鏡

    private val particles = mutableListOf<FallingParticle>()
    private var activeSeason = SeasonType.AUTUMN

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var aspectRatio = 0.5625f
    private var isTabletLayout = false

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val viewProjectionMatrix = FloatArray(16)

    // 視差與互動微風狀態
    private var parallaxX = 0f
    private var parallaxY = 0f
    private var targetParallaxX = 0f
    private var targetParallaxY = 0f
    private var windPulseX = 0f
    private var windPulseY = 0f

    private var lastFrameTimeNs = System.nanoTime()
    private var elapsedTimeSec = 0f

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        bgProgram = createShaderProgram(BG_VERTEX_SHADER, BG_FRAGMENT_SHADER)
        meshProgram = createShaderProgram(MESH_VERTEX_SHADER, MESH_FRAGMENT_SHADER)

        quadVao = createFullscreenQuad()
        petalMesh = RealisticGeometryBuilder.buildCurvedPetalMesh()
        fireflyMesh = RealisticGeometryBuilder.buildFireflyOrbMesh()
        mapleMesh = RealisticGeometryBuilder.buildMapleLeafMesh()
        snowMesh = RealisticGeometryBuilder.buildSnowCrystalMesh()

        activeSeason = detectCurrentSeason()
        rebuildParticlesForSeason(activeSeason)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, screenWidth, screenHeight)

        aspectRatio = screenWidth.toFloat() / screenHeight.toFloat()
        isTabletLayout = min(screenWidth, screenHeight) >= 1200 || aspectRatio > 1.1f

        // 依據手機直屏或平板寬屏自動調整視野與粒子數量
        val fov = if (isTabletLayout) 42f else 48f
        Matrix.perspectiveM(projMatrix, 0, fov, aspectRatio, 0.1f, 40f)

        // Rebuild once dimensions are known and after orientation/layout changes.
        // This ensures tablet landscape receives its intended particle density
        // instead of inheriting the initial phone-sized population.
        rebuildParticlesForSeason(activeSeason)
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastFrameTimeNs) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
        lastFrameTimeNs = nowNs
        elapsedTimeSec += dt

        // 檢查季節是否切換
        val desiredSeason = detectCurrentSeason()
        if (desiredSeason != activeSeason) {
            activeSeason = desiredSeason
            rebuildParticlesForSeason(activeSeason)
        }

        // 平滑更新陀螺儀視差與觸控風場衰減
        parallaxX += (targetParallaxX - parallaxX) * (dt * 4.5f)
        parallaxY += (targetParallaxY - parallaxY) * (dt * 4.5f)
        windPulseX *= (1f - dt * 1.8f).coerceAtLeast(0f)
        windPulseY *= (1f - dt * 1.8f).coerceAtLeast(0f)

        GLES30.glClearColor(0.03f, 0.015f, 0.04f, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        // 1. 繪製暗黑絲絨漸層與星月光暈背景（關閉深度寫入）
        GLES30.glDepthMask(false)
        drawVelvetBackground()
        GLES30.glDepthMask(true)

        // 2. 更新攝影機（加入微幅呼吸與陀螺儀 3D 景深視差）
        val camX = parallaxX * 0.65f
        val camY = parallaxY * 0.45f
        Matrix.setLookAtM(
            viewMatrix, 0,
            camX, camY, 8.5f,
            camX * 0.25f, camY * 0.25f, 0f,
            0f, 1f, 0f
        )

        // 3. 繪製 3D 寫實飄落物（由遠到近排序以確保半透明花瓣與雪花混合正確）
        updateParticles(dt)
        drawParticles()
    }

    fun refreshSeason() {
        val desired = detectCurrentSeason()
        if (desired != activeSeason) {
            activeSeason = desired
            rebuildParticlesForSeason(activeSeason)
        }
    }

    fun setParallaxTarget(x: Float, y: Float) {
        targetParallaxX = x
        targetParallaxY = y
    }

    fun setTouchWind(nx: Float, ny: Float) {
        windPulseX = nx * 1.6f
        windPulseY = ny * 0.8f
        targetParallaxX = (targetParallaxX * 0.6f + nx * 0.4f).coerceIn(-1f, 1f)
        targetParallaxY = (targetParallaxY * 0.6f + ny * 0.4f).coerceIn(-1f, 1f)
    }

    private fun detectCurrentSeason(): SeasonType {
        overrideSeason?.let { idx ->
            return SeasonType.values().firstOrNull { it.id == idx } ?: SeasonType.AUTUMN
        }
        val cal = Calendar.getInstance()
        return SeasonType.fromMonth(cal.get(Calendar.MONTH))
    }

    private fun detectCurrentHourFloat(): Float {
        overrideHour?.let { return it.coerceIn(0f, 23.99f) }
        val cal = Calendar.getInstance()
        return cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f
    }

    /**
     * 依據日夜時段計算絲絨背景色盤（深酒紅、暗夜紫、黑曜絲絨、香檳月光）
     */
    private fun computeTimePalette(hour: Float): Array<FloatArray> {
        // 0: 頂部暗夜色, 1: 中段絲絨主色, 2: 底部暗紅/暗紫反光, 3: 星月/暖陽主光源色
        return when {
            // 黎明 (05:00 - 08:00)：暗紫羅蘭轉玫瑰酒紅金
            hour in 5f..8f -> {
                val t = (hour - 5f) / 3f
                arrayOf(
                    lerpColor(floatArrayOf(0.05f, 0.02f, 0.08f), floatArrayOf(0.14f, 0.04f, 0.11f), t),
                    lerpColor(floatArrayOf(0.16f, 0.03f, 0.10f), floatArrayOf(0.32f, 0.07f, 0.14f), t),
                    lerpColor(floatArrayOf(0.08f, 0.02f, 0.05f), floatArrayOf(0.22f, 0.06f, 0.09f), t),
                    floatArrayOf(0.95f, 0.72f, 0.62f)
                )
            }
            // 白晝 (08:00 - 16:30)：高級絲絨暗酒紅與深勃艮第紫（不刺眼、保留暗黑御姐質感）
            hour in 8f..16.5f -> arrayOf(
                floatArrayOf(0.12f, 0.03f, 0.10f),
                floatArrayOf(0.26f, 0.05f, 0.13f),
                floatArrayOf(0.11f, 0.02f, 0.07f),
                floatArrayOf(1.00f, 0.88f, 0.80f)
            )
            // 黃昏暮光 (16:30 - 19:30)：濃郁緋紅絲絨與琥珀晚霞
            hour in 16.5f..19.5f -> {
                val t = (hour - 16.5f) / 3f
                arrayOf(
                    lerpColor(floatArrayOf(0.12f, 0.03f, 0.10f), floatArrayOf(0.06f, 0.02f, 0.09f), t),
                    lerpColor(floatArrayOf(0.34f, 0.06f, 0.12f), floatArrayOf(0.19f, 0.03f, 0.11f), t),
                    lerpColor(floatArrayOf(0.24f, 0.06f, 0.06f), floatArrayOf(0.07f, 0.01f, 0.05f), t),
                    floatArrayOf(0.98f, 0.65f, 0.52f)
                )
            }
            // 深夜 (19:30 - 05:00)：黑曜石絲絨、極深暗紫與冷月銀輝
            else -> arrayOf(
                floatArrayOf(0.03f, 0.01f, 0.05f),
                floatArrayOf(0.11f, 0.02f, 0.09f),
                floatArrayOf(0.05f, 0.01f, 0.04f),
                floatArrayOf(0.82f, 0.84f, 0.98f)
            )
        }
    }

    private fun drawVelvetBackground() {
        GLES30.glUseProgram(bgProgram)
        val hour = detectCurrentHourFloat()
        val palette = computeTimePalette(hour)

        GLES30.glUniform3fv(GLES30.glGetUniformLocation(bgProgram, "uTopColor"), 1, palette[0], 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(bgProgram, "uMidColor"), 1, palette[1], 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(bgProgram, "uBotColor"), 1, palette[2], 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(bgProgram, "uAccentLight"), 1, palette[3], 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(bgProgram, "uTime"), elapsedTimeSec)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(bgProgram, "uAspect"), aspectRatio)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(bgProgram, "uParallax"), parallaxX, parallaxY)
        // 夜間自動提升星辰與新月光暈強度
        val nightFactor = if (hour >= 19.5f || hour <= 5.5f) 1.0f else 0.25f
        GLES30.glUniform1f(GLES30.glGetUniformLocation(bgProgram, "uNightFactor"), nightFactor)

        GLES30.glBindVertexArray(quadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    /**
     * 依據季節重建寫實顏色與幾何比例的 3D 飄落物
     */
    private fun rebuildParticlesForSeason(season: SeasonType) {
        particles.clear()
        // 平板畫面較寬，增加粒子數量讓畫面豐盈但不雜亂
        val count = when (season) {
            SeasonType.SPRING -> if (isTabletLayout) 95 else 65
            SeasonType.SUMMER -> if (isTabletLayout) 75 else 50
            SeasonType.AUTUMN -> if (isTabletLayout) 80 else 55
            SeasonType.WINTER -> if (isTabletLayout) 110 else 75
        }

        val spreadX = 5.2f * max(1f, aspectRatio * 0.85f)
        repeat(count) {
            particles.add(spawnParticle(season, spreadX, randomY = true))
        }
    }

    private fun spawnParticle(season: SeasonType, spreadX: Float, randomY: Boolean): FallingParticle {
        val x = Random.nextFloat() * 2f * spreadX - spreadX
        val y = if (randomY) (Random.nextFloat() * 11f - 5.5f) else (5.6f + Random.nextFloat() * 2.2f)
        val z = Random.nextFloat() * 5.2f - 2.6f // 縱深層次：前景大而微糊，遠景小而深邃

        return when (season) {
            SeasonType.SPRING -> {
                // 真實絲絨玫瑰花瓣（深酒紅、緋紅）與淡霧櫻瓣（象牙粉）混合
                val isRosePetal = Random.nextFloat() < 0.62f
                val baseColor = if (isRosePetal) {
                    floatArrayOf(
                        0.42f + Random.nextFloat() * 0.25f,
                        0.03f + Random.nextFloat() * 0.05f,
                        0.10f + Random.nextFloat() * 0.08f,
                        0.94f
                    )
                } else {
                    floatArrayOf(
                        0.92f + Random.nextFloat() * 0.06f,
                        0.72f + Random.nextFloat() * 0.10f,
                        0.78f + Random.nextFloat() * 0.08f,
                        0.88f
                    )
                }
                val tipColor = if (isRosePetal) {
                    floatArrayOf(0.18f, 0.01f, 0.05f, 0.96f) // 花瓣邊緣絲絨暗紅滾邊
                } else {
                    floatArrayOf(0.99f, 0.90f, 0.93f, 0.90f)
                }
                FallingParticle(
                    x = x, y = y, z = z,
                    vx = (Random.nextFloat() - 0.5f) * 0.28f,
                    vy = -(0.45f + Random.nextFloat() * 0.45f),
                    vz = (Random.nextFloat() - 0.5f) * 0.15f,
                    rotX = Random.nextFloat() * 360f,
                    rotY = Random.nextFloat() * 360f,
                    rotZ = Random.nextFloat() * 360f,
                    vRotX = (Random.nextFloat() - 0.5f) * 65f,
                    vRotY = (Random.nextFloat() - 0.5f) * 80f,
                    vRotZ = (Random.nextFloat() - 0.5f) * 45f,
                    scale = 0.18f + Random.nextFloat() * 0.16f,
                    flutterPhase = Random.nextFloat() * 6.28f,
                    flutterFreq = 1.4f + Random.nextFloat() * 1.2f,
                    baseColor = baseColor,
                    tipColor = tipColor,
                    translucency = if (isRosePetal) 0.35f else 0.65f
                )
            }

            SeasonType.SUMMER -> {
                // 夏夜流螢：香檳琥珀金與薄荷冷螢光，向上緩慢盤旋漂浮
                val isWarmGold = Random.nextFloat() < 0.72f
                val baseColor = if (isWarmGold) {
                    floatArrayOf(1.0f, 0.84f, 0.42f, 0.95f)
                } else {
                    floatArrayOf(0.65f, 0.96f, 0.78f, 0.90f)
                }
                val tipColor = floatArrayOf(1.0f, 0.98f, 0.85f, 0.35f)
                FallingParticle(
                    x = x,
                    y = if (randomY) y else (-5.4f - Random.nextFloat() * 1.5f),
                    z = z,
                    vx = (Random.nextFloat() - 0.5f) * 0.35f,
                    vy = 0.22f + Random.nextFloat() * 0.32f, // 流螢輕盈上浮
                    vz = (Random.nextFloat() - 0.5f) * 0.25f,
                    rotX = 0f, rotY = 0f, rotZ = 0f,
                    vRotX = 0f, vRotY = 0f, vRotZ = 0f,
                    scale = 0.06f + Random.nextFloat() * 0.06f,
                    flutterPhase = Random.nextFloat() * 6.28f,
                    flutterFreq = 2.0f + Random.nextFloat() * 2.5f,
                    baseColor = baseColor,
                    tipColor = tipColor,
                    translucency = 0.95f
                )
            }

            SeasonType.AUTUMN -> {
                // 秋日寫實五裂楓葉：葉脈中心偏金紅，葉尖呈深緋紅或焦糖琥珀
                val tone = Random.nextFloat()
                val baseColor: FloatArray
                val tipColor: FloatArray
                when {
                    tone < 0.45f -> { // 濃郁猩紅楓
                        baseColor = floatArrayOf(0.76f, 0.14f, 0.07f, 0.96f)
                        tipColor = floatArrayOf(0.38f, 0.03f, 0.04f, 0.98f)
                    }
                    tone < 0.80f -> { // 焦糖琥珀橘紅楓
                        baseColor = floatArrayOf(0.86f, 0.34f, 0.08f, 0.96f)
                        tipColor = floatArrayOf(0.62f, 0.11f, 0.05f, 0.98f)
                    }
                    else -> { // 鎏金古銅葉
                        baseColor = floatArrayOf(0.84f, 0.56f, 0.14f, 0.95f)
                        tipColor = floatArrayOf(0.55f, 0.22f, 0.06f, 0.97f)
                    }
                }
                FallingParticle(
                    x = x, y = y, z = z,
                    vx = (Random.nextFloat() - 0.5f) * 0.42f,
                    vy = -(0.58f + Random.nextFloat() * 0.52f),
                    vz = (Random.nextFloat() - 0.5f) * 0.20f,
                    rotX = Random.nextFloat() * 360f,
                    rotY = Random.nextFloat() * 360f,
                    rotZ = Random.nextFloat() * 360f,
                    vRotX = (Random.nextFloat() - 0.5f) * 95f,
                    vRotY = (Random.nextFloat() - 0.5f) * 110f,
                    vRotZ = (Random.nextFloat() - 0.5f) * 70f,
                    scale = 0.24f + Random.nextFloat() * 0.18f,
                    flutterPhase = Random.nextFloat() * 6.28f,
                    flutterFreq = 1.6f + Random.nextFloat() * 1.4f,
                    baseColor = baseColor,
                    tipColor = tipColor,
                    translucency = 0.42f
                )
            }

            SeasonType.WINTER -> {
                // 冬日六角冰晶雪花：以清透冰藍為主色，銀白只保留在受光面
                // 避免高亮底色與暖色月光把整片晶體洗成純白。
                val baseColor = floatArrayOf(0.92f, 0.96f, 1.0f, 0.90f)
                val tipColor = floatArrayOf(0.72f, 0.84f, 0.98f, 0.78f)
                FallingParticle(
                    x = x, y = y, z = z,
                    vx = (Random.nextFloat() - 0.5f) * 0.22f,
                    vy = -(0.35f + Random.nextFloat() * 0.38f),
                    vz = (Random.nextFloat() - 0.5f) * 0.12f,
                    rotX = Random.nextFloat() * 360f,
                    rotY = Random.nextFloat() * 360f,
                    rotZ = Random.nextFloat() * 360f,
                    vRotX = (Random.nextFloat() - 0.5f) * 35f,
                    vRotY = (Random.nextFloat() - 0.5f) * 45f,
                    vRotZ = (Random.nextFloat() - 0.5f) * 55f,
                    scale = 0.13f + Random.nextFloat() * 0.14f,
                    flutterPhase = Random.nextFloat() * 6.28f,
                    flutterFreq = 0.9f + Random.nextFloat() * 1.0f,
                    baseColor = baseColor,
                    tipColor = tipColor,
                    translucency = 0.78f
                )
            }
        }
    }

    private fun updateParticles(dt: Float) {
        val spreadX = 5.4f * max(1f, aspectRatio * 0.85f)
        for (i in particles.indices) {
            val p = particles[i]
            p.flutterPhase += p.flutterFreq * dt

            // 寫實空氣動力學擺動：側向滑翔 + 螺旋氣流 + 指尖撥風
            val swayX = sin(p.flutterPhase) * 0.45f + cos(p.flutterPhase * 0.5f) * 0.2f
            val swayZ = cos(p.flutterPhase * 0.85f) * 0.25f

            p.x += (p.vx + swayX + windPulseX * (1f + p.z * 0.15f)) * dt
            p.y += (p.vy + windPulseY * 0.35f) * dt
            p.z += (p.vz + swayZ) * dt

            p.rotX += p.vRotX * dt
            p.rotY += p.vRotY * dt
            p.rotZ += p.vRotZ * dt

            // 邊界回收循環
            val outOfBounds = if (activeSeason == SeasonType.SUMMER) {
                p.y > 5.8f || abs(p.x) > spreadX + 1.2f
            } else {
                p.y < -5.8f || abs(p.x) > spreadX + 1.2f
            }
            if (outOfBounds) {
                particles[i] = spawnParticle(activeSeason, spreadX, randomY = false)
            }
        }
        // 依深度排序確保半透明疊加正確
        particles.sortBy { it.z }
    }

    private fun drawParticles() {
        GLES30.glUseProgram(meshProgram)

        val currentMesh = when (activeSeason) {
            SeasonType.SPRING -> petalMesh
            SeasonType.SUMMER -> fireflyMesh
            SeasonType.AUTUMN -> mapleMesh
            SeasonType.WINTER -> snowMesh
        }

        val hour = detectCurrentHourFloat()
        val palette = computeTimePalette(hour)

        // Winter crystals must be lit by a cool blue source, not the warm champagne
        // accent used by the velvet scene's dawn/day/sunset palette.
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(meshProgram, "uLightColor"), 1, palette[3], 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(meshProgram, "uTime"), elapsedTimeSec)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(meshProgram, "uSeasonMode"), activeSeason.id)

        val uMvpLoc = GLES30.glGetUniformLocation(meshProgram, "uMVPMatrix")
        val uModelLoc = GLES30.glGetUniformLocation(meshProgram, "uModelMatrix")
        val uBaseColorLoc = GLES30.glGetUniformLocation(meshProgram, "uBaseColor")
        val uTipColorLoc = GLES30.glGetUniformLocation(meshProgram, "uTipColor")
        val uTransLoc = GLES30.glGetUniformLocation(meshProgram, "uTranslucency")
        val uPhaseLoc = GLES30.glGetUniformLocation(meshProgram, "uPhase")

        GLES30.glBindVertexArray(currentMesh.vao)
        Matrix.multiplyMM(viewProjectionMatrix, 0, projMatrix, 0, viewMatrix, 0)

        for (p in particles) {
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, p.x, p.y, p.z)
            if (activeSeason != SeasonType.SUMMER) {
                Matrix.rotateM(modelMatrix, 0, p.rotX, 1f, 0f, 0f)
                Matrix.rotateM(modelMatrix, 0, p.rotY, 0f, 1f, 0f)
                Matrix.rotateM(modelMatrix, 0, p.rotZ, 0f, 0f, 1f)
            }
            val pulseScale = if (activeSeason == SeasonType.SUMMER) {
                p.scale * (0.85f + 0.35f * sin(p.flutterPhase * 1.8f))
            } else {
                p.scale
            }
            Matrix.scaleM(modelMatrix, 0, pulseScale, pulseScale, pulseScale)

            Matrix.multiplyMM(mvpMatrix, 0, viewProjectionMatrix, 0, modelMatrix, 0)

            GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(uModelLoc, 1, false, modelMatrix, 0)
            GLES30.glUniform4fv(uBaseColorLoc, 1, p.baseColor, 0)
            GLES30.glUniform4fv(uTipColorLoc, 1, p.tipColor, 0)
            GLES30.glUniform1f(uTransLoc, p.translucency)
            GLES30.glUniform1f(uPhaseLoc, p.flutterPhase)

            GLES30.glDrawElements(
                GLES30.GL_TRIANGLES,
                currentMesh.indexCount,
                GLES30.GL_UNSIGNED_SHORT,
                0
            )
        }

        GLES30.glBindVertexArray(0)
    }

    fun release() {
        if (bgProgram != 0) GLES30.glDeleteProgram(bgProgram)
        if (meshProgram != 0) GLES30.glDeleteProgram(meshProgram)
    }

    private fun lerpColor(a: FloatArray, b: FloatArray, t: Float): FloatArray {
        val k = t.coerceIn(0f, 1f)
        return floatArrayOf(
            a[0] + (b[0] - a[0]) * k,
            a[1] + (b[1] - a[1]) * k,
            a[2] + (b[2] - a[2]) * k
        )
    }

    private fun createFullscreenQuad(): Int {
        val vertices = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
        val vaoArr = IntArray(1)
        val vboArr = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoArr, 0)
        GLES30.glGenBuffers(1, vboArr, 0)

        GLES30.glBindVertexArray(vaoArr[0])
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0])
        val buf = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(vertices)
        buf.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glBindVertexArray(0)
        return vaoArr[0]
    }

    private fun createShaderProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            throw IllegalStateException("Velvet 3D shader compilation failed")
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val message = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw IllegalStateException("Velvet 3D shader link failed: $message")
        }
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val message = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            android.util.Log.e("DroidPyVelvet3D", "Shader compilation failed: $message")
            return 0
        }
        return shader
    }

    companion object {
        // 絲絨暗黑與星月漸層背景著色器
        private const val BG_VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            out vec2 vUv;
            void main() {
                vUv = aPos * 0.5 + 0.5;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val BG_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;

            uniform vec3 uTopColor;
            uniform vec3 uMidColor;
            uniform vec3 uBotColor;
            uniform vec3 uAccentLight;
            uniform float uTime;
            uniform float uAspect;
            uniform vec2 uParallax;
            uniform float uNightFactor;

            float hash21(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }

            void main() {
                vec2 uv = vUv;
                // 絲絨布料流動褶皺光澤
                float silkWave = sin(uv.x * 4.5 + uv.y * 2.2 + uTime * 0.18 + uParallax.x * 0.8) * 0.5 + 0.5;
                float silkSheen = pow(silkWave, 2.4) * 0.18;

                vec3 col = mix(uBotColor, uMidColor, smoothstep(0.0, 0.58, uv.y));
                col = mix(col, uTopColor, smoothstep(0.52, 1.0, uv.y));
                col += uAccentLight * silkSheen * 0.35;

                // 右上方暗夜新月與柔霧月暈（帶視差位移）
                vec2 aspectUv = vec2((uv.x - 0.5) * uAspect, uv.y - 0.5);
                vec2 moonCenter = vec2(0.28 * uAspect, 0.28) - uParallax * 0.04;
                float dMoon = length(aspectUv - moonCenter);
                float dShadow = length(aspectUv - (moonCenter + vec2(0.028, 0.022)));
                float crescent = smoothstep(0.068, 0.064, dMoon) * (1.0 - smoothstep(0.056, 0.062, dShadow));
                float moonHalo = exp(-dMoon * 5.5) * 0.32;
                col += uAccentLight * (crescent * 0.95 + moonHalo) * uNightFactor;

                // 微星閃爍（分層星點）
                vec2 starGrid = floor((uv + uParallax * 0.015) * vec2(65.0 * uAspect, 65.0));
                float rnd = hash21(starGrid);
                if (rnd > 0.992) {
                    vec2 cellUv = fract((uv + uParallax * 0.015) * vec2(65.0 * uAspect, 65.0)) - 0.5;
                    float starGlow = smoothstep(0.32, 0.0, length(cellUv));
                    float twinkle = 0.55 + 0.45 * sin(uTime * (2.0 + rnd * 4.0) + rnd * 50.0);
                    col += uAccentLight * starGlow * twinkle * 0.85 * uNightFactor;
                }

                // 暗角包覆感與微小抖動消除色帶
                float vignette = smoothstep(1.25, 0.32, length(aspectUv));
                col *= mix(0.62, 1.05, vignette);
                col += (hash21(uv * 1000.0 + uTime) - 0.5) * 0.006;

                fragColor = vec4(col, 1.0);
            }
        """

        // 3D 寫實飄落物頂點著色器（傳遞法線、UV 徑向距離與脈絡深度）
        private const val MESH_VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aTexCoord; // x=徑向比例(0中心->1邊緣), y=葉脈/晶軸紋理強度

            uniform mat4 uMVPMatrix;
            uniform mat4 uModelMatrix;

            out vec3 vNormal;
            out vec3 vWorldPos;
            out vec2 vDetail;

            void main() {
                vec4 worldPos = uModelMatrix * vec4(aPosition, 1.0);
                vWorldPos = worldPos.xyz;
                vNormal = mat3(uModelMatrix) * aNormal;
                vDetail = aTexCoord;
                gl_Position = uMVPMatrix * vec4(aPosition, 1.0);
            }
        """

        // 3D 寫實飄落物片段著色器（絲絨微絨毛邊緣高光 + 葉脈透光散射 + 冰晶折射）
        private const val MESH_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;

            in vec3 vNormal;
            in vec3 vWorldPos;
            in vec2 vDetail;

            uniform vec4 uBaseColor;
            uniform vec4 uTipColor;
            uniform vec3 uLightColor;
            uniform float uTranslucency;
            uniform float uTime;
            uniform float uPhase;
            uniform int uSeasonMode;

            out vec4 fragColor;

            void main() {
                // 夏季流螢專屬發光體著色
                if (uSeasonMode == 1) {
                    float dist = vDetail.x;
                    float core = smoothstep(1.0, 0.15, dist);
                    float pulse = 0.7 + 0.3 * sin(uTime * 3.5 + uPhase);
                    vec3 glow = mix(uTipColor.rgb, uBaseColor.rgb, core) * (1.2 + core * 1.1) * pulse;
                    float alpha = pow(1.0 - dist, 1.6) * uBaseColor.a * pulse;
                    fragColor = vec4(glow, alpha);
                    return;
                }

                vec3 N = normalize(vNormal);
                if (!gl_FrontFacing) N = -N;

                vec3 L = normalize(vec3(0.45, 0.80, 0.65));
                vec3 V = normalize(vec3(0.0, 0.0, 8.5) - vWorldPos);
                vec3 H = normalize(L + V);

                // 中心到邊緣的自然植物色素漸層 + 葉脈/晶軸微暗紋
                vec3 albedo = mix(uBaseColor.rgb, uTipColor.rgb, smoothstep(0.15, 0.98, vDetail.x));
                albedo *= (1.0 - vDetail.y * 0.18);

                // 漫反射 + 逆光次表面透光散射（模擬真實花瓣與楓葉被光線穿透的質感）
                float diff = max(dot(N, L), 0.0);
                float backLight = max(dot(-N, L), 0.0) * uTranslucency;

                // 絲絨邊緣反光 (Fresnel Sheen) 與冰晶高光
                float fresnel = pow(1.0 - max(dot(N, V), 0.0), 3.0);
                float specPower = (uSeasonMode == 3) ? 48.0 : 14.0;
                // Keep crystal highlights crisp but prevent a white specular wash.
                float specStrength = (uSeasonMode == 3) ? 0.85 : 0.22;
                float spec = pow(max(dot(N, H), 0.0), specPower) * specStrength;

                // Desaturate the time-of-day light tint for particles so the
                // material keeps its own hue (white snow stays white at dusk,
                // red maple stays red under silver moonlight).
                vec3 lightTint = mix(uLightColor, vec3(1.0), 0.55);

                vec3 ambient = albedo * 0.52;
                vec3 lighting = albedo * (diff * 0.72 + backLight * 0.65) * lightTint;
                // Keep Fresnel and specular highlights tinted by the material.
                // This preserves the original ice-blue edge instead of painting it white.
                vec3 rim = albedo * lightTint * fresnel * (uSeasonMode == 3 ? 0.55 : 0.28);

                vec3 finalRgb = ambient + lighting + rim + albedo * lightTint * spec;
                // Color floor: lighting may brighten the material but never
                // darken it below 75% of its own color, at any angle.
                finalRgb = max(finalRgb, albedo * 0.75);
                // Gentle gamma lift; values are authored as display colors,
                // not linear light, so this restores the intended brightness.
                finalRgb = pow(finalRgb, vec3(0.87));
                // Less see-through, so the dark velvet behind stops muddying
                // the color; translucency variation is preserved at half rate.
                float finalAlpha = mix(mix(uBaseColor.a, uTipColor.a, vDetail.x), 1.0, 0.5);

                fragColor = vec4(finalRgb, finalAlpha);
            }
        """
    }
}

private data class RealisticMesh(val vao: Int, val indexCount: Int)

/**
 * 寫實 3D 植物與冰晶幾何建構器
 * 使用極座標參數方程產生帶真實曲面弧度、葉脈凹凸、鋸齒裂葉與六角枝晶的 3D 網格
 */
private object RealisticGeometryBuilder {

    /**
     * 1. 春季寫實曲面花瓣（心形微凹弧面 + 邊緣自然反捲 + 中心花脈）
     */
    fun buildCurvedPetalMesh(): RealisticMesh {
        val rings = 10
        val sectors = 24
        val vertices = mutableListOf<Float>()
        val indices = mutableListOf<Short>()

        // 中心點
        vertices.addAll(listOf(0f, -0.15f, 0.04f, 0f, 0f, 1f, 0f, 0.2f))

        for (r in 1..rings) {
            val radial = r.toFloat() / rings
            for (s in 0 until sectors) {
                val theta = (s.toFloat() / sectors) * (2f * PI.toFloat())
                // 心形花瓣輪廓方程：頂端微凹、兩側飽滿、基部收窄
                val heartIndent = 1.0f - 0.18f * cos(theta).coerceAtLeast(0f).pow(3)
                val taperBase = 0.68f + 0.32f * sin(theta * 0.5f).absoluteValue
                val rx = radial * 0.88f * sin(theta) * heartIndent * taperBase
                val ry = radial * 1.12f * cos(theta) * heartIndent

                // 3D 碗狀曲面與邊緣反捲（讓花瓣在旋轉時有真實立體陰影）
                val bowlZ = -0.16f * radial.pow(1.7f) + 0.08f * radial.pow(3) * cos(theta * 2f)
                val vein = (sin(theta * 9f).absoluteValue * 0.5f) * radial

                val nx = -rx * 0.45f
                val ny = -ry * 0.35f
                val nz = 1.0f

                vertices.addAll(listOf(rx, ry, bowlZ, nx, ny, nz, radial, vein))
            }
        }

        buildPolarIndices(rings, sectors, indices)
        return uploadMesh(vertices, indices)
    }

    /**
     * 2. 秋季寫實五裂鋸齒楓葉 3D 網格（主裂片 + 兩側中裂片 + 基部小裂片 + 立體葉脈摺痕）
     */
    fun buildMapleLeafMesh(): RealisticMesh {
        val rings = 12
        val sectors = 60
        val vertices = mutableListOf<Float>()
        val indices = mutableListOf<Short>()

        // 葉柄交匯中心點
        vertices.addAll(listOf(0f, -0.22f, 0.03f, 0f, 0f, 1f, 0f, 0.6f))

        for (r in 1..rings) {
            val radial = r.toFloat() / rings
            for (s in 0 until sectors) {
                val theta = (s.toFloat() / sectors) * (2f * PI.toFloat()) - PI.toFloat() // -PI..PI, 0 為正上方主葉尖
                val absAngle = abs(theta)

                // 五裂楓葉極座標包絡函數
                val lobe1 = exp(-((absAngle - 0.00f) / 0.32f).pow(2)) * 1.18f // 頂端主裂片
                val lobe2 = exp(-((absAngle - 0.88f) / 0.30f).pow(2)) * 0.96f // 左右上側裂片
                val lobe3 = exp(-((absAngle - 1.72f) / 0.28f).pow(2)) * 0.58f // 左右基部小裂片
                val serration = 1.0f + 0.09f * cos(theta * 15f) * radial.pow(1.4f) // 葉緣細鋸齒

                val radiusEnvelope = (0.24f + lobe1 + lobe2 + lobe3) * serration
                val dist = radial * radiusEnvelope

                val x = dist * sin(theta)
                val y = dist * cos(theta) - 0.15f

                // 主葉脈沿 5 條軸線微隆起，葉片邊緣自然微捲
                val veinRidge = maxOf(
                    exp(-((absAngle - 0.00f) / 0.08f).pow(2)),
                    exp(-((absAngle - 0.88f) / 0.08f).pow(2)),
                    exp(-((absAngle - 1.72f) / 0.08f).pow(2))
                )
                val z = veinRidge * 0.045f * (1f - radial * 0.4f) - 0.12f * radial.pow(2.1f)

                vertices.addAll(listOf(x, y, z, -x * 0.3f, -y * 0.3f, 1f, radial, veinRidge * 0.8f))
            }
        }

        buildPolarIndices(rings, sectors, indices)
        return uploadMesh(vertices, indices)
    }

    /**
     * 3. 冬季寫實六角枝晶雪花 3D 網格（六道主晶軸 + 側枝晶棘 + 稜鏡折射面）
     */
    fun buildSnowCrystalMesh(): RealisticMesh {
        val rings = 10
        val sectors = 48
        val vertices = mutableListOf<Float>()
        val indices = mutableListOf<Short>()

        vertices.addAll(listOf(0f, 0f, 0.05f, 0f, 0f, 1f, 0f, 0f))

        for (r in 1..rings) {
            val radial = r.toFloat() / rings
            for (s in 0 until sectors) {
                val theta = (s.toFloat() / sectors) * (2f * PI.toFloat())
                // 六重對稱枝晶函數 (cos(6 * theta)) + 二級分叉晶棘
                val mainArm = cos(theta * 6f).coerceAtLeast(0f).pow(4) * 0.72f
                val subBranch = (sin(radial * 14f).coerceAtLeast(0f)) * cos(theta * 12f).coerceAtLeast(0f).pow(3) * 0.28f
                val radius = radial * (0.32f + mainArm + subBranch)

                val x = radius * sin(theta)
                val y = radius * cos(theta)
                // 晶軸中心稜線突起，產生冰晶閃耀折射
                val prismZ = (mainArm * 0.08f) * (1f - radial * 0.6f)

                vertices.addAll(listOf(x, y, prismZ, x * 0.6f, y * 0.6f, 1f, radial, 1f - mainArm))
            }
        }

        buildPolarIndices(rings, sectors, indices)
        return uploadMesh(vertices, indices)
    }

    /**
     * 4. 夏季流螢柔光體網格
     */
    fun buildFireflyOrbMesh(): RealisticMesh {
        val rings = 6
        val sectors = 20
        val vertices = mutableListOf<Float>()
        val indices = mutableListOf<Short>()

        vertices.addAll(listOf(0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f))
        for (r in 1..rings) {
            val radial = r.toFloat() / rings
            for (s in 0 until sectors) {
                val theta = (s.toFloat() / sectors) * (2f * PI.toFloat())
                val x = radial * 1.4f * sin(theta)
                val y = radial * 1.4f * cos(theta)
                vertices.addAll(listOf(x, y, 0f, 0f, 0f, 1f, radial, 0f))
            }
        }
        buildPolarIndices(rings, sectors, indices)
        return uploadMesh(vertices, indices)
    }

    private fun buildPolarIndices(rings: Int, sectors: Int, indices: MutableList<Short>) {
        // 內圈扇形
        for (s in 0 until sectors) {
            val nextS = (s + 1) % sectors
            indices.add(0)
            indices.add((1 + s).toShort())
            indices.add((1 + nextS).toShort())
        }
        // 外圈環帶
        for (r in 1 until rings) {
            val ringStart = 1 + (r - 1) * sectors
            val nextRingStart = 1 + r * sectors
            for (s in 0 until sectors) {
                val nextS = (s + 1) % sectors
                val a = (ringStart + s).toShort()
                val b = (ringStart + nextS).toShort()
                val c = (nextRingStart + s).toShort()
                val d = (nextRingStart + nextS).toShort()
                indices.add(a); indices.add(c); indices.add(b)
                indices.add(b); indices.add(c); indices.add(d)
            }
        }
    }

    private fun uploadMesh(vertices: List<Float>, indices: List<Short>): RealisticMesh {
        val vaoArr = IntArray(1)
        val vboArr = IntArray(1)
        val eboArr = IntArray(1)

        GLES30.glGenVertexArrays(1, vaoArr, 0)
        GLES30.glGenBuffers(1, vboArr, 0)
        GLES30.glGenBuffers(1, eboArr, 0)

        GLES30.glBindVertexArray(vaoArr[0])

        val vData = vertices.toFloatArray()
        val vBuf: FloatBuffer = ByteBuffer.allocateDirect(vData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(vData)
        vBuf.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vData.size * 4, vBuf, GLES30.GL_STATIC_DRAW)

        val iData = indices.toShortArray()
        val iBuf: ShortBuffer = ByteBuffer.allocateDirect(iData.size * 2)
            .order(ByteOrder.nativeOrder()).asShortBuffer().put(iData)
        iBuf.position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, eboArr[0])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, iData.size * 2, iBuf, GLES30.GL_STATIC_DRAW)

        val stride = 8 * 4 // pos(3) + normal(3) + detail(2)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, stride, 6 * 4)

        GLES30.glBindVertexArray(0)
        return RealisticMesh(vaoArr[0], iData.size)
    }
}