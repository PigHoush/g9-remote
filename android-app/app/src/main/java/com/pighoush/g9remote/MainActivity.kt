package com.pighoush.g9remote

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * G9 Remote v1.0.0 —— 松下 G9 的相机远程面板。
 *
 * 【唯一的需求来源】相机协议里有什么能力，这里就映射什么。
 * App 不发明相机没有的功能；延时/区间拍摄属于 X5R（大疆）那条线，本工程不做。
 *
 * 【代码分工】G9Client 只谈协议，本文件只谈"现在处于什么状态"。
 * 界面由 [Screen] 这一个快照 + [render] 这一个出口驱动，
 * 任何时刻看到的画面都能反推出内部状态，不存在第二处改 UI 的地方。
 *
 * 【快门顺序】见 g9-protocol.md §11–§13，实测固化，别乱改：
 *   play 取总数 → 停图传 → 复核 cammode → capture(重试 3) → 等 sd_access 回落
 *   → play 再取总数 → 增量判定
 * 其中"play 取总数"不能省：rec 下 DLNA ObjectID=0 回 701，总数读成 -1，
 * 会把拍成功误判成没落盘。
 */
class MainActivity : Activity() {

    private enum class Phase { OFFLINE, CONNECTING, READY, SHOOTING, TRANSFERRING }

    /** 界面的唯一数据源 */
    private data class Screen(
        val phase: Phase = Phase.OFFLINE,
        val message: String = "启动中…",
        val warn: Boolean = false,
        val cam: G9Client.CamState? = null,
        val fps: Int = 0,
        val shots: Int = 0
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var screen = Screen()
    private var previewJob: Job? = null
    private var frameCount = 0
    /** 上次踢流的时刻：协议实测两次 startstream 间隔 <8s 会 err_busy 并拖死会话 */
    private var lastKick = 0L

    /** 进相册时置 true，从相册回来时据此恢复 rec + 图传（不能靠 phase 判断：进页时 phase 已是 TRANSFERRING） */
    private var resumeAfterGallery = false

    /** 快门长按 = B 门：按下 700ms 才算长按，期间松手仍按普通快门处理 */
    private var pressAt = 0L
    private var pressed = false
    private var bulbOn = false

    /** 录像中标志（按钮与顶部胶囊据此变色） */
    private var recording = false
    private var recMiss = 0

    private lateinit var preview: ImageView
    private lateinit var recFrame: View
    private lateinit var overlay: View
    private lateinit var badge: TextView
    private lateinit var modeChip: TextView
    private lateinit var battChip: TextView
    private lateinit var cardChip: TextView
    private lateinit var fpsChip: TextView
    private lateinit var statusLine: TextView
    private lateinit var diagRow: View
    private lateinit var hostField: EditText
    private lateinit var shutterBtn: View
    private lateinit var recBtn: ImageView
    private lateinit var logPanel: ScrollView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        immersive()

        preview = find(R.id.preview)
        recFrame = find(R.id.recFrame)
        overlay = find(R.id.overlay)
        badge = find(R.id.badge)
        modeChip = find(R.id.modeChip)
        battChip = find(R.id.battChip)
        cardChip = find(R.id.cardChip)
        fpsChip = find(R.id.fpsChip)
        statusLine = find(R.id.statusLine)
        diagRow = find(R.id.diagRow)
        hostField = find(R.id.hostField)
        shutterBtn = find(R.id.shutterBtn)
        recBtn = find(R.id.recBtn)
        logPanel = find(R.id.logPanel)
        logView = find(R.id.logView)

        // 点画面空白：整层 UI 显隐（HDMI 外接监看要干净画面）
        find<View>(R.id.root).setOnClickListener { toggleUi() }
        // 快门：点一下 = 拍一张；按住不放 = B 门（按下开始曝光，松开 capture_cancel 结束）
        shutterBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressAt = System.currentTimeMillis()
                    pressed = true
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                    // 按住 700ms 才进 B 门；中途松手仍是普通快门
                    scope.launch {
                        delay(700)
                        if (pressed && !bulbOn) startBulb()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pressed = false
                    v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    if (bulbOn) scope.launch { stopBulb() } else scope.launch { shoot() }
                    true
                }
                else -> false
            }
        }
        find<View>(R.id.recBtn).setOnClickListener { toggleRecording() }
        find<View>(R.id.galleryBtn).setOnClickListener { openGallery() }
        find<View>(R.id.moreBtn).setOnClickListener {
            diagRow.visibility = if (diagRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        find<View>(R.id.logBtn).setOnClickListener {
            logPanel.visibility = if (logPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        find<View>(R.id.connectBtn).setOnClickListener {
            client.host = hostField.text.toString().trim().ifEmpty { G9Client.DEFAULT_HOST }
            scope.launch { connect() }
        }
        find<View>(R.id.fillBtn).setOnClickListener {
            preview.scaleType =
                if (preview.scaleType == ImageView.ScaleType.FIT_CENTER)
                    ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        }

        log("G9 Remote v${BuildConfig.VERSION_NAME} 启动，目标 ${client.host}")
        loops()
        scope.launch { connect() }
    }

    override fun onDestroy() {
        previewJob?.cancel()
        previewJob = null
        client.stopLiveView()
        scope.cancel()
        super.onDestroy()
    }

    private fun <T : View> find(id: Int): T = findViewById(id)

    // ---------------------------------------------------------------- 单一出口

    private fun update(
        phase: Phase = screen.phase,
        message: String = screen.message,
        warn: Boolean = false,
        cam: G9Client.CamState? = screen.cam,
        shots: Int = screen.shots
    ) {
        screen = Screen(phase, message, warn, cam, screen.fps, shots)
        render()
    }

    private fun render() {
        val s = screen
        // 录像红框：照机身——相机自报在录（progress_time > 0）才亮，停了一秒内灭
        recFrame.visibility = if (s.cam?.recActive == true) View.VISIBLE else View.GONE
        badge.text = when (s.phase) {
            Phase.OFFLINE -> "未连接"
            Phase.CONNECTING -> "连接中"
            Phase.READY -> "已连接"
            Phase.SHOOTING -> "拍摄中"
            Phase.TRANSFERRING -> "传输中"
        }
        // 非 READY 时快门半透明：明确"现在点了不算数"
        shutterBtn.alpha = if (s.phase == Phase.READY) 1f else 0.35f

        // 录像中：红圈按钮点亮，未录时是素圈
        recBtn.setBackgroundResource(if (recording) R.drawable.bg_circle_red else R.drawable.bg_circle)
        recBtn.alpha = if (recording) 1f else 0.8f

        statusLine.text = s.message
        statusLine.setTextColor(getColor(if (s.warn) R.color.warn else R.color.text_primary))

        fpsChip.text = if (s.fps > 0) "${s.fps} fps" else "-- fps"

        val cam = s.cam
        when (cam?.mode) {
            "rec" -> {
                modeChip.text = "REC"
                modeChip.setTextColor(getColor(R.color.accent))
            }
            "play" -> {
                modeChip.text = "PLAY"
                modeChip.setTextColor(getColor(R.color.warn))
            }
            else -> {
                modeChip.text = "—"
                modeChip.setTextColor(getColor(R.color.text_tertiary))
            }
        }

        val lowBatt = cam != null && cam.batt.substringBefore('/').toIntOrNull() == 0
        battChip.text = if (cam != null && cam.batt.isNotEmpty()) "电量 ${cam.batt}" else "电量 —"
        battChip.setTextColor(getColor(if (lowBatt) R.color.warn else R.color.text_secondary))

        when {
            cam == null -> {
                cardChip.text = "SD —"
                cardChip.setTextColor(getColor(R.color.text_tertiary))
            }
            cam.writing -> {
                cardChip.text = "写卡中"
                cardChip.setTextColor(getColor(R.color.warn))
            }
            cam.sd == "write_enable" -> {
                cardChip.text = "SD 可写"
                cardChip.setTextColor(getColor(R.color.accent))
            }
            cam.sd.isEmpty() -> {
                cardChip.text = "SD —"
                cardChip.setTextColor(getColor(R.color.text_tertiary))
            }
            else -> {
                cardChip.text = "SD ${cam.sd}"
                cardChip.setTextColor(getColor(R.color.warn))
            }
        }
    }

    private fun loops() {
        // fps
        scope.launch {
            while (isActive) {
                delay(1000)
                screen = screen.copy(fps = frameCount)
                frameCount = 0
                render()
            }
        }
        // 相机面板状态：平时 3 秒一次；**录像中 800ms 一次**（getstate 本身约 1.03s，收进来才不漏秒），
        // 让状态行的秒数跟机身屏幕对得上。
        // 拍摄/传输期间（非 READY）不打扰相机。
        scope.launch {
            while (isActive) {
                delay(if (recording) 800L else 3000L)
                if (screen.phase != Phase.READY) continue
                val cam = runCatching { client.readState() }.getOrNull() ?: continue
                if (recording) {
                    // 判据只用 `progress_time`：实测 `rec` 字段 recstop 后仍是 on，不可信；
                    // `progress_time` 录像时按秒递增（标定：真实 24s ↔ 自报 24），停止后即消失
                    if (cam.recActive) {
                        recMiss = 0
                        Log.i("G9Remote", "rec tick t=${cam.progressTime}")
                        update(Phase.READY, "REC ${hms(cam.progressTime)}", cam = cam)
                    } else {
                        recMiss++
                        if (recMiss >= 3) {
                            log("⚠ 已发录像命令，但 progress_time 连三次为 0——相机没在录")
                            recording = false
                            recMiss = 0
                            update(Phase.READY, "⚠ 相机没在录（progress_time=0，查机身拨盘是否在录像档）", warn = true, cam = cam)
                        } else {
                            screen = screen.copy(cam = cam)
                            render()
                        }
                    }
                } else {
                    screen = screen.copy(cam = cam)
                    render()
                }
            }
        }
        // 图传看门狗：READY 却一帧没有就重启，但两次踢流必须间隔 ≥8 秒——
        // 协议实测：3 秒内发第二次 startstream 回 err_busy，并把会话一起拖死
        scope.launch {
            while (isActive) {
                delay(3000)
                val dead = previewJob?.isActive != true
                val cooled = System.currentTimeMillis() - lastKick >= 8000
                if (screen.phase == Phase.READY && frameCount == 0 && dead && cooled) {
                    log("看门狗：图传不动，重启（距上次 ${(System.currentTimeMillis() - lastKick) / 1000}s）")
                    startPreview(force = true)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 连接 / 监看

    private suspend fun connect() {
        update(Phase.CONNECTING, "握手…")
        if (!client.handshake { log(it) }) {
            update(Phase.OFFLINE, "握手失败：确认手机连的是相机热点，再点 ⚙ → 连接", warn = true, cam = null)
            return
        }
        var cam = runCatching { client.readState() }.getOrNull()
        update(Phase.CONNECTING, "进入拍摄模式…", cam = cam)
        client.ensureRecMode { log(it) }
        client.ensureJpegQuality { log(it) }
        cam = runCatching { client.readState() }.getOrNull()
        startPreview()
        update(Phase.READY, "已就绪 · 本机已拍 ${screen.shots} 张", cam = cam)
    }

    private fun startPreview(force: Boolean = false) {
        // 已在推流就别再起：两个 startLiveView 抢 49152 会 EADDRINUSE，图传直接死
        if (!force && previewJob?.isActive == true) return
        previewJob?.cancel()
        previewJob = null
        lastKick = System.currentTimeMillis()
        previewJob = client.startLiveView(
            scope = scope,
            onJpeg = { bytes, _ ->
                val bmp: Bitmap? = client.decodeFrame(bytes)
                if (bmp != null) runOnUiThread {
                    preview.setImageBitmap(bmp)
                    frameCount++
                    // 断流告警在帧回来之后要自己消掉，否则一直挂着"正在重连"
                    if (screen.warn && screen.message.startsWith("图传")) {
                        update(Phase.READY, "已就绪 · 本机已拍 ${screen.shots} 张")
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    log("图传：$err")
                    if (screen.phase == Phase.READY) update(Phase.READY, "图传中断，正在重连…", warn = true)
                }
            }
        )
    }

    // ---------------------------------------------------------------- 快门

    private fun shutterTapped() {
        if (screen.phase != Phase.READY) {
            log("快门忽略：当前 ${screen.phase}")
            return
        }
        scope.launch { shoot() }
    }

    /**
     * 快门：**不动相机模式、不停图传**。
     *
     * 监看是监看、传数据是传数据。按快门只是把 capture 发给相机，
     * 卡上到底多了什么由相册页去核对；这里只报协议回执，不冒充"拍到了"。
     */
    private suspend fun shoot() {
        update(Phase.SHOOTING, "快门…")
        var ok = false
        var reply = ""
        var attempt = 0
        while (attempt < 3 && !ok) {
            attempt++
            reply = client.capture().trim()
            ok = reply.contains("<result>ok</result>")
            if (!ok) log("capture #$attempt -> ${reply.take(60)}")
        }
        val cam = runCatching { client.readState() }.getOrNull()
        val shots = screen.shots + if (ok) 1 else 0
        if (ok) {
            log("快门已发：capture ok（落盘去相册页核对）")
            update(Phase.READY, "快门已发 · 本次会话已按 ${shots} 次", shots = shots, cam = cam)
        } else {
            log("⚠ 快门失败：${reply.take(80)}")
            update(Phase.READY, "⚠ 快门没有回 ok（看机身拨盘是否在拍照档）", warn = true, cam = cam)
        }
    }

    // ---------------------------------------------------------------- B 门 / 录像

    /**
     * B 门：`capture` 开始曝光、`capture_cancel` 结束（协议照 libgphoto2 的 lumix 驱动）。
     * 机身拨盘不在 B 档时，capture 就是普通一张，随后的 cancel 回 ok 无副作用，所以不拦。
     */
    private suspend fun startBulb() {
        if (screen.phase != Phase.READY) return
        val r = client.capture().trim()
        if (!r.contains("<result>ok</result>")) {
            log("⚠ B 门开始失败：${r.take(60)}")
            update(Phase.READY, "⚠ B 门没能开始曝光", warn = true)
            return
        }
        bulbOn = true
        log("B 门开始：capture ok，松手结束曝光")
        update(Phase.SHOOTING, "B 门曝光中 · 松手结束")
    }

    private suspend fun stopBulb() {
        val r = client.captureCancel().trim()
        bulbOn = false
        val ok = r.contains("<result>ok</result>")
        log("B 门结束：capture_cancel -> ${r.take(40)}")
        val cam = runCatching { client.readState() }.getOrNull()
        update(Phase.READY, if (ok) "B 门已结束 · 写卡可能要几秒" else "⚠ B 门结束没回 ok", cam = cam)
    }

    /** 录像启停：`video_recstart` / `video_recstop`，回执只报"已发"，不冒充成片 */
    private fun toggleRecording() {
        if (screen.phase == Phase.OFFLINE || screen.phase == Phase.CONNECTING) {
            log("录像忽略：当前 ${screen.phase}")
            return
        }
        scope.launch {
            if (!recording) {
                // pylumix 的做法：每次录制前强制切 rec，裸发 video_recstart 在 play 位会被冷处理
                if (!client.ensureRecMode { log(it) }) log("⚠ 进 rec 模式失败，仍尝试发录像命令")
                val r = client.recStart().trim()
                val ok = r.contains("<result>ok</result>")
                log("录像开始 -> ${r.take(50)}")
                recording = ok
                render()
                delay(1200)  // 相机起录后要一点时间才出 progress_time，别立刻判失败
                val cam = runCatching { client.readState() }.getOrNull()
                update(
                    screen.phase,
                    when {
                        !ok -> "⚠ 相机没接受录像命令"
                        cam?.recActive == true -> "REC ${hms(cam.progressTime)}"
                        else -> "⚠ 命令回了 ok，但相机没报进度（机身拨盘要在录像档）"
                    },
                    warn = !ok || cam?.recActive != true,
                    cam = cam
                )
            } else {
                val r = client.recStop().trim()
                recording = false
                recMiss = 0
                log("录像停止 -> ${r.take(50)}")
                render()
                delay(1500)  // 相机收尾要一会儿，立刻读会读到上一段的 progress_time
                val cam = runCatching { client.readState() }.getOrNull()
                update(
                    Phase.READY,
                    when {
                        !r.contains("<result>ok</result>") -> "⚠ 停止没回 ok"
                        cam?.recActive == true -> "⚠ 停了但相机还在报进度 ${cam.progressTime} 秒"
                        else -> "录像已停止 · 相机已不报进度"
                    },
                    warn = !r.contains("<result>ok</result>") || cam?.recActive == true,
                    cam = cam
                )
            }
        }
    }

    /** 回传/相册走完 play 后，把相机带回 rec 并重推图传 */
    private suspend fun resumeLive() {        if (!client.ensureRecMode { log(it) }) log("⚠ 回 rec 失败，图传可能起不来")
        startPreview()
    }

    // ---------------------------------------------------------------- 回传 / 相册

    /**
     * 进相册：这是**另一件事**，不是监看的一部分。
     *
     * 顺序照协议来：停流 → playmode（卡上文件只能在 play 看，开着卡就没有图传）
     * → 交给 [GalleryActivity] 去列表/勾选/下载；返回时 [onResume] 切回 rec 续推流。
     */
    private fun openGallery() {
        if (screen.phase != Phase.READY) {
            log("相册忽略：当前 ${screen.phase}")
            return
        }
        scope.launch {
            update(Phase.TRANSFERRING, "打开相册…")
            previewJob?.cancel()
            previewJob = null
            client.stopLiveView()
            delay(400)
            if (!client.ensurePlayMode { log(it) }) {
                update(Phase.READY, "⚠ 相机没进 play，打不开相册", warn = true)
                resumeLive()
                return@launch
            }
            startActivity(Intent(this@MainActivity, GalleryActivity::class.java))
            resumeAfterGallery = true
        }
    }

    override fun onResume() {
        super.onResume()
        // 从相册页回来：相机还停在 play，而 play 下 startstream 只回 ok 不给帧，必须切回 rec。
        // 判据用 resumeAfterGallery 而不是 phase——进相册时 phase 已被置成 TRANSFERRING。
        if (resumeAfterGallery) {
            resumeAfterGallery = false
            scope.launch {
                // 相册可能自己又漂回 rec，也可能仍在写卡，等一拍再切，避免 err_busy 拖死会话
                delay(600)
                if (!client.ensureRecMode { log(it) }) log("⚠ 回 rec 失败，图传可能起不来")
                screen = screen.copy(cam = runCatching { client.readState() }.getOrNull())
                startPreview(force = true)
                update(Phase.READY, "已就绪 · 本次会话已按 ${screen.shots} 次")
            }
        }
    }

    // ---------------------------------------------------------------- 杂项

    private fun toggleUi() {
        overlay.visibility = if (overlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 把相机自报的秒数格式化成和机身屏幕一样的 00:00:14 */
    private fun hms(sec: String): String {
        val n = sec.toIntOrNull() ?: 0
        return String.format("%02d:%02d:%02d", n / 3600, (n % 3600) / 60, n % 60)
    }

    private fun log(line: String) {
        Log.i("G9Remote", line)
        logView.append("${clock.format(Date())}  $line\n")
        logPanel.post { logPanel.fullScroll(View.FOCUS_DOWN) }
    }

    private fun immersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    companion object {
        /**
         * 相册页共用同一个客户端。
         * 相机只认一个客户端，另开一个 G9Client 重新握手会把当前会话踢掉。
         */
        val client = G9Client()
    }
}
