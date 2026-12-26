package com.pighoush.g9remote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.util.TypedValue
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
import android.widget.SeekBar
import android.widget.Switch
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
    /**
     * 锁屏（v1.17.0）：当单监视器用。
     * 锁上之后界面栏全部收走、画面上的点击一律不理，唯一可触摸的是右下角那颗锁图标，
     * 而且要长按 0.8s 才解锁 —— 短按只抖一下，防止擦拭/搬动屏幕时把锁定解开。
     */
    private var screenLocked = false
    /** 上一次解锁的时刻。锁/解锁现在共用同一颗键，理论上不会再"重派发"，
     *  但保留这个时间戳可以挡住极少见的连点时序（解锁瞬间又锁上）。 */
    private var unlockedAt = 0L
    /** 锁定键下拉手势：按下点、是否在拖动 */
    private var lockDownY = 0f
    private var lockDragging = false
    /** v1.18.5：⚙ 与锁键的对齐偏移（translation，不是 layout 位置）。
     *  锁键的竖直拖动手势要在这个基线上叠加，所以必须存下来。 */
    private var moreBaseTy = 0f
    private var moreBaseTx = 0f
    private var lockBaseTy = 0f
    private var lockBaseTx = 0f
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
    private lateinit var lockHint: ImageView
    private lateinit var lockTrack: View
    private lateinit var lockTarget: ImageView
    private lateinit var moreBtnView: View
    // v1.18.21：MF 档「AF」键的状态（focusmode 只能读，拨杆是物理的）
    private lateinit var mfAfBtn: TextView
    // v1.18.22：MF 工具列（AF / 峰值；v1.18.24 删掉原「收放大」键），整列显隐与落位跟 AF 键同一套规则
    private lateinit var mfTools: android.widget.LinearLayout
    private lateinit var mfPeakBtn: TextView
    private lateinit var mfResetBtn: TextView
    private var focusModeRaw = ""
    private var lastFocusModeMs = 0L
    private var mfAfBusy = false
    /** 峰值当前档位：off / low / high（官方那颗 PEAK 键就是这三档循环） */
    private var peakingLevel = "off"    /** 滑块在槽里的可走行程（px）：槽高 − 上下内边距 − 滑块高，layout 后算一次 */
    private var lockTravel = 0f

    /** 上一次发 touch 对焦的时间（uptimeMillis）。G9 合完一次 AF 前会拒收新命令，用它做冷却 */
    private var lastFocusAt = 0L

    /** 上一次打过的右侧列几何串。layout 回调很密，只有几何真变了才写日志（免得刷屏） */
    private var lastGeoLog = ""
    /** 上一次套用的缩放系数：内容（字号/内边距/描边）只在 k 变了时重建一次 */
    private var lastCornerK = -1f
    /** 右侧整块（参数键 + 三颗圆键 + 锁槽）当前是否应该露出来；null = 还没算过 */
    private var lastKeysShown: Boolean? = null
    private var lastSlotShown: Boolean? = null
    /** 上一次布局真正用的缩放系数（可能被屏高压低）与"是否被压低" */
    private var appliedScale: Float? = null
    private var appliedLimited = false
    /** 实测高度超出可用带时的"反算系数"（只降不升，用户改缩放时清掉） */
    private var fitScaleOverride: Float? = null
    /** v1.18.16：本机实际能用的最大 k（滑条上限）+ 上次量到的可用带与列高"固定余量"，用来反算它 */
    private var usableMaxK = MAX_SCALE
    private var lastBandTop = 0f
    private var lastBandBottom = 0f
    private var lastH = 0
    private var lastColExtra = 0f
    /** 相机是否已就绪（Phase.READY）；参数键/锁槽/三颗键只在就绪后才许出现 */
    private var camReady = false
    /** v1.18.20：取景常亮开关（默认开）。生效条件 = 本开关 && camReady，
     *  断开/只剩遮罩时不常亮，省电；也解决 CrystalSky 自己睡了叫不醒的老问题 */
    private var keepAwakeOn = true
    /** 上一次真正落到 window 上的常亮状态，只在翻转时打一条日志，别刷屏 */
    private var lastKeepAwakeApplied: Boolean? = null
    /** 五件套一起淡入淡出的时长（ms）——一个常数，三棵子树共用，不许各自写数 */
    private val CHROME_FADE_MS = 160L

    /** 当前这一轮"点哪锁哪"的协程。连点时取消上一轮，避免两次锁焦互相踩 */
    private var focusJob: Job? = null

    /** 机身是否正处于 AF/AE 锁（= 半按状态）。锁着时再点要先解锁，退出 App 也要解开 */
    private var afAeLatched = false


    /** 对焦框的收尾计时（锁焦成功后 400ms 淡出 / 兜底 4s 超时），同一时刻只留一个 */
    private var reticleJob: Job? = null

    /** 锁焦成功的轻震动。拿不到就静默跳过（有的机器没马达） */
    private val vibrator: Vibrator? by lazy {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(VIBRATOR_SERVICE) as Vibrator
        }.getOrNull()
    }

    /** 点画面对焦用命中的协议写法（touch / touchaf），一次装机定案后固化 */
    private val prefs by lazy { getSharedPreferences("g9remote", MODE_PRIVATE) }
    private lateinit var topBar: View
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
    /** App 设置面板（v1.18.11，顶栏齿轮）：界面缩放滑条 + 连接诊断入口 */
    private lateinit var settingsPanel: View
    private lateinit var settingsBtn: View
    private lateinit var settingsClose: View
    private lateinit var scaleSeek: SeekBar
    private lateinit var scaleValue: TextView
    private lateinit var scaleMaxLabel: TextView
    private lateinit var scaleAuto: View
    /** v1.18.20：设置面板里的「取景时常亮」开关 */
    private lateinit var keepAwakeSwitch: Switch
    private lateinit var diagEntry: View
    private lateinit var settingsVer: TextView
    /** v1.18.17：设置面板底部那行开源地址（可点，跳到仓库） */
    private lateinit var repoLink: TextView
    /** 拍摄参数面板（点 ⚙）。和 [diagPanel]（长按 ⚙）互斥显示 */
    private lateinit var gearPanel: View
    private lateinit var gearState: TextView
    private lateinit var gearPageBtn: TextView
    private lateinit var hostField: EditText
    private lateinit var shutterBtn: View
    private lateinit var recBtn: ImageView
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
        // v1.18.20：常亮不再在 onCreate 无条件打开——那样"没连接、只剩遮罩"时也一直亮屏。
        // 现在唯一入口是 applyKeepAwake()，条件 = 开关（默认开）&& camReady。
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
        lockHint = find(R.id.lockHint)
        lockTrack = find(R.id.lockTrack)
        lockTarget = find(R.id.lockTarget)
        moreBtnView = find(R.id.moreBtn)
        // v1.18.21：MF 档 AF 键。单击 = 让机身合一次焦（camcmd&value=oneshot_af，官方同款）
        mfAfBtn = find(R.id.mfAfBtn)
        mfAfBtn.setOnClickListener { mfFireOnce() }
        // v1.18.24：MF 工具列只剩 AF 与峰值两颗（原「收放大」随点屏不再弹放大窗一并删掉）
        mfTools = find(R.id.mfTools)
        mfPeakBtn = find(R.id.mfPeakBtn)
        mfPeakBtn.setOnClickListener { cyclePeaking() }
        mfResetBtn = find(R.id.mfResetBtn)
        mfResetBtn.setOnClickListener { mfResetFocus() }
        // 峰值档位先按上次这台上设过的显示，连上相机进 MF 时再按回读值纠正
        peakingLevel = prefs.getString("peaking_level", "off").orEmpty()
        settingsPanel = find(R.id.settingsPanel)
        settingsBtn = find(R.id.settingsBtn)
        settingsClose = find(R.id.settingsClose)
        scaleSeek = find(R.id.scaleSeek)
        scaleValue = find(R.id.scaleValue)
        scaleMaxLabel = find(R.id.scaleMaxLabel)
        scaleAuto = find(R.id.scaleAuto)
        // v1.18.20：取景常亮开关。默认开——CrystalSky 那种"自己睡了、keyevent 叫不醒"的坑代价太大
        keepAwakeSwitch = find(R.id.keepAwakeSwitch)
        keepAwakeOn = prefs.getBoolean("keep_awake", true)
        keepAwakeSwitch.isChecked = keepAwakeOn
        keepAwakeSwitch.setOnCheckedChangeListener { _, on ->
            keepAwakeOn = on
            prefs.edit().putBoolean("keep_awake", on).apply()
            applyKeepAwake()
        syncMfTools()
            log("屏幕常亮：" + if (on) "开（仅取景时生效）" else "关")
        }
        diagEntry = find(R.id.diagEntry)
        settingsVer = find(R.id.settingsVer)
        // v1.18.17：设置面板底部加一行「开源地址 + 作者」，地址可点，跳到 GitHub 仓库
        repoLink = find(R.id.repoLink)
        repoLink.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)))
            }.onFailure { log("打不开浏览器：${it.message}") }
        }
        // v1.18.5：⚙ 与锁槽对齐到右侧操作列的同一条中轴、上下各 gap，两处关于列中心对称。
        // 用根布局的 layout 变化触发（操作列是 center_vertical，随屏幕高度变；4:3 与手机比例差别很大）。
        (lockTrack.parent as? View)?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            alignCornerButtons()
        }
        topBar = find(R.id.topBar)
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
        // 长按状态行 = 验证 ISO 白名单（会短暂改 ISO，最后一档写回原值）。排障用，不是日常动作。
        // 只读的档位打印仍在 captureIsoTable()（长按 ⚙ 的"更多参数"页不会触发它，需要时临时改调用即可）。
        gearState.setOnLongClickListener {
            verifyIsoWrites()
            true
        }
        gearPageBtn = find(R.id.gearPageBtn)
        gearRows = find(R.id.gearRows)
        hostField = find(R.id.hostField)
        shutterBtn = find(R.id.shutterBtn)
        recBtn = find(R.id.recBtn)
        galleryBtn = find(R.id.galleryBtn)
        actionColumn = find(R.id.actionColumn)
        logPanel = find(R.id.logPanel)
        logView = find(R.id.logView)

        focusReticle = find(R.id.focusReticle)

        // 画面手势（v1.13.0）：单击 = 对焦到该点，双击 = 收起/展开界面栏。
        // v1.18.24：界面栏改为常驻——点画面 = 对焦、点黑边 = 无动作、双击 = 无动作，
        // 想收起来只有一条路：右下角那颗滑槽锁屏（setLocked 里收栏，解锁再放回来）。
        // 面板开着时单击仍然只收面板（v1.12.5 定的退出路径）。
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            // 必须是 onSingleTapConfirmed 而不是 onSingleTapUp：
            // 后者第一下抬手就触发，双击时会先打一次对焦再切栏（两个动作一起发生）
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (screenLocked) return true
                handleStageTap(e.x, e.y)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                // v1.18.24：双击不再切换界面栏显隐（用户口径：界面栏常驻，要收起来就滑右下角那颗滑槽锁屏）。
                // 但仍然吃掉事件——否则双击会穿透成一次对焦。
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
        // 底栏的 AF 键在 v1.16.1 删除：点画面对焦（focusAndLock）已经是
        // MF → touch 移框 → AFS 合焦 → MF 冻住，和"半按后松手锁住"结果一致，
        // 单独一个 AF 键反而多一条要维护的路径。
        galleryBtn.setOnClickListener { openGallery() }
        noticeOk.setOnClickListener { noticeBar.visibility = View.GONE }

        // 锁屏（v1.17.0 → v1.18.6）：**一条常驻的竖向滑槽，滑块从槽顶滑到槽底才切换**。
        // 槽底那颗图标就是"滑过去会变成什么"：未锁时是锁图标（滑下去=锁上），已锁时是解锁图标（滑下去=解开）。
        // 触摸监听挂在整条槽上（不只是滑块那颗圆），监看屏上手粗也压得住；滑块跟手走，不跟手就没法判断滑了多远。
        lockTrack.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lockDownY = e.rawY
                    lockDragging = true
                    lockHint.animate().scaleX(1.08f).scaleY(1.08f).setDuration(110).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (lockDragging) {
                        val dy = (e.rawY - lockDownY).coerceIn(0f, lockTravel)
                        lockHint.translationY = dy
                        // 越靠近槽底，目标图标越亮：让人知道"再滑一点就成了"
                        lockTarget.alpha = 0.3f + 0.7f * (if (lockTravel > 0f) dy / lockTravel else 0f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dy = if (lockDragging) e.rawY - lockDownY else 0f
                    val fired = lockDragging && e.actionMasked == MotionEvent.ACTION_UP &&
                        dy >= dp(SLIDE_TOGGLE_DP) && lockTravel > 0f
                    lockDragging = false
                    lockHint.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                    lockTarget.animate().alpha(0.3f).setDuration(160).start()
                    if (fired) {
                        log(if (screenLocked) "锁屏：滑块到底 → 解锁" else "锁屏：滑块到底 → 锁定")
                        // 先让它滑到底（视觉上"划到底才生效"），再复原并换图标
                        lockHint.animate().translationY(lockTravel).setDuration(110).withEndAction {
                            setLocked(!screenLocked)
                            lockHint.translationY = 0f
                        }.start()
                    } else {
                        if (e.actionMasked == MotionEvent.ACTION_UP) {
                            buzz(10L, 60)
                            if (!screenLocked) showFlash("按住锁块往下滑到底：锁定", false)
                        }
                        lockHint.animate().translationY(0f).setDuration(160).start()
                    }
                    true
                }
                else -> false
            }
        }

        // 点「参数」= 拍摄参数面板（改相机）。这个键只干这一件事——
        // v1.18.11 起"长按打开诊断"取消：长按在监看屏上判不准，诊断属于 App 的事，挪进设置面板。
        find<View>(R.id.moreBtn).setOnClickListener {
            val open = !moreOpen
            moreOpen = open
            gearPanel.visibility = if (open) View.VISIBLE else View.GONE
            diagPanel.visibility = View.GONE
            settingsPanel.visibility = View.GONE
            fpsChip.visibility = if (open) View.VISIBLE else View.GONE
            cardChip.visibility = if (open) View.VISIBLE else View.GONE
            syncMaskText()
            if (open) openGear()
        }

        // 顶栏齿轮 = App 设置（界面缩放 / 连接诊断）。和"参数"彻底分开：
        // 参数改的是相机，这里改的是这个 App 自己怎么看、怎么连。
        settingsBtn.setOnClickListener {
            val open = settingsPanel.visibility != View.VISIBLE
            if (open) {
                closePanels()
                syncScaleUi()
                settingsPanel.visibility = View.VISIBLE
            } else {
                settingsPanel.visibility = View.GONE
            }
            syncMaskText()
        }
        settingsClose.setOnClickListener {
            settingsPanel.visibility = View.GONE
            syncMaskText()
        }
        diagEntry.setOnClickListener {
            settingsPanel.visibility = View.GONE
            diagPanel.visibility = View.VISIBLE
            syncMaskText()
        }
        // 界面缩放滑条：80%~140%，步进 5%。拖动即时生效（只改右侧那组按钮的 dp），松手落盘。
        // 不用"小/中/大"几档按钮：监看屏上手忙时按不准，也看不出按到了哪一档。
        scaleSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val k = progressToScale(p)
                prefs.edit().putFloat("ui_scale", k).apply()
                fitScaleOverride = null          // 用户重新选过系数，旧的"反算压低值"作废
                alignCornerButtons()
                // 尺寸这一轮可能只是排了队，等下一轮 layout 算完再按"实际生效值"回写文案
                scaleValue.post { syncScaleUi() }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val k = progressToScale(sb?.progress ?: 0)
                log("界面缩放：×" + String.format(Locale.US, "%.2f", k) + "（手动）")
            }
        })
        scaleAuto.setOnClickListener {
            prefs.edit().remove("ui_scale").apply()
            fitScaleOverride = null
            syncScaleUi()
            alignCornerButtons()
            log("界面缩放：恢复自动（" + String.format(Locale.US, "×%.2f", autoScale()) + "）")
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
            gearCentered.clear()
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
        // 半按锁要解掉：锁着退出，相机停机时还挂着 AF/AE 锁，下次连上画面偏黑/焦点不动
        if (afAeLatched) {
            runCatching { client.afAeLockOffBlocking() }
            afAeLatched = false
        }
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
            (::settingsPanel.isInitialized && settingsPanel.visibility == View.VISIBLE) ||
            (::diagPanel.isInitialized && diagPanel.visibility == View.VISIBLE)

    private fun closePanels() {
        moreOpen = false
        if (::gearPanel.isInitialized) gearPanel.visibility = View.GONE
        if (::settingsPanel.isInitialized) settingsPanel.visibility = View.GONE
        if (::diagPanel.isInitialized) diagPanel.visibility = View.GONE
        if (::fpsChip.isInitialized) fpsChip.visibility = View.GONE
        if (::cardChip.isInitialized) cardChip.visibility = View.GONE
        syncMaskText()
    }

    /**
     * 未连接遮罩上的说明文字：有面板开着时先藏起来（v1.18.20）。
     *
     * 遮罩挪到面板下层后，面板那块是半透明深色底，「未连接」几行字会透上来显脏。
     * 只藏文字、整块深色底照留——该挡取景面的还挡着，只是不往面板上透影。
     */
    private fun syncMaskText() {
        if (!::maskTitle.isInitialized) return
        val v = if (panelsOpen()) View.INVISIBLE else View.VISIBLE
        maskTitle.visibility = v
        maskHint.visibility = v
        maskDetail.visibility = v
    }

    /**
     * 返回键先解锁、再关面板，最后才退出。
     * 锁定态下返回键必须被吃掉：当监视器时面板/顶部都看不见了，
     * 一次误触退到桌面等于监视中断。
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (screenLocked) {
            showFlash("已锁定：把右下角的锁往下滑到底解锁", false)
            return
        }
        if (panelsOpen()) {
            closePanels()
            return
        }
        super.onBackPressed()
    }

    /**
     * 锁屏开关（v1.17.0 / 手势 v1.18.5）。
     * 锁上 = 收起顶栏与右侧操作列、藏掉 ⚙、关掉所有面板、画面上的点击全部不理；
     * 右下角那颗常驻的锁图标留在原地（锁定时更亮），**按住往下滑**才切换（锁定与解锁同一个动作）。
     * 相机侧照常图传/录像，锁定只是本地 UI 层的事，不发任何 cam.cgi。
     */
    private fun setLocked(on: Boolean) {
        if (screenLocked == on) return
        screenLocked = on
        // 槽底那颗图标 = "滑下去会变成的状态"；滑块自己 = "现在是什么状态"
        lockTarget.setImageResource(if (on) R.drawable.ic_unlock else R.drawable.ic_lock)
        lockHint.setImageResource(if (on) R.drawable.ic_lock else R.drawable.ic_unlock)
        lockTarget.alpha = 0.3f
        // 这颗槽常驻，永远可拖：锁定时滑块实一点（1.0），平时 0.85 不抢画面
        lockHint.animate().alpha(if (on) 1f else 0.85f).setDuration(180).start()
        lockHint.scaleX = 1f
        lockHint.scaleY = 1f
        lockHint.translationY = 0f   // 滑块永远回槽顶（槽本身的位置由 alignCornerButtons 管）
        if (on) {
            closePanels()
            hideFocusReticle()
            if (chromeOn) toggleChrome()   // 顶栏 + 右侧列一起收走
            syncMoreBtn()                   // ⚙ 不在顶栏里了，得自己藏
            buzz(16L, 90)
            log("锁屏：已锁定（把滑块往下滑到底解锁）")
        } else {
            unlockedAt = SystemClock.uptimeMillis()
            if (!chromeOn) toggleChrome()
            syncMoreBtn()
            buzz(16L, 90)
            log("锁屏：已解锁")
        }
    }

    /**
     * **⚙ 与锁键的对齐（v1.18.5）**。
     *
     * 用户原话：「大疆 CrystalSky 按钮跟锁定按钮太靠近边缘，触控不方便」「设置往录制按钮靠近一点，
     * 锁定按钮靠近相册按钮一点，这两个按钮位置对立」。
     * 4:3 屏（2048×1536）比手机短，顶/底边到操作列的距离很小，所以不再让它们贴屏幕边，
     * 改成**跟着操作列走**：⚙ 在录制键上方 gap、锁键在相册键下方 gap，两键同一中轴、关于列中心对称。
     *
     * 用 translation 而不是改 margin：操作列是 center_vertical，屏幕高度一变位置就变，
     * 而且锁定时操作列会 GONE —— 布局参数会失效，translation 却是相对"当前布局位置"的稳定偏移。
     */
    /**
     * 右侧操作列 + ⚙ + 锁槽的定位（v1.18.10：按屏幕比例选排法，任何比例都不互相压）
     *
     * 实测（小米 Mi 10 Pro 2340×1080，密度 2.75）：屏高 1080px、顶栏 192px、操作列 539px(196dp)、
     * 锁槽 264px(96dp)、⚙ 105px(38dp)。竖排"⚙ + 列 + 槽"要 985px，可用只有 838px ——
     * 原尺寸在 19.5:9 上根本排不下。之前一版只按"列已上移"算坐标却没真搬列，
     * 槽就被摆到假想的列底上，压住了相册键（用户实测指出）。
     *
     * 现在**只有一套排法**：一个缩放系数 k，所有尺寸 = 基准dp × k（v1.18.11）。
     * 基准就是 v1.18.6 那套：按钮 56 / gap 14 / 参数键 38 / 槽 96 / 槽内图标 38。
     * k 的来源：
     *   1) 用户在 App 设置里拖了滑条 → 用他的值（0.80~1.40）；
     *   2) 没拖过 → 按屏幕最短边自动：k = 最短边dp / 393，夹在 [1.00, 1.40]。
     *      手机（393dp）→ 1.00；4:3 监看屏（768dp）→ 1.40，按钮相对屏幕不再显小。
     * 兜底：算出来的"参数键 + 列 + 槽"若超出可用带，k 等比压到刚好放得下（这样
     * 极高窄屏上按钮会自己变小，不用再维护一套"紧凑档"常量）。
     *
     * 注意：改变控件尺寸会触发下一轮 layout，这一轮只改尺寸就 return，位移留到下一轮算，
     * 否则拿到的列高/槽高还是旧值（上一版压相册键就是这个坑）。
     */
    private fun alignCornerButtons() {
        if (!::actionColumn.isInitialized || !::lockTrack.isInitialized) return
        val root = lockTrack.parent as? View ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        if (moreBtnView.height == 0 || lockTrack.height == 0 || topBar.height == 0) return   // 还没量过
        // 可用带的上沿取 topBar 的"内容底"，不是整个 View 底：顶栏那 26dp paddingBottom 是
        // 渐变遮罩的留白（无人使用），算进来等于白白少掉 26dp，缩放上限被压得很低（v1.18.14）。
        val bandTop = (topBar.height - topBar.paddingBottom + dp(4)).toFloat()
        val bandBottom = (h - dp(LOCK_BOTTOM_DP)).toFloat()
        val band = bandBottom - bandTop
        val density = resources.displayMetrics.density

        // 基准整组高（dp）：参数键 38 + gap 14 + 列(56*3+14*2) + gap 14 + 槽 96 = 358dp
        val BASE_STACK_DP = 358f
        // 整组高用"逐个取整后相加"来算：理论 dp 放得下、五个部件各自 roundToInt 完会多出十几 px，
        // 多出来的那点会让整组顶到顶栏下沿，拍照键就被挤离屏中（v1.18.13 踩到，小米上偏 28px）。
        fun stackPxOf(kk: Float): Int {
            fun p(baseDp: Float): Int = (baseDp * kk * density).roundToInt()
            val gap = p(CORNER_GAP_DP.toFloat())
            return p(38f) + gap + (p(56f) * 3 + gap * 2) + gap + p(SLOT_H_DP.toFloat())
        }
        var k = fitScaleOverride ?: effectiveScale()
        var limited = stackPxOf(k) > band
        if (limited) {
            // 每次降 0.5%，直到"含取整"的整组真能塞进可用带
            while (k > MIN_SCALE && stackPxOf(k) > band) k -= 0.005f
        }
        k = k.coerceIn(MIN_SCALE, MAX_SCALE)
        appliedScale = k
        appliedLimited = limited

        fun pxOf(baseDp: Float): Int = (baseDp * k * density).roundToInt()

        val btnPx = pxOf(56f)
        val gapPx = pxOf(CORNER_GAP_DP.toFloat())
        val morePx = pxOf(38f)
        val slotPx = pxOf(SLOT_H_DP.toFloat())
        // 槽内上下留白也按 k 走（XML 里写死 8dp，这里按比例改），图标按槽高反算保证两颗不叠
        val padPx = (8f * k * density).roundToInt().coerceAtLeast(dp(6))
        if (lockTrack.paddingTop != padPx || lockTrack.paddingBottom != padPx) {
            lockTrack.setPadding(lockTrack.paddingLeft, padPx, lockTrack.paddingRight, padPx)
        }
        val iconPx = ((slotPx - padPx * 2 - dp(6)) / 2)
            .coerceAtLeast((26f * k * density).roundToInt())

        // ⚠ 只放大外框、不放大"里面"就不统一（用户实测指出：参数键的字、按钮里的图标、细环都还是原尺寸，
        // 于是同一列里有的显大有的显小）。所以内外一起按 k 走：字号、内边距、描边粗细、圆角半径全乘 k。
        applyCornerContentScale(k, density)

        // ① 只改尺寸；改完等下一轮 layout 再算位移
        var resized = false
        for (b in arrayOf(recBtn, shutterBtn, galleryBtn)) {
            if (b.layoutParams.width != btnPx) {
                b.layoutParams = b.layoutParams.also { it.width = btnPx; it.height = btnPx }
                resized = true
            }
        }
        if (moreBtnView.layoutParams.width != morePx) {
            moreBtnView.layoutParams = moreBtnView.layoutParams.also { it.width = morePx; it.height = morePx }
            resized = true
        }
        if (lockTrack.layoutParams.height != slotPx) {
            lockTrack.layoutParams = lockTrack.layoutParams.also { it.height = slotPx }
            resized = true
        }
        // 槽宽也要跟着 k（XML 写死 46dp）：只高不宽，放大后槽会变成一根细棍
        val slotWPx = pxOf(46f)
        if (lockTrack.layoutParams.width != slotWPx) {
            lockTrack.layoutParams = lockTrack.layoutParams.also { it.width = slotWPx }
            resized = true
        }
        for (iv in arrayOf(lockHint, lockTarget)) {
            if (iv.layoutParams.height != iconPx) {
                iv.layoutParams = iv.layoutParams.also { it.height = iconPx; it.width = iconPx }
                resized = true
            }
        // v1.18.31：MF 三颗（峰值 / AF / 重设）是同一列的子控件，整列 center_vertical —— AF 居中，
        // 天然与拍照键同高、就贴在拍照键左边。这里只按缩放系数 k 重算右缘，不做任何纵向位移。
        if (::mfTools.isInitialized) {
            val want = dp(14) + btnPx + pxOf(12f)
            val lp = mfTools.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null && lp.rightMargin != want) {
                lp.rightMargin = want
                mfTools.layoutParams = lp
                resized = true
            }
        }
        }
        if (resized) {
            root.post { alignCornerButtons() }
            return
        }

        // ② 尺寸定了，算位置。锚点 = **拍照键中心对准屏高中线**（横握时那条中线正对机身充电口/竖屏中线），
        // 不是"整组在带内居中"——整组上轻下重（参数键在上、锁槽在下），居中会把快门推下去一小截，
        // 用户实测能看出来："以拍照键对准手机充电口"。列高 = 3 键 + 2 缝，几何中心就是中间那颗快门键。
        val colH = actionColumn.height.toFloat()
        if (colH <= 0f) return
        val total = morePx + gapPx + colH + gapPx + lockTrack.height
        // 实测整组比"参数键+三键+缝+槽"的理论值还高十几 px（列自身余量），
        // 理论放得下、实际塞不进去时，整块会被顶到顶栏下沿，拍照键就离开屏中线。
        // 这里用实测高度反算，按比例再压一点并重排一轮（只降不升，最多几次就收敛）。
        if (total > band + 0.5f) {
            val k2 = (k * (band - dp(1)) / total).coerceAtLeast(MIN_SCALE)
            if (k2 < k - 0.002f) {
                fitScaleOverride = k2
                appliedLimited = true
                root.post { alignCornerButtons() }
                return
            }
        } else if (fitScaleOverride != null) {
            appliedLimited = true
        }
        val colTopWant = h / 2f - colH / 2f
        val stackTopMax = bandBottom - total
        val stackTopWant = colTopWant - morePx - gapPx
        // 锚点优先于"整组别超界"：想对准屏中却撞到顶栏下沿、或整组底压到屏底时，宁可按 1% 降 k 重排，
        // 直到参数键在顶栏下沿之下、锁槽仍在屏底之上、拍照键稳在屏中线上（最多压到 0.75）。
        if ((stackTopWant < bandTop - 0.5f || stackTopWant + total > bandBottom + 0.5f) && k > MIN_SCALE + 0.001f) {
            fitScaleOverride = (k - 0.01f).coerceAtLeast(MIN_SCALE)
            appliedLimited = true
            root.post { alignCornerButtons() }
            return
        }
        // 只在这条带里挪最小的量，避免为了对准中线把参数键顶进顶栏、或把槽推出屏底
        val stackTop = stackTopWant.coerceIn(bandTop, stackTopMax.coerceAtLeast(bandTop))
        val colTop = stackTop + morePx + gapPx
        val colCx = w - dp(14) - btnPx / 2f

        actionColumn.translationY = colTop - actionColumn.top
        moreBaseTx = colCx - (moreBtnView.left + moreBtnView.right) / 2f
        moreBaseTy = stackTop - moreBtnView.top
        moreBtnView.translationX = moreBaseTx
        moreBtnView.translationY = moreBaseTy
        // 滑槽挂在操作列下面 gap 处（槽顶到相册键下沿的距离 = gap）
        lockBaseTx = colCx - (lockTrack.left + lockTrack.right) / 2f
        lockBaseTy = (colTop + colH + gapPx) - lockTrack.top
        lockTrack.translationX = lockBaseTx
        lockTrack.translationY = lockBaseTy
        // 滑块在槽里的行程：槽高 − 上下内边距 − 滑块高
        lockTravel = (lockTrack.height - lockTrack.paddingTop - lockTrack.paddingBottom - lockHint.height)
            .coerceAtLeast(0).toFloat()
        // v1.18.16：记下这次量到的可用带 + 列高相对"三键+两缝"的固定余量，反算"本机真能用的最大 k"。
        lastBandTop = bandTop
        lastBandBottom = bandBottom
        lastH = h
        val naturalCol = (btnPx * 3 + gapPx * 2).toFloat()
        if (naturalCol > 0f && colH > 0f) lastColExtra = colH - naturalCol
        val newMax = computeUsableMaxK()
        if (kotlin.math.abs(newMax - usableMaxK) > 0.004f) {
            usableMaxK = newMax
            applyScaleRange()
            // 量程一变，SeekBar 可能把 progress 自动夹到新上限，面板文案要跟着重算（不回调 align，避免死循环）
            scaleSeek.post { syncScaleUi() }
        }
        applyScaleRange()
        // 缩放系数/尺寸/位置变一次就打一行，排查"某台机器按钮贴边/重叠/偏小"时直接看数
        val geo = "屏 ${w}x$h，缩放 ×" + String.format(Locale.US, "%.2f", k) +
            (if (scaleFromUser()) "（手动）" else "（自动）") +
            "，按钮 ${btnPx}，参数键 ${morePx}，列顶 ${colTop.toInt()}，列高 ${colH.toInt()}，上限 ×" + String.format(Locale.US, "%.2f", usableMaxK) + "（列余量 " + lastColExtra.roundToInt().toString() + "px" + "），快门中心 ${(colTop + colH / 2f).toInt()}（屏中 ${h / 2}），槽 ${lockTrack.height}，图标 ${iconPx}，行程 ${lockTravel.toInt()}，槽底 ${(colTop + colH + gapPx + lockTrack.height).toInt()}，带 ${bandTop.toInt()}~${bandBottom.toInt()}，整组 ${total.toInt()}"
        if (geo != lastGeoLog) {
            lastGeoLog = geo
            log("右侧列几何：$geo")
        }
    }

    /**
     * 角落控件的"内容"等比缩放（v1.18.11）。
     *
     * 只放大外框、里面不动，同一列里就会有的显大有的显小（用户实测指出：参数键的字、
     * 按钮里的图标、快门细环、槽的圆角都还是原尺寸）。这里把内部要素也乘上 k：
     * 字号、图标内边距、描边粗细、圆角半径、槽宽。
     * 只在 k 变了时重建一次背景，避免每帧重建 drawable。
     */
    private fun applyCornerContentScale(k: Float, density: Float) {
        if (k == lastCornerK) return
        lastCornerK = k

        fun d(v: Float): Int = (v * k * density).roundToInt().coerceAtLeast(1)

        // 参数键：字跟圆一起变
        (moreBtnView as? TextView)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * k)

        // 图标字形 = 边长 − 2×内边距；内边距按 k 走，字形才会跟着圆一起大
        for (v in arrayOf(recBtn, galleryBtn)) v.setPadding(d(15f), d(15f), d(15f), d(15f))
        for (v in arrayOf(lockHint, lockTarget)) v.setPadding(d(10f), d(10f), d(10f), d(10f))

        fun oval(solid: Int, strokeW: Float, strokeColor: Int) = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(solid)
            setStroke(d(strokeW), strokeColor)
        }

        recBtn.background = oval(0x33FF4B4B.toInt(), 1.5f, 0xFFFF4B4B.toInt())
        galleryBtn.background = oval(0x73000000, 1f, 0x40FFFFFF)
        moreBtnView.background = oval(0x73000000, 1f, 0x40FFFFFF)
        lockHint.background = oval(0x73000000, 1f, 0x4DFFFFFF.toInt())
        lockTarget.background = null

        // 快门细环：外环 3dp + 内芯四周内缩 7dp，两层都按 k
        val ring = oval(Color.TRANSPARENT, 3f, 0xFFFFFFFF.toInt())
        val core = oval(0x26FFFFFF, 0f, Color.TRANSPARENT)
        shutterBtn.background = LayerDrawable(arrayOf(ring, core)).apply {
            val inset = d(7f)
            setLayerInset(1, inset, inset, inset, inset)
        }

        // 滑槽底：胶囊；圆角 = 半宽（46dp 的一半 = 23dp），描边 1.5dp
        lockTrack.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0x59000000)
            setStroke(d(1.5f), 0x5CFFFFFF)
            cornerRadius = 23f * k * density
        }
    }

    // ---------------------------------------------------------------- 界面缩放（v1.18.11）    // 一个系数管所有角落控件的大小。存 prefs "ui_scale"，0/缺失 = 自动。

    /** 用户是否手动拖过滑条（有存值就算手动） */
    private fun scaleFromUser(): Boolean = prefs.getFloat("ui_scale", 0f) > 0f

    /** 自动档：按屏幕最短边算。393dp（常见手机）= 1.00，768dp（4:3 监看屏）= 1.40 */
    private fun autoScale(): Float {
        val dm = resources.displayMetrics
        val shortDp = minOf(dm.widthPixels, dm.heightPixels) / dm.density
        return (shortDp / 393f).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /** 当前生效系数：用户设过就用用户的，否则自动。上限 = 本机真能用的最大 k（v1.18.16） */
    private fun effectiveScale(): Float {
        val user = prefs.getFloat("ui_scale", 0f)
        return if (user > 0f) user.coerceIn(MIN_SCALE, usableMaxK) else autoScale().coerceAtMost(usableMaxK)
    }

    /**
     * **本机实际能用的最大 k（v1.18.16）**。
     *
     * 用户原话：「把缩放滑条的上限改为跟随当前设备实际能用的 k 值」。滑条原来一律 80%~140%，
     * 手机短边只有 393dp，锚点（拍照键对准屏中）+ 可用带（顶栏下沿 ~ 屏底）两头顶着，实际只能到
     * ×0.87 —— 拖到 140% 那一大截全是空转，用户以为没生效。
     *
     * 算法与 alignCornerButtons 的判据**同一套**：从 MAX_SCALE 往下每 1% 试，第一个同时满足
     *   整组不超可用带 && 参数键不顶顶栏 && 锁槽不压屏底
     * 的 k 就是上限。列高 = 三键+两缝 **+ 固定余量**（列自身 padding，不随 k 变；用比例推会偏乐观，
     * 手机上会算出 ×0.91 而实际只能收敛到 ×0.87）。
     */
    private fun computeUsableMaxK(): Float {
        if (lastBandBottom <= 0f || lastH <= 0) return MAX_SCALE   // 还没量过，先放开
        val d = resources.displayMetrics.density
        val band = lastBandBottom - lastBandTop
        var kk = MAX_SCALE
        while (kk > MIN_SCALE + 0.001f) {
            fun p(base: Float): Int = (base * kk * d).roundToInt()
            val gap = p(CORNER_GAP_DP.toFloat())
            val more = p(38f)
            val slot = p(SLOT_H_DP.toFloat())
            val colH = (p(56f) * 3 + gap * 2 + lastColExtra).roundToInt()
            val total = more + gap + colH + gap + slot
            val want = lastH / 2f - colH / 2f - more - gap
            if (total <= band + 0.5f &&
                want >= lastBandTop - 0.5f &&
                want + total <= lastBandBottom + 0.5f
            ) return kk
            kk -= 0.01f
        }
        return MIN_SCALE
    }

    /** 把滑条量程与"大 xx%"标签同步到本机上限（上限变了才动，避免拖动中被反复改） */
    private fun applyScaleRange() {
        val maxP = ((usableMaxK - SCALE_MIN_UI) / SCALE_STEP).roundToInt()
            .coerceIn(0, SCALE_PROGRESS_MAX)
        if (scaleSeek.max != maxP) scaleSeek.max = maxP
        val pct = (usableMaxK * 100f).roundToInt()
        val label = if (pct >= 140) "大 140%" else "大 $pct%（本机上限）"
        if (scaleMaxLabel.text != label) scaleMaxLabel.text = label
    }

    private fun progressToScale(p: Int): Float =
        (SCALE_MIN_UI + p * SCALE_STEP).coerceIn(MIN_SCALE, usableMaxK)

    private fun scaleToProgress(k: Float): Int =
        ((k - SCALE_MIN_UI) / SCALE_STEP).roundToInt().coerceIn(0, scaleSeek.max)

    /** 把滑条与数值文案同步到当前生效值（自动档也把滑块摆到"自动算出来的那一段"） */
    private fun syncScaleUi() {
        applyScaleRange()
        val want = effectiveScale()
        // 屏高不够时 alignCornerButtons 会把 k 压下去，面板必须显示**实际**用的那个系数，
        // 否则用户看到 ×1.00 而按钮其实是 ×0.86（v1.18.12 实测踩到）。
        val real = appliedScale ?: want
        scaleSeek.progress = scaleToProgress(want)
        scaleValue.text = "×" + String.format(Locale.US, "%.2f", real) +
            (if (scaleFromUser()) "" else " · 自动") +
            (if (appliedLimited) " · 屏高限制" else "")
        settingsVer.text = "v" + BuildConfig.VERSION_NAME
    }

    /**
     * **右侧五件套（参数键 / 录制 / 拍照 / 相册 / 锁槽）只有一套显隐机制（v1.18.11）**。
     *
     * 用户原话：「未连接相机之前参数的按钮以及锁定的，整一个模块也显示出来了。这个隐藏回去吧，有点突兀」，
     * 紧接着又提：「这五件套消失或者呈现的时机应该是一样才对。现在会先看见参数第 1，然后其他才出现。」
     *
     * 原因是它们物理上分属三棵子树（actionColumn 里三颗圆键；两张根布局的独立子 View：参数键、锁槽），
     * 之前各走各的：三颗键与锁槽是直接改 visibility（瞬时），参数键单独 animate alpha（160ms 淡入）——
     * 于是出现"参数键先/后到"的错位。现在统一成**一个开关 + 同一个 duration + 同一次循环**：
     *
     *   显示条件 = camReady（相机就绪）&& chromeOn（界面栏展开）&& !screenLocked（没锁屏）
     *
     * 三者在同一帧里一起 alpha 0→1 / 1→0，谁都不许单独动。
     */
    private fun syncRightChrome(force: Boolean = false, dur: Long = CHROME_FADE_MS) {
        // v1.18.12：锁定态必须例外——槽是解锁的唯一入口，锁上以后把它一起淡掉等于把用户锁死
        //（实测：锁定后屏幕上看不到槽，只能摸黑往右下角滑）。所以锁定时只留槽，其余照旧一起隐。
        val showKeys = camReady && chromeOn && !screenLocked
        val showSlot = camReady && (screenLocked || chromeOn)
        if (!force && lastKeysShown == showKeys && lastSlotShown == showSlot) return
        lastKeysShown = showKeys
        lastSlotShown = showSlot

        fun apply(v: View, show: Boolean, current: Boolean) {
            // ⚠ v1.18.15：这里**不许**再把 translationY 归零。三个控件的位移是 alignCornerButtons 用
            // translation 摆的（参数键在列上方、槽在列下方），归零等于把人放回 XML 的原始位置——
            // 用户实测正是这个现象：「锁屏的时候，锁屏控件会飘到底部又复原」（槽 XML 是 end|bottom）。
            // 显隐只走 alpha，位置一律归 alignCornerButtons 管。
            if (show) {
                v.visibility = View.VISIBLE
                v.animate().alpha(1f).setDuration(dur).start()
            } else {
                // 反向再来一次时缓存值已经翻回 true，旧的 endAction 自然不会把新状态藏掉
                v.animate().alpha(0f).setDuration(dur).withEndAction {
                    if (current == false) v.visibility = View.INVISIBLE
                }.start()
            }
        }
        for (v in arrayOf<View>(moreBtnView, actionColumn)) apply(v, showKeys, showKeys)
        apply(lockTrack, showSlot, showSlot)
        syncMfTools()
    }

    /** 相机是否就绪 → 只负责改这个事实，然后交给 [syncRightChrome] 一次算完 */
    private fun syncActionChrome(reveal: Boolean) {
        camReady = reveal
        syncRightChrome()
        applyKeepAwake()
    }


    // ================================================== 对焦模式轮询

    // ================================================== MF 档「AF 对焦」键（v1.18.21）
    //
    // 需求（用户 2026-12-26）：机身拨杆拨到 MF 时，界面多一颗 AF 键，点一下让机身自己合一次焦
    // （等价半按快门 AF-ON），合完仍留在 MF。**不要放大窗**。
    //
    // 协议取证（不是猜的）：官方 Image App 1.10.26 连 G9，点它右下角那颗 [AF] 键，
    // logcat 只有一条 `mode=camcmd&value=oneshot_af`，真机回 ok；同状态下 pushaf 回 err_critical。
    // 之前做成放大辅助、以及拿 pushaf 三级兜底，都是错的，v1.18.21 已按官方实测改掉。

    private fun isMfMode() = focusModeRaw == "mf"

    /** 显隐只由这一个函数算：已连接 && 界面栏展开 && 未锁屏 && 机身 focusmode=mf */
    private fun syncMfTools() {
        if (!::mfTools.isInitialized) return
        val show = camReady && chromeOn && !screenLocked && isMfMode()
        // v1.18.33：三颗改用官方原厂图标（图里自带 PEAK OFF/L/H、AF、重设字样），
        // 档位靠切图表达，不再拼字符串；忙碌时只压 alpha，不换字。
        mfAfBtn.alpha = if (mfAfBusy) 0.45f else 1f
        mfPeakBtn.text = "峰值 " + when (peakingLevel) {
            "low" -> "L"
            "high" -> "H"
            else -> "OFF"
        }
        // v1.18.31：三颗同在 mfTools 一列里，显隐只由父列控制
        if (show == (mfTools.visibility == View.VISIBLE)) return
        mfTools.animate().cancel()
        if (show) {
            mfTools.visibility = View.VISIBLE
            mfTools.alpha = 0f
            mfTools.animate().alpha(1f).setDuration(CHROME_FADE_MS).start()
        } else {
            mfTools.animate().alpha(0f).setDuration(CHROME_FADE_MS).withEndAction {
                if (!(camReady && chromeOn && !screenLocked && isMfMode())) {
                    mfTools.visibility = View.INVISIBLE
                    mfTools.alpha = 1f
                }
            }.start()
        }
    }

    /**
     * 峰值三档：官方那颗 PEAK 键的实录 = `setsetting&type=peaking&value=off|low|high`，
     * 点一次循环 OFF → L → H → OFF（2026-12-26 真机连点三次逐条核对过）。
     */
    private fun cyclePeaking() {
        if (!canOperate()) { showFlash("未连接相机", true); return }
        val next = when (peakingLevel) {
            "off" -> "low"
            "low" -> "high"
            else -> "off"
        }
        scope.launch {
            val r = runCatching { client.setPeaking(next) }.getOrNull().orEmpty()
            val okRes = r.contains("<result>ok</result>")
            Log.i("G9Remote", "峰值[peaking=$next] -> " + oneLine(r))
            log("峰值[peaking=$next] -> " + oneLine(r))
            if (okRes) {
                peakingLevel = next
                prefs.edit().putString("peaking_level", next).apply()
                syncMfTools()
                showFlash("峰值 " + next.uppercase(), false)
            } else {
                showFlash("相机拒绝了峰值切换", true)
            }
        }
    }

    /**
     * MF「重设」—— 官方那颗「重设」键的等价物（2026-12-26 logcat 实录）：
     *   `camctrl&type=focus&value=wide-normal`（官方点完跟一条 `getstate` 刷界面）
     * 单独发这条只把机身对焦位置复位，画面上的框不会自己跳回中心（真机逐帧比过），
     * 所以这里再补一次 touch_trace 把框移到画面中心（对焦有效区中点 500/500），
     * 让机身框与本地框一起回中，用户看到的才和官方那颗键一样。
     */
    private fun mfResetFocus() {
        if (!canOperate()) { showFlash("未连接相机", true); return }
        focusJob?.cancel()
        val c = (MF_AF_MIN + MF_AF_MAX) / 2
        focusJob = scope.launch {
            val r = runCatching { client.focusWideNormal() }.getOrNull().orEmpty()
            delay(60)
            val a = runCatching { client.touchTrace("start", c, c) }.getOrNull().orEmpty()
            delay(40)
            val b = runCatching { client.touchTrace("continue", c, c) }.getOrNull().orEmpty()
            delay(40)
            val d = runCatching { client.touchTrace("stop", c, c) }.getOrNull().orEmpty()
            // 本地框跟着回中，并像点屏后一样常驻（v1.18.32：框不再自己淡出）
            val bmp = (preview.drawable as? BitmapDrawable)?.bitmap
            val rect = if (bmp != null) stageRect(bmp.width, bmp.height) else null
            if (rect != null) {
                showFocusReticle(
                    rect.left + rect.width() * c / 1000f,
                    rect.top + rect.height() * c / 1000f
                )
            }
            // camctrl 类命令回的是纯文本 `ok,348,1024`（不是 XML），判据不能用 <result>ok</result>
            val okRes = r.trim().startsWith("ok")
            val msg = "MF 重设[focus wide-normal] -> " + oneLine(r) +
                " / 移框回中($c/$c) start -> " + oneLine(a) +
                " / continue -> " + oneLine(b) + " / stop -> " + oneLine(d)
            Log.i("G9Remote", msg)
            log(msg)
            showFlash(if (okRes) "对焦点已复位到中心" else "机身拒绝了这次重设", !okRes)
        }
    }

    /** 点一下：发 oneshot_af 让机身合一次焦；被拒就明说被拒，不假装成功 */
    private fun mfFireOnce() {
        if (!::mfAfBtn.isInitialized) return
        if (!canOperate()) { showFlash("未连接相机", true); return }
        if (mfAfBusy) { log("MF 对焦：上一轮还没回来，忽略这次点击"); return }
        mfAfBusy = true
        syncMfTools()
        scope.launch {
            val r = runCatching { client.oneshotAf() }.getOrNull().orEmpty()
            val okRes = r.contains("<result>ok</result>")
            Log.i("G9Remote", "MF 对焦[oneshot_af] -> " + oneLine(r))
            log("MF 对焦[oneshot_af] -> " + oneLine(r))
            if (okRes) showFlash("机身对焦中", false) else showFlash("机身拒绝了这次对焦", true)
            delay(600)
            mfAfBusy = false
            syncMfTools()
        }
    }

    /** 只读对焦模式：2 秒一次，跟得住手上拨杆，又不给相机 HTTP 栈添负担 */
    private suspend fun pollFocusMode() {
        val now = System.currentTimeMillis()
        if (now - lastFocusModeMs <= 2000) return
        lastFocusModeMs = now
        val raw = runCatching { client.getSetting("focusmode") }.getOrNull().orEmpty()
        val fm = attrField(raw, "focusmode", "value")
        if (fm.isEmpty() || fm == focusModeRaw) return
        focusModeRaw = fm
        if (fm == "mf") {
            // 机身可能还留着上次触摸的 MF 辅助放大窗：进 MF 时按官方「退出」键的原命令收一次
            scope.launch {
                val r = runCatching { client.mfAssistOff() }.getOrNull().orEmpty()
                Log.i("G9Remote", "MF 放大窗收回[asst_disp off] -> " + oneLine(r))
            }
            // 峰值档位可能是上次这台 App 设的，也可能在机身上被改过：进 MF 时回读一次，键上显示真值
            scope.launch {
                val raw = runCatching { client.getSetting("peaking") }.getOrNull().orEmpty()
                val lv = attrField(raw, "peaking", "value")
                Log.i("G9Remote", "峰值回读 -> " + oneLine(raw))
                if (lv == "off" || lv == "low" || lv == "high") {
                    peakingLevel = lv
                    prefs.edit().putString("peaking_level", lv).apply()
                    syncMfTools()
                }
            }
        }
        log("对焦模式 = $fm")
        syncMfTools()
    }

    /**
     *
     * 生效条件 = 开关 && camReady：只在真有画面在推的时候顶住系统息屏。
     * 断开、只剩「未连接」遮罩时清掉标志，让它按系统设置正常熄灭——原来在 onCreate
     * 无条件 addFlags，是"没连接也一直亮着"、"CrystalSky 待机后 keyevent 叫不醒"的根。
     *
     * 只动本 Activity 的 Window 标志：不改系统息屏时间、不拦电源键、退到后台随生命周期失效。
     */
    private fun applyKeepAwake() {
        val want = keepAwakeOn && camReady
        if (lastKeepAwakeApplied == want) return
        lastKeepAwakeApplied = want
        if (want) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        log("屏幕常亮：" + (if (want) "已生效（取景中）" else "已放开（未取景）"))
    }

    /** 收起界面栏 / 锁屏时走同一条路（顶栏那边有自己的 slide，这里只管右侧五件套） */
    private fun syncMoreBtn() = syncRightChrome()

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
        linkDot.setTextColor(col(dotColor))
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
        battValue.setTextColor(col(if (lowBatt) R.color.warn else R.color.text_primary))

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
                cardChip.setTextColor(col(R.color.text_tertiary))
            }
            cam.writing -> {
                cardChip.text = "写卡中"
                cardChip.setTextColor(col(R.color.warn))
            }
            cam.sd == "write_enable" -> {
                cardChip.text = "SD 可写"
                cardChip.setTextColor(col(R.color.accent))
            }
            cam.sd.isEmpty() -> {
                cardChip.text = "SD —"
                cardChip.setTextColor(col(R.color.text_tertiary))
            }
            else -> {
                cardChip.text = "SD ${cam.sd}"
                cardChip.setTextColor(col(R.color.warn))
            }
        }

        // ---- 快门/相册：什么能用、什么不能用，一律用透明度明说
        val ready = s.phase == Phase.READY
        syncActionChrome(ready)   // 没就绪 → 右侧整块（参数键 + 三颗键 + 锁槽）一律藏起来
        shutterBtn.alpha = if (ready) 1f else 0.3f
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
            // 面板正开着时别让说明字透到面板上（v1.18.20）
            syncMaskText()
        } else {
            mask.visibility = View.GONE
        }
    }

    /** 一次性回执：成功 3 秒、报错 5 秒，自己淡出，绝不常驻 */
    private fun showFlash(text: String, error: Boolean) {
        flashJob?.cancel()
        flashBar.text = text
        flashBar.setTextColor(col(if (error) R.color.warn else R.color.text_primary))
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
        // 连接成功先无条件解一次锁，让每次进来都是干净状态。
        runCatching { client.afAeLock(false) }
        afAeLatched = false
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
        // v1.18.21：对焦模式只读（写 focusmode 回 ok 但读回不变，档位被物理拨杆压着）
        runCatching { pollFocusMode() }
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

    /** 显示优先级：主动探测（刚测过，最可信）> curmenu 直读（实时真值）> 行为观察 > 「—」 */
    private fun showMode() {
        if (!::modeGuessValue.isInitialized) return
        val shown = when {
            modeProbing -> "…"
            modeFromCurMenu.isNotEmpty() -> modeFromCurMenu
            modeFromBehavior.isNotEmpty() -> modeFromBehavior
            else -> ""
        }
        modeGuessValue.text = shown.ifEmpty { "—" }
        modeGuessValue.setTextColor(
            col(if (shown.isEmpty()) R.color.text_tertiary else R.color.text_primary)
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

    /** 每行"当前档"在 strip 里的索引（v1.18.1 打开面板时把当前档滚进可视区用） */
    private val gearCurrentIndex = HashMap<String, Int>()

    /** 本次展开里已经定位过的行；展开面板 / 换页时清空，重新定位一次 */
    private val gearCentered = HashSet<String>()

    /** 每行想要的横滑位置：-1 = 还没定位过（滚到当前档），>=0 = 回到这个 scrollX */
    private val gearWantScroll = HashMap<String, Int>()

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
            "iso" -> {
                // v1.18.1：过去 iso 只认台账，台账是「边用边学」，换台新设备就是零起点 ——
                // 大疆 CrystalSky 实测 ISO 行只剩 3200 / 6400 两颗，得一个个点过去才补齐。
                // allmenu 的 iso 段就是相机自己列的档（auto / i_iso / L100 / L125 / L160 / 200…），
                // 拿它打底、台账补全，新装即全档；顺序也天然是相机的升序，稳定不乱跳。
                //
                // v1.18.4：allmenu 是**全集**，不反映机身「ISO 增量」——
                // 增量 1EV 时 4000 / 5000 / 1250 这些 1/3 档写进去一律 err_reject，摆在面板上就是"点了没用"。
                // 现在改成读 `curmenu` 的 `enable="yes"` 白名单（见 isoAllowedList），
                // 这个属性跟着机身步进自动变，所以不用写死两张步进表、也不用试写探测。
                // 读不出来才退回 allmenu 全集，由 err_reject 黑名单兜底。
                val allow = isoAllowedList()
                if (allow.isNotEmpty()) {
                    ordered += allow
                    ordered += learned.filter { it in allow }
                } else {
                    ordered += menuOrder(type)
                    ordered += learned
                }
            }
            "shtrspeed" -> {
                // v1.18.1：allmenu 里**没有** shtrspeed（2026-12-21 探底：37 个 cmd_type 无此项），
                // 过去全新设备上快门行只剩"当前值"一颗（CrystalSky 实测 1/125 孤零零一颗）。
                // 改用 Apex 的标准 1/3 档序列打底（1/8000…60"），台账补全；
                // 机身不支持的档写入会被就近吸附，靠写-回读对比如实提示，不假装成功。
                ordered += Apex.shutterRawList()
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
        // 相机明确拒写过的档不再摆出来：当前值永远保留（相机自己停在那档，说明它是活的）
        val bad = gearStore.blocked(type)
        val cur = gearValues[type].orEmpty()
        return ordered.filter { it == cur || it !in bad }.map { gearLabelOf(type, it) to it }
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
            gearCentered.clear()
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
        gearCurrentIndex.clear()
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
            addGearRow(gearTitle(type), opts, gearValues[type].orEmpty(), type, locked,
                opts.indexOfFirst { it.second == gearValues[type].orEmpty() })
        }
        // 横滑位置：本次展开已经定过位的行 → 回到原处（拨盘时别跳）；
        // 还没定过的（刚展开 / 刚换页）→ 自动滚到当前档。ISO 27 档、快门 58 档，
        // 不定位的话一打开看到的是最快档那一头，根本看不出"现在停在哪一档"。
        // 注意：scrollTo 必须等这一轮 layout 量完（否则宽度还是 0，会被夹回 0），所以统一延后执行。
        gearWantScroll.clear()
        for (t in gearTypes()) {
            val saved = keepScroll[t]
            gearWantScroll[t] = if (t in gearCentered && saved != null) saved else -1
        }
        gearRows.postDelayed({ applyGearScroll() }, 120)
        renderGearChrome()
    }

    /** 按 [gearWantScroll] 摆放每行横滑位置；-1 = 还没定位过，滚到当前档 */
    private fun applyGearScroll() {
        for (i in 0 until gearRows.childCount) {
            val rowG = gearRows.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until rowG.childCount) {
                val hsv = rowG.getChildAt(j) as? HorizontalScrollView ?: continue
                val t = hsv.tag as? String ?: continue
                val want = gearWantScroll[t] ?: continue
                if (want >= 0) {
                    hsv.scrollTo(want, 0)
                    continue
                }
                val idx = gearCurrentIndex[t] ?: continue
                if (idx < 0) continue
                val strip = hsv.getChildAt(0) as? ViewGroup ?: continue
                val chip = strip.getChildAt(idx) ?: continue
                hsv.scrollTo(maxOf(0, chip.left - dp(24)), 0)
                gearCentered += t
            }
        }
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

    private fun addGearRow(
        title: String,
        options: List<Pair<String, String>>,
        currentWrite: String,
        cmdType: String,
        locked: Boolean,
        currentIndex: Int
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
            setTextColor(col(R.color.text_secondary))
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
                setTextColor(col(R.color.text_tertiary))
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
                setTextColor(col(if (on) R.color.accent else R.color.text_primary))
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
        gearCurrentIndex[cmdType] = currentIndex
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
            // v1.18.2：err_reject 是"这本就没有这档"，跟"回 ok 但值被吸附"是两回事。
            // 过去不区分，拒绝也被报成"相机把 A 改成了 B"，等于把不存在的档说得像存在。
            // 现在：拒写就记进黑名单并从面板删掉，只留一句"这台没有这档"。
            if (set.contains("err_reject")) {
                gearStore.block(type, value)
                gearBusy = false
                refreshGearValues()
                if (type == "iso" || type == "shtrspeed") readExposure() else render()
                buildGear()
                log("档位 $title 写 $value → 相机 err_reject，已从列表去掉")
                update(flash = "$title：这台机身没有 ${label}，已去掉", flashError = true)
                return@launch
            }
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
            // v1.16.0：拍照后**不读卡、不列目录、不读 EXIF**。读 EXIF 必须先 DLNA Browse 列目录，
            // 而 G9 一收到 Browse 就自己切 play（机身显示"请稍后"），约 3 秒才漂回 rec，
            // 这期间图传整段断掉。档位已由 curmenu 实时直读，EXIF 这条兜底净亏，整条链路删除。
            // 相机按下快门那一下会把推流掐断（本机侧收不到帧），这里补一次重拉 ——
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
     * v1.16.1：原来这里是 `halfPressDown()` / `halfPressUp()`（AF 键按住 = 半按、松手 = 冻住）。
     * 用户实拍后判定「点画面对焦」和「AF 半按松手锁住」观感一致，AF 键成了重复入口，已连同底栏一起删除。
     * 半按那条路的唯一独有价值是"按住期间相机持续合焦"，实际拍摄里没人会隔着手机按住找焦，故不迁移。
     */

    // ---------------------------------------------------------------- 点画面对焦（v1.13.0）

    /**
     * 画面单击的分流，顺序不能换：
     * 1. 有面板开着 → 只收面板（v1.12.5 的退出路径）
     * 2. 点在取景画面内 → 对焦到该点
     * 3. 点在黑边 → 老行为，切界面栏（画面外本来就不是取景范围）
     */
    private fun handleStageTap(vx: Float, vy: Float) {
        // 锁定态：画面上的任何点击都不处理（对焦、切栏统统不做）
        if (screenLocked) return
        if (panelsOpen()) {
            closePanels()
            return
        }
        val bmp = (preview.drawable as? BitmapDrawable)?.bitmap
        val rect = if (bmp != null) stageRect(bmp.width, bmp.height) else null
        if (rect == null || !rect.contains(vx, vy)) {
            // v1.18.24：点黑边不再切界面栏（用户口径：界面栏常驻，收起只走右下角滑槽锁屏）。
            // 面板开着的情况在上面已经 closePanels 处理过，这里什么都不用做。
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
        // 冷却窗只有 500ms，而整条锁焦要 ~1.2s。期间再点会 focusJob.cancel()，
        // 上一轮如果正卡在"已切 AFS、还没切回 MF"之间，焦点就被丢在 AFS 里自己漂——
        // 表现为"点了一下反而糊了"。整轮跑完之前一律不受理（v1.16.1 修）。
        if (focusJob?.isActive == true) {
            log("上一轮锁焦还没走完，忽略这次点击")
            return
        }
        lastFocusAt = now
        val nx = (((vx - rect.left) / rect.width()) * 1000f).roundToInt().coerceIn(0, 1000)
        val ny = (((vy - rect.top) / rect.height()) * 1000f).roundToInt().coerceIn(0, 1000)
        // v1.18.23：MF 档点屏改成官方完整序列 start → continue → stop，再补一次 oneshot_af。
        // 上一版只发 start + stop，机身一律回 ok 却毫无反应（用户实测"不放大、相机也没反应"）——
        // 用 curl 直连对照确认：`continue` 才是真正把坐标送进机身的那个，漏了它 start/stop 等于空转。
        // 移完框再发 oneshot_af，机身就按框位置单次合焦（真机对照：框移前景 → 前景实、背景虚；
        // 框移背景 → 背景实、前景虚），全程不弹、不放大。
        //
        // 坐标：机身对焦有效区实测只收归一 x,y ∈ [296,703]（4:3 画幅内嵌的那一块），
        // 越界会被机身钳住。所以本地先钳位再画框，保证"看到的框 = 机身真实框"，不会一个在东一个在西。
        // 这条不做 af_ae_lock：机身已经在 MF（物理拨杆定的档），半按锁没有意义。
        if (isMfMode()) {
            val cx = nx.coerceIn(MF_AF_MIN, MF_AF_MAX)
            val cy = ny.coerceIn(MF_AF_MIN, MF_AF_MAX)
            showFocusReticle(rect.left + rect.width() * cx / 1000f, rect.top + rect.height() * cy / 1000f)
            focusJob = scope.launch {
                val a = runCatching { client.touchTrace("start", cx, cy) }.getOrNull().orEmpty()
                delay(40)
                val b = runCatching { client.touchTrace("continue", cx, cy) }.getOrNull().orEmpty()
                delay(40)
                val c = runCatching { client.touchTrace("stop", cx, cy) }.getOrNull().orEmpty()
                delay(120)
                val d = runCatching { client.oneshotAf() }.getOrNull().orEmpty()
                val okAf = d.contains("<result>ok</result>")
                // v1.18.25：合焦成功就把框点亮成绿（与 AF 档 markFocusLocked 同一套确认：绿框 + 轻震 + 400ms 淡出），
                // 否则 MF 档点屏只有白框、看不出机身到底合没合上。
                if (okAf) markFocusLocked()
                val msg = "MF 移框+对焦[touch_trace] ($cx/$cy) start -> " + oneLine(a) +
                    " / continue -> " + oneLine(b) + " / stop -> " + oneLine(c) +
                    " / oneshot_af -> " + oneLine(d)
                Log.i("G9Remote", msg)
                log(msg)
                showFlash(if (okAf) "已移框并单次合焦" else "已移框，机身拒绝合焦", !okAf)
            }
            return
        }
        showFocusReticle(vx, vy)
        focusAndLock(nx, ny)
    }

    /**
     * 点哪锁哪（v1.18.9：走机身自己的"半按"）
     *
     * 真机复核（2026-12-22 22:41，小米 Mi 10 Pro + G9 固件 V3.00）：
     * 相机的 focusmode 平时停在 `aff`（机身自己会找焦点），此时点一下画面 = touch 移框，
     * 机身立刻在该点合焦（绿框 + 响声），这是它自己的 AF，不是我们切档位切出来的。
     * 合焦过程中（touch 后 ~850ms）发 `camctrl&type=af_ae_lock&value=on` 能 **ok**，
     * 之后 AF 与 AE 一起锁住 —— 这就是机身上"半按快门"的那种状态。
     * 之前的 err_reject 全是因为时机不对：MF 档下必拒、已锁着再锁必拒、AFS 正忙必拒。
     * （`pushaf` 依然一律 err_critical，与"半按"无关，只在别型号备用。）
     *
     * 所以正式路径改回官方这条：
     * 1) 若已锁 → 先 `af_ae_lock=off`；
     * 2) `touch` 移框，让机身自己合焦；
     * 3) 850ms 后 `af_ae_lock=on` 锁住 AF+AE；
     * 4) 锁不上（相机忙/别型号不支持）才回退四步 [focusAt] 保底。
     */
    private fun focusAndLock(nx: Int, ny: Int) {
        if (!canOperate()) return
        focusJob?.cancel()
        focusJob = scope.launch { if (latchFocus(nx, ny)) return@launch; focusAt(nx, ny) }
    }

    /** 半按式取景：touch 让机身自己合焦 → 850ms 后 af_ae_lock=on 锁住 AF+AE */
    private suspend fun latchFocus(nx: Int, ny: Int): Boolean {
        if (afAeLatched) {
            val off = runCatching { client.afAeLock(false) }.getOrNull().orEmpty()
            log("换点取景：先解 AF/AE 锁 -> " + oneLine(off))
            afAeLatched = false
        }
        val known = prefs.getString("touch_style", "").orEmpty()
        val first = client.touchFocusAt(nx, ny, known)
        var reply = first.first
        var used = first.second
        if (!reply.contains("<result>ok</result>")) {
            delay(FOCUS_RETRY_MS)
            val second = client.touchFocusAt(nx, ny, known)
            reply = second.first
            used = second.second
        }
        log("移框 ($nx/$ny) 用 $used -> " + oneLine(reply))
        if (!reply.contains("<result>ok</result>")) {
            log("移框被拒 → 回退四步")
            return false
        }
        if (used.isNotEmpty() && known.isEmpty()) prefs.edit().putString("touch_style", used).apply()
        delay(FOCUS_LATCH_MS)
        val lock = runCatching { client.afAeLock(true) }.getOrNull().orEmpty()
        log("af_ae_lock=on -> " + oneLine(lock))
        if (!lock.contains("<result>ok</result>")) {
            log("AF/AE 锁没回 ok → 回退四步")
            return false
        }
        afAeLatched = true
        // MF 档点按也会让机身弹 MF 辅助放大窗：锁上焦后补一次收回（官方「退出」键的原命令）
        if (isMfMode()) {
            scope.launch {
                val moff = runCatching { client.mfAssistOff() }.getOrNull().orEmpty()
                Log.i("G9Remote", "MF 档锁焦后收放大[asst_disp off] -> " + oneLine(moff))
            }
        }
        markFocusLocked()
        update(screen.phase)
        return true
    }

    /** 点按对焦四步（v1.13.3 起，真机零失败）：MF 停自发 AF → touch 移框 → AFS 合焦 → MF 冻住。 */
    private suspend fun focusAt(nx: Int, ny: Int) {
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
            hideFocusReticle()
            update(screen.phase, flash = "对焦没回 ok", flashError = true)
            return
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
            markFocusLocked()
            // 不再弹"焦点已锁"文字：那句气泡正压在框心、挡住主体，
            // 绿框 + 一次轻震本身就是"可以按了"的确认（v1.16.1）。
            update(screen.phase)
        } else {
            log("锁焦失败： " + oneLine(lr))
            hideFocusReticle()
            update(screen.phase, flash = "锁焦失败 · 点一下画面重试", flashError = true)
        }
    }

    /** 把一段 XML 回包压成一行，日志里不换行 */
    private fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim().take(70)

    /**
     * 对焦框落在手指位置，缩一下就停在那儿（不再自己 700ms 淡出）。
     *
     * v1.16.1 前：框 700ms 自己消失，而整条锁焦要 ~1.2s 才走完 —— 等到真锁住时框早就没了，
     * 缺了机身那种"绿框一亮、可以按了"的确认感。现在框一直留到 [markFocusLocked]
     * 或 [hideFocusReticle] 收尾，并留 4s 超时兜底（网络卡住时不会永远挂在画面上）。
     */
    private fun showFocusReticle(vx: Float, vy: Float) {
        val w = if (focusReticle.width > 0) focusReticle.width else dp(74)
        val h = if (focusReticle.height > 0) focusReticle.height else dp(74)
        focusReticle.animate().cancel()
        reticleJob?.cancel()
        reticleJob = scope.launch { delay(4000); hideFocusReticle() }
        focusReticle.setBackgroundResource(R.drawable.focus_reticle)
        focusReticle.visibility = View.VISIBLE
        focusReticle.alpha = 1f
        focusReticle.x = vx - w / 2f
        focusReticle.y = vy - h / 2f
        focusReticle.scaleX = 1.25f
        focusReticle.scaleY = 1.25f
        focusReticle.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
    }

    /**
     * 锁焦成功：框换绿描边 + 一次轻震动，然后**留在画面上**（v1.18.32）。
     *
     * 官方 Image App 合焦后绿框一直挂着，直到下一次点屏把它挪走；框只亮 400ms 就淡出，
     * 视觉上等于"没有对焦框"，所以这里不再自己收框，收框只由下一次点屏或 [hideFocusReticle] 负责。
     */
    private fun markFocusLocked() {
        focusReticle.setBackgroundResource(R.drawable.focus_reticle_locked)
        focusReticle.animate().cancel()
        focusReticle.visibility = View.VISIBLE
        focusReticle.alpha = 1f
        focusReticle.scaleX = 1.12f
        focusReticle.scaleY = 1.12f
        focusReticle.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
        buzz(18L, 90)
        // v1.18.32：取消 4s 兜底并保持常驻——绿框要一直看得见，挪框交给下一次点屏
        reticleJob?.cancel()
        reticleJob = null
    }

    /** 框淡出并归位 GONE */
    private fun hideFocusReticle() {
        focusReticle.animate().cancel()
        focusReticle.animate().alpha(0f).setDuration(220)
            .withEndAction { focusReticle.visibility = View.GONE }.start()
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
        // 右侧那条**不再单独 slide**：五件套（参数键/三颗圆键/锁槽）已经交给 syncRightChrome 统一淡出，
        // 两套动画同时改 actionColumn 会互相盖掉（translation 与 alpha 在同一个 ViewPropertyAnimator 上）。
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
            syncMaskText()
        }
        log(if (chromeOn) "展开界面栏" else "收起界面栏（双击画面恢复）")
        // 五件套与顶栏同一个时长一起淡入淡出（force：chromeOn 刚翻过，缓存必须重算）
        syncRightChrome(force = true, dur = dur)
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

    /**
     * **ISO 档位表采集（只读，一次采集一次机会）**。
     *
     * 要采两遍：机身菜单「ISO 增量」= 1/3EV 采一遍，再改成 1EV 采一遍。
     * 每遍看 logcat 里 `ISO-DUMP` 开头的行，回答三件事：
     *   1. `curmenu` 的 sensitivity 组到底列多少子项（27？8？）—— 决定能不能"只读判断步进"；
     *   2. 子项 id 的后缀（`L100` / `100` / `iISO`）与它的 value 怎么对应 —— 决定解析写法；
     *   3. allmenu 的 iso 段两遍是否一模一样（预计一样，用来确认 allmenu 不能当判据）。
     * 采完把两遍结果写死成 `ISO_TABLE_13` / `ISO_TABLE_1` 两张常量表，运行期只读不写。
     */
    private fun captureIsoTable() {
        if (probeRunning) {
            showFlash("采集还在跑，等它跑完", true)
            return
        }
        if (screen.phase != Phase.READY) {
            showFlash("先连上相机再采集", true)
            return
        }
        probeRunning = true
        scope.launch {
            showFlash("采集中…（只读）", false)
            val cur = attrField(
                runCatching { client.getSetting("iso") }.getOrNull().orEmpty(), "iso", "value"
            )
            val cm = runCatching { client.rawCurMenu() }.getOrNull().orEmpty()
            val all = runCatching { client.settingValues("iso") }.getOrElse { emptyList() }
            // sensitivity 组：先看有哪些 id、哪些带 value
            val ids = Regex("<item id=\"(menu_item_id_sensitivity[^\"]*)\"").findAll(cm)
                .map { it.groupValues[1] }.toList()
            val withVal = Regex("<item id=\"(menu_item_id_sensitivity[^\"]*)\"[^>]*?\\bvalue=\"([^\"]*)\"")
                .findAll(cm).map { it.groupValues[1] to it.groupValues[2] }.toList()
            val cmdVals = Regex("<item id=\"(menu_item_id_sensitivity[^\"]*)\"[^>]*?\\bcmd_value=\"([^\"]*)\"")
                .findAll(cm).map { it.groupValues[1] to it.groupValues[2] }.toList()
            val i = cm.indexOf("menu_item_id_sensitivity")
            val slice = if (i >= 0) cm.substring(i, minOf(cm.length, i + 1200)) else "(未找到 sensitivity 段)"
            // 关键判据：curmenu 的 sensitivity 子项带 enable="yes/no" —— yes 就是当前这台机身可选的档。
            // 子项 id 后缀带 L/H 前缀（L100 = 扩展低感、H16000 = 什么还没定），写回去只取数字部分。
            val state = Regex("<item id=\"menu_item_id_sensitivity_([^\"]+)\"[^>]*?\\benable=\"(yes|no)\"")
                .findAll(cm).map { it.groupValues[1] to it.groupValues[2] }.toList()
            fun valueOf(suffix: String) = suffix.removePrefix("L").removePrefix("H")
            val enabled = state.filter { it.second == "yes" }.map { valueOf(it.first) }
            val disabled = state.filter { it.second == "no" }.map { valueOf(it.first) }
            Log.i("G9Remote", "ISO-DUMP A cur=$cur curmenuLen=${cm.length} ids=${ids.size} withVal=${withVal.size} cmdVal=${cmdVals.size}")
            Log.i("G9Remote", "ISO-DUMP B ids :: " + ids.joinToString(" "))
            Log.i("G9Remote", "ISO-DUMP C withVal :: " + withVal.joinToString(" ") { "${it.first}=${it.second}" })
            Log.i("G9Remote", "ISO-DUMP D cmdVal :: " + cmdVals.joinToString(" ") { "${it.first}=${it.second}" })
            Log.i("G9Remote", "ISO-DUMP E allmenu(${all.size}) :: " + all.joinToString(" "))
            Log.i("G9Remote", "ISO-DUMP F slice :: " + slice.replace(Regex("\\s+"), " "))
            Log.i("G9Remote", "ISO-DUMP G enabled(${enabled.size}) :: " +
                state.filter { it.second == "yes" }.joinToString(" ") { it.first })
            Log.i("G9Remote", "ISO-DUMP H disabled(${disabled.size}) :: " +
                state.filter { it.second == "no" }.joinToString(" ") { it.first })
            log("采集完成：curmenu 子项 ${ids.size} 个（带 value ${withVal.size}），完整结果在 logcat 的 ISO-DUMP 行")
            showFlash("采集完成：logcat ISO-DUMP", false)
            probeRunning = false
        }
    }

    /**
     * **ISO 可写档白名单（只读）**：从 `curmenu` 的 sensitivity 子项里挑 `enable="yes"`。
     *
     * 2026-12-22 实测（CrystalSky + G9 V3.00）：`curmenu` 的 sensitivity 组**恒为 62 个全集子项**，
     * 但每个子项带 `enable="yes|no"`，且这个属性**跟着机身「ISO 增量」变**：
     *   · 1/3EV → enable=yes 共 32 个（含 4000 / 5000 / 1250 这些 1/3 档）
     *   · 1EV   → enable=yes 只剩 13 个（auto、L50、L100、200、400、800、1600、3200、6400、12500、12800、25000、25600）
     * 所以运行期不需要写死两张步进表、更不需要试写，直接读这个属性即可。
     * 读不出来（老固件/断连）就返回空表，调用方退回 allmenu 全集 + err_reject 黑名单。
     */
    private suspend fun isoAllowedList(): List<String> {
        val cm = runCatching { client.rawCurMenu() }.getOrNull().orEmpty()
        if (cm.isEmpty()) return emptyList()
        return Regex("<item id=\"menu_item_id_sensitivity_([^\"]+)\"[^>]*?\\benable=\"yes\"")
            .findAll(cm)
            .map { it.groupValues[1].removePrefix("L").removePrefix("H") }
            .map { ISO_ALIAS[it] ?: it }
            .distinct()
            .toList()
    }

    /**
     * 同曝光双编码归一：相机把 12500/12800、25000/25600 都标 `enable="yes"`，
     * 2026-12-22 实测两者都能写、读回各回各的原样（不是被吸附），说明是同曝光的两套编码。
     * 机身菜单只显示 12800 / 25600 这一套，面板上并排摆两颗同档只会让人点错，统一归到大的那档。
     */
    private val ISO_ALIAS = mapOf("12500" to "12800", "25000" to "25600")

    /**
     * **ISO 白名单逐个写-回读验证（开发期一次，非运行期行为）**。
     *
     * 为什么还要验：`enable="yes"` 只是"菜单项可用"，不等于"写进去会被接受"——
     * 1EV 实测里 `12500` 与 `12800`、`25000` 与 `25600` 同时 yes，`L50` 也冒出来，
     * 这些到底是真档还是菜单残留，只能靠"写一次看回读"定案。
     * 每个候选写一次、回读比对，ACCEPT/REJECT 打进 logcat 的 `ISO-VERIFY` 行，最后把原值写回。
     */
    private fun verifyIsoWrites() {
        if (probeRunning) {
            showFlash("还有探底在跑，等它跑完", true)
            return
        }
        if (screen.phase != Phase.READY) {
            showFlash("先连上相机再验证", true)
            return
        }
        probeRunning = true
        scope.launch {
            val orig = attrField(
                runCatching { client.getSetting("iso") }.getOrNull().orEmpty(), "iso", "value"
            )
            val cands = isoAllowedList()
            if (cands.isEmpty()) {
                showFlash("读不到 ISO 可选档（curmenu 无 sensitivity 段）", true)
                probeRunning = false
                return@launch
            }
            showFlash("验证 ${cands.size} 档，会短暂改 ISO…", false)
            val ok = mutableListOf<String>()
            val bad = mutableListOf<String>()
            for (v in cands) {
                val set = runCatching { client.setSetting("iso", v) }.getOrNull().orEmpty()
                val got = attrField(
                    runCatching { client.getSetting("iso") }.getOrNull().orEmpty(), "iso", "value"
                )
                val rejected = set.contains("err_reject") || set.contains("err_unsupported")
                val accept = !rejected && got == v
                if (accept) ok += v else bad += v
                Log.i(
                    "G9Remote",
                    "ISO-VERIFY $v set=${set.replace(Regex("\\s+"), " ").take(70)} read=$got " +
                        if (accept) "ACCEPT" else "REJECT"
                )
            }
            if (orig.isNotEmpty()) runCatching { client.setSetting("iso", orig) }
            Log.i("G9Remote", "ISO-VERIFY OK(${ok.size}) :: " + ok.joinToString(" "))
            Log.i("G9Remote", "ISO-VERIFY BAD(${bad.size}) :: " + bad.joinToString(" "))
            log("ISO 验证：可写 ${ok.size} 档／拒写 ${bad.size} 档（原值 $orig 已写回）")
            showFlash("ISO 验证完成：可写 ${ok.size}，拒写 ${bad.size}，明细看 logcat", false)
            probeRunning = false
            maybeRebuildGear()
        }
    }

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

    /** API 23 才有 Context.getColor；API 22（诺基亚 N1 / CrystalSky）走 resources.getColor */
    private fun col(id: Int): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) getColor(id)
        else @Suppress("DEPRECATION") resources.getColor(id)

    /** 轻震：API 26 才有 VibrationEffect，更老的设备直接 vibrate(ms) 才有震感 */
    private fun buzz(ms: Long, amplitude: Int) {
        val v = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                v.vibrate(VibrationEffect.createOneShot(ms, amplitude))
            else @Suppress("DEPRECATION") v.vibrate(ms)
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

        /**
         * MF 档 touch_trace 的对焦有效区（归一坐标，实测 G9 fw3.00 / 4:3）。
         * 机身只在这段区间里挪 AF 框：发 200 回 296，发 900/999/1000 回 703，x 与 y 边界一致。
         * 本地点击先钳到这里，避免"屏幕上的框"和"机身的框"错位。
         */
        private const val MF_AF_MIN = 296
        private const val MF_AF_MAX = 703

        /** touch 之后等这么久再切 MF 冻焦点。太短会打断合焦过程，焦点停在中途更糟 */
        private const val FOCUS_SETTLE_MS = 900L

        /**
         * 半按式锁焦（v1.18.9）：touch 之后等这么久再发 `af_ae_lock=on`。
         * 真机对照：900ms 发 = ok（相机 AFF 正在合焦、还没合完，正好能锁）；
         * 2500ms 发 = err_reject（已锁着，重复锁被拒）。取 850ms 贴着实测那个窗口。
         */
        private const val FOCUS_LATCH_MS = 850L

        /** 切回 AFS 之后等这么久再发 touch。切模式不是瞬时的，发早了还是旧模式在收命令 */
        private const val FOCUS_ARM_MS = 300L

        /** 第一次 touch 被 err_reject 时，隔这么久重试一次 */
        private const val FOCUS_RETRY_MS = 450L

        /**
         * 滑槽切换阈值（v1.18.5→v1.18.6）。取代原来的"长按 0.8s 解锁"：
         * 在 4:3 屏上按着不放本来就别扭，改成一划就切换、划不够弹回，误触率更低。
         * 26dp 比整条行程（42dp）短一点，滑过大半就算数；滑块位置本身跟手，用户看着槽底那颗图标对齐。
         */
        private const val SLIDE_TOGGLE_DP = 26

        /** ⚙ / 锁键与右侧操作列之间、以及操作列内部按钮之间的统一间距 */
        private const val CORNER_GAP_DP = 14

        /** 锁槽满高（与布局里 96dp 一致）；槽内图标的上/下限 */
        private const val SLOT_H_DP = 96
        private const val SLOT_ICON_DP = 38
        private const val SLOT_ICON_MIN_DP = 30

        /** 界面缩放（v1.18.11）：滑条 80%~140%，步进 5%（13 个刻度）。
         *  MIN/MAX 也用于自动档的夹取——4:3 监看屏自动算就是 MAX。 */
        private const val SCALE_MIN_UI = 0.80f
        private const val SCALE_STEP = 0.05f
        private const val SCALE_PROGRESS_MAX = 12          // 0..12 → 0.80..1.40
        private const val MIN_SCALE = 0.75f
        private const val MAX_SCALE = 1.40f

        /** 锁槽底边离屏幕底至少留这么多，别贴着手势条/边缘 */
        private const val LOCK_BOTTOM_DP = 10

        /** 设置面板里那行开源地址（v1.18.17） */
        private const val REPO_URL = "https://github.com/PigHoush/g9-remote"
    }
}