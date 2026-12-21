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
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * 相册页 —— **和监看分开的一件事**。
 *
 * 进来之前 MainActivity 已经把相机切到 play、停了图传；这里只做三件事：
 * 列卡上的文件 → 让人勾选 → 把选中的原图下载到手机。
 * 退出（返回）由 MainActivity.onResume 负责切回 rec 并续推流。
 *
 * 协议约束（实测）：
 * - 卡上文件只能在 play 模式读；开着卡就没有图传，这不是 bug。
 * - 目录只取一页（≤50 条）：批量翻页会把相机 HTTP 栈打死（g9-protocol.md §12）。
 * - 文件 URL 必须从 <res> 原样取，别拼。
 */
class GalleryActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = MainActivity.client

    private lateinit var grid: GridView
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var downloadBtn: TextView

    private var items = listOf<G9Client.G9Item>()
    private val picked = LinkedHashSet<String>()
    private var adapterRef: Adapter? = null
    private var thumbJobs: List<Job> = emptyList()

    /**
     * 缩略图按"滚到跟前才取"来做（PanaControl 的 Cards 页用 `loading="lazy"`，同一个道理）。
     *
     * 之前取的是 `items.take(18)` —— 那 18 个永远是列表最前面的 18 张照片，
     * 视频排在 1642 之后，**永远轮不到**，所以视频格子一直空着。
     * 现在改成滚到哪取到哪：一个串行队列 + 滚动监听补充。
     */
    private val thumbWanted = ArrayDeque<String>()
    private val thumbDone = HashSet<String>()
    private val thumbLock = Any()
    private var thumbWorker: Job? = null

    /** 重试计数：404 只说明"这一秒相机不在 play"，不是这张图坏了，拉回 play 后要再试 */
    private val thumbTries = HashMap<String, Int>()
    private var keepPlayJob: Job? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 单格图高：按列宽 4:3 算，跟列宽一起决定，写死会让横竖屏都错位 */
    private var cellH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)
        grid = findViewById(R.id.galleryGrid)
        title = findViewById(R.id.galleryTitle)
        status = findViewById(R.id.galleryStatus)
        downloadBtn = findViewById(R.id.galleryDownload)

        // GridView 不给 columnWidth 时，MATCH_PARENT 的子项会被测成整屏宽，
        // 列宽算错 → 横向留出巨大空隙、纵向挤在一起。这里按屏宽自己算列宽。
        run {
            val dm = resources.displayMetrics
            val sidePad = dp(18) * 2
            val span = dp(4)
            val cols = if (dm.widthPixels > dm.heightPixels) 6 else 3
            val colW = ((dm.widthPixels - sidePad - span * (cols - 1)) / cols).coerceAtLeast(dp(80))
            cellH = colW * 3 / 4
            grid.numColumns = cols
            // columnWidth 只当"期望列宽"，再由 STRETCH_COLUMN_WIDTH 均分到整屏，
            // 否则算出的列宽和 GridView 实际布的列会对不上，右侧留一条空。
            grid.columnWidth = 1
            grid.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        }

        findViewById<View>(R.id.galleryBack).setOnClickListener { finish() }
        findViewById<View>(R.id.galleryRefresh).setOnClickListener { load() }
        downloadBtn.setOnClickListener { scope.launch { downloadPicked() } }

        // 滚到哪取到哪：GridView 只告诉我们"第一个可见 / 可见几个"，前后各多备 6 格
        grid.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, state: Int) {}
            override fun onScroll(v: android.widget.AbsListView?, first: Int, visible: Int, total: Int) {
                requestVisible(first, visible)
            }
        })

        load()
        startKeepPlay()
    }

    /**
     * **play 看门狗 —— 相册页能不能用全看这个。**
     *
     * 实测：相机进 play 之后大约 **10 秒**就自己漂回 rec（同一文件 3 s 时 200、11 s 时 404）。
     * 而列目录 + 串行取 18 张缩略图轻松超过 10 秒，于是就出现"整页缩略图全空、
     * 外部 curl 同一个 URL 也是 404"的怪象 —— 不是图坏了，是相机不在 play 了。
     *
     * 对策照 PanaControl 的 `_hold_playback()`：每 5 秒查一次 `cammode`，
     * 不在 play 就补一次 `playmode`（内部自带 8 秒节奏，不会连发）。
     */
    private fun startKeepPlay() {
        keepPlayJob?.cancel()
        keepPlayJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(5000)
                val mode = runCatching { client.currentMode() }.getOrDefault("")
                if (mode.isNotEmpty() && mode != "play") {
                    runOnUiThread { Log.i("G9Remote", "相册：相机漂回 $mode，拉回 play") }
                    client.ensurePlayMode { Log.i("G9Remote", it) }
                    // 拉回来以后把"404 过"的排回队列，让它们重取
                    synchronized(thumbLock) {
                        thumbDone.clear()
                        thumbTries.clear()
                        thumbWanted.clear()
                        thumbWorker?.cancel()
                        thumbWorker = null
                    }
                    runOnUiThread {
                        val f = grid.firstVisiblePosition
                        val v = grid.childCount
                        requestVisible(f, v)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        thumbJobs.forEach { it.cancel() }
        synchronized(thumbLock) { thumbWorker = null }
        keepPlayJob = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 列表

    private fun load() {
        status.text = "读取卡上文件…"
        picked.clear()
        grid.adapter = null
        scope.launch {
            // 相机可能已自己漂回 rec（rec 下列目录和取文件都不通），先确保 play
            if (client.currentMode() != "play") client.ensurePlayMode { Log.i("G9Remote", it) }
            // 官方 App 的顺序：先问 content_info（相机建索引时给 -1，说明还在忙），再列一页
            val info = runCatching { client.contentInfo() }.getOrNull()
            val infoRaw = info?.second ?: ""
            if (infoRaw.contains("err_db")) {
                status.text = "相机媒体库报 err_db（卡上索引坏了，需要在机身上重建）"
                title.text = "卡上文件"
                return@launch
            }
            if (info != null && info.first < 0) {
                status.text = "相机还在建索引（total=-1），等一下再刷新"
            }
            // RAW 要先让相机愿意发，否则 RAW 项在目录里没有原图 URL
            runCatching { client.enableRawSend(true) }

            val page = runCatching { client.browse(50) }.getOrNull()
            if (page == null) {
                status.text = "读不到目录（相机可能没在 play 模式）"
                title.text = "卡上文件"
                return@launch
            }
            items = page.items
            val total = if (page.total >= 0) page.total else (info?.first ?: -1)
            title.text = if (total >= 0) "卡上文件 · 共 $total 个" else "卡上文件"
            val vCount = items.count { it.isVideo }
            val pCount = items.size - vCount
            status.text = when {
                items.isEmpty() && total == 0 -> "卡上这一页没有文件"
                items.isEmpty() && total > 0 -> "总数 $total 但这一页没解析出条目（目录结构可能和预期不同）"
                total > items.size ->
                    "只取最新一页 ${items.size} 个（共 $total，不翻页以免相机撑死）· 图 $pCount / 视频 $vCount"
                else -> "共 ${items.size} 个 · 图 $pCount / 视频 $vCount · 点选后下载"
            }
            synchronized(thumbLock) {
                thumbWanted.clear()
                thumbDone.clear()
                thumbTries.clear()
                thumbWorker?.cancel()
                thumbWorker = null
            }
            val adapter = Adapter()
            adapterRef = adapter
            grid.adapter = adapter
            requestVisible(0, 18)        // 首屏先排 18 格，其余等滚动
            refreshDownloadBtn()
        }
    }

    /**
     * 缩略图请求：把 [first]..[first+visible] 前后各 6 格排进串行队列。
     *
     * 相机 DLNA 侧扛不住并发——实测连发 5~15 个请求就能把它的 HTTP 栈打死
     * （回 `000` / 0 字节，严重时卡 LUMIX logo 要抠电池），所以真正的取图是一个一个来的：
     * 这里只排队，取由 [thumbLoop] 串行做，每张之间停 250 ms。
     */
    private fun requestVisible(first: Int, visible: Int) {
        if (items.isEmpty()) return
        val from = (first - 6).coerceAtLeast(0)
        val to = (first + visible + 6).coerceAtMost(items.size)
        if (from >= to) return
        synchronized(thumbLock) {
            var added = false
            for (i in from until to) {
                val id = items[i].id
                if (id in thumbDone || thumbWanted.contains(id)) continue
                thumbWanted.add(id)
                added = true
            }
            if (added && thumbWorker?.isActive != true) {
                thumbWorker = scope.launch(Dispatchers.IO) { thumbLoop() }
            }
        }
    }

    private suspend fun thumbLoop() {
        while (true) {
            var id: String? = null
            synchronized(thumbLock) {
                id = thumbWanted.removeFirstOrNull()
                if (id == null) thumbWorker = null
            }
            val cur = id ?: return
            val item = items.firstOrNull { it.id == cur }
            if (item != null) {
                val url = item.thumbUrl
                if (url != null) {
                    // 视频：同一地址 + X-CONVERT: SmallSize，相机把首帧当 640×360 JPEG 给（约 44 KB）
                    val bytes = client.fetchBytes(url, item.thumbConvert)
                    if (bytes != null) {
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                adapterRef?.setThumb(item.id, bmp)
                            }
                        }
                    } else {
                        // 拿不到（多半 404 = 相机这一秒不在 play）不是这张图坏了，排回队尾再试
                        var retry = false
                        synchronized(thumbLock) {
                            val n = (thumbTries[cur] ?: 0) + 1
                            thumbTries[cur] = n
                            retry = n < 3
                            if (!retry) thumbDone.add(cur)
                            if (retry) thumbWanted.addLast(cur)
                        }
                        if (retry) {
                            delay(1200)
                            continue
                        }
                    }
                }
            }
            synchronized(thumbLock) { thumbDone.add(cur) }
            delay(250)
        }
    }

    private fun toggle(item: G9Client.G9Item) {
        if (!picked.remove(item.id)) picked.add(item.id)
        adapterRef?.notifyDataSetChanged()
        refreshDownloadBtn()
    }

    private fun refreshDownloadBtn() {
        downloadBtn.text = if (picked.isEmpty()) "下载所选" else "下载所选 (${picked.size})"
        downloadBtn.alpha = if (picked.isEmpty()) 0.4f else 1f
    }

    // ------------------------------------------------------------------ 下载

    private suspend fun downloadPicked() {
        val targets = items.filter { picked.contains(it.id) }
        if (targets.isEmpty()) {
            status.text = "先勾选要传的文件"
            return
        }
        var done = 0
        var fail = 0
        // 相机一次只肯伺候一个连接：缩略图任务还在跑时开下载，实测会被它掐成 0 字节 EOF。
        // 所以下载一开始就把取略图的任务全停掉。
        thumbJobs.forEach { it.cancel() }
        thumbJobs = emptyList()
        synchronized(thumbLock) {
            thumbWanted.clear()
            thumbWorker?.cancel()
            thumbWorker = null
        }
        for ((index, item) in targets.withIndex()) {
            val url = item.originalUrl
            if (url == null) {
                fail++
                Log.i("G9Remote", "跳过 ${item.title}：目录里没有原图 URL")
                continue
            }
            status.text = "传 ${index + 1}/${targets.size}：${item.title}…"
            // 相机自己会从 play 漂回 rec；而 rec 下文件服务对任何文件都回 404（实测），
            // 所以**每一张下载前**都要确认还在 play，不能只在进页时切一次
            if (client.currentMode() != "play") {
                status.text = "相机掉回 rec，切回 play 再传…"
                client.ensurePlayMode { Log.i("G9Remote", it) }
            }
            val ok = runCatching {
                // 每 256KB 才刷一次条：视频是几百 MB，64KB 一次会把主线程刷爆
                var lastShown = 0L
                fetchToGallery(item, url) { got ->
                    if (got - lastShown >= 256 * 1024) {
                        lastShown = got
                        runOnUiThread {
                            status.text =
                                "传 ${index + 1}/${targets.size}：${item.title} ${got / 1048576.0} MB"
                        }
                    }
                }
            }.getOrDefault(false)
            if (ok) done++ else fail++
        }
        status.text = "完成：成功 $done 个" + if (fail > 0) " · 失败 $fail 个" else ""
        for (t in targets) picked.remove(t.id)
        adapterRef?.notifyDataSetChanged()
        refreshDownloadBtn()
    }

    /**
     * 原图落进手机媒体库（Pictures/G9Remote、Movies/G9Remote），
     * 这样系统相册/剪辑软件能直接看到，而不是躺在 App 私有目录里。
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
            val mime = if (isVideo) "video/quicktime" else "image/jpeg"
            val rel = if (isVideo) "Movies/G9Remote" else "Pictures/G9Remote"
            // 视频标题是相机给的 115-1622（没有扩展名），落库时补上 .MOV，播放器才认
            val fname =
                if (isVideo && !item.title.contains('.')) item.title + ".MOV" else item.title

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
            val resolver = contentResolver
            val uri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            Log.i("G9Remote", "已存媒体库：$rel/${item.title}（$n 字节）")
            true
        } catch (e: Exception) {
            Log.i("G9Remote", "下载失败 ${item.title}：${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            tmp.delete()
        }
    }

    // ------------------------------------------------------------------ 网格

    private inner class Adapter : BaseAdapter() {
        private val thumbs = HashMap<String, Bitmap>()

        fun setThumb(id: String, bmp: Bitmap?) {
            if (bmp == null) return
            thumbs[id] = bmp
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            val gv = parent as? GridView
            val gw = if (gv != null) gv.width / gv.numColumns.coerceAtLeast(1) else 0
            val cell = (convertView as? FrameLayout) ?: buildCell(if (gw > 0) gw else cellH * 4 / 3)
            val img = cell.getChildAt(0) as ImageView
            val name = cell.getChildAt(1) as TextView
            val mark = cell.getChildAt(2) as TextView
            val play = cell.getChildAt(3) as TextView

            val bmp = thumbs[item.id]
            if (bmp != null) img.setImageBitmap(bmp) else img.setImageDrawable(null)
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            // 视频相机不给缩略图，给它一块暖色底 + 名称条里的 MOV 标记，和照片一眼分开
            img.setBackgroundColor(
                if (item.isVideo) Color.parseColor("#33FF7043") else Color.parseColor("#1AFFFFFF")
            )
            img.alpha = if (picked.contains(item.id)) 1f else 0.72f
            name.text = when {
                item.isVideo && item.size > 0 ->
                    String.format(Locale.US, "%s · MOV · %.1f MB", item.title, item.size / 1048576.0)
                item.isVideo -> item.title + " · MOV"
                item.size > 0 ->
                    String.format(Locale.US, "%s · %.1f MB", item.title, item.size / 1048576.0)
                else -> item.title
            }
            mark.visibility = if (picked.contains(item.id)) View.VISIBLE else View.GONE
            play.visibility = if (item.isVideo) View.VISIBLE else View.GONE
            cell.setOnClickListener { toggle(item) }
            return cell
        }


        private fun buildCell(colW: Int): FrameLayout = FrameLayout(this@GalleryActivity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                colW * 3 / 4
            )
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(ImageView(this@GalleryActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#1AFFFFFF"))
            })
            addView(TextView(this@GalleryActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
                setBackgroundColor(Color.parseColor("#99000000"))
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setTextColor(Color.WHITE)
                textSize = 11f
                maxLines = 1
            })
            addView(TextView(this@GalleryActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { setMargins(0, dp(8), dp(8), 0) }
                text = "✓"
                setTextColor(Color.parseColor("#FF35D0A5"))
                textSize = 20f
                visibility = View.GONE
            })
            // 视频格中间那颗 ▶：相机不给视频缩略图，光靠暗色底不够一眼分清
            addView(TextView(this@GalleryActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
                text = "▶"
                setTextColor(Color.parseColor("#B3FFFFFF"))
                textSize = 28f
                visibility = View.GONE
            })
        }
    }
}
