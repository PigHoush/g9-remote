package com.pighoush.g9remote

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * G9 Remote —— 松下 G9 的相机远程面板（监看页）。
 *
 * 【唯一的需求来源】相机协议里有什么能力，这里就映射什么。
 * App 不发明相机没有的功能；延时/区间拍摄属于 X5R（大疆）那条线，本工程不做。
 *
 * 【代码分工】G9Client 只谈协议，本文件只谈"现在处于什么状态"。
 * 界面由 [Screen] 这一个快照 + [render] 这一个出口驱动，
 * 任何时刻看到的画面都能反推出内部状态，不存在第二处改 UI 的地方。
 *
 * 【v1.4.0 重排的三条铁律】照实测与同类实现（PanaControl）定的，交互层不许破：
 *   1. 录像和停止是**两个独立键、位置固定**。同一个键既开又停，手一滑就把正在录的停了；
 *      停止键只认真实触摸（[View.OnClickListener] 被键盘/辅助功能触发时一律不算）。
 *   2. 单击画面不做任何事，双击切全屏。点画面刷 UI 才是误触的源头。
 *   3. 正常操作不常驻文字：成功回执走 3 秒淡出的 flash，异常用整块遮罩讲"现在怎么了 + 你该怎么办"。
 *
 * 【录像判据】只看 `progress_time > 0`（见 g9-protocol.md §15）。`rec` 字段 recstop 后仍是 on。
 */
class MainActivity : Activity() {

    private enum class Phase { OFFLINE, CONNECTING, READY, SHOOTING, TRANSFERRING }

    /** 界面的唯一数据源 */
    private data class Screen(
        val phase: Phase = Phase.OFFLINE,
        /** 一次性回执（3 秒淡出）。不参与常驻显示 */
        val flash: String = "",
        val flashError: Boolean = false,
        /** 非空则遮罩常驻，讲清"现在怎么了"与"该怎么办" */
        val maskTitle: String = "",
        val maskHint: String = "",
        val cam: G9Client.CamState? = null,
        val fps: Int = 0,
        val iso: String = "—",
        val shutter: String = "—",
        /** 光圈（f/N，由 focal 的 APEX 值换算），见 [Apex] */
        val aperture: String = "—",
        val shots: Int = 0
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var screen = Screen()
    private var previewJob: Job? = null
    private var flashJob: Job? = null
    private var frameCount = 0
    /** 上次踢流的时刻：协议实测两次 startstream 间隔 <8s 会 err_busy 并拖死会话 */
    private var lastKick = 0L

    /** 进相册时置 true，从相册回来时据此恢复 rec + 图传（不能靠 phase 判断：进页时 phase 已是 TRANSFERRING） */
    private var resumeAfterGallery = false

    /**
     * 正处于"关图传 → 切 play → 看卡 → 回 rec"这段流程里。
     *
     * 图传和 play 模式互斥，而图传看门狗每 3 秒就会把没有帧的流重新拉起来——
     * 实测这会让 `playmode` 永远切不进去（连切 3 次 cammode 都还是 rec）。
     * 所以这段流程里必须让看门狗闭嘴。
     */
    @Volatile private var galleryFlow = false

    /** 快门长按 = B 门：按下 700ms 才算长按，期间松手仍按普通快门处理 */
    private var pressAt = 0L
    private var pressed = false
    private var bulbOn = false

    /** 本机发起的录像（按钮可用性据此判断，不能只靠相机的 800ms 轮询） */
    private var recording = false
    private var recMiss = 0
    /** 上一拍相机自报是否在录：用来抓"在别处被停掉" */
    private var lastRecActive = false
    /** 本机点停止的时刻（0 = 没停过）。轮询抓"别处停的"时要跳过自己刚停的这几秒 */
    private var selfStoppedAt = 0L
    /**
     * 界面栏（顶栏 + 底栏）是否展开展示。
     * 画面永远吃满整屏，栏是浮在画面上的半透明薄层；单击画面就在这两个状态间切。
     */
    private var chromeOn = true
    /** 上一帧图传的像素尺寸：相机切模式会换一套尺寸，变了就要重贴红框与 REC */
    private var frameW = 0
    private var frameH = 0
    /** 展开 ⚙ 才显示 fps / 卡状态这类次要读数 */
    /** 拍摄参数面板（点 ⚙）开着没有。诊断面板（长按 ⚙）不算——它不该触发档位轮询与学习 */
    private var moreOpen = false

    private lateinit var preview: ImageView
    private lateinit var recFrame: View
    private lateinit var recTag: View
    private lateinit var recTime: TextView
    private lateinit var stage: View
    private lateinit var focusReticle: View

    /** 上一次发 touch 对焦的时间（uptimeMillis）。G9 合完一次 AF 前会拒收新命令，用它做冷却 */
    private var lastFocusAt = 0L

    /** 当前这一轮"点哪锁哪"的协程。连点时取消上一轮，避免两次锁焦互相踩 */
    private var focusJob: Job? = null

    /** AF 键半按：按下时长，松开时按它补齐"合焦所需时间"再切 MF 冻住 */
    private var afDownAt = 0L

    /** AF 键按下的流程（MF → touch on → AFS）。故意不在松手时取消它：
     *  快速点一下也要让它把 on 和 AFS 发出去，否则等于没按 */
    private var afDownJob: Job? = null

    /** AF 键松开的流程（touch off → 等够合焦时间 → MF 冻住） */
    private var afUpJob: Job? = null

    /** 点画面对焦用命中的协议写法（touch / touchaf），一次装机定案后固化 */
    private val prefs by lazy { getSharedPreferences("g9remote", MODE_PRIVATE) }
    private lateinit var topBar: View
    private lateinit var dock: View
    private lateinit var actionColumn: View
    private lateinit var linkDot: TextView
    private lateinit var linkText: TextView
    private lateinit var modeGuessValue: TextView
    private lateinit var isoValue: TextView
    private lateinit var shutterValue: TextView
    private lateinit var apertureValue: TextView
    private lateinit var battValue: TextView
    private lateinit var remainValue: TextView
    private lateinit var fpsChip: TextView
    private lateinit var cardChip: TextView
    private lateinit var mask: View
    private lateinit var maskTitle: TextView
    private lateinit var maskHint: TextView
    private lateinit var maskDetail: TextView
    private lateinit var noticeBar: View
    private lateinit var noticeTitle: TextView
    private lateinit var noticeText: TextView
    private lateinit var noticeOk: TextView
    private lateinit var flashBar: TextView
    private lateinit var diagPanel: View
    /** 拍摄参数面板（点 ⚙）。和 [diagPanel]（长按 ⚙）互斥显示 */
    private lateinit var gearPanel: View
    private lateinit var gearState: TextView
    private lateinit var gearPageBtn: TextView
    private lateinit var hostField: EditText
    private lateinit var shutterBtn: View
    private lateinit var recBtn: ImageView
    private lateinit var afBtn: View
    private lateinit var galleryBtn: View
    private lateinit var logPanel: ScrollView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 画面要吃到挖孔那条短边：横屏时左侧挖孔会白占一条 30dp 的黑带，
        // 结果不只是画面变窄，还会整体偏右（左右黑边不对称）。必须在 setContentView 之前设。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 让窗口能铺到挖孔/系统栏所在的那条边上，否则 root 从挖孔右侧起算，
        // 4:3 画面在剩余区域居中 → 视觉上偏右（实测左黑边 495 / 右 405）。
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        setContentView(R.layout.activity_main)
        // immersive() 必须在 setContentView 之后：它要摸 window.insetsController，
        // 而 DecorView 在 setContentView 之前还没建出来（会 NPE 崩掉）。
        immersive()

        preview = find(R.id.preview)
        recFrame = find(R.id.recFrame)
        recTag = find(R.id.recTag)
        recTime = find(R.id.recTime)
        stage = find(R.id.stage)
        topBar = find(R.id.topBar)
        dock = find(R.id.dock)
        linkDot = find(R.id.linkDot)
        linkText = find(R.id.linkText)
        modeGuessValue = find(R.id.modeGuessValue)
        isoValue = find(R.id.isoValue)
        shutterValue = find(R.id.shutterValue)
        apertureValue = find(R.id.apertureValue)
        battValue = find(R.id.battValue)
        remainValue = find(R.id.remainValue)
        fpsChip = find(R.id.fpsChip)
        cardChip = find(R.id.cardChip)
        mask = find(R.id.mask)
        maskTitle = find(R.id.maskTitle)
        maskHint = find(R.id.maskHint)
        maskDetail = find(R.id.maskDetail)
        noticeBar = find(R.id.noticeBar)
        noticeTitle = find(R.id.noticeTitle)
        noticeText = find(R.id.noticeText)
        noticeOk = find(R.id.noticeOk)
        flashBar = find(R.id.flashBar)
        diagPanel = find(R.id.diagPanel)
        gearPanel = find(R.id.gearPanel)
        gearState = find(R.id.gearState)
        gearPageBtn = find(R.id.gearPageBtn)
        gearRows = find(R.id.gearRows)
        hostField = find(R.id.hostField)
        shutterBtn = find(R.id.shutterBtn)
        recBtn = find(R.id.recBtn)
        afBtn = find(R.id.afBtn)
        galleryBtn = find(R.id.galleryBtn)
        actionColumn = find(R.id.actionColumn)
        logPanel = find(R.id.logPanel)
        logView = find(R.id.logView)

        focusReticle = find(R.id.focusReticle)

        // 画面手势（v1.13.0）：单击 = 对焦到该点，双击 = 收起/展开界面栏。
        // 原来"单击切栏"被点画面对焦占掉，所以切栏挪到双击——双击本来就不容易误触。
        // 面板开着时单击仍然只收面板（v1.12.5 定的退出路径）；点在黑边上仍按老行为切栏。
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            // 必须是 onSingleTapConfirmed 而不是 onSingleTapUp：
            // 后者第一下抬手就触发，双击时会先打一次对焦再切栏（两个动作一起发生）
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                handleStageTap(e.x, e.y)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleChrome()
                return true
            }
        })
        stage.isClickable = true
        stage.setOnTouchListener { _, e -> gestures.onTouchEvent(e) }

        // 遮罩盖着时不该能点画面切栏：那不是取景状态
        mask.setOnClickListener { /* 吃掉点击 */ }

        // 快门：点一下 = 拍一张；按住不放 = B 门（按下开始曝光，松开 capture_cancel 结束）
        shutterBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!canOperate()) return@setOnTouchListener true
                    pressAt = System.currentTimeMillis()
                    pressed = true
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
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

        // 录像键一键两态：没在录 → 开始；正在录（本机发的或相机自报的）→ 停止。
        // 防误触靠三件事：图标明确（红点 / 白方块）、isEnabled 只在真能用时为 true、
        // 点击只认手指（performClick / 无障碍 / 键盘产生的点击 detail==0 一律不理）。
        recBtn.setOnClickListener { v ->
            if (!v.isEnabled) return@setOnClickListener
            if (recording || screen.cam?.recActive == true) stopRecording() else startRecording()
        }
        // AF 键 = 真·半按快门（v1.15.0，口径来自开源安卓遥控 App PKRemote）：
        // 按住 = 合焦中（MF 停自由 AF → touch on 移框到中心 → 切 AFS 让它合），
        // 松手 = 冻住 + touch off 释放。原来这里是 onClick（中心锁焦）+ 长按解锁，手感不是"半按"。
        afBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70).start()
                    halfPressDown()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(70).start()
                    halfPressUp()
                    true
                }
                else -> false
            }
        }
        // 长按不再需要：半按按下时若相机还停在 MF（上次点哪锁哪留下的），会自动先恢复 AFS 再合焦
        galleryBtn.setOnClickListener { openGallery() }
        noticeOk.setOnClickListener { noticeBar.visibility = View.GONE }

        // 点 ⚙ = 拍摄参数面板。拍摄时要改的东西全在这儿，连接诊断不占这个位置。
        find<View>(R.id.moreBtn).setOnClickListener {
            val open = !moreOpen
            moreOpen = open
            gearPanel.visibility = if (open) View.VISIBLE else View.GONE
            diagPanel.visibility = View.GONE
            fpsChip.visibility = if (open) View.VISIBLE else View.GONE
            cardChip.visibility = if (open) View.VISIBLE else View.GONE
            if (open) openGear()
        }
        // 长按 ⚙ = 连接诊断面板（IP / 连接 / 完整 / 日志）。拍摄时根本不用打开它。
        find<View>(R.id.moreBtn).setOnLongClickListener {
            val open = diagPanel.visibility != View.VISIBLE
            diagPanel.visibility = if (open) View.VISIBLE else View.GONE
            moreOpen = false
            gearPanel.visibility = View.GONE
            true
        }
        find<View>(R.id.logBtn).setOnClickListener {
            logPanel.visibility = if (logPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        // 长按「日志」= 只读探底：把 allmenu 里的 cmd_type 各读一次，看这台机身真能读出哪些项。
        // 藏在诊断面板的日志键上，因为它本身就是诊断动作。
        find<View>(R.id.logBtn).setOnLongClickListener {
            probeGearTypes()
            true
        }
        // 分页：常用 ⇄ 更多。不做纵向滚动——横滑条和外层竖向滚动会抢手势。
        // 切页必须先量一遍新页的当前值，否则新页没有"哪一档现在是选中的"，看着像全空
        gearPageBtn.setOnClickListener {
            gearPage = 1 - gearPage
            scope.launch {
                runCatching { refreshGearValues() }
                buildGear()
            }
        }
        // 长按「更多参数」= 主动测档位：写相邻一档快门再写回，看快门到底可不可控。
        // 不另开按钮，是因为这动作偶尔才用一次，不该在面板上占一格。
        gearPageBtn.setOnLongClickListener {
            probeMode()
            true
        }
        // 点画面 = 收起面板 / 对焦（v1.13.0 起统一交给 handleStageTap）。
        // 以前这里给 preview 挂了 OnClickListener，于是 preview clickable=true 把触摸全吃了，
        // stage 的监听器一次也收不到——点画面既不切栏也不对焦。必须让它不吃触摸。
        // 顺序不能反：View.setOnClickListener(null) 内部会无条件 setClickable(true)，
        // 所以必须先摘监听器、再关 clickable，否则 preview 又把触摸全吃掉（实测踩过）。
        preview.setOnClickListener(null)
        preview.isClickable = false
        find<View>(R.id.connectBtn).setOnClickListener {
            client.host = hostField.text.toString().trim().ifEmpty { G9Client.DEFAULT_HOST }
            scope.launch { connect() }
        }
        find<View>(R.id.fillBtn).setOnClickListener { v ->
            // 默认完整（fitCenter）：保持相机 4:3 的比例，放大到高度吃满整屏——比例永不改。
            // 点一下切成铺满（centerCrop）：填满屏幕但裁掉画面上下/左右。
            val toFit = preview.scaleType != ImageView.ScaleType.FIT_CENTER
            preview.scaleType =
                if (toFit) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            (v as TextView).text = if (toFit) "完整" else "铺满"
            layoutStageOverlays()
            log(if (toFit) "画面切完整（按相机比例，两侧留黑）" else "画面切铺满（裁切填满，比例不再等于相机）")
        }

        log("G9 Remote v${BuildConfig.VERSION_NAME} 启动，目标 ${client.host}")
        // 顶栏是浮层、高度由内容量出来，所以下面这些东西得等它量完再对位
        topBar.post {
            syncBelowTopBar()
            layoutStageOverlays()
        }
        loops()
        scope.launch { connect() }
    }

    override fun onDestroy() {
        previewJob?.cancel()
        previewJob = null
        client.stopLiveView()
        // 退出必须把相机会话放掉：不发 stopstream，相机就一直占着会话，
        // 之后每条命令都回 err_busy/err_reject，直到它断电（PanaControl 实测）。
        // 这里必须阻塞 —— 进程随后就被回收，launch 出去的协程来不及跑。
        runCatching { client.releaseSessionBlocking() }
        scope.cancel()
        super.onDestroy()
    }

    private fun <T : View> find(id: Int): T = findViewById(id)

    private fun canOperate() = screen.phase == Phase.READY

    // ---------------------------------------------------------------- 单一出口

    private fun update(
        phase: Phase = screen.phase,
        flash: String = "",
        flashError: Boolean = false,
        maskTitle: String = "",
        maskHint: String = "",
        cam: G9Client.CamState? = screen.cam,
        shots: Int = screen.shots
    ) {
        // 用 copy 而不是重建：fps / iso / shutter / aperture 由各自的更新点负责，
        // 这里只改状态机相关的字段，避免"每次 emit 就把曝光信息清成 —"（曾漏掉 aperture 的坑）
        screen = screen.copy(
            phase = phase,
            flash = flash,
            flashError = flashError,
            maskTitle = maskTitle,
            maskHint = maskHint,
            cam = cam,
            shots = shots
        )
        if (flash.isNotEmpty()) showFlash(flash, flashError)
        render()
    }

    // ================================================== 面板开合
    // 一个地方管"有没有面板开着"和"全关掉"，避免各处 toggle 逻辑走岔
    private fun panelsOpen(): Boolean =
        (::gearPanel.isInitialized && gearPanel.visibility == View.VISIBLE) ||
            (::diagPanel.isInitialized && diagPanel.visibility == View.VISIBLE)

    private fun closePanels() {
        moreOpen = false
        if (::gearPanel.isInitialized) gearPanel.visibility = View.GONE
        if (::diagPanel.isInitialized) diagPanel.visibility = View.GONE
        if (::fpsChip.isInitialized) fpsChip.visibility = View.GONE
        if (::cardChip.isInitialized) cardChip.visibility = View.GONE
    }

    /**
     * 返回键先关面板，没有再退出。
     * 之前没接管，面板开着按返回直接把 App 退了——用户的原话是"版面没法返回"。
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (panelsOpen()) {
            closePanels()
            return
        }
        super.onBackPressed()
    }

    private fun render() {
        val s = screen
        val cam = s.cam
        val active = cam?.recActive == true

        // 录像档 ⇄ 拍照档，参数面板的"更多"页就该换内容（视频编码 vs 照片画幅）。
        // 拨盘一动相机自己改 cammode，这里跟着重建一次，不用用户手动刷新
        val recNow = cam?.mode == "rec"
        if (recNow != gearRecMode) {
            gearRecMode = recNow
            if (moreOpen) runOnUiThread { scope.launch { buildGear() } }
        }

        // ---- 取景：红框 + REC 秒数，只认相机自己报的数
        recFrame.visibility = if (active) View.VISIBLE else View.GONE
        recTag.visibility = if (active) View.VISIBLE else View.GONE
        if (active) recTime.text = hms(cam!!.progressTime)

        // ---- 顶栏：只看不摸
        val (dotColor, linkLabel) = when (s.phase) {
            Phase.OFFLINE -> R.color.text_tertiary to "未连接"
            Phase.CONNECTING -> R.color.warn to "连接中"
            Phase.READY -> R.color.accent to "已连接"
            Phase.SHOOTING -> R.color.accent to "拍摄中"
            Phase.TRANSFERRING -> R.color.warn to "传输中"
        }
        linkDot.setTextColor(getColor(dotColor))
        linkText.text = linkLabel

        // 顶栏那格「档位」= P/A/S/M。相机不给读（recmode 只写不读），只能从行为推断：
        // 快门在自动变 → A；光圈在自动变 → S；两个都在变 → P；两个都纹丝不动 → M。
        // cammode（拍照/录像）在这台机身上恒为 rec，是个坏字段，只进日志不上界面。
        if (cam?.mode != lastCamMode) {
            lastCamMode = cam?.mode
            log("机身 cammode = ${cam?.mode ?: "?"}（仅供排查，不上界面）")
        }
        updateModeGuess(s.shutter, s.aperture)

        isoValue.text = s.iso.ifEmpty { "—" }
        shutterValue.text = s.shutter.ifEmpty { "—" }
        apertureValue.text = s.aperture.ifEmpty { "—" }

        val lowBatt = cam != null && cam.batt.substringBefore('/').toIntOrNull() == 0
        battValue.text = cam?.batt?.ifEmpty { "—" } ?: "—"
        battValue.setTextColor(getColor(if (lowBatt) R.color.warn else R.color.text_primary))

        // 剩余：原来靠 cammode 判断"该报张数还是该报时长"，但 cammode 在这台机身上恒为 rec，
        // 于是永远显示视频时长、拍照时看不到张数。两个都报，不猜模式。
        val shots = cam?.remain.orEmpty()
        val vid = cam?.videoRemain.orEmpty()
        remainValue.text = when {
            shots.isNotEmpty() && vid.isNotEmpty() -> "$shots 张 · ${hms(vid)}"
            shots.isNotEmpty() -> "$shots 张"
            vid.isNotEmpty() -> hms(vid)
            else -> "—"
        }

        // ---- 次要读数（只在 ⚙ 展开时可见）
        fpsChip.text = if (s.fps > 0) "${s.fps} fps" else "-- fps"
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

        // ---- 底栏：什么能用、什么不能用，一律用透明度明说
        val ready = s.phase == Phase.READY
        shutterBtn.alpha = if (ready) 1f else 0.3f
        afBtn.alpha = if (ready) 1f else 0.3f
        // 录像中不开相册：进 play 会把录像断掉
        galleryBtn.alpha = if (ready && !recording && !active) 1f else 0.3f

        // 录像键一键两态：接好了就能点（在录时点它 = 停）。图标与底色跟着状态走，
        // 扫一眼就知道现在按下去是「开始」还是「停止」。
        val recActiveNow = recording || active
        val recEnabled = ready
        recBtn.alpha = if (recEnabled) 1f else 0.25f
        recBtn.isEnabled = recEnabled
        recBtn.setBackgroundResource(if (recActiveNow) R.drawable.bg_circle else R.drawable.bg_circle_red)
        recBtn.setImageResource(if (recActiveNow) R.drawable.ic_stop else R.drawable.ic_rec)
        recBtn.contentDescription = if (recActiveNow) "停止录像" else "开始录像"

        // ---- 遮罩：异常才盖，且必须说"怎么办"
        val derived = when {
            s.phase == Phase.OFFLINE ->
                "未连接" to "确认手机连的是相机热点（G9-xxxxx），再点右上角 ⚙ → 连接"
            s.phase == Phase.CONNECTING ->
                "连接中" to "首次连上时相机会在机身上问你确认，按一下相机上的确认键"
            ready && cam == null ->
                "相机没回状态" to "再等两秒；一直这样，点右上角 ⚙ 重新连接"
            ready && cam?.mode == "play" ->
                "相机在 PLAY" to "播放模式下没有图传、也不能录。按机身回放键退出，或半按快门；远程改不了这个模式"
            else -> null
        }
        val title = s.maskTitle.ifEmpty { derived?.first ?: "" }
        val hint = if (s.maskTitle.isNotEmpty()) s.maskHint else (derived?.second ?: "")
        if (title.isNotEmpty()) {
            mask.visibility = View.VISIBLE
            maskTitle.text = title
            maskHint.text = hint
            maskDetail.text = ""
        } else {
            mask.visibility = View.GONE
        }
    }

    /** 一次性回执：成功 3 秒、报错 5 秒，自己淡出，绝不常驻 */
    private fun showFlash(text: String, error: Boolean) {
        flashJob?.cancel()
        flashBar.text = text
        flashBar.setTextColor(getColor(if (error) R.color.warn else R.color.text_primary))
        // ⚙ 面板展开时把回执压到屏幕最下沿：原来那位置会正好盖住白平衡那行 chip
        flashBar.translationY = if (moreOpen) dp(132).toFloat() else 0f
        flashBar.visibility = View.VISIBLE
        flashJob = scope.launch {
            delay(if (error) 5000 else 3000)
            flashBar.visibility = View.GONE
        }
    }

    private fun notice(title: String, text: String) {
        noticeTitle.text = title
        noticeText.text = text
        noticeBar.visibility = View.VISIBLE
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
        // 让 REC 秒数跟机身屏幕对得上。拍摄/传输期间（非 READY）不打扰相机。
        scope.launch {
            while (isActive) {
                delay(if (recording) 800L else 3000L)
                if (screen.phase != Phase.READY) continue
                val cam = runCatching { client.readState() }.getOrNull() ?: continue

                // 相机在别处停了录像：上一拍还在报进度、这一拍没了，而本机没点停止。
                // 原因相机只通过 GENA 事件说（G9 未测），这里不猜原因，只如实说"在别处停了"。
                // 但**自己刚停的 5 秒内不算数**：轮询可能在本机复位 lastRecActive 之前又读到一次
                // recActive=true，下一拍回落就误判成"别处停的"（实测必现）。
                val justSelfStopped = System.currentTimeMillis() - selfStoppedAt < 5000
                if (lastRecActive && !cam.recActive && !recording && !justSelfStopped) {
                    notice("录像已结束", "不是在这台手机上停的：机身按键、卡满、卡太慢或过热都可能。到机身上确认一下。")
                }
                lastRecActive = cam.recActive

                if (recording) {
                    if (cam.recActive) {
                        recMiss = 0
                        Log.i("G9Remote", "rec tick t=${cam.progressTime}")
                        screen = screen.copy(cam = cam, maskTitle = "", maskHint = "")
                        render()
                    } else {
                        recMiss++
                        if (recMiss >= 3) {
                            log("⚠ 已发录像命令，但 progress_time 连三次为 0——相机没在录")
                            recording = false
                            recMiss = 0
                            update(
                                Phase.READY,
                                cam = cam,
                                flash = "命令发了但相机没在录 · 机身拨盘要在录像档，切好再点一次",
                                flashError = true
                            )
                        } else {
                            screen = screen.copy(cam = cam, maskTitle = "", maskHint = "")
                            render()
                        }
                    }
                } else {
                    screen = screen.copy(cam = cam, maskTitle = "", maskHint = "")
                    render()
                }
            }
        }
        // 曝光读数：机身拨盘、镜头环随时会动，靠它跟上。平时 5 秒一轮，
        // **录像中放慢到 10 秒**——别和 800ms 的状态轮询叠在一起挤相机 HTTP 栈。
        scope.launch {
            while (isActive) {
                // delay 放在**读之后**：周期 = 读耗时(实测 104ms) + 等待，才和"几秒一刷"的直觉一致
                if (screen.phase == Phase.READY) runCatching { readExposure() }
                // 平时 1s（实测三项一轮只要 ~112ms，周期≈1.1s，拨盘一动就跟着变）；
                // 录像中 2s——录像时相机在写卡，读太密会互相拖
                delay(if (recording) 2_000L else 1_000L)
            }
        }
        // 图传看门狗：READY 却一帧没有就重启，但两次踢流必须间隔 ≥8 秒——
        // 协议实测：3 秒内发第二次 startstream 回 err_busy，并把会话一起拖死。
        // **录像中一律不踢流**：踢流可能把正在录的一起停掉。宁可短暂没画面。
        scope.launch {
            while (isActive) {
                delay(3000)
                if (galleryFlow) continue          // 相册流程里别抢流：play 和图传互斥
                if (recording || screen.cam?.recActive == true) continue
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
        update(Phase.CONNECTING, maskTitle = "连接中", maskHint = "首次连上时相机会在机身上问你确认，按一下相机上的确认键")
        if (!client.handshake { log(it) }) {
            update(
                Phase.OFFLINE,
                maskTitle = "未连接",
                maskHint = "确认手机连的是相机热点（G9-xxxxx），再点右上角 ⚙ → 连接",
                cam = null
            )
            return
        }
        var cam = runCatching { client.readState() }.getOrNull()
        update(Phase.CONNECTING, maskTitle = "连接中", maskHint = "进入拍摄模式…", cam = cam)
        client.ensureRecMode { log(it) }
        client.ensureJpegQuality { log(it) }
        // 图传档位：相机自己会停在 qvga(320×240)，不设就一直是糊的（实测）
        client.ensureLiveViewSize { log(it) }
        cam = runCatching { client.readState() }.getOrNull()
        readExposure()
        // 档位直读：curmenu 的 recmode 项带当前值（v1.12.12 实测）。
        // 走 cam.cgi，不碰 50001 文件端口，所以**不会**像读 EXIF 那样把推流打断。
        runCatching { readCurMenuMode() }
        startPreview()
        update(Phase.READY, flash = "已就绪", cam = cam)
    }

    /**
     * 读一次曝光参数填顶栏（ISO / 快门 / 光圈）。
     *
     * 回包是**属性式**不是标签式（2026-12-21 探底实证，G9 fw3.00）：
     *   `<settingvalue iso="1600"/>` / `shtrspeed="1792/256"` / `focal="1024/256"`
     * 按 `<iso>1600</iso>` 解析永远拿不到。
     *
     * 相机上报的是 APEX 1/256 编码，显示前用 [Apex] 换算：
     *   `shtrspeed="1792/256"` → `1/125`；`focal="1024/256"` → `f/4.0`
     * 换算不出来（B 门、表外值）就**原样显示原始编码**，不猜。
     *
     * 三项**串行**读——相机 HTTP 栈经不起并发；实测三项一轮 104–112ms（2026-12-21 计时）。
     */
    private suspend fun readExposure() {
        val t0 = System.currentTimeMillis()
        val isoRaw = runCatching { client.getSetting("iso") }.getOrNull().orEmpty()
        val shRaw = runCatching { client.getSetting("shtrspeed") }.getOrNull().orEmpty()
        val apRaw = runCatching { client.getSetting("focal") }.getOrNull().orEmpty()
        val iso = attrField(isoRaw, "iso", "value")
        val sh = attrField(shRaw, "shtrspeed", "value")
        val ap = attrField(apRaw, "focal", "value")
        // 档位台账的**唯一**写入点：读到的就是相机真有的。不写相机、不猜表。
        var learned = false
        if (iso.isNotEmpty() && gearStore.learn("iso", iso)) learned = true
        if (sh.isNotEmpty() && gearStore.learn("shtrspeed", sh)) learned = true
        // 白平衡只在面板开着时顺带学一次：不给常驻轮询多加一条请求
        if (moreOpen) {
            val wbNow = attrField(runCatching { client.getSetting("whitebalance") }.getOrNull().orEmpty(), "whitebalance", "value")
            if (wbNow.isNotEmpty()) {
                gearValues["whitebalance"] = wbNow
                if (gearStore.learn("whitebalance", wbNow)) learned = true
            }
        }
        // 面板开着时新学到档位，就把这一行补上（节流，别每 1.1 秒闪一次）
        if (learned) maybeRebuildGear()
        if (iso.isEmpty() || sh.isEmpty() || ap.isEmpty()) {
            log("曝光读取：iso=<${isoRaw.take(80)}> sh=<${shRaw.take(80)}> focal=<${apRaw.take(80)}>")
        }
        val newIso = if (iso.isEmpty()) screen.iso else if (iso == "auto") "AUTO" else iso.uppercase()
        val newSh = if (sh.isEmpty()) screen.shutter else Apex.shutter(sh).ifEmpty { sh }
        val newAp = if (ap.isEmpty()) screen.aperture else Apex.aperture(ap).ifEmpty { ap }
        // 只在**真的变了**时打一条：用来验收"机身拨盘动了，App 几秒内跟上"，不刷屏
        if (newIso != screen.iso || newSh != screen.shutter || newAp != screen.aperture) {
            Log.i("G9Remote", "曝光变化 iso=$newIso 快门=$newSh 光圈=$newAp（本轮 ${System.currentTimeMillis() - t0}ms）")
        }
        // 慢轮告警：三项本该 <1s，超过 1.2s 说明相机被别的事占着（写卡/出图/会话卡），
        // 这时再压间隔没有意义——先让人看见，别让"跟随不灵"变成哑巴 bug
        val cost = System.currentTimeMillis() - t0
        if (cost > 1200) Log.w("G9Remote", "曝光读取偏慢 ${cost}ms，相机可能正忙")
        screen = screen.copy(iso = newIso, shutter = newSh, aperture = newAp)
        // curmenu 回包 37 KB，别跟着 1.1 秒的曝光轮询每轮拉；3 秒一次足够跟住机身拨盘
        val now = System.currentTimeMillis()
        if (now - lastCurMenuMs > 3000) {
            lastCurMenuMs = now
            runCatching { readCurMenuMode() }
        }
        render()
    }

    /** 从 `<settingvalue key="值">` 这种属性式回包里取值 */
    private fun attrField(xml: String, vararg keys: String): String {
        for (k in keys) {
            val m = Regex("$k=\"([^\"]*)\"").find(xml)
            if (m != null) return m.groupValues[1]
        }
        return ""
    }

    // ================================================== 档位面板（v1.10.0）
    // 需求（用户 2026-12-21）：ISO / 快门 / 白平衡都能点改，EV 只读灰字。
    // 铁律三条：
    //   ① 合法值只从相机 allmenu 取（[G9Client.settingValues]），不在代码里写死；
    //   ② 写只代表"相机收下了"，界面一律显示**回读**值；
    //   ③ 相机吸附或被拒，就明说"相机选了 X 不是 Y"，不假装写成功。

    private lateinit var gearRows: LinearLayout
    private var gearBusy = false

    // ================================================== 档位推断（P/A/S/M）
    // 相机没有"读当前曝光模式"的接口：recmode 只能写（getsetting → err_critical），
    // cammode 只报拍照/录像而且这台机身上恒为 rec。所以只能看行为：
    //   快门自己在变  → 快门是自动的 → A（光圈优先）
    //   光圈自己在变  → 光圈是自动的 → S（快门优先）
    //   两个都在变    → P
    //   两个都不动    → M
    // 窗口 = 最近 12 次轮询（约 12 秒）。刚启动 5 秒内不下结论，显示「—」。
    private val modeWin = ArrayDeque<Pair<String, String>>()
    /** 从"谁在自动变"推出来的档位。只能推出 A / S / P —— 推不出 M（静止场景下 A 也会一动不动）。 */
    private var modeFromBehavior = ""
    /** 照片 EXIF 的 ExposureProgram 换算出来的档位。这是相机自己写的真值，只是滞后到"最近一次拍摄"。 */
    private var modeFromExif = ""
    /**
     * `getinfo&type=curmenu` 里 `menu_item_id_recmode` 的 value 换算出来的档位。
     * **这是实时真值**：只读 cam.cgi、不碰文件端口、不断流、不用拍照（v1.12.12 实测）。
     */
    private var modeFromCurMenu = ""
    /** curmenu 的整份当前值快照（recmode/sensitivity/whitebalance/quality… 45 项），留给面板高亮用 */
    private var curMenu: Map<String, String> = emptyMap()
    private var lastCurMenuMs = 0L
    private var modeProbing = false

    private fun updateModeGuess(shutter: String, aperture: String) {
        if (!::modeGuessValue.isInitialized) return
        val unusable = shutter.isEmpty() || aperture.isEmpty() ||
            shutter == "—" || aperture == "—" || recording || screen.cam?.recActive == true
        if (unusable) {
            modeWin.clear()
            modeFromBehavior = ""
            showMode()
            return
        }
        modeWin.addLast(shutter to aperture)
        while (modeWin.size > 12) modeWin.removeFirst()
        if (modeWin.size >= 5) {
            // 用户自己在 App 里改快门/光圈也会造成"变化"，所以写入成功时清窗口（见 applyGear）
            val shVar = modeWin.map { it.first }.toSet().size > 1
            val apVar = modeWin.map { it.second }.toSet().size > 1
            // 只认"某一项自己在变"这一种硬信号。两个都不变时**不下结论**：
            // M 档本身就不变，但 A 档在静物 + 恒定灯光下也不变 —— 这条路推不出 M。
            val guess = when {
                shVar && apVar -> "P"
                shVar -> "A"
                apVar -> "S"
                else -> ""
            }
            if (guess.isNotEmpty() && guess != modeFromBehavior) {
                modeFromBehavior = guess
                log("档位观察 → $guess（快门${if (shVar) "在变" else "固定"} / 光圈${if (apVar) "在变" else "固定"}）")
            }
        }
        showMode()
    }

    /** 显示优先级：主动探测（刚测过，最可信）> curmenu 直读（实时真值）> 拍摄 EXIF（真值但滞后）> 行为观察 > 「—」 */
    private fun showMode() {
        if (!::modeGuessValue.isInitialized) return
        val shown = when {
            modeProbing -> "…"
            modeFromCurMenu.isNotEmpty() -> modeFromCurMenu
            modeFromExif.isNotEmpty() -> modeFromExif
            modeFromBehavior.isNotEmpty() -> modeFromBehavior
            else -> ""
        }
        modeGuessValue.text = shown.ifEmpty { "—" }
        modeGuessValue.setTextColor(
            getColor(if (shown.isEmpty()) R.color.text_tertiary else R.color.text_primary)
        )
    }

    /** recmode 的 value → 顶栏那个字母。不认识的档（新固件加档）就留空，宁可不显示也不猜。 */
    private fun modeLetter(v: String): String = when (v.trim().lowercase()) {
        "program_ae" -> "P"
        "aperture_ae" -> "A"
        "shutter_ae" -> "S"
        "manual_exposure" -> "M"
        "ia" -> "iA"
        "creative_movie" -> "V"
        "creative_ctrl" -> "C"
        "c1" -> "C1"
        "c2" -> "C2"
        "c3" -> "C3"
        else -> ""
    }

    /**
     * 从 `getinfo&type=curmenu` 读**实时档位**。
     *
     * 之前判定"recmode 只写不读"是查错了地方：`getsetting&type=recmode` 确实 err_critical，
     * 但 curmenu 的父 item 直接带 `value="manual_exposure"`（= M）。
     * 顺带把整份当前值快照存进 [curMenu]，以后面板高亮当前值不用再一遍遍 getsetting。
     */
    private suspend fun readCurMenuMode(): Boolean {
        val m = runCatching { client.readCurMenu() }.getOrNull() ?: return false
        curMenu = m
        val raw = m["menu_item_id_recmode"].orEmpty()
        val letter = modeLetter(raw)
        if (letter.isNotEmpty()) {
            if (letter != modeFromCurMenu) log("档位 curmenu → $letter（recmode=$raw）")
            modeFromCurMenu = letter
        }
        showMode()
        return letter.isNotEmpty()
    }

    /**
     * 从**最近一张照片的 EXIF** 读档位。这是相机自己写进文件的 ExposureProgram：
     * 1 = 手动(M)、2 = 程序(P)、3 = 光圈优先(A)、4 = 快门优先(S)。
     *
     * 为什么不用它做实时：EXIF 只在按过快门之后才有，是"最近一次拍摄时"的档位。
     * 但它比任何推断都硬 —— 相机没给读接口，这是唯一一条能拿到真值的路。
     * 只取文件头 256 KB（EXIF 的 APP1 段在最前面），不为了一字节档位去拉 6 MB 原片。
     */
    private suspend fun readModeFromLatestPhoto() {
        val page = runCatching { client.browse(200) }.getOrNull() ?: return
        // 列表是按拍摄先后升序给的，第一项是最旧的（实测第一条是 115-1600，最新那张在末尾）。
        // 所以按标题里的「目录号-序号」取最大，而不是取 firstOrNull。
        fun key(t: String): Int {
            val dir = t.substringBefore('-').toIntOrNull() ?: 0
            val num = t.substringAfter('-', "0").substringBefore('.').toIntOrNull() ?: 0
            return dir * 100000 + num
        }
        val item = page.items
            .filter { it.originalUrl?.endsWith(".JPG", true) == true }
            .maxByOrNull { key(it.title) } ?: return
        val head = runCatching { client.fetchHead(item.originalUrl!!) }.getOrNull() ?: return
        val ep = runCatching {
            ExifInterface(java.io.ByteArrayInputStream(head))
                .getAttributeInt(ExifInterface.TAG_EXPOSURE_PROGRAM, -1)
        }.getOrNull() ?: -1
        val m = when (ep) {
            1 -> "M"
            2 -> "P"
            3 -> "A"
            4 -> "S"
            else -> ""
        }
        if (m.isEmpty()) return
        if (m != modeFromExif) {
            modeFromExif = m
            log("档位 EXIF（${item.title}）→ $m（ExposureProgram=$ep）")
        }
        showMode()
    }

    /**
     * 主动测档位（长按「更多参数」键）。
     *
     * 相机不给读模式，但**快门可不可控**是硬判据，能直接试出来：
     *   M 档：写相邻一档 → 回读就是新值，而且光圈不动
     *   S 档：写相邻一档 → 回读是新值，但相机会动光圈保曝光
     *   A / P 档：快门由相机算 → 写进去被忽略，回读仍是原值
     * 全程只碰快门一个参数，探完立刻写回原值；录像中 / 正在写参数时拒绝执行。
     * A 与 P 分不开（光圈 fnumber 读不出也写不进），这种情况如实报「A 或 P」。
     */
    private fun probeMode() {
        if (modeProbing) return
        if (gearBusy || recording || screen.cam?.recActive == true) {
            update(flash = "正在录制/写入，先别测档位", flashError = true)
            return
        }
        scope.launch {
            modeProbing = true
            showMode()
            try {
                val curSh = attrField(
                    runCatching { client.getSetting("shtrspeed") }.getOrNull().orEmpty(),
                    "shtrspeed", "value"
                )
                if (curSh.isEmpty()) {
                    update(flash = "测档位：读不到快门，放弃", flashError = true)
                    return@launch
                }
                val opts = gearOptions("shtrspeed").map { it.second }
                val idx = opts.indexOf(curSh)
                val alt = opts.getOrNull(idx + 1) ?: opts.firstOrNull { it != curSh }
                if (alt == null) {
                    update(flash = "测档位：快门只有一档，没法测", flashError = true)
                    return@launch
                }
                val apBefore = attrField(
                    runCatching { client.getSetting("focal") }.getOrNull().orEmpty(), "focal", "value"
                )
                runCatching { client.setSetting("shtrspeed", alt) }
                delay(500)
                val afterSh = attrField(
                    runCatching { client.getSetting("shtrspeed") }.getOrNull().orEmpty(),
                    "shtrspeed", "value"
                )
                val apAfter = attrField(
                    runCatching { client.getSetting("focal") }.getOrNull().orEmpty(), "focal", "value"
                )
                // 不管测出什么，先把快门写回原值
                runCatching { client.setSetting("shtrspeed", curSh) }
                delay(500)
                val back = attrField(
                    runCatching { client.getSetting("shtrspeed") }.getOrNull().orEmpty(),
                    "shtrspeed", "value"
                )
                val moved = afterSh == alt
                val verdict = when {
                    moved && apAfter.isNotEmpty() && apBefore.isNotEmpty() && apAfter != apBefore -> "S"
                    moved -> "M"
                    else -> ""
                }
                log(
                    "测档位：写 ${Apex.shutter(alt)} → 回读 ${Apex.shutter(afterSh)}" +
                        "｜光圈 $apBefore→$apAfter｜写回 ${Apex.shutter(back)}"
                )
                if (verdict.isNotEmpty()) {
                    // 探测只是 curmenu 之外的另一条旁证；写进同一个槽位，让下一次 curmenu 自动校准
                    modeFromCurMenu = verdict
                    update(flash = "档位 = $verdict（快门可控）")
                } else {
                    // 快门写不动 = 相机在自动算快门 → A 或 P。光圈是不是也在自动，靠行为观察补
                    update(flash = "快门由相机自动 → A 或 P${if (modeFromBehavior.isNotEmpty()) "（观察：$modeFromBehavior）" else ""}")
                }
                if (back.isNotEmpty() && back != curSh) {
                    update(flash = "注意：快门没写回原值，现在停在 ${Apex.shutter(back)}", flashError = true)
                }
                refreshGearValues()
            } finally {
                modeProbing = false
                showMode()
            }
        }
    }

    /** 当前行的值（全部是回读值），键 = cmd_type */
    private val gearValues = HashMap<String, String>()
    /** 只读项：EV（相机不接受写入） */
    private var gearEv = ""
    /** 0 = 常用页，1 = 更多页。不做纵向滚动：横滑条和外层竖向滚动会抢手势 */
    private var gearPage = 0

    /**
     * 常用页：拍摄时最常动的四项。
     * **对焦（focusmode）故意不放**：G9 的对焦模式由机身拨杆压着，`setsetting` 回 ok 但回读
     * 仍是原值（实测写 afc → 读回 afs），放上来就是一颗按了没反应的键。
     */
    private val gearPage0 = listOf("iso", "shtrspeed", "whitebalance", "lightmetering")
    /**
     * 更多页（拍照档）。
     * **驱动（drivemode）同样不放**：单张/连拍/自拍由机身拨杆决定，远程写不动，
     * 放上来只会是一颗按了没反应的键。对焦（focusmode）同因被删。
     */
    private val gearPagePhoto = listOf("afmode", "aspectratio", "colormode", "quality")
    /**
     * 更多页（录像档）：画幅和照片格式换成视频编码两项。
     * 录像档下视频画幅由 `videoquality` 决定，`aspectratio` 在那儿基本没用；
     * 而 `quality` 是照片格式，录像时要看的显然是 `videoformat` + `videoquality`。
     */
    private val gearPageRec = listOf("afmode", "colormode", "videoformat", "videoquality")

    /** 相机当前在录像档还是拍照档，由 `getstate` 的 `cammode` 决定，不自己猜 */
    private var gearRecMode = false
    /** 上一次读到的 cammode，只在变化时打一行日志，不刷屏 */
    private var lastCamMode: String? = null

    private fun gearTypes(): List<String> =
        if (gearPage == 0) gearPage0 else if (gearRecMode) gearPageRec else gearPagePhoto

    private fun gearTitle(type: String): String = when (type) {
        "iso" -> "ISO"
        "shtrspeed" -> "快门"
        "whitebalance" -> "白平衡"
        "focusmode" -> "对焦"
        "lightmetering" -> "测光"
        "afmode" -> "AF区域"
        "drivemode" -> "驱动"
        "aspectratio" -> "画幅"
        "colormode" -> "照片风格"
        "quality" -> "画质"
        "videoformat" -> "视频格式"
        "videoquality" -> "视频画质"
        else -> type
    }

    /**
     * 协议值 → 界面文案。**这只是翻译，不是档位表**——值本身一律由相机给出，
     * 这里只负责把 `lightmetering` 的 `multi` 显示成「多点」。
     */
    private fun gearLabelOf(type: String, v: String): String = when (type) {
        "focusmode" -> when (v) {
            "afs" -> "AFS"; "aff" -> "AFF"; "afc" -> "AFC"; "mf" -> "MF"; else -> v
        }
        "lightmetering" -> when (v) {
            "multi" -> "多点"; "center" -> "中央"; "spot" -> "点测"; "highlight" -> "高光"; else -> v
        }
        "afmode" -> when (v) {
            "auto_recognize" -> "识别"; "aftracking" -> "追踪"; "225area" -> "225区"
            "custom_multi" -> "多区"; "1area" -> "1区"; "pinpoint" -> "精准"; else -> v
        }
        "drivemode" -> when (v) {
            "normal" -> "单张"; "burst_1" -> "连拍1"; "burst_2" -> "连拍2"
            "6k4k_photo" -> "6K/4K"; "focusselect" -> "对焦选择"
            "selftimer" -> "自拍"; "stopmotion_interval" -> "定格/间隔"; else -> v
        }
        "colormode" -> when (v) {
            "standard" -> "标准"; "vivid" -> "鲜艳"; "natural" -> "自然"; "bw" -> "黑白"
            "l_bw" -> "L黑白"; "l_bw_d" -> "L黑白D"; "scenery" -> "风景"; "portrait" -> "人像"
            "custom1" -> "自定义1"; "custom2" -> "自定义2"; "custom3" -> "自定义3"; "custom4" -> "自定义4"
            "cinelike_d" -> "Cine-D"; "cinelike_v" -> "Cine-V"; "hlg" -> "HLG"; "vlog_gamma" -> "V-Log"
            else -> v
        }
        "quality" -> when (v) {
            "fine" -> "精细"; "standard" -> "标准"; "raw_fine" -> "RAW+精细"
            "raw_standard" -> "RAW+标准"; "raw" -> "RAW"
            "mpo_fine" -> "MPO精细"; "mpo_standard" -> "MPO标准"; else -> v
        }
        "videoformat" -> when (v) {
            "avchd" -> "AVCHD"; "mp4" -> "MP4"; "mp4hevc" -> "MP4 HEVC"; "mov" -> "MOV"; else -> v
        }
        // 相机的编码长这样：`mov_50p_100mbps` / `avchd_60i_17mbps` / `mp4hevc_24p_72mbps_4k_10bit`。
        // 三个坑都在这一行里：
        //   ① 隔行是 `i` 不是 `p`（AVCHD 的 60i/50i）；
        //   ② 4K 档尾巴还挂着 `_4k` / `_4k_10bit`；
        //   ③ allmenu 把所有容器的档**全列在一起**，只显示帧率+码率会出现两颗一模一样的
        //      `50p 28M`（mov 一颗 mp4 一颗），用户根本分不出点哪个 → 所以必须带容器名。
        "videoquality" -> Regex("^([a-z0-9]+)_(\\d+)([pi])_(\\d+)mbps(?:_(.+))?$").find(v)
            ?.let { m ->
                val container = when (m.groupValues[1]) {
                    "mov" -> "MOV"; "mp4" -> "MP4"; "mp4hevc" -> "HEVC"
                    "avchd" -> "AVCHD"; else -> m.groupValues[1].uppercase()
                }
                val tail = m.groupValues[5].takeIf { it.isNotEmpty() }
                    ?.split("_")?.joinToString(" ") { if (it == "4k") "4K" else it }
                    ?.let { " $it" } ?: ""
                "$container ${m.groupValues[2]}${m.groupValues[3]} ${m.groupValues[4]}M$tail"
            } ?: v
        "iso" -> isoLabel(v)
        "shtrspeed" -> Apex.shutter(v).ifEmpty { v }
        "whitebalance" -> wbLabel(v)
        "aspectratio" -> v.replace(":", " : ")
        else -> v
    }

    /** allmenu 里某个 type 的原始顺序，按 type 缓存（229KB XML 不能每次重建都正则扫五遍） */
    private val menuOrderCache = HashMap<String, List<String>>()
    private suspend fun menuOrder(type: String): List<String> =
        menuOrderCache[type] ?: runCatching { client.settingValues(type) }
            .getOrElse { emptyList() }
            .also { if (it.isNotEmpty()) menuOrderCache[type] = it }

    /**
     * 某个 type 的可选值 —— **顺序必须稳定，点一颗 chip 不能让它自己换位置**。
     *
     * 乱序是怎么来的：台账对非 iso/快门 的 type 按字典序排（`1area` < `225area` < `aftracking`），
     * 所以某颗 chip 一旦被点、被 `learn()` 记进台账，它就从 allmenu 的原位跳到台账那一段，
     * 用户看到的就是"点完自己挪了"。教训：**排序规则本身在变，界面就不该按排序结果排。**
     *
     * 现在的口径：
     *  · iso / 快门 —— 只认台账（allmenu 的 iso 是全集，含 1250 这类机身根本没有的档）
     *  · 其余 —— **以 allmenu 顺序为基准**（相机自己发布的菜单顺序，天然固定），
     *    台账里 allmenu 没列到的追加末尾（学习只是补全，不改顺序）
     */
    private suspend fun gearOptions(type: String): List<Pair<String, String>> {
        val learned = gearStore.list(type)
        val ordered = LinkedHashSet<String>()
        when (type) {
            "iso", "shtrspeed" -> {
                ordered += learned
            }
            "videoquality" -> {
                // 视频画质强依赖容器：当前是 MOV 就只列 mov_* 的档，别让人去点 AVCHD 的档被拒。
                // allmenu 把四种容器的档全列在一起，不过滤的话这一行 90% 是点不动的。
                val fmt = gearValues["videoformat"].orEmpty()
                fun mine(xs: List<String>) =
                    if (fmt.isEmpty()) xs else xs.filter { it.startsWith("${fmt}_") }
                val fromMenu = mine(menuOrder(type))
                ordered += (if (fromMenu.isNotEmpty()) fromMenu else menuOrder(type))
                ordered += mine(learned)
            }
            else -> {
                ordered += menuOrder(type)
                ordered += learned
            }
        }
        gearValues[type]?.takeIf { it.isNotEmpty() }?.let { ordered += it }
        return ordered.map { gearLabelOf(type, it) to it }
    }

    /** 已提示过的快门外表外编码，避免每次重建面板都刷同一句日志 */
    private var unknownShutterNote = ""

    /** 档位台账：只装相机真报回来的值，空着就空着，不拿编出来的表凑数 */
    private val gearStore by lazy { GearStore(this) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 台账学到新档位时补面板；节流 800ms，避免拨盘时每秒重搭一次视图 */
    private var gearRebuildAt = 0L
    private fun maybeRebuildGear() {
        if (!moreOpen) return
        val now = System.currentTimeMillis()
        if (now - gearRebuildAt < 800) return
        gearRebuildAt = now
        runOnUiThread { scope.launch { buildGear() } }
    }

    /** 展开 ⚙ 时调用：先量当前值，再搭面板 */
    private fun openGear() {
        scope.launch {
            if (screen.phase == Phase.READY) refreshGearValues()
            buildGear()
        }
    }

    private suspend fun refreshGearValues() {
        // 先对齐模式：更多页的内容取决于相机在录像档还是拍照档
        gearRecMode = screen.cam?.mode == "rec"
        // 只读**当前页**的项：两页各 5 项，一起读就是每秒 10 个请求，拨盘时太重
        for (t in gearTypes()) {
            val v = attrField(runCatching { client.getSetting(t) }.getOrNull().orEmpty(), t, "value")
            if (v.isNotEmpty()) {
                gearValues[t] = v
                // 读到的就是相机真有的：进台账
                gearStore.learn(t, v)
            }
        }
        gearEv = attrField(runCatching { client.getSetting("exposure") }.getOrNull().orEmpty(), "exposure", "value")
    }

    private suspend fun buildGear() {
        if (!::gearRows.isInitialized) return
        // 重建前记住各行横滑位置：拨盘时这行每秒都在补档，不记位置的话视图会一直跳回最左，看着就是"乱"
        val keepScroll = gearScrollPositions()
        gearRows.removeAllViews()
        val ready = screen.phase == Phase.READY
        val locked = gearBusy || !ready || recording || screen.cam?.recActive == true

        for (type in gearTypes()) {
            val all = gearOptions(type)
            val opts = if (type == "shtrspeed") {
                // 快门表外编码（目前只见到 16384/256 一种，含义未确认，可能是 T 门标志）
                // 不往界面上甩原始码，免得看着像乱码；原始值仍在台账里
                all.filter { Apex.shutter(it.second).isNotEmpty() }.also {
                    if (it.size != all.size && unknownShutterNote != type) {
                        unknownShutterNote = type
                        log("快门：档位行已跳过表外编码（含义未确认）")
                    }
                }
            } else {
                all
            }
            addGearRow(gearTitle(type), opts, gearValues[type].orEmpty(), type, locked)
        }
        restoreGearScroll(keepScroll)
        renderGearChrome()
    }

    /** 状态行 + 分页按钮：每次重建都跟着刷新，因为面板高度变了 */
    private fun renderGearChrome() {
        gearPageBtn.text = if (gearPage == 0) "更多参数 ▸" else "‹ 常用参数"
        val st = screen.cam
        val parts = ArrayList<String>()
        Apex.ev(gearEv).ifEmpty { gearEv }.takeIf { it.isNotEmpty() }?.let { parts += "EV $it（只读）" }
        st?.let { c ->
            if (c.remain.isNotEmpty()) parts += "${c.remain} 张"
            if (c.videoRemain.isNotEmpty()) parts += "视频 ${hms(c.videoRemain)}"
            val sd = when (c.sd) {
                "write_enable" -> "SD 可写"
                "write_protect" -> "SD 写保护"
                "no_card" -> "无卡"
                else -> c.sd.ifEmpty { "" }
            }
            if (sd.isNotEmpty()) parts += sd
            c.temperature.takeIf { it.isNotEmpty() }?.let { parts += "温度 " + if (it == "low") "低" else it }
            c.firmware.takeIf { it.isNotEmpty() }?.let { parts += it }
        }
        gearState.text = if (parts.isEmpty()) "状态未知" else parts.joinToString("  ·  ")
    }

    /** 按 cmdType 收集各行横向滚动位置 */
    private fun gearScrollPositions(): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (i in 0 until gearRows.childCount) {
            val row = gearRows.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until row.childCount) {
                val hsv = row.getChildAt(j) as? HorizontalScrollView ?: continue
                val t = hsv.tag as? String ?: continue
                out[t] = hsv.scrollX
            }
        }
        return out
    }

    private fun restoreGearScroll(saved: Map<String, Int>) {
        if (saved.isEmpty()) return
        for (i in 0 until gearRows.childCount) {
            val row = gearRows.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until row.childCount) {
                val hsv = row.getChildAt(j) as? HorizontalScrollView ?: continue
                val t = hsv.tag as? String ?: continue
                saved[t]?.let { hsv.scrollTo(it, 0) }
            }
        }
    }

    private fun addGearRow(
        title: String,
        options: List<Pair<String, String>>,
        currentWrite: String,
        cmdType: String,
        locked: Boolean
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 宽度必须跟着面板走（MATCH_PARENT），不能写死 760dp：
            // 写死的那版比面板内部可用宽度还宽，尾端整截溢出面板被裁掉，
            // 而且 HorizontalScrollView 的 weight=1 在"比父容器还宽"的行里不生效，
            // 表现就是"最后几颗 chip 永远露半截、还未必滚得出来"。
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(8) }
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(getColor(R.color.text_secondary))
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(30))
        })
        if (options.isEmpty()) {
            row.addView(TextView(this).apply {
                text = when {
                    screen.phase != Phase.READY -> "未连接"
                    // 不拿编出来的表凑数：没学到就说没学到，并告诉人怎么让它学
                    else -> "还没学到——拨一下机身拨盘，读到的每一档都会记下来"
                }
                setTextColor(getColor(R.color.text_tertiary))
                textSize = 12f
            })
            gearRows.addView(row)
            return
        }
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, write) in options) {
            val on = write == currentWrite
            strip.addView(TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                minHeight = dp(30)
                setTextColor(getColor(if (on) R.color.accent else R.color.text_primary))
                setBackgroundResource(if (on) R.drawable.bg_chip_on else R.drawable.bg_chip)
                alpha = if (locked && !on) 0.35f else 1f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).also { it.marginEnd = dp(6) }
                setOnClickListener {
                    if (locked) return@setOnClickListener
                    applyGear(cmdType, write, title, label)
                }
            })
        }
        // 末尾留一段空：滑到最头时最后一颗 chip 不会被容器边缘切一半
        strip.setPadding(0, 0, dp(18), 0)
        row.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // 右端渐隐：视觉上明确"这行还能往右滑"，比硬切在圆角边缘干净
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            tag = cmdType   // 重建时按这个把横滑位置放回去
            addView(strip)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        gearRows.addView(row)
    }

    /** 只读项：灰字 + 一句为什么，不装成能点 */
    private fun addGearReadonly(title: String, value: String, why: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 同 addGearRow：跟着面板宽度走，不写死
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(8) }
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(getColor(R.color.text_secondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(this).apply {
            text = (value.ifEmpty { "—" }) + "　" + why
            setTextColor(getColor(R.color.text_tertiary))
            textSize = 12f
        })
        gearRows.addView(row)
    }

    private fun isoLabel(v: String): String = when (v) {
        "auto" -> "AUTO"
        "i_iso" -> "iISO"
        else -> v
    }

    /** 白平衡显示名（纯文案，不是协议值；协议值仍是 cmd_value 原文） */
    private fun wbLabel(v: String): String = when {
        v == "auto" -> "自动"
        v == "auto_cool" -> "自动冷"
        v == "auto_warm" -> "自动暖"
        v == "daylight" -> "日光"
        v == "cloudy" -> "阴天"
        v == "shade" -> "阴影"
        v == "halogen" -> "白炽灯"
        v == "flash" -> "闪光灯"
        v.startsWith("white_set") -> "自定义" + v.removePrefix("white_set")
        v.startsWith("color_temp") -> "色温" + v.removePrefix("color_temp")
        else -> v
    }

    private fun applyGear(type: String, value: String, title: String, label: String) {
        // 我们自己改快门/光圈，会让"快门/光圈在变"这个判据失真，所以先清掉档位推断窗口
        if (type == "shtrspeed" || type == "fnumber" || type == "iso") modeWin.clear()
        scope.launch {
            gearBusy = true
            buildGear()
            val set = runCatching { client.setSetting(type, value) }.getOrNull().orEmpty()
            // 相机对 setsetting 的回包首字符就是换行，原样截取会让日志看起来像空回包。
            // 更关键的是"回 ok 但值被改"在 G9 上是常态（ISO 步进 1EV 时就近吸附），所以只认回读。
            val setTag = set.replace(Regex("\\s+"), " ").trim().take(120)
            // 写入不是立刻可见：最多读 3 轮，读到写入值就停，既不白等也不误判
            var got = ""
            for (i in 0 until 3) {
                delay(if (i == 0) 600L else 350L)
                val read = runCatching { client.getSetting(type) }.getOrNull().orEmpty()
                got = attrField(read, type, "value")
                if (got == value) break
            }
            gearBusy = false
            refreshGearValues()
            if (type == "iso" || type == "shtrspeed") readExposure() else render()
            buildGear()
            // 相机在自动档时，写入会先瞬时生效、随后被自动曝光改回去（实测快门 1/3200 三秒内跳到 1/2000，
            // ISO 1600 跳到 400）。只读一次会把这种情况误报成成功，所以守 1.5 秒再复查一次。
            delay(1500)
            val again = runCatching { client.getSetting(type) }.getOrNull().orEmpty()
            val got2 = attrField(again, type, "value")
            if (got2.isNotEmpty() && got2 != got) {
                got = got2
                refreshGearValues()
                if (type == "iso" || type == "shtrspeed") readExposure() else render()
                buildGear()
            }
            // 相机最后停留的那个值，就是它真有的那一档，记台账
            if (got.isNotEmpty()) gearStore.learn(type, got)
            log("档位 $title 写 $value → 回读 ${got.ifEmpty { "(空)" }}｜set=$setTag")
            when {
                got.isEmpty() -> update(flash = "$title：相机没回话，看日志", flashError = true)
                got != value -> update(
                    flash = "$title：相机把 $label 改成了 ${gearShow(type, got)}",
                    flashError = true
                )
                else -> update(flash = "$title → $label")
            }
        }
    }

    /** 回读值转成屏幕上的说法（相机吸附加提示时用，不能把原始编码甩给用户） */
    private fun gearShow(type: String, raw: String): String = gearLabelOf(type, raw)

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
                    // 相机切模式会把图传换一套尺寸（拍照 4:3 ↔ 录像 16:9 之类）。
                    // 尺寸一变就重贴红框与 REC，否则它们会停在上一套比例上。
                    if (bmp.width != frameW || bmp.height != frameH) {
                        frameW = bmp.width
                        frameH = bmp.height
                        log("图传尺寸 ${bmp.width}x${bmp.height}")
                        layoutStageOverlays()
                    }
                    frameCount++
                }
            },
            onError = { err ->
                runOnUiThread {
                    log("图传：$err")
                    // 录像中图传断了不是异常：录像照录，画面回来就好，不弹遮罩吓人
                    if (screen.phase == Phase.READY && !recording && screen.cam?.recActive != true) {
                        update(Phase.READY, flash = "图传中断，正在重连…", flashError = true)
                    }
                }
            }
        )
    }

    // ---------------------------------------------------------------- 快门

    private suspend fun shoot() {
        if (!canOperate()) {
            log("快门忽略：当前 ${screen.phase}")
            return
        }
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
            update(Phase.READY, flash = "快门已发 · 本机已按 $shots 次", shots = shots, cam = cam)
            // v1.15.1：**不再每拍必读 EXIF**。
            // 读 EXIF 必须先用 DLNA Browse 列目录，而 G9 一收到 Browse 就自己切 play
            //（机身显示"请稍后"），约 3 秒后才漂回 rec，这期间图传整段断掉 —— 实测日志：
            //   快门已发 → 5s 后 cammode=play → 再 3s 回 rec → 图传超时 3 秒没有帧。
            // 而档位已由 curmenu 实时直读（showMode 里优先级高于 EXIF），EXIF 只是兜底。
            // 所以只在"curmenu 一次都没读到"时才走这条重路子，正常拍摄不再打断图传。
            if (modeFromCurMenu.isEmpty() && modeFromExif.isEmpty()) {
                delay(2000)
                runCatching { readModeFromLatestPhoto() }
            }
            // 相机按下快门那一下会把推流掐断（本机侧收不到帧）。原来靠上面读 EXIF 之后那句
            // startPreview(force) 顺带恢复，现在不读 EXIF 了，这里单独补一次重拉 ——
            // 成本只有本地 UDP 重绑，不会再让相机切 play。不补的话看门狗要等 9 秒才自愈。
            startPreview(force = true)
        } else {
            log("⚠ 快门失败：${reply.take(80)}")
            update(
                Phase.READY, cam = cam,
                flash = "快门没回 ok · 机身拨盘要在拍照档",
                flashError = true
            )
        }
    }

    /**
     * AF 键 · 按下 = 半按快门（v1.15.0）。
     *
     * 口径来源：开源安卓遥控 App **MRSa/PKRemote** 的 `PanasonicAutoFocusControl`，
     * 它的 `halfPressShutter(isPressed)` 就是成对发
     * `camctrl&type=touch&value=500/500&value2=on|off` —— 按下 on、松开 off。
     * G9 实测两种都回 ok（之前我们只发过 on，从没发过 off）。
     *
     * 顺序仍然是 v1.13.3 证明过的那套：先 MF 停掉自由 AF（AFS 自由 AF 期间 touch 一律 err_reject），
     * 再 touch 移框到中心，最后切 AFS 让它按框合焦。差别只在**不再立刻切回 MF**：
     * 按住期间留在 AFS，相机持续合焦 —— 这就是"半按"的手感；松手才冻住。
     */
    private fun halfPressDown() {
        if (!canOperate()) return
        afDownAt = SystemClock.uptimeMillis()
        lastFocusAt = afDownAt
        focusJob?.cancel()
        afDownJob?.cancel()
        afUpJob?.cancel()
        afDownJob = scope.launch {
            runCatching { client.setSetting("focusmode", "mf") }
            delay(FOCUS_ARM_MS)
            val r = runCatching { client.touchHold(500, 500, true) }.getOrDefault("")
            log("半按 down -> touch on " + oneLine(r))
            // 让相机按中心框合焦；按住期间保持在 AFS 就是"半按"的观感
            runCatching { client.setSetting("focusmode", "afs") }
            update(screen.phase, flash = "半按 · 合焦中")
        }
    }

    /** AF 键 · 松开 = 半按抬起：释放触摸 AF，并按"合焦所需时间"补齐后再切 MF 冻住 */
    private fun halfPressUp() {
        if (!canOperate()) return
        val held = SystemClock.uptimeMillis() - afDownAt
        afUpJob?.cancel()
        afUpJob = scope.launch {
            val off = runCatching { client.touchHold(500, 500, false) }.getOrDefault("")
            log("半按 up -> touch off " + oneLine(off) + "（按住 ${held}ms）")
            // 快速点一下时按下流程可能还没把 AFS 切上，这里等够 ARM+SETTLE 再冻，保证真的合过焦
            val need = (FOCUS_ARM_MS + FOCUS_SETTLE_MS) - held
            if (need > 0) delay(need)
            val lr = runCatching { client.setSetting("focusmode", "mf") }.getOrNull().orEmpty()
            if (lr.contains("<result>ok</result>")) {
                log("半按松开：焦点已锁")
                update(screen.phase, flash = "焦点已锁")
            } else {
                log("半按松开切 MF 失败：" + oneLine(lr))
                update(screen.phase, flash = "锁焦失败", flashError = true)
            }
        }
    }

    // ---------------------------------------------------------------- 点画面对焦（v1.13.0）

    /**
     * 画面单击的分流，顺序不能换：
     * 1. 有面板开着 → 只收面板（v1.12.5 的退出路径）
     * 2. 点在取景画面内 → 对焦到该点
     * 3. 点在黑边 → 老行为，切界面栏（画面外本来就不是取景范围）
     */
    private fun handleStageTap(vx: Float, vy: Float) {
        if (panelsOpen()) {
            closePanels()
            return
        }
        val bmp = (preview.drawable as? BitmapDrawable)?.bitmap
        val rect = if (bmp != null) stageRect(bmp.width, bmp.height) else null
        if (rect == null || !rect.contains(vx, vy)) {
            toggleChrome()
            return
        }
        tapFocus(vx, vy, rect)
    }

    /** 把屏幕点换算成协议要的 0–1000 归一坐标，然后发对焦 */
    private fun tapFocus(vx: Float, vy: Float, rect: RectF) {
        if (!canOperate()) return
        // G9 在做一次 AF 的 1~2 秒里会拒收新的 touch（err_reject）。连点时前一下还没合完，
        // 后面全被拒，看起来就像"点了没用"。所以给一个冷却窗，让手上连点只算第一下。
        val now = SystemClock.uptimeMillis()
        if (now - lastFocusAt < FOCUS_COOLDOWN_MS) {
            log("对焦冷却中（${now - lastFocusAt}ms），忽略这次点击")
            return
        }
        lastFocusAt = now
        val nx = (((vx - rect.left) / rect.width()) * 1000f).roundToInt().coerceIn(0, 1000)
        val ny = (((vy - rect.top) / rect.height()) * 1000f).roundToInt().coerceIn(0, 1000)
        showFocusReticle(vx, vy)
        focusAndLock(nx, ny)
    }

    /**
     * 点哪锁哪（v1.13.3）—— 四步走，顺序不能换：
     * 1. 先切 MF，把相机自己的自由 AF 停掉（AFS 里它一直在找焦点，那期间 touch 必被 err_reject）；
     * 2. MF 下发 touch 移框（只移框、不合焦，正好）；
     * 3. 开 AFS，让相机按刚移好的框合一次焦；
     * 4. 等 FOCUS_SETTLE_MS 后切回 MF，把焦点冻住。
     *
     * 为什么必须第 4 步：AFS 不半按就不锁焦，相机自己的自由 AF 会在 1~2 秒内把焦点收回到
     * 它认为的主体上（实测：点完 0.6s 近处清晰 → 2.6s 又糊回远处）。协议里没有 halfpress /
     * af_lock（全部 err_param，oneshot_af 恒 err_reject），**MF 是这台机器唯一能锁住焦点的开关**。
     * 顺序也是试出来的：直接"AFS → touch → MF"时，第一次点在自由 AF 期间发 touch 连重试都被拒；
     * 换成"先 MF 停 AF 再 touch"，同一条命令一次就过。
     */
    private fun focusAndLock(nx: Int, ny: Int) {
        if (!canOperate()) return
        focusJob?.cancel()
        focusJob = scope.launch {
            // 1) 先切 MF 把相机自己的自由 AF 停掉。
            //    AFS 下相机会持续找焦点，这期间发 touch 一律回 err_reject —— 实测这就是"第一次点没反应"的真因
            //    （AFS 里连点两下都拒；MF 里同一条 touch 一次就过，零失败）。
            val m1 = runCatching { client.setSetting("focusmode", "mf") }.getOrNull().orEmpty()
            if (!m1.contains("<result>ok</result>")) log("停 AF 没回 ok：" + oneLine(m1))
            delay(FOCUS_ARM_MS)
            // 2) 移框（MF 下只移框，不合焦，正合适）
            val known = prefs.getString("touch_style", "").orEmpty()
            val first = client.touchFocusAt(nx, ny, known)
            var reply = first.first
            var used = first.second
            if (!reply.contains("<result>ok</result>")) {
                log("对焦第一次被拒（" + oneLine(reply) + "），${FOCUS_RETRY_MS}ms 后重试")
                delay(FOCUS_RETRY_MS)
                val second = client.touchFocusAt(nx, ny, known)
                reply = second.first
                used = second.second
            }
            val ok = reply.contains("<result>ok</result>")
            // 回包正文以换行开头，不压空白的话 Logcat 会在这里断行，看着像"没回包"（v1.10.0 踩过）
            val line = oneLine(reply)
            log("对焦 ($nx/$ny) " + if (used.isEmpty()) "两种写法都没回 ok -> $line" else "用 $used -> $line")
            if (!ok) {
                log("对焦被拒：$line")
                update(screen.phase, flash = "对焦没回 ok", flashError = true)
                return@launch
            }
            if (used.isNotEmpty() && known.isEmpty()) {
                prefs.edit().putString("touch_style", used).apply()
                log("对焦写法定为 $used，之后只用这一种")
            }
            // 3) 开 AFS 让它按刚移好的框合焦。框已经在位，这一步只需要合，不会再被拒。
            runCatching { client.setSetting("focusmode", "afs") }
            // 4) 等它合完再切 MF 冻住。太早切会把合焦过程打断，焦点停在中途更糟。
            delay(FOCUS_SETTLE_MS)
            val lr = runCatching { client.setSetting("focusmode", "mf") }.getOrNull().orEmpty()
            if (lr.contains("<result>ok</result>")) {
                log("锁焦 ok：MF → touch → AFS 合焦 → MF 冻住")
                update(screen.phase, flash = "焦点已锁")
            } else {
                log("锁焦失败： " + oneLine(lr))
                update(screen.phase, flash = "锁焦失败 · 按一下 AF 键恢复", flashError = true)
            }
        }
    }

    /** 把一段 XML 回包压成一行，日志里不换行 */
    private fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim().take(70)

    /** 长按 AF 键：把对焦模式还给相机（AFS），之后是普通自由 AF */
    private fun unlockFocus() {
        if (!canOperate()) return
        focusJob?.cancel()
        scope.launch {
            val r = runCatching { client.setSetting("focusmode", "afs") }.getOrNull().orEmpty()
            val ok = r.contains("<result>ok</result>")
            log("解锁对焦 -> " + oneLine(r))
            update(screen.phase, flash = if (ok) "对焦已解锁 · AFS" else "解锁失败", flashError = !ok)
        }
    }

    /**
     * 对焦框落在手指位置，缩一下就淡出。
     * 只做"点到了这里"的确认 —— 相机不回报合焦与否，App 不编"已合焦"。
     */
    private fun showFocusReticle(vx: Float, vy: Float) {
        val w = if (focusReticle.width > 0) focusReticle.width else dp(74)
        val h = if (focusReticle.height > 0) focusReticle.height else dp(74)
        focusReticle.animate().cancel()
        focusReticle.visibility = View.VISIBLE
        focusReticle.alpha = 1f
        focusReticle.x = vx - w / 2f
        focusReticle.y = vy - h / 2f
        focusReticle.scaleX = 1.25f
        focusReticle.scaleY = 1.25f
        focusReticle.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        scope.launch {
            delay(700)
            focusReticle.animate().alpha(0f).setDuration(220)
                .withEndAction { focusReticle.visibility = View.GONE }.start()
        }
    }

    // ---------------------------------------------------------------- B 门

    /**
     * B 门：`capture` 开始曝光、`capture_cancel` 结束（协议照 libgphoto2 的 lumix 驱动）。
     * 机身拨盘不在 B 档时，capture 就是普通一张，随后的 cancel 回 ok 无副作用，所以不拦。
     */
    private suspend fun startBulb() {
        if (!canOperate()) return
        val r = client.capture().trim()
        if (!r.contains("<result>ok</result>")) {
            log("⚠ B 门开始失败：${r.take(60)}")
            update(screen.phase, flash = "B 门没能开始曝光", flashError = true)
            return
        }
        bulbOn = true
        log("B 门开始：capture ok，松手结束曝光")
        update(Phase.SHOOTING, flash = "B 门曝光中 · 松手结束")
    }

    private suspend fun stopBulb() {
        val r = client.captureCancel().trim()
        bulbOn = false
        val ok = r.contains("<result>ok</result>")
        log("B 门结束：capture_cancel -> ${r.take(40)}")
        val cam = runCatching { client.readState() }.getOrNull()
        update(
            Phase.READY,
            flash = if (ok) "B 门已结束 · 写卡可能要几秒" else "B 门结束没回 ok",
            flashError = !ok,
            cam = cam
        )
    }

    // ---------------------------------------------------------------- 录像（开 / 停分开）

    /** 开始录像。pylumix 的做法：每次录制前强制切 rec，裸发 video_recstart 在 play 位会被冷处理 */
    private fun startRecording() {
        if (!canOperate() || recording) return
        if (screen.cam?.recActive == true) {
            log("录像忽略：相机已在录")
            return
        }
        scope.launch {
            if (!client.ensureRecMode { log(it) }) log("⚠ 进 rec 模式失败，仍尝试发录像命令")
            val r = client.recStart().trim()
            val ok = r.contains("<result>ok</result>")
            log("录像开始 -> ${r.take(50)}")
            if (!ok) {
                // 被拒的声音就一句"重来"就够了：这是可恢复的瞬时错误，不该拿遮罩把画面全盖住。
                // 原始回包只进日志，界面上不甩 XML。
                log("⚠ 录像命令被拒：${r.take(80)}")
                update(
                    screen.phase, cam = screen.cam,
                    maskTitle = "",
                    flash = if (r.contains("err_busy"))
                        "相机正忙 · 多半在写卡或机身刚被操作，等两秒再点"
                    else "相机没接录像命令 · 到机身确认拨盘在录像档",
                    flashError = true
                )
                return@launch
            }
            recording = true
            recMiss = 0
            noticeBar.visibility = View.GONE   // 下次开录，上一条结束提示自动作废
            render()
            delay(1200)  // 相机起录后要一点时间才出 progress_time，别立刻判失败
            val cam = runCatching { client.readState() }.getOrNull()
            if (cam?.recActive == true) {
                lastRecActive = true
                update(Phase.READY, cam = cam)
            } else {
                // 别急着判死：交给状态轮询连判三次（相机起录偶尔要 1.5s 以上）
                update(Phase.READY, cam = cam)
            }
        }
    }

    /** 停止录像。只从按钮进来，且按钮只认真实触摸 */
    private fun stopRecording() {
        if (!canOperate()) return
        selfStoppedAt = System.currentTimeMillis()   // 刚自己停的：5 秒内不判"别处停的"
        scope.launch {
            val r = client.recStop().trim()
            val ok = r.contains("<result>ok</result>")
            recording = false
            recMiss = 0
            lastRecActive = false
            log("录像停止 -> ${r.take(50)}")
            render()
            delay(1500)  // 相机收尾要一会儿，立刻读会读到上一段的 progress_time
            val cam = runCatching { client.readState() }.getOrNull()
            lastRecActive = cam?.recActive == true
            if (!ok) {
                update(Phase.READY, flash = "停止没回 ok：${r.take(40)}", flashError = true, cam = cam)
            } else if (cam?.recActive == true) {
                update(
                    Phase.READY, cam = cam,
                    flash = "停了但相机还在录 ${hms(cam.progressTime)} · 到机身上按一次停止",
                    flashError = true
                )
            } else {
                update(Phase.READY, flash = "录像已停止", cam = cam)
            }
        }
    }

    // ---------------------------------------------------------------- 相册

    /**
     * 进相册：这是**另一件事**，不是监看的一部分。
     *
     * 顺序照协议来：停流 → playmode（卡上文件只能在 play 看，开着卡就没有图传）
     * → 交给 [GalleryActivity] 去列表/勾选/下载；返回时 [onResume] 切回 rec 续推流。
     */
    private fun openGallery() {
        if (!canOperate()) return
        if (recording || screen.cam?.recActive == true) {
            log("相册忽略：正在录像（进 play 会把录像断掉）")
            update(screen.phase, flash = "录像中不能开相册，先停录", flashError = true)
            return
        }
        scope.launch {
            update(Phase.TRANSFERRING, maskTitle = "正在切到播放模式", maskHint = "卡上的文件只能在播放模式下列出来；这会停掉图传")
            galleryFlow = true          // 先按住看门狗，再停流，否则它 3 秒内就把流拉回来
            previewJob?.cancel()
            previewJob = null
            client.stopLiveView()
            delay(400)
            if (!client.ensurePlayMode { log(it) }) {
                galleryFlow = false
                // 三种失败要分开说，不然用户只知道"没进去"却不知道是不是该断电
                val err = client.lastModeErr
                val (t, h) = when {
                    err.contains("err_reject") || err.contains("err_busy") ->
                        "相机拒绝了这次切换" to "相机会话没释放掉（常见于 App 被强杀过）。把相机电源拨 OFF 等 10 秒再开，然后 ⚙ → 连接"
                    err.isEmpty() ->
                        "相机回应了，但模式没变" to "再点一次相册；连续三次不成就重启相机"
                    else ->
                        "相机没进 PLAY" to "相机回的是 $err。重启相机后再试"
                }
                update(Phase.READY, cam = null, maskTitle = t, maskHint = h)
                resumeLive()
                return@launch
            }
            startActivity(Intent(this@MainActivity, GalleryActivity::class.java))
            resumeAfterGallery = true
        }
    }

    private suspend fun resumeLive() {
        if (!client.ensureRecMode { log(it) }) log("⚠ 回 rec 失败，图传可能起不来")
        startPreview()
    }

    override fun onResume() {
        super.onResume()
        if (resumeAfterGallery) {
            resumeAfterGallery = false
            scope.launch {
                // 相册可能自己又漂回 rec，也可能仍在写卡，等一拍再切，避免 err_busy 拖死会话
                delay(600)
                if (!client.ensureRecMode { log(it) }) log("⚠ 回 rec 失败，图传可能起不来")
                val cam = runCatching { client.readState() }.getOrNull()
                startPreview(force = true)
                galleryFlow = false          // rec 已到位、流已重新开，这时才放开看门狗
                update(Phase.READY, flash = "已回到取景", cam = cam)
            }
        }
    }

    // ---------------------------------------------------------------- 界面栏

    /**
     * 收起 / 展开界面栏。
     *
     * 画面本身不吃布局高度（preview 是 match_parent 铺满整屏），所以这里只管两件事：
     * 让顶栏往上滑出去、底栏往下滑出去，透明度归零后设 GONE（GONE 是为了别挡住画面的点击）。
     * 录像红框与左上 REC 不在其中——那是取景的一部分，任何时候都得看见。
     */
    private fun toggleChrome() {
        chromeOn = !chromeOn
        val dur = 190L
        slide(topBar, up = true, dur = dur)
        slide(dock, up = false, dur = dur)
        // 右侧操作列跟着底栏一起让位：画面要能整块空出来
        slide(actionColumn, up = false, dur = dur)
        // REC 标签跟着顶栏一起让位，不然录像时顶栏一展开就把秒数压住了
        recTag.animate()
            .translationY(if (chromeOn) topBar.height.toFloat() else 0f)
            .setDuration(dur).start()

        if (!chromeOn) {
            // 收起时把 ⚙ 面板一起收了，更多一次点击才干净。
            // moreOpen 必须跟着复位，否则再展开后第一次点 ⚙ 只是把 true 翻成 false，看着像"点了没反应"
            diagPanel.visibility = View.GONE
            fpsChip.visibility = View.GONE
            cardChip.visibility = View.GONE
            moreOpen = false
        }
        log(if (chromeOn) "展开界面栏" else "收起界面栏（单击画面恢复）")
    }

    /** 把一条栏往上 / 往下滑出去再滑回来，透明度同步 */
    private fun slide(v: View, up: Boolean, dur: Long) {
        if (chromeOn) {
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).translationY(0f).setDuration(dur).start()
        } else {
            val dist = if (up) -v.height.toFloat() else v.height.toFloat()
            v.animate().alpha(0f).translationY(dist).setDuration(dur)
                .withEndAction {
                    if (!chromeOn) {
                        v.visibility = View.GONE
                        v.translationY = 0f // 复位，下次展开不从屏幕外飞入
                    }
                }.start()
        }
    }

    // ---------------------------------------------------------------- 画面内定位

    /**
     * 画面在屏幕上实际占的矩形（考虑 scaleType）。
     *
     * preview 铺满整屏，但图传是 4:3，屏幕上左右必然留黑。红框和 REC 必须贴着**画面**，
     * 不是贴屏幕边——否则录像时红框会跑到黑边上，看着像整个屏幕都在录。
     */
    private fun stageRect(imgW: Int, imgH: Int): RectF? {
        val vw = stage.width
        val vh = stage.height
        if (vw == 0 || vh == 0 || imgW <= 0 || imgH <= 0) return null
        val r = imgW.toFloat() / imgH
        val vr = vw.toFloat() / vh
        var w = vw.toFloat()
        var h = vh.toFloat()
        if (preview.scaleType == ImageView.ScaleType.FIT_CENTER) {
            if (vr > r) w = vh * r else h = vw / r
        } else {
            if (vr > r) h = vw / r else w = vh * r
        }
        val l = (vw - w) / 2f
        val t = (vh - h) / 2f
        return RectF(l, t, l + w, t + h)
    }

    /** 红框与 REC 贴到画面矩形上；尺寸或比例一变就要重贴 */
    private fun layoutStageOverlays() {
        val bmp = (preview.drawable as? BitmapDrawable)?.bitmap ?: return
        val rect = stageRect(bmp.width, bmp.height) ?: return
        val d = resources.displayMetrics.density

        (recFrame.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = rect.width().toInt()
            lp.height = rect.height().toInt()
            lp.gravity = Gravity.CENTER
            lp.setMargins(0, 0, 0, 0)
            recFrame.layoutParams = lp
        }

        (recTag.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.TOP or Gravity.START
            lp.setMargins(
                (rect.left + 14 * d).toInt(),
                (rect.top + 14 * d).toInt(),
                0, 0
            )
            recTag.layoutParams = lp
        }
        // 顶栏展开时把 REC 让到顶栏下面，收起时回到画面左上——位移交给 translationY，
        // 直接改 margin 会跳一下，跟着栏一起滑才顺眼
        recTag.translationY = if (chromeOn) topBar.height.toFloat() else 0f
    }

    /**
     * 提示条与 ⚙ 面板要落在顶栏下沿之外。
     * 顶栏是浮层、高度由内容决定，所以只能等它量完之后再把下面这些东西推开。
     */
    private fun syncBelowTopBar() {
        val h = topBar.height
        if (h <= 0) return
        listOf(noticeBar, diagPanel).forEach { v ->
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = h + 8
                v.layoutParams = lp
            }
        }
    }

    // ---------------------------------------------------------------- 杂项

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

    /**
     * **只读探底**：把 allmenu 里出现过的 `cmd_type` 各读一次，判断这台机身真正能读出值的项。
     *
     * 为什么需要它：allmenu 是"菜单项枚举"，相机永远列全集，不代表这台机身能读能写
     * ——实测 allmenu 的 iso 列表里赫然有 1250，而写 1250 会被吸附到 1600。
     * 想知道哪些项真能上界面，只能一个个读一次。
     *
     * **只读不写**：全程没有 `setsetting`，不会动用户的相机设置。
     * 触发方式是长按 ⚙（藏在开发者手势里，不占界面）。
     */
    private val probeTypes = listOf(
        "iso", "shtrspeed", "focal", "fnumber", "lens", "exposure",
        "whitebalance", "lightmetering", "focusmode", "afmode", "drivemode",
        "colormode", "creativectrl", "filter_setting", "pictsize", "pictsize_burstspeed",
        "quality", "aspectratio", "4kcrop", "flash", "peaking", "touch_type",
        "liveviewsize", "recmode", "videoformat", "videoquality", "prerec",
        "bracket", "bracket_exposure_sequence", "bracket_exposure_shoot_type",
        "bracket_exposure_step", "bracket_focal_shoot_num",
        "bracket_focus_sequence", "bracket_focus_shoot_num", "bracket_focus_step",
        "hrs_is_mode", "hrs_pictsize", "hrs_quality", "hrs_simul_rec", "hrs_wait_time"
    )

    private var probeRunning = false

    private fun probeGearTypes() {
        if (probeRunning) {
            showFlash("探底还在跑，等它跑完", true)
            return
        }
        if (screen.phase != Phase.READY) {
            showFlash("先连上相机再探底", true)
            return
        }
        probeRunning = true
        scope.launch {
            log("探底开始：${probeTypes.size} 项，只读不写")
            showFlash("探底中… ${probeTypes.size} 项，约 20 秒", false)
            val res = runCatching { client.probeReadable(probeTypes) }.getOrElse { emptyList() }
            var readable = 0
            var rejected = 0
            for ((type, raw) in res) {
                val one = raw.replace(Regex("\\s+"), " ").trim()
                val value = attrField(one, type, "value")
                val verdict = when {
                    one.startsWith("ERR:") -> "TIMEOUT ${one.take(40)}"
                    one.contains("<result>ok</result>") && value.isNotEmpty() -> {
                        readable++
                        "OK value=$value"
                    }
                    one.contains("<result>ok</result>") -> {
                        readable++
                        "OK value=(空) len=${one.length}"
                    }
                    else -> {
                        rejected++
                        "REJ ${one.take(60)}"
                    }
                }
                Log.i("G9Remote", "PROBE $type :: $verdict")
                log("探底 $type → $verdict")
            }
            val tail = "探底完成：可读 $readable / ${res.size}，被拒 $rejected（完整结果看 logcat PROBE 行）"
            Log.i("G9Remote", "PROBE-DONE $tail")
            log(tail)
            showFlash(tail, false)
            probeRunning = false
        }
    }

    private fun immersive() {
        // 注意：不要用 window.insetsController —— 它内部是 mDecor.getWindowInsetsController()，
        // mDecor 还没建好时会直接 NPE（MIUI/Android 14 上实测必崩）。
        // window.decorView 的 getter 会自己 installDecor()，是安全的入口。
        val dv = window.decorView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dv.windowInsetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            dv.systemUiVisibility =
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

        /** 一次 AF 大约 1~2s，但只挡"手抖连点"这一层，所以取 500ms */
        private const val FOCUS_COOLDOWN_MS = 500L

        /** touch 之后等这么久再切 MF 冻焦点。太短会打断合焦过程，焦点停在中途更糟 */
        private const val FOCUS_SETTLE_MS = 900L

        /** 切回 AFS 之后等这么久再发 touch。切模式不是瞬时的，发早了还是旧模式在收命令 */
        private const val FOCUS_ARM_MS = 300L

        /** 第一次 touch 被 err_reject 时，隔这么久重试一次 */
        private const val FOCUS_RETRY_MS = 450L
    }
}
