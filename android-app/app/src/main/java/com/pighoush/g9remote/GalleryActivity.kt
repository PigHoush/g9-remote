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

        load()
    }

    override fun onDestroy() {
        scope.cancel()
        thumbJobs.forEach { it.cancel() }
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
            status.text = when {
                items.isEmpty() && total == 0 -> "卡上这一页没有文件"
                items.isEmpty() && total > 0 -> "总数 $total 但这一页没解析出条目（目录结构可能和预期不同）"
                total > items.size -> "只取最新一页 ${items.size} 个（共 $total，不翻页以免相机撑死）"
                else -> "共 ${items.size} 个 · 点选后下载"
            }
            val adapter = Adapter()
            adapterRef = adapter
            grid.adapter = adapter
            loadThumbs()
            refreshDownloadBtn()
        }
    }

    /** 缩略图走 DT/DS 小图，逐个异步取，不阻塞列表 */
    private fun loadThumbs() {
        thumbJobs.forEach { it.cancel() }
        thumbJobs = items.map { item ->
            scope.launch(Dispatchers.IO) {
                val url = item.thumbUrl ?: item.originalUrl ?: return@launch
                val bytes = client.fetchBytes(url) ?: return@launch
                val bmp: Bitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                launch(Dispatchers.Main) {
                    adapterRef?.setThumb(item.id, bmp)
                }
            }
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
            val ok = runCatching { fetchToGallery(item, url) { got ->
                runOnUiThread {
                    status.text = "传 ${index + 1}/${targets.size}：${item.title} ${got / 1024} KB"
                }
            } }.getOrDefault(false)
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
            val n = client.download(url, tmp, onProgress)
            if (n <= 0) return false
            val isVideo = url.endsWith(".MP4", true) || url.endsWith(".MOV", true)
            val mime = if (isVideo) "video/mp4" else "image/jpeg"
            val rel = if (isVideo) "Movies/G9Remote" else "Pictures/G9Remote"

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.title)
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

            val bmp = thumbs[item.id]
            if (bmp != null) img.setImageBitmap(bmp) else img.setImageDrawable(null)
            img.alpha = if (picked.contains(item.id)) 1f else 0.72f
            name.text = if (item.size > 0)
                String.format(Locale.US, "%s · %.1f MB", item.title, item.size / 1048576.0)
            else item.title
            mark.visibility = if (picked.contains(item.id)) View.VISIBLE else View.GONE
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
        }
    }
}
