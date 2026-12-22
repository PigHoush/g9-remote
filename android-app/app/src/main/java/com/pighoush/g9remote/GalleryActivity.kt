package com.pighoush.g9remote

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 相册页 —— **和监看分开的一件事**（v1.8.0）。
 *
 * 进来之前 MainActivity 已经把相机切到 play、停了图传；这里只做三件事：
 * 列卡上的文件 → 勾选 → 把原片下载到手机。
 * 退出（返回）由 MainActivity.onResume 负责切回 rec 并续推流。
 *
 * ## 为什么是网格，而不是照 PanaControl 的行式列表
 *
 * PanaControl 的 Cards 页是**竖屏手机**：宽 390dp、高 850dp，一行横向铺开正好。
 * 本 App 是**横屏监看器**：宽 850dp、高 390dp —— 空间是"宽而矮"。
 * 实测行式列表在这里一屏只放得下 4 个、每行右边大片空白（第一版就栽在这），
 * 而网格 8 列一屏能放 20 个。所以**形制回到网格**，但把行式才装得下的信息压进格子：
 *
 * - 底部一条 3dp 进度细线 = 这一格传到哪了
 * - 左上角标 = 已存 / 失败 / 排队
 * - 右上角 ✓ = 已勾选
 * - 底部文件名条 = 哪个文件（相机标题就这 8 位数字，必须能看见）
 *
 * 这就是"学思路不抄实现"：抄的是它**把状态摊在一行里**的意图，
 * 落地方式按本屏的真实尺寸重新算。
 *
 * ## 协议约束（实测，见 g9-protocol.md §12 / §16）
 *
 * - 卡上文件只能在 play 模式读；开着卡就没有图传，这不是 bug。
 * - **play 是短窗口**：进 play 约 10 秒就漂回 rec，rec 下 `:50001` 对任何文件都 404。
 *   所以挂 keepPlay 看门狗（[startKeepPlay]），下载前逐次确认。
 * - 目录只取一页（相机每页上限 50 条，批量翻页能把 HTTP 栈打死）。
 * - 相机一次只伺候一个连接：缩略图与下载都必须串行。
 */
class GalleryActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = MainActivity.client

    private lateinit var grid: GridView
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var totalBar: ProgressBar
    private lateinit var downloadAllBtn: TextView
    private lateinit var cancelBtn: TextView
    private lateinit var downloadBtn: TextView
    private lateinit var colsBtn: TextView

    /** 一屏显示多少格 —— 横屏宽而矮、竖屏窄而高，两套档位分开给 */
    private var cols = 8
    private val prefs by lazy { getSharedPreferences("g9remote", MODE_PRIVATE) }

    private var items: List<G9Client.G9Item> = emptyList()
    private var adapterRef: Adapter? = null
    private val picked = LinkedHashSet<String>()

    // ------------------------------------------------------------------ 格状态

    /** 一格的下载状态。UI 只看这个，不猜。 */
    enum class St { IDLE, QUEUED, RUNNING, SAVED, FAILED }

    private val cellSt = HashMap<String, St>()
    private val cellMsg = HashMap<String, String>()
    private val cellFrac = HashMap<String, Float>()

    /** 格 View 索引：进度回调要能"就地"改那一格，不能整表重绘（会闪、会卡）。 */
    private val cellViews = HashMap<String, FrameLayout>()

    /** FAT32 单文件上限。超过就只能拔卡读卡器。 */
    private val MAX_DIRECT = 4L * 1024 * 1024 * 1024

    // ------------------------------------------------------------------ 缩略图队列

    /**
     * 缩略图按"格被绑定时才取"= 网页 `loading="lazy"`。
     *
     * 以前取的是 `items.take(18)`，那 18 个永远是最前面的照片，视频排在 1642 之后
     * **永远轮不到**。现在只有真正绑上格的才进队列；串行消费、每张隔 250 ms
     * （相机扛不住并发，实测 5~15 个并发能把 HTTP 栈打死）。
     */
    private val thumbWanted = ArrayDeque<String>()
    private val thumbDone = HashSet<String>()
    private val thumbLock = Any()
    private var thumbWorker: Job? = null
    private val thumbTries = HashMap<String, Int>()
    private val thumbs = HashMap<String, Bitmap>()

    private var keepPlayJob: Job? = null

    // ------------------------------------------------------------------ 下载队列

    private val dlQueue = ArrayDeque<String>()
    private var dlJob: Job? = null
    /** 取消标记：决定收尾时说「完成」还是「已取消」 */
    private var dlCancelled = false
    private var savedNames = HashSet<String>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private var cellH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)
        grid = findViewById(R.id.galleryGrid)
        title = findViewById(R.id.galleryTitle)
        status = findViewById(R.id.galleryStatus)
        summary = findViewById(R.id.gallerySummary)
        totalBar = findViewById(R.id.galleryTotalBar)
        downloadAllBtn = findViewById(R.id.galleryDownloadAll)
        cancelBtn = findViewById(R.id.galleryCancel)
        downloadBtn = findViewById(R.id.galleryDownload)
        colsBtn = findViewById(R.id.galleryCols)
        colsBtn.setOnClickListener { cycleColumns() }

        cols = prefs.getInt("gallery_cols", if (isLandscape()) 6 else 3)
        applyColumns(cols)

        findViewById<View>(R.id.galleryBack).setOnClickListener { finish() }
        findViewById<View>(R.id.galleryRefresh).setOnClickListener { load() }
        downloadAllBtn.setOnClickListener { enqueueAll() }
        cancelBtn.setOnClickListener { cancelDownloads() }
        downloadBtn.setOnClickListener {
            if (picked.isEmpty()) toast("先点格子勾选要传的文件")
            else enqueue(picked.toList(), clearPickedAfter = true)
        }

        // 快速滑动时队列有上限（相机扛不住并发），滑过去那几格请求会被丢。
        // 停下来的这一屏必须重新排一次，否则那几格永远空着。
        grid.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, state: Int) {
                if (state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    retryVisibleMissing()
                }
            }
            override fun onScroll(v: android.widget.AbsListView?, first: Int, visible: Int, total: Int) {}
        })

        load()
        startKeepPlay()
    }

    /**
     * **play 看门狗 —— 相册页能不能用全看这个。**
     *
     * 实测：相机进 play 约 **10 秒**就自己漂回 rec（同一文件 3 s 时 200、11 s 时 404）。
     * 列目录 + 串行取缩略图轻松超过 10 秒，于是出现"整页缩略图全空、外部 curl 同一 URL 也 404"
     * 的怪象 —— 不是图坏了，是相机不在 play 了。
     *
     * 对策照 PanaControl 的 `_hold_playback()`：每 5 秒查 `cammode`，不在 play 就补一次
     * （`ensurePlayMode` 自带 8 秒节奏，不会连发把会话拖死）。
     */
    private fun startKeepPlay() {
        keepPlayJob?.cancel()
        keepPlayJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(5000)
                val mode = runCatching { client.currentMode() }.getOrDefault("")
                if (mode.isNotEmpty() && mode != "play") {
                    Log.i(TAG, "相册：相机漂回 $mode，拉回 play")
                    client.ensurePlayMode { Log.i(TAG, it) }
                    synchronized(thumbLock) {
                        thumbDone.clear()
                        thumbTries.clear()
                        thumbWanted.clear()
                        thumbWorker?.cancel()
                        thumbWorker = null
                    }
                    runOnUiThread { retryVisibleMissing() }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        synchronized(thumbLock) { thumbWorker = null }
        keepPlayJob = null
        dlJob = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 一屏几格

    private fun isLandscape(): Boolean {
        val dm = resources.displayMetrics
        return dm.widthPixels > dm.heightPixels
    }

    /**
     * 一屏几列（v1.18.11）。
     *
     * 用户定稿：**6 列已经是上限，再密就不看了**，所以横屏砍掉 8/10/12；
     * 而 6 列之前原来一档都没有（只有 6 起步），所以在前面补 4、5 两档，
     * 让 4:3 监看屏上也能挑"大格子"。竖屏维持 3/4/5 不变。
     */
    private fun columnOptions(): List<Int> =
        if (isLandscape()) listOf(4, 5, 6) else listOf(3, 4, 5)

    private fun cycleColumns() {
        val opts = columnOptions()
        val i = opts.indexOf(cols)
        cols = opts[if (i < 0) 0 else (i + 1) % opts.size]
        prefs.edit().putInt("gallery_cols", cols).apply()
        applyColumns(cols)
        toast("一屏 $cols 列")
    }

    /**
     * 设列数并重排。
     *
     * GridView 不给 columnWidth 时 MATCH_PARENT 的子项会被测成整屏宽，列宽算错 →
     * 横向空一大截、格子文字被裁。所以按屏宽自己算，再用 STRETCH_COLUMN_WIDTH 均分。
     */
    private fun applyColumns(c: Int) {
        // 旧版本存过 8/10/12 的机器：一律夹到当前允许的范围（6 列上限），不要跳回最小档
        val opts = columnOptions()
        val cc = c.coerceIn(opts.first(), opts.last())
        if (cc != c) prefs.edit().putInt("gallery_cols", cc).apply()
        cols = cc
        val dm = resources.displayMetrics
        val sidePad = dp(14) * 2
        val span = dp(3)
        val colW = ((dm.widthPixels - sidePad - span * (cc - 1)) / cc).coerceAtLeast(dp(40))
        cellH = colW * 3 / 4
        grid.numColumns = cc
        // columnWidth 只当"期望列宽"，实际由 STRETCH_COLUMN_WIDTH 均分到整屏
        grid.columnWidth = 1
        grid.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        val a = adapterRef
        if (a != null) {
            grid.adapter = a      // 改 numColumns 后重挂一次，旧格子才会按新宽度重建
            a.notifyDataSetChanged()
        }
        colsBtn.text = "$cc 列"
    }

    // ------------------------------------------------------------------ 列表加载

    private fun load() {
        status.text = "读取卡上文件…"
        summary.text = ""
        picked.clear()
        dlQueue.clear()
        dlJob?.cancel()
        dlJob = null
        cellSt.clear()
        cellMsg.clear()
        cellFrac.clear()
        cellViews.clear()
        thumbs.clear()
        downloadBtn.text = "下载所选"
        synchronized(thumbLock) {
            thumbWanted.clear()
            thumbDone.clear()
            thumbTries.clear()
            thumbWorker?.cancel()
            thumbWorker = null
        }
        cancelBtn.visibility = View.GONE
        totalBar.visibility = View.GONE

        scope.launch {
            // 相机可能已自己漂回 rec（rec 下列目录和取文件都不通），先确保 play
            if (client.currentMode() != "play") client.ensurePlayMode { Log.i(TAG, it) }
            // 官方 App 的顺序：先问 content_info（建索引时给 -1，说明还在忙），再列一页
            val info = runCatching { client.contentInfo() }.getOrNull()
            val infoRaw = info?.second ?: ""
            if (infoRaw.contains("err_db")) {
                status.text = "相机媒体库报 err_db（卡上索引坏了，需在机身重建）"
                title.text = "卡上文件"
                return@launch
            }
            if (info != null && info.first < 0) status.text = "相机还在建索引（total=-1），等一下再刷新"
            // RAW 要先让相机愿意发，否则 RAW 项在目录里没有原图 URL
            runCatching { client.enableRawSend(true) }

            // 总数只认 contentInfo 的 `total_content_number`（相机媒体库真值）；
            // 拿不到（相机忙时回 err_busy）才退回 Browse 的 TotalMatches 兜底。
            var total0 = info?.first ?: -1
            if (total0 <= 0) total0 = runCatching { client.browse(1, 0).total }.getOrDefault(-1)

            // 相机 DLNA 是**升序**返回（115-1600 → 115-1611 …），第 0 页永远是最老的；
            // 新拍的落在页外 —— 这就是"拍完进相册看不到新文件"的真因。
            // **而 `TotalMatches` 在分页请求里只反映"这一窗口"的条数（实测 total=50），不能拿来判有没有下一页。**
            // 注意适用范围：这条只在 G9（固件 V3.00）上实测过；S5、GH5 等机型没有验证，
            // 换机型复测之前不要当通用结论用。
            // 唯一可靠的结束条件是"本页返回条数 < 每页条数"，所以从最新那页起逐页往后取到取完为止。
            // 卡里文件过千时不全取：只回看最新 [maxItems] 条，标题会标出截断。
            val pageSize = 50
            val maxItems = 200
            val from = if (total0 > maxItems) total0 - maxItems else 0
            val collected = ArrayList<G9Client.G9Item>()
            var start = from
            var pages = 0
            while (pages < 4 && collected.size < maxItems) {
                val p = runCatching { client.browse(pageSize, start) }.getOrNull() ?: break
                pages++
                if (p.items.isEmpty()) break
                collected += p.items
                start += p.items.size
                if (p.items.size < pageSize) break
            }
            if (collected.isEmpty()) {
                if (total0 == 0) {
                    status.text = "卡上没有文件"
                    title.text = "共 0 个"
                } else {
                    status.text = "读不到目录（相机可能没在 play 模式）"
                    title.text = "卡上文件"
                }
                return@launch
            }
            items = collected.reversed()
            val total = if (total0 > 0) total0 else items.size
            title.text = if (total > items.size) "共 $total 个 · 显示最新 ${items.size}" else "共 $total 个"
            Log.i(TAG, "目录：content_info total=$total0，取到 ${items.size} 条（$pages 页，起始 $from）")
            // 视频识别诊断（保留）：视频格没首帧/没播放键时，先看这几行判断它被当成了什么
            items.take(10).forEach {
                Log.i(TAG, "  条目 ${it.title} video=${it.isVideo} size=${it.size} org=${it.originalUrl ?: "-"} thumb=${it.thumbUrl ?: "-"}")
            }

            // 手机里已有的同名文件 → 直接标"已存"，不用再下一次
            savedNames = querySavedNames()
            for (it in items) {
                cellSt[it.id] = if (savedNames.contains(baseName(it.title))) St.SAVED else St.IDLE
            }

            val vCount = items.count { it.isVideo }
            val pCount = items.size - vCount
            // 口径必须和标题一致：标题写"显示最新 200"时，这里的图/视频也只是这 200 条里的，
            // 不加这句的话两处数字对不上（标题说共 84 个，底栏加起来只有 200 以内的那部分）
            status.text =
                if (total > items.size) "图 $pCount / 视频 $vCount（仅最新 ${items.size}）"
                else "图 $pCount / 视频 $vCount"

            adapterRef = Adapter()
            grid.adapter = adapterRef
            refreshSummary()
        }
    }

    /**
     * 手机媒体库里已存在的文件 —— **只比基名，不比扩展名**。
     *
     * 踩过的坑：相机的 DLNA `dc:title` 是 `115-1600`（**不带扩展名**，照片视频都不带），
     * 而落进媒体库后系统会补成 `115-1600.jpg`。按完整文件名比对，照片永远匹配不上，
     * 于是手机里明明有、界面还显示"可传"（实测只匹配到两条视频，因为视频那边补了 `.MOV`）。
     *
     * 重名副本 `115-1600 (1).jpg` 去掉 ` (n)` 后缀后与原件同基名 —— 同一张原片，算已存。
     */
    private fun querySavedNames(): HashSet<String> {
        val out = HashSet<String>()
        for (uri in listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )) {
            runCatching {
                contentResolver.query(
                    uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf("%G9Remote%"), null
                )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out.add(baseName(it)) } }
            }
        }
        return out
    }

    /** `115-1600 (2).jpg` → `115-1600`；`115-1642.MOV` → `115-1642` */
    private fun baseName(name: String): String =
        name.substringBeforeLast('.').replace(Regex("\\s*\\(\\d+\\)$"), "").trim()

    /** 落进媒体库时用的文件名：相机标题没扩展名，必须按类型补上，播放器/相册才认 */
    private fun savedNameOf(item: G9Client.G9Item): String = when {
        item.title.contains('.') -> item.title
        // 视频按原片 URL 的真实扩展名落（G9 可录 MOV 也可录 MP4，一律写 .MOV 会让播放器按错了容器解）
        item.isVideo -> item.title + run {
            val e = item.originalUrl?.substringAfterLast('.', "")?.uppercase() ?: ""
            if (e == "MP4" || e == "MOV") ".$e" else ".MOV"
        }
        else -> item.title + ".jpg"
    }

    // ------------------------------------------------------------------ 缩略图

    private fun enqueueThumb(id: String) {
        synchronized(thumbLock) {
            if (id in thumbDone || thumbWanted.contains(id)) return
            if (thumbWanted.size > 80) return      // 防极端堆积；滚动停下时 retryVisibleMissing 会清队列
            thumbWanted.add(id)
            if (thumbWorker?.isActive != true) {
                thumbWorker = scope.launch(Dispatchers.IO) { thumbLoop() }
            }
        }
    }

    /**
     * 把当前可见但还没图的格子重新排进队列，并**清空队列**：
     * 快速滑过去那几十个请求已经不在屏幕上了，继续伺候它们只会挤占 play 的短窗口。
     * 同时清掉"失败过就永不重试"的死标记（thumbDone / thumbTries）。
     */
    private fun retryVisibleMissing() {
        val missing = ArrayList<String>()
        for (i in 0 until grid.childCount) {
            val cell = grid.getChildAt(i) ?: continue
            val id = cell.tag as? String ?: continue
            if (thumbs[id] == null) missing.add(id)
        }
        if (missing.isEmpty()) return
        synchronized(thumbLock) {
            thumbWanted.clear()
            for (id in missing) {
                thumbDone.remove(id)
                thumbTries.remove(id)
                if (!thumbWanted.contains(id)) thumbWanted.addLast(id)
            }
            if (thumbWorker?.isActive != true) {
                thumbWorker = scope.launch(Dispatchers.IO) { thumbLoop() }
            }
        }
    }

    private suspend fun thumbLoop() {
        while (true) {
            val cur = synchronized(thumbLock) {
                val id = thumbWanted.removeFirstOrNull()
                if (id == null) thumbWorker = null
                id
            } ?: return

            val item = items.firstOrNull { it.id == cur }
            val url = item?.thumbUrl
            if (item != null && url != null) {
                // 视频：同一地址 + X-CONVERT: SmallSize，相机把首帧当 640×360 JPEG 给（约 44 KB）
                val bytes = client.fetchBytes(url, item.thumbConvert)
                val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp != null) {
                    withContext(Dispatchers.Main) {
                        thumbs[cur] = bmp
                        (cellViews[cur]?.getChildAt(0) as? ImageView)?.setImageBitmap(bmp)
                    }
                } else {
                    // 拿不到（多半 404 = 相机这一秒不在 play）不是这张图坏了，排回队尾再试
                    var retry = false
                    var tries = 0
                    synchronized(thumbLock) {
                        val n = (thumbTries[cur] ?: 0) + 1
                        thumbTries[cur] = n
                        tries = n
                        retry = n < 3
                        if (!retry) thumbDone.add(cur) else thumbWanted.addLast(cur)
                    }
                    // 不记日志的话，"这一格为什么一直不显示"永远查不出来
                    Log.i(TAG, "缩略图 $cur 取不到（第 $tries 次）" + if (retry) "，排回队尾" else "，放弃")
                    if (retry) {
                        delay(1200)
                        continue
                    }
                }
            }
            synchronized(thumbLock) { thumbDone.add(cur) }
            delay(250)
        }
    }

    // ------------------------------------------------------------------ 下载

    private fun enqueueAll() {
        val ids = items.filter { cellSt[it.id] == St.IDLE || cellSt[it.id] == St.FAILED }.map { it.id }
        if (ids.isEmpty()) {
            toast("没有可下载的了")
            return
        }
        enqueue(ids, clearPickedAfter = true)
    }

    private fun enqueue(ids: List<String>, clearPickedAfter: Boolean = false) {
        var queued = 0
        for (id in ids) {
            val st = cellSt[id]
            if (st == St.SAVED || st == St.RUNNING || st == St.QUEUED) continue
            cellSt[id] = St.QUEUED
            cellMsg.remove(id)
            cellFrac.remove(id)
            dlQueue.addLast(id)
            queued++
        }
        if (clearPickedAfter) picked.clear()
        adapterRef?.notifyDataSetChanged()
        refreshSummary()
        if (queued == 0) {
            toast("这些都已在传或在手机里了")
            return
        }
        if (dlJob?.isActive != true) {
            dlCancelled = false
            dlJob = scope.launch { downloadLoop() }
        }
    }

    private fun cancelDownloads() {
        Log.i(TAG, "点了取消：队列 ${dlQueue.size}，job=${dlJob?.isActive}")
        dlCancelled = true
        dlQueue.clear()
        dlJob?.cancel()
        dlJob = null
        for (it in items) {
            val st = cellSt[it.id]
            if (st == St.QUEUED || st == St.RUNNING) {
                cellSt[it.id] = St.FAILED
                cellMsg[it.id] = "已取消"
                cellFrac.remove(it.id)
            }
        }
        adapterRef?.notifyDataSetChanged()
        cancelBtn.visibility = View.GONE
        downloadAllBtn.visibility = View.VISIBLE
        totalBar.visibility = View.GONE
        status.text = "已取消下载"
        refreshSummary()
    }

    /**
     * 串行下载循环。**必须串行**：相机一次只伺候一个连接，
     * 并发时实测会被掐成 0 字节 EOF（历史上 EOFException size=0 的来源）。
     */
    private suspend fun downloadLoop() {
        val totalCount = dlQueue.size
        var idx = 0
        cancelBtn.visibility = View.VISIBLE
        downloadAllBtn.visibility = View.GONE   // 顶栏宽度有限，传的时候把它收起来给"取消"让位
        totalBar.visibility = View.VISIBLE
        totalBar.progress = 0
        try {
            while (true) {
                // 取消后不要再领下一项（removeFirstOrNull 不是挂起函数，不会自己抛）
                currentCoroutineContext().ensureActive()
                val id = dlQueue.removeFirstOrNull() ?: break
                idx++
                val item = items.firstOrNull { it.id == id } ?: continue
                val url = item.originalUrl

                if (url == null) {
                    cellSt[id] = St.FAILED
                    cellMsg[id] = "目录里没有原图 URL"
                    notifyCell(id)
                    continue
                }
                if (item.size > MAX_DIRECT) {
                    cellSt[id] = St.FAILED
                    cellMsg[id] = "超过 4 GB，只能拔卡用读卡器"
                    notifyCell(id)
                    continue
                }

                cellSt[id] = St.RUNNING
                cellFrac[id] = 0f
                notifyCell(id)

                // 相机自己会从 play 漂回 rec；rec 下文件服务对任何文件都 404，
                // 所以**每个文件前**都要确认还在 play
                if (client.currentMode() != "play") {
                    status.text = "相机掉回 rec，切回 play 再传…"
                    client.ensurePlayMode { Log.i(TAG, it) }
                }

                val started = System.currentTimeMillis()
                var lastUi = 0L
                val ok = try {
                    fetchToGallery(item, url) { got ->
                        val now = System.currentTimeMillis()
                        if (now - lastUi >= 200) {
                            lastUi = now
                            val sec = ((now - started) / 1000.0).coerceAtLeast(0.1)
                            val mbps = got / 1048576.0 / sec
                            val known = item.size > 0
                            val frac = if (known) (got.toFloat() / item.size).coerceIn(0f, 1f) else 0f
                            runOnUiThread {
                                cellFrac[id] = frac
                                applyCellProgress(id, frac, known)
                                status.text = String.format(
                                    Locale.US, "传 %d/%d：%s · %.1f MB · %.1f MB/s",
                                    idx, totalCount, item.title, got / 1048576.0, mbps
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e          // 取消要一路抛到 downloadLoop 的 catch，别再当"失败"处理
                } catch (e: Exception) {
                    Log.i(TAG, "传这一项出错：${item.title} ${e.javaClass.simpleName}")
                    false
                }

                if (ok) {
                    cellSt[id] = St.SAVED
                    cellFrac[id] = 1f
                    cellMsg[id] = "已存"
                    savedNames.add(baseName(item.title))
                } else {
                    cellSt[id] = St.FAILED
                    cellMsg[id] = "中断，可重试"
                    cellFrac.remove(id)
                }
                notifyCell(id)
                totalBar.progress = (idx * 1000 / totalCount.coerceAtLeast(1))
                refreshSummary()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "下载循环异常：${e.javaClass.simpleName} ${e.message}")
        } finally {
            if (dlQueue.isEmpty()) {
                cancelBtn.visibility = View.GONE
                downloadAllBtn.visibility = View.VISIBLE
                totalBar.visibility = View.GONE
            }
        }

        val saved = items.count { cellSt[it.id] == St.SAVED }
        val failed = items.count { cellSt[it.id] == St.FAILED }
        status.text = (if (dlCancelled) "已取消：已存 $saved 个" else "完成：已存 $saved 个") +
            if (failed > 0) " · 未成 $failed 个（点格子可重传）" else ""
        refreshSummary()
    }

    /**
     * 原片落进手机媒体库（Pictures/G9Remote、Movies/G9Remote），
     * 系统相册/剪辑软件能直接看到，而不是躺在 App 私有目录里。
     */
    private suspend fun fetchToGallery(
        item: G9Client.G9Item,
        url: String,
        onProgress: (Long) -> Unit
    ): Boolean {
        val tmp = File(cacheDir, item.title)
        return try {
            val n = client.downloadResume(url, tmp, onProgress)
            if (n <= 0) return false
            val isVideo = item.isVideo || url.endsWith(".MP4", true) || url.endsWith(".MOV", true)
            // G9 可录 MOV 也可录 MP4，MIME 要跟着真实容器走，否则相册/播放器识别不对
            val mime = if (!isVideo) "image/jpeg"
                       else if (url.endsWith(".MP4", true)) "video/mp4"
                       else "video/quicktime"
            val rel = if (isVideo) "Movies/G9Remote" else "Pictures/G9Remote"
            val fname = savedNameOf(item)

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fname)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val collection =
                if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val uri = contentResolver.insert(collection, values) ?: return false
            contentResolver.openOutputStream(uri)?.use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            } ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            Log.i(TAG, "已存媒体库：$rel/$fname（$n 字节）")
            true
        } catch (e: CancellationException) {
            // 取消不是失败：必须往外抛，绝不能被当成"这一项坏了"咽掉
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "下载失败 ${item.title}：${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            tmp.delete()
        }
    }

    // ------------------------------------------------------------------ UI 刷新

    private fun refreshSummary() {
        val total = items.size
        if (total == 0) {
            summary.text = ""
            downloadAllBtn.alpha = 0.4f
            return
        }
        val saved = items.count { cellSt[it.id] == St.SAVED }
        val failed = items.count { cellSt[it.id] == St.FAILED }
        val busy = items.count { cellSt[it.id] == St.QUEUED || cellSt[it.id] == St.RUNNING }
        val can = items.count {
            val s = cellSt[it.id]
            (s == St.IDLE || s == St.FAILED) && it.size <= MAX_DIRECT
        }
        summary.text = "可传 $can · 已存 $saved" +
                (if (failed > 0) " · 待重试 $failed" else "") +
                (if (busy > 0) " · 进行中 $busy" else "")
        downloadAllBtn.alpha = if (can > 0) 1f else 0.4f
        downloadBtn.text = if (picked.isEmpty()) "下载所选" else "下载所选 (${picked.size})"
        downloadBtn.alpha = if (picked.isEmpty()) 0.45f else 1f
    }

    private fun notifyCell(id: String) {
        val cell = cellViews[id] ?: return
        val item = items.firstOrNull { it.id == id } ?: return
        bindCell(cell, item)
    }

    /** 进度就地更新：只改那一格的细线，不重绘整表。 */
    private fun applyCellProgress(id: String, frac: Float, known: Boolean) {
        val cell = cellViews[id] ?: return
        val bar = cell.getChildAt(2) as ProgressBar
        bar.visibility = View.VISIBLE
        bar.isIndeterminate = !known
        if (known) bar.progress = (frac * 1000).toInt()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ 网格

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            val gv = parent as? GridView
            val gw = if (gv != null) gv.width / gv.numColumns.coerceAtLeast(1) else 0
            val cell = (convertView as? FrameLayout) ?: buildCell(if (gw > 0) gw else cellH * 4 / 3)
            val old = cell.tag as? String
            if (old != null && old != item.id) cellViews.remove(old)
            cell.tag = item.id
            cellViews[item.id] = cell
            bindCell(cell, item)
            return cell
        }
    }

    /**
     * 一格的结构。**子 View 索引是绑定契约**（[bindCell] 与 [applyCellProgress] 都按它取）：
     *
     *     [0] ImageView   缩略图
     *     [1] TextView    底部文件名条
     *     [2] ProgressBar 底部进度细线（3dp）
     *     [3] TextView    右上 ✓ 勾选
     *     [4] TextView    中心 ▶（视频，压深底圆）
     *     [5] TextView    左上角标（已存 / 失败 / 排队）
     */
    private fun buildCell(colW: Int): FrameLayout = FrameLayout(this).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, colW * 3 / 4)
        setPadding(dp(2), dp(2), dp(2), dp(2))

        addView(ImageView(this@GalleryActivity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#1AFFFFFF"))
        })
        addView(TextView(this@GalleryActivity).apply {      // 文件名条
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { bottomMargin = dp(3) }
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(dp(5), dp(2), dp(5), dp(2))
            setTextColor(Color.WHITE)
            textSize = 9.5f
            maxLines = 1
        })
        addView(ProgressBar(this@GalleryActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM
            )
            max = 1000
            progress = 0
            progressDrawable = getDrawable(R.drawable.bar_progress)
            visibility = View.GONE
        })
        addView(TextView(this@GalleryActivity).apply {      // 勾选
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(0, dp(4), dp(5), 0) }
            text = "✓"
            setTextColor(Color.parseColor("#FF35D0A5"))
            textSize = 17f
            visibility = View.GONE
        })
        addView(TextView(this@GalleryActivity).apply {      // 视频 ▶
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_circle)
            text = "▶"
            setTextColor(Color.parseColor("#E6FFFFFF"))
            textSize = 12f
            visibility = View.GONE
        })
        addView(TextView(this@GalleryActivity).apply {      // 角标
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { setMargins(dp(5), dp(4), 0, 0) }
            setPadding(dp(6), dp(2), dp(6), dp(2))
            setTextColor(Color.WHITE)
            textSize = 10f
            maxLines = 1
            visibility = View.GONE
        })
    }

    private fun bindCell(cell: FrameLayout, item: G9Client.G9Item) {
        val img = cell.getChildAt(0) as ImageView
        val label = cell.getChildAt(1) as TextView
        val bar = cell.getChildAt(2) as ProgressBar
        val check = cell.getChildAt(3) as TextView
        val play = cell.getChildAt(4) as TextView
        val badge = cell.getChildAt(5) as TextView

        val bmp = thumbs[item.id]
        if (bmp != null) img.setImageBitmap(bmp) else img.setImageDrawable(null)
        // 视频相机不给缩略图，给一块暖色底 + ▶，和照片一眼分开
        img.setBackgroundColor(
            if (item.isVideo) Color.parseColor("#33FF7043") else Color.parseColor("#1AFFFFFF")
        )
        if (bmp == null && item.thumbUrl != null) enqueueThumb(item.id)
        play.visibility = if (item.isVideo) View.VISIBLE else View.GONE

        label.text = item.title
        val st = cellSt[item.id] ?: St.IDLE
        val isPicked = picked.contains(item.id)
        img.alpha = if (isPicked) 1f else 0.62f
        check.visibility = if (isPicked) View.VISIBLE else View.GONE

        // 角标 + 进度细线：把"行式列表才装得下的信息"压进格子
        when (st) {
            St.SAVED -> {
                badge.visibility = View.VISIBLE
                badge.text = "已存"
                badge.setBackgroundColor(Color.parseColor("#CC1F6F5A"))
                bar.visibility = View.GONE
            }
            St.FAILED -> {
                badge.visibility = View.VISIBLE
                badge.text = cellMsg[item.id] ?: "失败"
                badge.setBackgroundColor(Color.parseColor("#CC8A5A00"))
                bar.visibility = View.GONE
            }
            St.QUEUED -> {
                badge.visibility = View.VISIBLE
                badge.text = "排队"
                badge.setBackgroundColor(Color.parseColor("#99000000"))
                bar.visibility = View.GONE
            }
            St.RUNNING -> {
                badge.visibility = View.GONE
                bar.visibility = View.VISIBLE
                val known = item.size > 0
                bar.isIndeterminate = !known
                if (known) bar.progress = ((cellFrac[item.id] ?: 0f) * 1000).toInt()
            }
            St.IDLE -> {
                badge.visibility = View.GONE
                bar.visibility = View.GONE
                if (item.size > MAX_DIRECT) {
                    badge.visibility = View.VISIBLE
                    badge.text = "需读卡器"
                    badge.setBackgroundColor(Color.parseColor("#CC8A5A00"))
                }
            }
        }

        cell.setOnClickListener {
            when (cellSt[item.id]) {
                St.SAVED -> toast("已在手机里：${savedNameOf(item)}")
                St.RUNNING, St.QUEUED -> toast("正在传，等它传完或点取消")
                else -> {
                    if (!picked.remove(item.id)) picked.add(item.id)
                    bindCell(cell, item)
                    refreshSummary()
                }
            }
        }
        // 长按 = 直接传这一格（省掉勾选再点按钮）
        cell.setOnLongClickListener {
            when (cellSt[item.id]) {
                St.SAVED -> toast("已在手机里")
                St.RUNNING, St.QUEUED -> toast("正在传")
                else -> enqueue(listOf(item.id))
            }
            true
        }
    }

    private companion object {
        const val TAG = "G9Remote"
    }
}
