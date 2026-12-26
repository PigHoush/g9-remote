package com.pighoush.g9remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.URL

/**
 * 松下 G9 遥控协议客户端（Wi-Fi / cam.cgi + UDP 图传 + DLNA）。
 *
 * 这一层只做协议，不认识界面。所有结论都来自 2026-12-21 的 G9 真机实测，
 * 详细依据见工程同级目录 `g9-protocol.md` §10。
 *
 * 三条铁律（踩过的坑，别改）：
 * 1. **设备 ID 必须固化**。相机同一时刻只认一个客户端 ID，谁最后拿到 `ok` 谁独占；
 *    换 ID 会把现有会话顶掉，还会把相机卡在 `err_others_requesting`。
 * 2. **握手要发两次**。第 1 次只回 `ok_under_research*`，隔 1–2 秒重发才回 `ok`。
 * 3. **请求必须串行、连接不许复用**。并发或长连接会把相机 HTTP 服务噎死
 *    （ping 通、:80 连不上，20–30 秒自愈）。所以这里用 Mutex + `Connection: close`。
 */
class G9Client(
    @Volatile var host: String = DEFAULT_HOST
) {
    companion object {
        const val DEFAULT_HOST = "192.168.54.1"

        /** 实测被这台 G9 接受的设备 ID（相机按它认主，改了就丢会话） */
        const val DEVICE_ID = "4D454930-0100-1000-8001-020A0003BD13"
        const val DEVICE_NAME = "pylumix"

        /** 图传 UDP 端口，相机往这里推整帧 JPEG */
        const val LIVEVIEW_PORT = 49152

        private const val CAM_BASE = "cam.cgi?mode="
        private const val DLNA_URL = "/Server0/CDS_control"
    }

    private val mutex = Mutex()
    /** 会话 ID：G9 握手回复里可能没有，有就带上下载请求（官方口径） */
    @Volatile var sessionId: String = ""

    /**
     * 上一份会话 ID。PanaControl 实测：出现 `err_busy` 之后 `session_id` 会变成 None，
     * 此时如果直接跳过 `stopstream`，相机就一直占着会话，之后每条命令都回 `err_busy`
     * **直到断电**。所以退出时宁可拿旧 ID 补发一次。
     */
    @Volatile private var staleSessionId: String = ""

    /** 最近一次模式切换的拒绝原文（`err_reject`/`err_busy`/…），给界面分类提示用 */
    @Volatile var lastModeErr: String = ""
    private var streamSetUp = false
    private var udpSocket: DatagramSocket? = null
    private var streamJob: Job? = null

    // ---------------------------------------------------------------- 基础请求

    /** 串行发一条 cam.cgi 请求，返回去掉 XML 声明后的原文；异常时返回 `ERR:...` */
    private suspend fun get(query: String, timeoutMs: Int = 8000): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("http://$host/$CAM_BASE$query").openConnection() as HttpURLConnection).apply {
                        connectTimeout = timeoutMs
                        readTimeout = timeoutMs
                        requestMethod = "GET"
                        // 关键：禁用长连接，否则挂死的连接会被连接池一直复用
                        setRequestProperty("Connection", "close")
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    body.substringAfter("?>", body)
                } catch (e: Exception) {
                    "ERR:${e.javaClass.simpleName}:${e.message ?: ""}"
                } finally {
                    conn?.disconnect()
                }
            }
        }

    private fun isOk(xml: String) = xml.contains("<result>ok</result>")

    /**
     * 原样发一条 `cam.cgi?mode=...`（排障用：让诊断把候选命令逐条打出去看哪条能过）。
     * 只给长按诊断用，正常业务代码一律走语义化方法，别在业务里散着写裸命令。
     */
    suspend fun rawGet(query: String, timeoutMs: Int = 6000): String = get(query, timeoutMs)

    // ---------------------------------------------------------------- 会话

    /**
     * 两步握手。返回 true 表示 `getstate` 已经 `ok`（会话可用）。
     *
     * 2026-12-26 实测（G9 fw3.00）：相机在"会话刚被别人放下/正准备交给我们"的阶段，
     * `req_acc` 会在 `ok` 和 `ok_under_research_no_msg` 之间**交替**回；拿到 ok 的那一次
     * getstate 立刻可用，下一次请求又变 under_research。官方 Image App 的做法（反编译
     * `P0/a.java` 第 367–387 行）就是：只要是 under_research 就 sleep 1000ms 再请求，
     * **一直重试到不再是 under_research**，从不当失败。
     * 我们原来只重试 3 次就报"握手失败"，正好会撞在 under_research 上，界面停在"未连接"。
     * 所以这里照官方：最多 12 次、每次间隔 900ms，总上限约 11 秒；每次成功拿到 ok 就立刻验 getstate。
     */
    suspend fun handshake(log: (String) -> Unit = {}): Boolean {
        repeat(12) { i ->
            val r = get("accctrl&type=req_acc&value=$DEVICE_ID&value2=$DEVICE_NAME")
            val line = r.trim()
            val waiting = line.contains("under_research")
            if (i == 0 || !waiting) log("accctrl #${i + 1} -> $line")

            if (line.startsWith("ok") && !waiting) {
                delay(400)
                val st = get("getstate")
                if (isOk(st)) {
                    log("会话建立：getstate ok（第 ${i + 1} 次请求）")
                    return true
                }
                log("getstate -> ${st.take(60)}")
            } else if (waiting && i == 11) {
                log("accctrl：相机一直回 under_research（它在等交还会话），已到重试上限")
            }
            delay(900)
        }
        log("握手失败：相机 12 次都没把会话交出来（建议把相机 Wi-Fi 关一下再开）")
        return false
    }

    /** 读完整状态 XML（要自己用正则取字段） */
    suspend fun getState(): String = get("getstate")

    /** 读某项设置，返回 settingvalue 的原始 XML；G9 上 fnumber/lens 恒为 err_critical */
    suspend fun getSetting(type: String): String = get("getsetting&type=$type")

    /**
     * **当前菜单快照**：`getinfo&type=curmenu`。
     *
     * 这是全协议里唯一能读到"当前值"的地方 —— allmenu 只列全集、没有 current 机制，
     * 但 curmenu 的父 item 直接带 `value="当前值"`（G9 fw3.00 实测）：
     *   `<item id="menu_item_id_recmode" enable="no" value="manual_exposure"/>`  ← 当前档位 M
     *   `<item id="menu_item_id_sensitivity" ... value="3200"/>`                ← 当前 ISO
     *   `<item id="menu_item_id_whitebalance" ... value="auto"/>`
     * 注意父项 `enable="no"` 是"这条菜单不可点"，**不是值无效**，别拿它当判据。
     *
     * 只读、走 cam.cgi（不碰 50001 文件端口），所以**不会打断图传**。
     * 回包约 37 KB，别每帧拉，见调用方的节流。
     */
    suspend fun readCurMenu(timeoutMs: Int = 8000): Map<String, String>? {
        val raw = try {
            get("getinfo&type=curmenu", timeoutMs)
        } catch (e: Exception) {
            null
        } ?: return null
        if (!raw.contains("<item")) return null
        val out = LinkedHashMap<String, String>()
        Regex("<item id=\"([^\"]+)\"[^>]*?\\bvalue=\"([^\"]*)\"").findAll(raw).forEach { m ->
            val key = m.groupValues[1]
            if (!out.containsKey(key)) out[key] = m.groupValues[2]
        }
        return out.ifEmpty { null }
    }

    /** curmenu 原始 XML（采集用，不做解析）：37 KB 上下，只给诊断入口调 */
    suspend fun rawCurMenu(): String = get("getinfo&type=curmenu")

    /**
     * 写一项设置。**回包只说"收下了"，不代表"改了"**——相机可能吸附或直接拒绝，
     * 所以调用方必须再 [getSetting] 回读，界面只认回读值。
     */
    suspend fun setSetting(type: String, value: String): String =
        get("""setsetting&type=$type&value=$value""")

    /**
     * **只读探底**：对一串 `cmd_type` 各发一次 `getsetting`，把原始回包收回来。
     *
     * 存在的理由：allmenu 给的是"菜单项枚举"（相机永远列全集），不等于这台机身真正能读能写的子集
     * ——实测 iso 里赫然列着 1250，而写 1250 会被吸附到 1600。想知道哪些真能读，只能一个个读一次。
     *
     * 约定：**只读不写**。这里绝不碰 `setsetting`，避免把用户的相机设置搅乱。
     * 每个 type 之间留 [gapMs]，相机对陌生 type 可能直接断连，密了容易连累后面的。
     */
    suspend fun probeReadable(
        types: List<String>,
        gapMs: Long = 260,
        perTimeoutMs: Int = 4000
    ): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(types.size)
        for (t in types) {
            val raw = get("getsetting&type=$t", timeoutMs = perTimeoutMs)
            out += t to raw
            if (gapMs > 0) delay(gapMs)
        }
        return out
    }

    // ------------------------------------------------------ 档位合法值（来自相机）

    /** allmenu 约 222 KB，只拉一次；失败不缓存，下次再试 */
    private var allMenuXml: String? = null

    private val itemRe = Regex("<item\\b[^>]*>")
    private val attrRe = Regex("([A-Za-z_][\\w-]*)=\"([^\"]*)\"")

    /**
     * 拉 `getinfo&type=allmenu` 并缓存。**档位的合法值一律从这儿取，不在代码里写死**——
     * 换机身/换固件时表格会变，写死的那一刻就和相机脱钩了。
     */
    suspend fun loadAllMenu(): String {
        allMenuXml?.let { return it }
        val xml = get("getinfo&type=allmenu", timeoutMs = 25000)
        if (xml.contains("cmd_value")) allMenuXml = xml
        return xml
    }

    /** 某个 `cmd_type` 的全部合法 `cmd_value`（按相机发布的顺序，去重） */
    suspend fun settingValues(type: String): List<String> {
        val xml = loadAllMenu()
        if (xml.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (m in itemRe.findAll(xml)) {
            val attrs = attrRe.findAll(m.value).associate { it.groupValues[1] to it.groupValues[2] }
            if (attrs["cmd_mode"] == "setsetting" && attrs["cmd_type"] == type) {
                attrs["cmd_value"]?.let { out += it }
            }
        }
        return out.toList()
    }

    // ---------------------------------------------------------------- 拍摄

    /**
     * 远程快门前置：**必须**把画质切成 JPEG。
     * 实测：`raw` / `raw_fine` 档下 capture 照样回 ok，但一个字节都不写卡。
     */
    suspend fun ensureJpegQuality(log: (String) -> Unit = {}): Boolean {
        val set = get("setsetting&type=quality&value=fine")
        delay(600)
        val read = get("getsetting&type=quality")
        val ok = read.contains("quality=\"fine\"") || read.contains("quality=\"standard\"")
        log("画质切 JPEG：set=${set.trim()}  read=${read.trim()}")
        return ok
    }

    /**
     * 把图传档位拉回 `vga`（640×480）。G9 的 allmenu 里这一项只有两档：`vga` / `qvga`。
     *
     * 实测（2026-12-21）：App 不设它时，相机会停在 `qvga`（320×240），
     * 画面糊一半且没人纠正。所以会话建立后显式设一次并回读。
     * 注意它**只在推流会话里可读**——没有 startstream 时 `getsetting&type=liveviewsize`
     * 回 `err_critical`（探底实测三次都这样），所以只能"设完回读"。
     */
    suspend fun ensureLiveViewSize(log: (String) -> Unit = {}): Boolean {
        val set = get("setsetting&type=liveviewsize&value=vga")
        delay(400)
        val read = get("getsetting&type=liveviewsize")
        val ok = read.contains("liveviewsize=\"vga\"")
        log("图传档位拉 vga：set=${set.trim()}  read=${read.trim()}")
        return ok
    }

    /** 发一次快门。返回 ok **不代表拍到**（G9 上 ok 只说明命令收下了），落盘与否去相册页核对 */
    suspend fun capture(): String = get("camcmd&value=capture")

    suspend fun recStart(): String = get("camcmd&value=video_recstart")
    suspend fun recStop(): String = get("camcmd&value=video_recstop")

    /** B 门：capture 开始曝光、capture_cancel 结束（libgphoto2 lumix 驱动的用法） */
    suspend fun captureCancel(): String = get("camcmd&value=capture_cancel")

    suspend fun toPlayMode(): String = get("camcmd&value=playmode")
    suspend fun toRecMode(): String = get("camcmd&value=recmode")

    // ---------------------------------------------------------------- 面板状态 / 拍摄前置

    /** 从 getstate 的 XML 里取一个字段值，取不到返回空串 */
    fun pickField(xml: String, key: String): String =
        Regex("<$key>([^<]*)</$key>").find(xml)?.groupValues?.get(1) ?: ""

    /**
     * 一次 getstate 读回的面板状态。**只映射相机协议里真有的字段**，不加工不推断：
     * `cammode` / `batt` / `sdcardstatus` / `sd_access`。
     */
    data class CamState(
        val mode: String,     // rec / play
        val batt: String,     // 如 "2/4"
        val sd: String,       // write_enable / write_protect / no_card ...
        val writing: Boolean, // sd_access == on，即正在写卡
        // `rec` 与 `progress_time` 只在 rec 模式下出现。相机自己在报"正在录第几秒"，
        // 这是判"录像真的在跑"最硬的信号——比任何外部取证都可信（相机会对非官方客户端降权）。
        val recording: Boolean = false,
        val progressTime: String = "",  // 录像已录秒数（纯数字，标定：真实 24s ↔ 自报 24）；停止后回到 "0"
        // 相机自己报的余量：照片还能拍几张 / 视频还能录几秒。rec 模式下才有值。
        val remain: String = "",
        val videoRemain: String = "",
        // 机内温度提示（low / high …）与固件版本，都直接来自 getstate，不改写含义
        val temperature: String = "",
        val firmware: String = ""
    ) {
        /** 是否真在录：只看 `progress_time > 0`。`rec` 字段 recstop 后仍是 on，不可作判据。 */
        val recActive: Boolean get() = (progressTime.toIntOrNull() ?: 0) > 0
    }

    /** 读一次完整状态（界面上 2–3 秒刷一次足够，别高频轮询去挤相机 HTTP） */
    suspend fun readState(): CamState {
        val xml = getState()
        return CamState(
            mode = pickField(xml, "cammode"),
            batt = pickField(xml, "batt"),
            sd = pickField(xml, "sdcardstatus"),
            writing = pickField(xml, "sd_access") == "on",
            recording = pickField(xml, "rec") == "on",
            progressTime = pickField(xml, "progress_time"),
            remain = pickField(xml, "remaincapacity"),
            videoRemain = pickField(xml, "video_remaincapacity"),
            temperature = pickField(xml, "temperature"),
            firmware = pickField(xml, "version")
        )
    }

    /** 当前模式（rec / play）。**相机会自己掉回 play**，连拍循环里必须逐张复核。 */
    suspend fun currentMode(): String = pickField(getState(), "cammode")

    /**
     * 轮询 `cammode` 直到等于 [want]。**等状态，不等时钟**——G9 的模式切换实测 3.3 s 到 5 s 以上不等，
     * 固定 `delay(2500)` 要么太早（读到旧值就判失败），要么白等。
     */
    private suspend fun waitMode(want: String, windowMs: Long, pollMs: Long = 800): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < windowMs) {
            if (currentMode() == want) return true
            delay(pollMs)
        }
        return currentMode() == want
    }

    /**
     * 确保进了 rec 模式并确认到位。
     *
     * 节奏照 PanaControl 实测值：两次 `recmode` 间隔 8 s（不是 2.5 s），单次给 12 s 的窗口轮询状态，
     * 到位后再验一次（`rec` 要稳定才算真到位，否则会被下一条命令打回 play）。
     */
    suspend fun ensureRecMode(timeoutMs: Long = 60_000, log: (String) -> Unit = {}): Boolean {
        if (currentMode() == "rec") return true
        val t0 = System.currentTimeMillis()
        var attempt = 0
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            attempt++
            toRecMode()
            val ok = waitMode("rec", 12_000)
            log("切 rec 第 $attempt 次 → ${if (ok) "rec" else currentMode()}")
            if (ok) {
                delay(2000)                          // SETTLE_STABLE：rec 要稳住 2 s
                if (currentMode() == "rec") return true
                log("rec 稳不住，再来一次")
            }
            delay(8000)                              // SETTLE_RETRY
        }
        return currentMode() == "rec"
    }

    /**
     * 确保进了 play 模式。**列目录（DLNA ObjectID=0）只在 play 下有效**，
     * rec 下会回 `701 No such object` —— 所以"拍前/拍后取 TotalMatches"必须先切 play。
     *
     * 两个关键点（都是 PanaControl 真机踩出来的）：
     * 1. **切之前先 `stopstream`**：图传占着会话时 `playmode` 会被相机吞掉，回 `ok` 但 `cammode` 不变。
     * 2. **持续维持**，不是切一次就完：媒体页只要开着，任何时候发现不在 play 就再来一次，间隔 8 s。
     */
    suspend fun ensurePlayMode(timeoutMs: Long = 90_000, log: (String) -> Unit = {}): Boolean {
        if (currentMode() == "play") return true
        val t0 = System.currentTimeMillis()
        var attempt = 0
        lastModeErr = ""
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            // 图传还在推（或者相机以为还在推）就先收掉，否则 playmode 白发
            if (streamSetUp) {
                streamSetUp = false
                runCatching { stopStreamRequest() }
                delay(800)
            }
            attempt++
            val r = toPlayMode()
            if (r.contains("err_")) lastModeErr = r.trim()
            val ok = waitMode("play", 12_000)
            log("切 play 第 $attempt 次 → ${if (ok) "play" else currentMode()}")
            if (ok) return true
            delay(8000)                              // PLAYMODE_RETRY
        }
        return currentMode() == "play"
    }

    /**
     * 放掉相机会话。**这是防"僵尸会话"的唯一手段**：
     * 不发 `stopstream`，相机会一直占着远程会话，之后每条命令都回 `err_busy`/`err_reject`，直到断电。
     *
     * 阻塞版是给 `onDestroy` 用的 —— 那里不能 `launch`，进程随时会被杀。
     */
    fun releaseSessionBlocking(timeoutMs: Long = 3000) {
        streamSetUp = false
        val sid = if (sessionId.isNotEmpty()) sessionId else staleSessionId
        // 没有 session id 也照样发：`stopstream` 是 cam.cgi 上的无状态命令，发了不会有害，不发可能留会话
        runCatching {
            runBlocking {
                withTimeoutOrNull(timeoutMs) {
                    if (sid.isNotEmpty()) staleSessionId = sid
                    stopStreamRequest()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 图传

    /**
     * 开图传。回调在工作线程里给到原始 JPEG 字节和包长，界面自己解码。
     *
     * 实测：每包就是**一整帧完整 JPEG**，640×360，22.5–30fps，约 25.7KB/帧。
     * SOI 位置不固定（观测到 248），所以此处在前 512 字节里搜 `FF D8`，别硬编码。
     */
    fun startLiveView(
        scope: CoroutineScope,
        onJpeg: (ByteArray, Int) -> Unit,
        onError: (String) -> Unit = {}
    ): Job {
        stopLiveView()
        val job = scope.launch(Dispatchers.IO) {
            try {
                // 先让相机开始推流（绑定端口必须在 startstream 之前，否则丢头几帧）
                val sock = openSocket() ?: run {
                    onError("图传端口 $LIVEVIEW_PORT 仍被占用（上次图传没关干净）")
                    return@launch
                }
                udpSocket = sock

                var setup = get("startstream&value=$LIVEVIEW_PORT")
                if (setup.contains("err_busy")) {
                    // App 被强杀后相机仍认为在推流，直接 startstream 恒 err_busy：先收一次再重开
                    runCatching { stopStreamRequest() }
                    delay(600)
                    setup = get("startstream&value=$LIVEVIEW_PORT")
                }
                streamSetUp = true
                if (!setup.trim().startsWith("ok") && !isOk(setup)) {
                    onError("startstream -> ${setup.trim()}")
                }

                val buf = ByteArray(65535)
                val pkt = DatagramPacket(buf, buf.size)
                var missStreak = 0
                while (isActive) {
                    try {
                        sock.receive(pkt)
                        missStreak = 0
                        val len = pkt.length
                        val off = findJpegSoi(buf, len)
                        if (off >= 0) {
                            // 必须在缓冲被下一包覆盖前拷出来
                            val frame = buf.copyOfRange(off, len)
                            onJpeg(frame, len - off)
                        }
                    } catch (e: java.net.SocketTimeoutException) {
                        // 3 秒没包：相机可能在切模式，连续两次就报错退出
                        if (++missStreak >= 2) {
                            onError("图传超时：3 秒内没有收到帧")
                            break
                        }
                    } catch (e: java.net.SocketException) {
                        // 主动 stopLiveView() 会关掉 socket，这里静默退出，不当错误
                        break
                    }
                }
            } catch (e: Exception) {
                onError("图传异常：${e.javaClass.simpleName} ${e.message ?: ""}")
            } finally {
                runCatching { stopStreamRequest() }
            }
        }
        streamJob = job
        return job
    }

    /**
     * 绑图传端口。旧 socket 刚 close 时内核释放有延迟，直接 new DatagramSocket(49152) 会
     * `EADDRINUSE`，图传就此永久死掉——所以开 SO_REUSEADDR 并重试约 2 秒。
     */
    private fun openSocket(): DatagramSocket? {
        repeat(12) {
            try {
                return DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(LIVEVIEW_PORT))
                    soTimeout = 3000
                }
            } catch (e: Exception) {
                Thread.sleep(160)
            }
        }
        return null
    }

    fun stopLiveView() {
        streamJob?.cancel()
        streamJob = null
        // 先置空再关：关 socket 会打断另一线程的 receive()，顺序反过来会留下"活着但没人收"的 socket
        val old = udpSocket
        udpSocket = null
        runCatching { old?.close() }
        if (streamSetUp) {
            streamSetUp = false
            // 发 stopstream 需要协程，交给调用方所在作用域；这里用全局兜底
            CoroutineScope(Dispatchers.IO).launch { runCatching { stopStreamRequest() } }
        }
    }

    private suspend fun stopStreamRequest() {
        get("stopstream", 4000)
    }

    /** 在前 [len] 字节里找 JPEG SOI（FF D8 FF），找不到返回 -1 */
    private fun findJpegSoi(d: ByteArray, len: Int): Int {
        val limit = minOf(len - 2, 512)
        for (i in 0 until limit) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()) return i
        }
        return -1
    }

    fun decodeFrame(jpeg: ByteArray): Bitmap? =
        runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()

    // ---------------------------------------------------------------- DLNA 目录

    data class G9Item(
        val id: String,
        val title: String,
        val originalUrl: String?,
        val thumbUrl: String?,
        /** 原图字节数，取自 `<res size="...">`；未知为 -1 */
        val size: Long = -1,
        /**
         * 视频（MOV）。G9 的 DLNA 只给它标题、不给任何 `<res>`，
         * 下载地址是按相机自己的命名规律拼出来的，见 `browse()` 里的实测说明。
         */
        val isVideo: Boolean = false,
        /**
         * 取缩略图时要带的 `X-CONVERT` 值。视频用 `SmallSize`（相机把首帧当 640×360 JPEG 吐出来），
         * 照片为 null（DT/DS 小图本身就是缩略图）。
         */
        val thumbConvert: String? = null
    )

    /**
     * DLNA 一页结果。`total` 来自 `<TotalMatches>`，这是判"有没有新文件"的**唯一可靠信号**：
     * 拍一张它就 +1。注意相机把每页上限卡在 50 条，`items` 只是一页，别拿它数总数。
     */
    data class BrowsePage(val total: Int, val items: List<G9Item>)

    /**
     * 列当前文件夹。**只能在 play 模式用**：rec 模式下 ObjectID=0 会报 `701 No such object`。
     *
     * `startIndex` 是必须的：相机 DLNA 按文件名**升序**返回（115-1600 → 115-1611 …），
     * 只取 `StartingIndex=0` 拿到的永远是**最老的 50 个**，新拍的照片/视频全在页外，
     * 表现为"拍了新的，相册里没有"。要最新的就得从 `total - 50` 开始取。
     */
    suspend fun browse(count: Int = 50, startIndex: Int = 0): BrowsePage = withContext(Dispatchers.IO) {
        mutex.withLock {
            val body = """
                <?xml version="1.0" encoding="utf-8"?>
                <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body><u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
                <ObjectID>0</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>
                <StartingIndex>$startIndex</StartingIndex><RequestedCount>$count</RequestedCount><SortCriteria></SortCriteria>
                </u:Browse></s:Body></s:Envelope>
            """.trimIndent()

            var conn: HttpURLConnection? = null
            val raw = try {
                conn = (URL("http://$host:60606$DLNA_URL").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 20000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Connection", "close")
                    setRequestProperty(
                        "SOAPAction",
                        "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\""
                    )
                    setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.inputStream.bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                return@withLock BrowsePage(-1, emptyList())
            } finally {
                conn?.disconnect()
            }

            // 整个 DIDL 是 HTML 转义的一层，先反转义再解析
            val xml = raw
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&")

            val total = Regex("<TotalMatches>(\\d+)</TotalMatches>").find(xml)
                ?.groupValues?.get(1)?.toIntOrNull() ?: -1

            val itemRe = Regex("<item[^>]*id=\"([^\"]+)\".*?</item>", RegexOption.DOT_MATCHES_ALL)
            val items = itemRe.findAll(xml).mapNotNull { m ->
                val block = m.value
                val id = m.groupValues[1]
                val title = Regex("<dc:title>([^<]*)</dc:title>").find(block)?.groupValues?.get(1) ?: id

                // 官方 LUMIX Sync 的口径：原图/缩略图不是靠 URL 前缀猜，而是读 <res> 的
                // protocolInfo 里 PANASONIC.COM_PN=xxx。前缀(/DO /DS /DT)只作兜底。
                val org = ArrayList<String>()
                val thm = ArrayList<String>()
                var orgSize = -1L
                // 视频判定（v1.16.1）：**不能只看"有没有 res"**。
                // 2026-12-21 那批 22 段 MOV 确实一条 res 都没有；但 2026-12-22 录的新视频
                // 会带 `CAM_TN`（DTxxxx.JPG 缩略图）+ `CAM_AVC_MP4_ORG` / `CAM_AVC_MOV_ORG`（原片）三四个 res，
                // 于是被旧规则当成照片 —— 表现就是"视频格没有首帧、没有播放键"，size 却是十几 MB 的视频体量。
                var pnVideo = false
                Regex("<res([^>]*)>([^<]+)</res>").findAll(block).forEach { r ->
                    val attr = r.groupValues[1]
                    val url = r.groupValues[2].trim()
                    val size = Regex("size=\"(\\d+)\"").find(attr)
                        ?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                    val kind = Regex("PANASONIC\\.COM_PN=([A-Z0-9_]+)")
                        .find(attr)?.groupValues?.get(1)
                    when (kind) {
                        "CAM_AVC_MP4_ORG", "CAM_AVC_MP4_4K_ORG", "CAM_AVC_MOV_ORG" -> {
                            org.add(url)
                            pnVideo = true
                            if (size > 0) orgSize = size
                        }
                        "CAM_ORG", "CAM_RAW", "CAM_RAW_JPG",
                        "CAM_HSP_JPG", "CAM_HSP_RAW", "CAM_HSP_RAW_JPG" -> {
                            org.add(url)
                            if (size > 0) orgSize = size
                        }
                        "CAM_TN", "CAM_LRGTN" -> thm.add(url)
                        else -> {
                            if (url.contains("/DO")) {
                                org.add(url)
                                if (size > 0) orgSize = size
                            } else if (url.contains("/DT") || url.contains("/DS")) thm.add(url)
                        }
                    }
                }
                // PN 不可靠：2026-12-22 测到录的视频也标成 `CAM_ORG`。所以拿原片 URL 的扩展名再兜一层
                // （照片侧固定 `.JPG`，视频 `.MOV` / `.MP4`，这条规律在 2026-12-21 逐条对照卡目录时验过）。
                val orgIsVideo = pnVideo || org.any {
                    val u = it.uppercase()
                    u.endsWith(".MOV") || u.endsWith(".MP4")
                }
                // **老式条目（无 res）= 视频**：2026-12-21 实测 22 段 MOV（P1151622…P1151650）
                // 在列表里只有 `<item><dc:title>115-1622</dc:title>`，没有 upnp:class、没有任何 res；
                // 相机不给地址，但文件确实在 `http://<cam>:50001/DO<id>.MOV`（Range 取 1KB → 206）。
                // 新固件/新录的条目会带 res，那时靠上面 res 里的 `CAM_AVC_*` 判（orgIsVideo）。
                val bareVideo = org.isEmpty() && thm.isEmpty()
                val isVideo = orgIsVideo || bareVideo
                val movUrl = if (bareVideo) "http://$host:50001/DO$id.MOV" else null
                G9Item(
                    id, title,
                    originalUrl = org.firstOrNull() ?: movUrl,
                    // 有 DT/DS 小图就直接用（视频同样有首帧 JPG）；只有裸视频才靠原片地址 + SmallSize 现问首帧
                    thumbUrl = thm.firstOrNull() ?: movUrl,
                    size = orgSize,
                    isVideo = isVideo,
                    // SmallSize 只对"视频原片"有意义；缩略图本身就是 JPG，带了反而可能被相机拒
                    thumbConvert = if (isVideo && thm.isEmpty()) "SmallSize" else null
                )
            }.toList()
            BrowsePage(total, items)
        }
    }

    /**
     * 取一小段字节（缩略图用）。
     *
     * [convert] 是相机自己的降尺寸开关，2026-12-21 实测（G9 V3.00，同一个 110MB 的 MOV）：
     * - 不带 → `image/jpeg`，`X-FILE_SIZE: 110596599`（整段原片）
     * - `X-CONVERT: SmallSize` → **640×360 JPEG，44 KB**
     * - `X-CONVERT: MediumSize` → **1920×1080 JPEG，232 KB**
     * 也就是视频虽然 DLNA 里不给任何 `<res>`，但拿这个头一问，相机会把**首帧**当图片吐出来。
     * 这就是视频格子的缩略图来源，也是官方 App 那张预览图的真身。
     */
    suspend fun fetchBytes(url: String, convert: String? = null): ByteArray? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                setRequestProperty("Connection", "close")
                setRequestProperty("User-Agent", "LUMIX Sync")
                if (sessionId.isNotEmpty()) setRequestProperty("X-SESSION_ID", sessionId)
                if (convert != null) setRequestProperty("X-CONVERT", convert)
            }
            if (conn.responseCode != 200) return@withContext null
            conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------------------------------------------------------- 对焦（相机有才调）

    /**
     * v1.16.1：`touchHold(x, y, held)`（`value2=on|off` 成对下发）随 AF 键一起删除。
     * 它唯一的调用者是 MainActivity 的 halfPressDown/Up，那条路已被「点画面对焦」取代。
     * 结论保留：G9 上 `camctrl&type=touch&value=x/y&value2=on|off` 两种都回 ok，
     * 但 off 对 G9 没有"松手解锁"的额外意义（MF 才是唯一能冻住焦点的开关）。
     */

    /**
     * 点画面对焦。坐标 0–1000 归一，x 水平、y 垂直。
     *
     * 写法有两代，G9 上还没实测出是哪一代（capability 只报了 `touch_command_auto` 与
     * `af_size_change_pinch`，没说走哪个 type）：
     *  - 新口径（G9II 等）：`camctrl&type=touch&value=x/y&value2=on`
     *  - 老口径：`camctrl&type=touchaf&value=x/y`
     * 传入上次成功的那一种就只试它；不传则两种都试，返回 (回包, 命中的写法)。
     * 这样一次装机就能定案，不用在界面上做试验开关。
     */
    suspend fun touchFocusAt(x: Int, y: Int, style: String = ""): Pair<String, String> {
        val order = if (style.isNotEmpty()) listOf(style) else listOf("touch", "touchaf")
        var last = ""
        for (s in order) {
            val r = when (s) {
                "touch" -> get("camctrl&type=touch&value=$x/$y&value2=on")
                "touchaf" -> get("camctrl&type=touchaf&value=$x/$y")
                else -> ""
            }
            last = r
            if (r.contains("<result>ok</result>")) return r to s
        }
        return last to ""
    }

    // ---------------------------------------------- 对焦：官方那三条（v1.18.7 逆向 LUMIX Sync 1.10.26 得到）
    //
    // 官方（`Y0/t.java`、`Y0/C1105g.java`，jadx 反编译）对焦靠三条独立命令，没有半按：
    //   · `camcmd&value=pushaf`               —— 一次性 AF（等价 AF-ON）
    //   · `camctrl&type=af_ae_lock&value=on|off` —— AF/AE 锁定（"半按"的等价物）
    //   · `camcmd&value=touchafrelease`       —— 释放触摸 AF
    // 别和 v1.13 试过的名字混：当年探的 `af_lock` / `oneshot_af` 全 err_param / err_reject，那是名字不对。
    //
    // **但 G9（固件 V3.00）实测这三条用不了**（2026-12-22，小米 Mi 10 Pro 真机）：
    //   · `pushaf` → 一律 err_critical（focusmode 换 mf / afs / afc 都试过，先 af_ae_lock=on 再 pushaf 也一样）；
    //   · `af_ae_lock=on` → 时 ok 时 err_reject，不可当功能用。
    // 所以对焦流程（MainActivity.focusAt）不调用它们，只留给别的机身型号备用。

    /** 一次性 AF（官方 AF-ON）。G9 回 err_critical，不可用。 */
    suspend fun pushAf(): String = get("camcmd&value=pushaf")

    /**
     * **MF 档下一次对焦**（v1.18.21，官方那颗 AF 键的真身）。
     *
     * 取证不是猜的：官方 Image App 1.10.26 连 G9 时，点它右下角 [AF] 键，
     * logcat（`D/a [EXECUTED] a#execute: URL = …`）里只出现一条
     * `mode=camcmd&value=oneshot_af`，真机回 ok；同一状态下 pushaf 回 err_critical。
     */
    suspend fun oneshotAf(): String = get("camcmd&value=oneshot_af")

    // ---------------------------------------------- 触摸移框 / MF 辅助放大 / 峰值（v1.18.22 官方实录）
    //
    // 取证方式：官方 Image App 1.10.26 连 G9，`adb logcat` 过滤 `cam.cgi`，只读官方自己发什么。
    //   · MF 档点屏幕：`camctrl&type=touch_trace&value=start|continue|stop&value2=x/y`
    //     （x/y 是 0–1000 归一，先 start、动就 continue、抬手 stop；官方 tap 只发 continue+stop）
    //     —— 它不是 touch/touchaf：MF 档下这条只移框，驱不驱对焦由机身自己决定。
    //     ★ v1.18.23 真机实测：**continue 不能省**。只发 start + stop 时机身照样回 ok，但框不动、
    //       画面毫无反应（用户："不放大，相机也没反应"）；补上 continue 立刻生效。
    //       另：机身只收 x,y ∈ [296,703] 这块有效区，越界会被钳住（发 200 回 296，发 1000 回 703）。
    //   · 官方的"退出"键（收 MF 辅助放大）：`camctrl&type=asst_disp&value=off&value2=mf_asst/0/0`
    //     —— 之前试的 `touchaf_magnify_off` 是另一个菜单体系的名字，G9 回 err_param，别再试。
    //   · 官方那颗 PEAK 键：`setsetting&type=peaking&value=off|low|high`，逐次循环 OFF→L→H。

    /** 触摸轨迹：phase = start / continue / stop，坐标 0–1000 归一 */
    suspend fun touchTrace(phase: String, x: Int, y: Int): String =
        get("camctrl&type=touch_trace&value=$phase&value2=$x/$y")

    /** 收 MF 辅助放大窗（官方"退出"键的原命令）。已退出再发也无副作用 */
    suspend fun mfAssistOff(): String =
        get("camctrl&type=asst_disp&value=off&value2=mf_asst/0/0")

    /** 开 MF 辅助放大窗，把放大中心落在 (x,y)（0–1000 归一） */
    suspend fun mfAssistOn(x: Int, y: Int): String =
        get("camctrl&type=asst_disp&value=pinp&value2=mf_asst/$x/$y")

    /** 峰值对焦档位：off / low / high */
    suspend fun setPeaking(value: String): String = setSetting("peaking", value)

    /**
     * MF「重设」—— 官方 Image App 那颗「重设」键的原命令（2026-12-26 logcat 实录）：
     *   `camctrl&type=focus&value=wide-normal`，回包形如 `ok,736,1024`。
     * 官方点完紧跟一条 `getstate` 刷新界面。单独发它不会移动画面上的框，
     * 所以 App 侧在做完这条之后再补一次 touch_trace 把框移回中心（见 MainActivity.mfResetFocus）。
     */
    suspend fun focusWideNormal(): String =
        get("camctrl&type=focus&value=wide-normal")

    /**
     * AF/AE 锁定开关 —— G9 上这就是"半按快门"那个状态（锁住 AF 与 AE，绿框常亮）。
     *
     * 时机很关键（2026-12-22 真机对照）：`touch` 之后约 850ms、相机 AFF 还在合焦时发 `on` 会回 ok；
     * 已经锁着再发 `on` 回 err_reject；focusmode=mf 时也回 err_reject。所以只在"刚点完、正合焦"的窗口里发。
     */
    suspend fun afAeLock(on: Boolean): String =
        get("camctrl&type=af_ae_lock&value=" + if (on) "on" else "off")

    /** 退出用：阻塞发一次 `af_ae_lock=off`，别把相机留在锁焦状态（进程马上被回收，launch 跑不完） */
    fun afAeLockOffBlocking(timeoutMs: Long = 800) {
        runCatching { runBlocking { withTimeoutOrNull(timeoutMs) { afAeLock(false) } } }
    }

    /** 释放触摸 AF（离开触摸对焦态）。 */
    suspend fun touchAfRelease(): String = get("camcmd&value=touchafrelease")

    // ---------------------------------------------------------------- MF 辅助对焦（v1.18.21）
    //
    // 官方那颗「AF 辅助」按钮的「点一下」= `camcmd&value=pushaf`（反编译取证：
    // `com.panasonic.avc.cng.view.liveview.g` 的按钮回调 b() → `Y0\t.java` 的 K()）。
    // 放大窗那条 `asst_disp` 通道本版**不做**（用户明确不要放大），实测记录见 CHANGELOG v1.18.21。

    /**
     * 让相机把 RAW 也放进列表（官方 App 也是先开这个才看得到 RAW）。
     * 不开的时候 RAW 项在目录里没有原图 URL。
     */
    suspend fun enableRawSend(on: Boolean = true): String =
        get("setsetting&type=raw_img_send&value=" + if (on) "enable" else "disable")

    /**
     * 官方 App 列目录前先问这个：`get_content_info` 回 `total_content_number`。
     * 相机还在建索引时给 `-1`（要每秒再问），`err_db` 表示它的媒体库坏了。
     * 这比直接 browse 猜总数可靠。
     */
    suspend fun contentInfo(objectId: String = "0"): Pair<Int, String> = withContext(Dispatchers.IO) {
        val r = get("get_content_info&value=$objectId")
        val n = Regex("<total_content_number>(-?\\d+)</total_content_number>")
            .find(r)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        n to r
    }

    /**
     * 断点续传式下载（照片、视频都走这条）。
     *
     * 为什么必须续传 —— 2026-12-21 在 G9（固件 V3.00）上量的，同一个 23MB MOV：
     * `playmode` 返回 ok 后 **3 秒**取 → 200 / 24,117,248 字节；再等 8 秒（共 11 秒）→ **404**。
     * 也就是 play 模式是个**短窗口**，相机自己退回 rec，一退回去 `:50001` 对卡上任何文件
     * 都回 404。卡上 MOV 平均 274MB，一个连接根本撑不过这个窗口。
     *
     * 所以按已落盘字节数发 `Range: bytes=<written>-`，断了就重切 play 接着拉；
     * 相机若回 200（不接受 Range）就把文件截断重写。
     *
     * @return 已落盘总字节；调用方自己判断是否等于真实大小
     */
    suspend fun downloadResume(
        url: String,
        dest: File,
        onProgress: (Long) -> Unit = {},
        maxTries: Int = 30
    ): Long = withContext(Dispatchers.IO) {
        var written = if (dest.exists()) dest.length() else 0L
        var tries = 0
        while (tries < maxTries) {
            tries++
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 15000
                    setRequestProperty("Connection", "close")
                    setRequestProperty("User-Agent", "LUMIX Sync")
                    if (sessionId.isNotEmpty()) setRequestProperty("X-SESSION_ID", sessionId)
                    if (written > 0) setRequestProperty("Range", "bytes=$written-")
                }
                val code = conn.responseCode
                if (code == 404 || code == 403) {
                    // 掉回 rec（或还没真进 play）：这个状态下文件服务不认任何文件
                    conn.disconnect()
                    toPlayMode()
                    delay(1800)
                    continue
                }
                if (code != 200 && code != 206) {
                    conn.disconnect()
                    delay(1200)
                    continue
                }
                // 总大小：相机在 X-FILE_SIZE 里给真值，拿不到就退回 Content-Length
                val expect = conn.getHeaderField("X-FILE_SIZE")?.trim()?.toLongOrNull()
                    ?: conn.contentLengthLong
                if (code == 200) written = 0   // 没按 Range 给，从头覆盖
                conn.inputStream.use { input ->
                    FileOutputStream(dest, written > 0).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            // 每个 chunk 检查一次取消：不然用户点「取消」后要等 readTimeout(15s) 才停
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            written += n
                            onProgress(written)
                        }
                    }
                }
                conn.disconnect()
                if (expect <= 0 || written >= expect) return@withContext written
                // 没下完（连接被相机掐了）：下一轮带 Range 接着来
            } catch (e: Exception) {
                runCatching { conn?.disconnect() }
                delay(1200)
            }
        }
        written
    }
}