# Panasonic LUMIX DC-G9 遥控协议实测笔记

> 实测对象：DC-G9，机身固件自报 `V3.00`，`comm_proto_ver = 2.0`，`allmenu` 菜单集日期 `20210203`
> 实测环境：笔记本 Windows + 有线网走外网 + Wi-Fi 连相机热点 `G9-32151E`（Open / 2.4G ch1），本机 `192.168.54.10`
> 全部结论均为**本机实测**，未实测的部分在文末单列，不外推。

---

## 1. 连接前提（踩过才知道）

| 项 | 实测结论 |
|---|---|
| 相机 Wi-Fi | **只有 2.4GHz**（802.11b/g/n）。家里 5G SSID 相机根本看不见，别指望相机连 5GHz |
| 相机 IP | 直连（Direct）模式固定 `192.168.54.1`，本机由相机 DHCP 分配 `192.168.54.x` |
| 热点安全 | G9 的 Direct 热点是 **Open / 无加密**，不需要密码 |
| 等待态 | 相机必须停在「Wi-Fi 功能 → 新连接 → 遥控拍摄与查看 → 直接连接」的**等待连接屏**；超时会自己退出，退出后所有 `cam.cgi` 全部 `err_critical` |
| 手机侧影响 | 手机连相机热点时**没有外网**；相机加入家庭 2.4G 路由则可以边看边联网（本次未实测该模式） |

---

## 2. 握手：必须先申请接入授权

**这是所有 `err_critical` 的根源。** 相机在等一个"设备接入申请"，没有这一步，`getstate`、`getinfo`、`camcmd` 一律返回 `err_critical`（HTTP 仍是 200）。

```
GET http://192.168.54.1/cam.cgi?mode=accctrl&type=req_acc&value=<设备ID>&value2=<设备名>
```

- `value`：MEI 风格设备 ID，参考实现用 `4D454930-0100-1000-8001-020A0003BD13`（pylumix）/ `4D454930-0100-1000-8000-F02765BACACE`（DMC-CM1）。实测这个 ID 直接被接受。
- `value2`：设备名，实测传 `pylumix` 即可。
- 响应**不是 XML**，是逗号分隔纯文本：

| 阶段 | 响应 | 含义 |
|---|---|---|
| 首次发送 | `ok_under_research,G9-32151E,remote,open` 或 `ok_under_research_no_msg,...` | 相机还在"搜索/待确认"，此时 `getstate` 仍 `err_critical` |
| 再发一次 | `ok,G9-32151E,remote,open` | **授权成立**，紧接 `getstate` 立刻返回 `ok` |

响应四段 = 结果, SSID, 模式(`remote`), 加密(`open`)。

> 结论：**`accctrl` 可以重复发**，直到响应第一段变成纯 `ok`；不要只发一次就放弃。

---

## 3. 接口可用性矩阵（G9 实测）

| 请求 | 结果 |
|---|---|
| `mode=accctrl&type=req_acc&value=…&value2=…` | ✅ `ok,...`（见上） |
| `mode=getstate` | ✅ 返回完整状态 XML |
| `mode=getinfo&type=capability` | ✅ 协议版本、机型、camcmd 列表、camspec 列表 |
| `mode=getinfo&type=allmenu` | ✅ 全量菜单树（含每项的 `cmd_mode/cmd_type/cmd_value`） |
| `mode=getinfo&type=camera` | ❌ `err_param` —— **G9 不支持**（不是授权问题，别再试） |
| `mode=getinfo&type=menu` | ❌ `err_param` |
| `mode=getsetting&type=iso` | ✅ `1600` |
| `mode=setsetting&type=iso&value=800` | ✅ 写入生效（回读 800，可还原） |
| `mode=setsetting&type=creativectrl&value=m` | ❌ `err_param` —— creativectrl 只认滤镜名（pop/retro/noeffect…），不是曝光模式 |
| `mode=setsetting&type=recmode&value=manual_exposure` | ⚠️ 回 `ok`，但**不改变物理转盘档位** |
| `mode=getsetting&type=recmode` | ❌ `err_critical` —— 曝光模式**读不到** |
| `mode=camcmd&value=capture` | ⚠️ 回 `ok`，**但当前机位没落文件**（见 §7.1） |
| `mode=camcmd&value=video_recstart` / `video_recstop` | ✅ 生效，`getstate` 里 `rec=on/off`、`progress_time` 递增 |
| `mode=getsetting`（不带 type） | ❌ `err_critical` —— 必须逐个 type 取 |
| `mode=camcmd&value=recmode` | ✅ `ok`（从 play 切到拍摄） |
| `mode=camcmd&value=playmode` | ✅ `ok` |
| `mode=camcmd&value=startclient` / `endclient` | ❌ `err_critical`（无效参数） |
| `mode=startstream&value=<port>` | ✅ `ok`，UDP 图传启动 |
| `mode=stopstream` | ✅ `ok` |
| `mode=getsetting&type=shtrspeed` | ✅ `1707/256`（= 1/100，编码见 §6） |
| `mode=getsetting&type=fnumber` | ❌ `err_critical`（当前 MF/无镜头电子触点时不提供） |
| `mode=getsetting&type=whitebalance` | ✅ `color_temp4` + 5200 |
| `mode=getsetting&type=focusmode` | ✅ `mf` |

### getstate 实测全文

```xml
<camrply><result>ok</result><state>
  <batt>4/4</batt>
  <cammode>play</cammode>
  <sdcardstatus>write_enable</sdcardstatus>
  <sd_memory>unset</sd_memory>          <!-- 槽1 空 -->
  <version>V3.00</version>
  <play>stop</play>
  <temperature>low</temperature>
  <sd_access>off</sd_access>
  <lens>normal</lens>
  <add_location_data>off</add_location_data>
  <sd2_cardstatus>write_enable</sd2_cardstatus>
  <sd2_memory>set</sd2_memory>          <!-- 槽2 有卡 -->
  <sd2_access>off</sd2_access>
  <current_sd>sd2</current_sd>          <!-- 当前用槽2 -->
  <batt_grip>-1/0</batt_grip>
  <sd_full>false</sd_full>
  <sd2_full>false</sd2_full>
</state></camrply>
```

`sd_access` 是**判拍摄完成的唯一可靠信号**：拍照后拉高（on）再回落（off）表示写卡完成。这是 libgphoto2 / LumixController 共同的判定方式。

### capability 实测节选

```xml
<comm_proto_ver>2.0</comm_proto_ver>
<productinfo><modelname>G9</modelname></productinfo>
<camcmdlist>
  tele-normal, tele-fast, wide-normal, wide-fast, poweroff, 4kphoto_marking
</camcmdlist>
<camspeclist>
  touch_command_auto, oneshot_af_enable, setting_play_sort_mode_enable,
  af_size_change_pinch, long_expo_disp_B, geotag_disable, peaking_flag_use_enable,
  menu_notify_enable, copy_assist_enable, rating_enable, slotnum_2,
  mult_del_enable, raw_send_enable
</camspeclist>
<asst_disp>
  <disp_mag min="300" max="2000"></disp_mag>
  <pinp_mag min="300" max="600"></pinp_mag>
</asst_disp>
```

要点：
- **`poweroff` 在 camcmdlist 里** → App 可以远程关机。
- 有 **`tele/wide`** → 支持电动变焦镜头（G9 本身无机身变焦，接电动变焦头才有意义）。
- `raw_send_enable` → 支持传 RAW 原片。
- 没有 `4kphoto` 之外的录像命令出现在 camcmdlist，但 `video_recstart/recstop` 是常规 Lumix 命令（本机未实测）。

---

## 4. liveview UDP 图传（最关键的实测结论）

```
GET /cam.cgi?mode=startstream&value=49152     → <result>ok</result>
（本机事先 bind 0.0.0.0:49152）
GET /cam.cgi?mode=stopstream                  → <result>ok</result>
```

**实测数据（15 秒采样，337 包）：**

| 指标 | 值 |
|---|---|
| 帧率 | **22.5 – 30.3 fps**（两次采样：337 包/15 s = 22.5；303 包/10 s = 30.3，随画面复杂度波动） |
| 一包 = ? | **一包就是一整帧完整 JPEG**（SOI 和 EOI 都在同一包里） |
| JPEG 起始偏移 | **固定在第 248 字节**（前 248 字节是相机自定义包头） |
| 帧尾 | EOI 落在包的最后两个字节 |
| 包长 | 最小 25,560 B / 平均 25,749 B / 最大 30,286 B |
| 分辨率 | **640 × 360**（不是 640×480，是 16:9） |
| 带宽 | ≈ 580 KB/s ≈ **4.6 Mbps** |
| 方向 | 相机主动打到客户端指定端口，**源端口随机**（本次 51106） |

**对 App 的直接含义（重要）：**
1. 不需要做 MJPEG 重组 / 缓冲拼接，`UdpClient.Receive` 拿到包后**直接 `BitmapFactory.decodeByteArray(data, 248, len-248)`** 就能出图。
2. 248 字节包头可以跳过不复用；但要注意不同机型偏移可能不同，代码里应**动态搜 `FFD8`**（上限 512 字节内），不要硬编码 248。
3. 640×360 @22fps 只能当构图/对焦监视器；要精确跟焦得靠峰值辅助或换 USB/HDMI。
4. 相机 2.4G 单频 + 22fps 已吃掉 4.6Mbps，码率没得再提；`liveviewsize` 可切 `vga` / `qvga`（allmenu 里 `cmd_type=liveviewsize`），弱链路时降 QVGA 省一半带宽。

---

## 4.1 rec 模式下的 getstate（区间拍摄字段齐全）

`recmode` 之后 `getstate` 变成另一套字段，**这是做延时/区间拍摄的关键**：

```xml
<camrply><result>ok</result><state>
  <batt>4/4</batt>
  <rec>off</rec>                                  <!-- 录像开关 -->
  <cammode>rec</cammode>
  <video_remaincapacity>385</video_remaincapacity>
  <remaincapacity>173</remaincapacity>            <!-- 剩余可拍张数 -->
  <burst_interval_status>off</burst_interval_status>
  <interval_status>off</interval_status>          <!-- 区间拍摄状态 -->
  <stop_motion>off</stop_motion>                  <!-- 定格动画 -->
  <stop_motion_num>0</stop_motion_num>            <!-- 已拍帧数 -->
  <progress_time>0</progress_time>                <!-- 区间进度 -->
  <sdi_state>none</sdi_state>
  <operate>enable/disable</operate>               <!-- 相机是否允许操作 -->
  <rem_disp_typ>time</rem_disp_typ>
  <cinelike>off</cinelike>
  <slotfunc>slot2</slotfunc>
  <warn_disp>no_disp</warn_disp>
</state></camrply>
```

## 4.2 区间拍摄（相机原生能力，allmenu 实测存在）

延时摄影**不必由 App 自己定时快门**，G9 固件就带区间拍摄与定格动画，协议里有完整命令：

```xml
<item cmd_mode="setsetting" cmd_type="drivemode"
      cmd_value="stopmotion_interval" cmd_value2="interval" >     <!-- 拍间隔 -->
<item cmd_mode="setsetting" cmd_type="drivemode"
      cmd_value="stopmotion_interval" cmd_value2="stop_motion" >  <!-- 开启定格/区间 -->
```

配合 `getstate` 的 `interval_status` / `stop_motion_num` / `progress_time` 可以读出进度。
> 对 App 的意义：延时可做成"下发一次设置 + 读进度"，比手机端循环发快门可靠得多，也不怕 App 掉线。**写入行为本机未实测**（见 §8）。

## 4.3 可变设置的 cmd_type 全量（G9 实测）

```
liveviewsize  creativectrl  aspectratio  pictsize  quality  videoformat
videoquality  colormode  filter_setting  lightmetering  flash
pictsize_burstspeed  prerec  hrs_pictsize  hrs_quality  hrs_simul_rec
hrs_wait_time  hrs_is_mode  bracket  bracket_exposure_step
bracket_exposure_sequence  bracket_exposure_shoot_type  bracket_focal_shoot_num
bracket_focus_step  bracket_focus_shoot_num  bracket_focus_sequence  4kcrop
touch_type  exposure  afmode  iso  whitebalance  drivemode  recmode
focusmode  peaking
```

`camcmd` 全量（capability 实测）：`tele-normal` `tele-fast` `wide-normal` `wide-fast` `poweroff` `4kphoto_marking`
（`recmode` / `playmode` / `capture` / `video_recstart` / `video_recstop` 不在这张表里，但属于通用 Lumix 命令，`recmode`/`playmode` 本机已验证 ok。）

## 5. 会话保活

参考实现（LumixController）的做法：**每 1 秒发一次 `getstate` + `recmode`** 作为心跳，每 60 秒重发一次 `accctrl`。相机长时间没心跳会退出遥控态。本机实测 15 秒无请求不会退，但长时间 idle 后需重握手。

---

## 6. 参数编码（写设置时必用）

`setsetting` 走文本值，快门是 `分子/256` 编码。libgphoto2 的对照表：

| 相机值 | 实际快门 |
|---|---|
| 3158/256 | 1/5000 |
| 2902/256 | 1/2500 |
| 2646/256 | 1/1300 |
| 2560/256 | 1/1000 |
| 2390/256 | 1/500 |
| 2219/256 | 1/320 |
| 1963/256 | 1/160 |
| 1792/256 | 1/125 |
| **1707/256** | **1/100**（本机实测读到这个值） |
| 1451/256 | 1/40 |
| 1280/256 | 1/25 |
| 1024/256 | 1/10 |

ISO 直接写数字（`value=ISO` 或菜单树里的 cmd_value）。

---

## 7. 踩坑清单（照抄可省时间）

1. **`err_critical` 有至少三种含义**，别一律当"没授权"：
   - 未做 `accctrl` 授权 → 所有接口都 err（最常见）
   - 相机不在"遥控等待态"（超时退出、或开了别的 Wi-Fi 功能）→ 所有接口都 err
   - 相机 HTTP 服务被**并发请求噎住** → 连接超时 / 端口短暂不可连
2. **相机的 HTTP 服务极其脆弱，只能串行单请求**。实测并发或快速重试会让它卡死几十秒，期间端口 80 连不上（ping 却正常）。诊断口诀：**ping 通 + 80 不通 = 相机小 HTTP 服务噎住了，等 20–30 秒自愈**。
3. **PowerShell 的 `Invoke-WebRequest` 会复用连接池**，相机侧粘住后 IWR 会一直挂到超时；换 `curl.exe --no-keepalive` 立刻恢复。写探测脚本一律用 curl 短连接。
4. `mode=getinfo&type=camera` 在 G9 上是 `err_param`，机型信息要从 `getinfo&type=capability` 里的 `productinfo/modelname` 拿。
5. `mode=getsetting` 不带 `type` 是 `err_critical`，必须逐项取。
6. `accctrl` 第一次可能只回 `ok_under_research`，**重复发**到纯 `ok` 为止。

---

## 7.1 拍照与传输（实测边角）

### 完成判定：G9 上 `sd_access` 不可靠

文件里 `getstate.sd_access` 对**静态照片**实测**全程 off**（0.12 s 粒度轮询 10 s 一次都没翻），但**录像**后状态确实变过。libgphoto2 / LumixController 用 `sd_access` 翻判的做法在 G9 上不能照抄。

同理 `total_content_number` **不刷新**：拍完/录完仍是 1790。判断"有没有新文件"只有两条可靠路：
1. DLNA 列目录比对 `item id`（新增 id 即新文件）
2. `remaincapacity` / `video_remaincapacity` 差值（受录像与画质影响，只能粗略参考）

### DLNA 列目录（传输的地基）

```
POST http://192.168.54.1:60606/Server0/CDS_control
SOAPAction: "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"
Content-Type: text/xml; charset="utf-8"
```

```xml
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
 <s:Body><u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
  <ObjectID>0</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>
  <StartingIndex>0</StartingIndex><RequestedCount>3</RequestedCount><SortCriteria></SortCriteria>
 </u:Browse></s:Body></s:Envelope>
```

实测要点：
- `ObjectID=0` 是**当前文件夹**，`TotalMatches=23`（不是整卡 1790 张），只列这一夹
- 响应体里 `<Result>` 是**被 HTML 转义过的 DIDL XML**（`&lt;` `&quot;`），必须先反转义再解析
- 每个 item 给 3 个 `<res>`：`DO` = 原图/原片、`DT` = 缩略、`DS` = 中间尺寸
- 条目 id 递增，最新在列表里靠后（`113-9587` → `113-9887` → `114-0001`）

### 下载实测

```
GET http://192.168.54.1:50001/DO11139587.JPG
```

| 指标 | 实测 |
|---|---|
| 文件 | 4.1 MB，**5184 × 3888**（20MP 原图 JPG） |
| 耗时 | 0.95 s |
| 速度 | **≈ 4.55 MB/s**（Direct 2.4G 直连，信号 99%） |

> 传 RAW（RW2 约 25–30 MB）按此速度约 6–7 s，比 ASCOM 作者测到的 8–15 s 更好，可能因为他走的是相机连路由器的路径。

## 8. 尚未实测 / 待验证（不要外推）

- **远程快门（最高优先）**：`camcmd&value=capture` 回 `ok` 但未产生文件。ASCOM **已结案（见 §10）：与 M 档无关，根因是画质档为 `raw_fine`（含 RAW）时远程快门不落文件；切成 JPEG `fine` 后一次成功。**
- `setsetting&type=drivemode&value=stopmotion_interval&value2=interval`（区间拍摄写入，未测）
- `liveviewsize` 切 qvga / vga 的实际分辨率与码率变化
- 相机加入家庭 2.4G 路由（非 Direct）后的同网段发现与连通性
- 触屏对焦 / AF 区域设置（`af` 相关 setsetting）
- 多客户端并发（相机是否只接受一个会话）
- RAW(RW2) 实际下载速度与断点续传

---

## 9. 参考实现对照

| 仓库 | 用途 |
|---|---|
| `github.com/abichinger/pylumix` | Wi-Fi 协议最完整，`ensure_access()` / `stream_preview()` 直接可抄 |
| `github.com/totoantibes/LumixCameraAscomDriver` | VB.NET，Wi-Fi + USB 双栈，G9 归 20MP 组，LiveView MJPEG over UDP |
| `github.com/davidkim9/LumixController` | Electron，心跳 + 抢拍 + 取图流程清晰 |
| `github.com/gphoto/libgphoto2` (`camlibs/lumix`) | C，快门/ISO 编码表与 DLNA 目录浏览 |
| `github.com/velkilllmer/lumix-USB-tether-monitor-android` | 安卓 Kotlin USB(PTP) 骨架，走 USB 路线时用 |

---

## 10. 远程快门验收（2026-12-21 真机复测，已结案）

### 10.1 结论：能不能拍，只取决于画质档

| quality 设置值 | 含义 | 远程 `capture` 结果 | 是否落文件 |
|---|---|---|---|
| `fine` | JPEG 精细 | `ok` | ✅ **落，5184×3888 JPEG** |
| `standard` | JPEG 标准 | 未单测（与 fine 同路径） | 预期 ✅ |
| `raw_fine` | RAW（含 JPEG 记法异名） | `ok` | ❌ 无文件，文件编号不前进 |
| `raw` | RAW | `ok` | ❌ 无文件，文件编号不前进 |

**判定方法（关键）**：连拍两张 JPEG，文件编号 `115-1605` → `115-1606`，只前进 1 格，证明中间那两次 RAW 档 capture 确实一个字节都没写。命令回 `ok` 完全不代表成功。

对 App 的硬性要求：**远程拍照前必须把 `quality` 切到 `fine` 或 `standard`**；用户要 RAW 只能落地拍或后续单做"RAW 传输"通道（`camspeclist` 里有 `raw_send_enable`，未测）。

### 10.2 三个新错误码（此前文档没有）

| 返回 | 含义 | 触发条件（实测） |
|---|---|---|
| `err_reject` | 本客户端未被这台相机接受 | 会话未建立 / 被别的 ID 顶掉 / 刚重启相机 |
| `err_others_requesting` | 有另一台设备正在请求中 | 用第二个设备 ID 发过 `accctrl`，把相机卡在"待处理请求"态 |
| `err_unsuitable_app` | 相机认为当前 App 不合用 | 会话处于半中断态时的连锁反应；重连后消失 |

### 10.3 客户端独占 + 设备 ID 绑定（App 必须按这个设计）

- 相机**同一时刻只认一个客户端 ID**，谁最后拿到 `ok` 谁独占；协议层没有"多客户端"概念，别做并发。
- 换设备 ID 会**把原会话顶掉**，而且新手 ID 往往只拿到 `ok_under_research_no_msg`，把相机留在 `err_others_requesting`。
- 因此：**App 内固化一个 deviceID + deviceName**（本机实测可用的是 `4D454930-0100-1000-8001-020A0003BD13` / `pylumix`，另一个 `...F02765BACACE` / `DMC-CM1` 也能拿到 `ok`，两个都能用，但只能固定用一个）。
- 握手固定两步：第 1 次回 `ok_under_research*`，**隔 1–2 秒重发第 2 次才回 `ok`**，拿到 `ok` 后再 `getstate` 校验。

### 10.4 会话卡死时的重置手段（已验证）

**在客户端断开 Wi-Fi 重连**即可清空相机侧的客户端登记：`netsh wlan disconnect` → 6s → `netsh wlan connect name="G9-32151E"` → 等 DHCP 拿到 `192.168.54.10` → 重新两步握手，一次即恢复。比等相机自愈（20–30s）可靠。

### 10.5 判定"拍到没有"的正确信号（前面文档里错的地方在此纠正）

| 信号 | 能不能用 |
|---|---|
| `camcmd&value=capture` 返回 `ok` | ❌ 完全不能，RAW 档也回 ok |
| `sd_access` 翻 on | ❌ G9 静态照片全程 off |
| `remaincapacity` 变化 | ❌ 不可靠：RAW 档掉了又不动、JPEG 档拍到也不掉 |
| `getstate` 的 `total_content_number` | ❌ 本版固件 play 模式根本不返回该字段 |
| **DLNA 条目 id 增量** | ✅ **唯一可靠** |
| 文件编号跳号（`115-1605`→`1606`） | ✅ 可靠，可反推是否写卡 |

### 10.6 DLNA 的两个模式差异

- **rec 模式**下 `ObjectID=0` 报 `701 No such object`（不是故障，只是当前没有"当前文件夹"上下文）。
- **play 模式**下 `ObjectID=0` 才是当前文件夹列表；切模式命令 `camcmd&value=playmode` / `recmode`，各需等 2–3 秒生效。
- 目录里只有 JPEG 与 MP4，**RAW(.RW2) 不出现**，所以"DLNA 没有新条目"不能直接等价于"没拍"——必须配合文件编号跳号交叉验证。

### 10.7 成功案例实测数据

- 文件：`115-1605`，id `11151605`，URL `http://192.168.54.1:50001/DO11151605.JPG`
- 尺寸 **5184×3888**，**5,941,248 字节（5.67 MB）**，下载 **1.41s ≈ 4.02 MB/s**
- EXIF `DateTimeOriginal = 2026:12:21 15:00:34`（与本地时间一致，**相机时钟是准的**；之前看到的 `2026:10:31` 那张 `114-0002` 是卡里的旧片）
- 三档资源齐全：`DO`（原图 5.9MB）/ `DS`（中间 100KB）/ `DT`（缩略 5KB）

### 10.8 镜头相关（顺带纠正）

- 装镜头后 `focusmode` 由 `mf` 变为 **`aff`**，这是"镜头电子触点已通"的可靠判据。
- `getsetting&type=fnumber` 在 G9 上**始终 `err_critical`**（装镜头前后一个样），**不能当"有没有装镜头"的判据**——之前据此判断是错的。
- `setsetting&type=focusmode&value=mf` 回 `ok` 但读回仍是 `aff`：**镜头上的物理 AF/MF 开关优先**，协议改不动（与 `recmode` 同一类现象）。
---

## 11 远程快门二次验收（App 内落地，v0.1.3）

### 11.1 先纠正 §10 的三处说法

1. **`TotalMatches` 就是可靠信号，别去数文件编号**。DLNA Browse 响应里的 `<TotalMatches>` 拍一张就 +1，实测严格线性：`1799 → 1800 → 1801 → 1802 → 1804 → 1805`。§10 里被判定"不可用"的是 `getstate` 的 `total_content_number` 字段，那是另一个东西，两者被混为一谈了。
2. **play 模式下 `capture` 回 `ok` 但绝不会拍**。§10 记的两次"回 ok 不落文件"，当时很可能相机根本还在 play 模式（App 日志显示切模式后立刻拍，且判定阶段已经在 play）。现在要求：**切 rec 后必须读 `cammode` 确认到 `rec` 才发快门**。
3. **新错误码 `err_busy`**：图传正被 30fps 真实消费时偶发，回 `err_busy` 且不落图。停流后重试即恢复。

### 11.2 唯一正确的拍照序列（已验证）

1. **play 模式**列一次目录，记 `TotalMatches` 作基准（rec 模式下列目录报 `701 No such object`）
2. `camcmd&value=recmode` → 等 3s → 读 `cammode` 确认 `rec`（未到位再等 2s，仍未到位别拍）
3. `setsetting&type=quality&value=fine`（`raw`/`raw_fine` 下远程快门不落盘）
4. **停图传** → 等 1.5s → `camcmd&value=capture`（`err_busy` 则重试，最多 3 次）
5. `camcmd&value=playmode` → 等 3s → 再列目录，`TotalMatches` **+1 即成功**

### 11.3 四项隔离实验（手机端 curl 直打，排除 App 变量）

| 场景 | 结果 |
|---|---|
| A 已在 rec、无图传、直接拍 | `ok`，`+1` |
| B 已在 rec、发过 startstream 但无人收包、拍 | `ok`，`+1` |
| C 切 `quality=fine` 后 2s 拍 | `ok`，`+1` |
| D 切 `quality=fine` 后 5s 拍 | `ok`，`+1` |

结论：**图传和切画质都不是必然阻塞**，`err_busy` 只在"图传被真实消费"时偶发；工程上直接拍照前停流最省事。

### 11.4 反面教材补课：为什么"比第一页 diff"必然误判

- 相机对 `RequestedCount=200` 也只返回 **50 条**，硬上限。
- 排序既不是文件名也不是纯 id：`TotalMatches=1799` 时第一页前三条是 `113-9587`、`113-9887`（一个 MP4，id `11139887`）、`113-9588`。
- 新拍的文件通常不落在第一页，所以"拍前 50 条 vs 拍后 50 条 无差异"**完全不能证明没拍到**。

### 11.5 存储卡换过，总数不可跨会话比较

探底时 `current_sd=sd2`，现在 `sd1` 且 `sdcardstatus=write_enable`、`sd_full=false`。`TotalMatches` 只能同一会话内做前后差分，别跟昨天的 1790 比。

---

## 12 相机整挂事故复盘 + 格式化后的基线（2026-12-21 下午）

### 12.1 事故：开机卡在 LUMIX logo，必须抠电池

**触发原因（自找的）**：为了在一堆乱序条目里找"最新文件"，对着 DLNA `:60606` 连发 **37 页 Browse（1809 条全扫）**。后果链条：

1. 相机的 HTTP 栈先噎住 → `:80` 请求超时，约 20–30 s 自愈
2. `:50001` 文件服务持续不通（curl 返回 `000`，TCP connect 挂住不返回），等 95 s 也没恢复
3. 相机随后死机，重新上电**卡在 logo**，等多久都不进系统
4. **抠电池 → 等 30 s → 装回 → 正常启动**

**结论 / 铁律**：
- **绝对不要批量翻页扫 DLNA**。一次最多取 1 页（50 条），要翻页必须间隔 ≥1 s，且总页数控制在个位数。
- 相机卡 logo 时，处理顺序是：电源拨 OFF → 抠电池 → 等 30 s → 装回。不要反复开关机，也别急着判定硬件故障。
- 相机重启后 **会话全清**：必须重新走两步握手（`ok_under_research_no_msg` → `ok`），否则所有 cam.cgi 接口只回 90 字节的 `err_critical`。

### 12.2 格式化存储卡后的基线（重要）

在相机机身菜单格式化 sd1 之后：

| 项 | 格式化前 | 格式化后 |
|---|---|---|
| DLNA `TotalMatches` | 1809 | **4** |
| 文件编号 | `115-1610` 起往回 | **`115-1600` 起**（不是 `100-0001`） |
| `current_sd` / `sdcardstatus` | sd1 / write_enable | sd1 / write_enable（不变） |

- G9 格式化**不会把目录号和文件号归零到 100-0001**，而是接着上次的 115 文件夹、从 1600 续编。所以"编号变小了"不代表卡换过。
- **`TotalMatches` 跨重启 / 跨格式化不可比**。任何"有没有新文件"的判定，基准必须在**本次拍摄前现读**，绝不允许缓存上一次会话的数字。App v0.1.3 的 `doCapture()` 已经是"每次现读基准"，无需改动；但 UI 上要能把"总数跳变"提示出来，避免用户以为丢照片。

### 12.3 文件下载：真实 URL 与真实速度

- **URL 必须从 DLNA 的 `<res>` 里取，禁止拼**。本次实测格式是 `DO0` + 6 位序号，例如 `115-1603` → `http://192.168.54.1:50001/DO01151603.JPG`；但早先笔记本那次是 `115-1605` → `DO11151605.JPG`（7 位）。**同一台相机两种长度都出现过，拼 URL 会 404**。
- 原图 / 中间图 / 缩略图三档后缀：`DO`（原图）/ `DS`（约 100 KB）/ `DT`（约 5 KB）。
- **手机端实测**：5,855,744 字节 / **1.48 s** / **3.95 MB/s ≈ 31.6 Mbps**。笔记本端同卡同期测到 4.02 MB/s。**两者一致，瓶颈在相机 Wi-Fi（802.11n ch1），换客户端不会更快。**
- **陷阱：DLNA `<res size="...">` 不等于真实字节数**。本例标签写 `size="6320640"`，实际下载 5,855,744 字节（差 7.4%）。**做下载进度条不能用这个值算百分比**，只能用已收字节数滚动显示，或用 `Content-Length`。
- `:50001` 对根路径 `/` 返回 **404 属正常**（服务活着），不能用 404 判断服务死了。

---

## 13 区间拍摄路线裁决（2026-12-21 16:0x）

### 13.1 结论：**不用机身原生区间，改由 App 自己按节拍调快门**

- 机身确实有 `drivemode=stopmotion_interval`，`allmenu` 里两个子项 `value2="interval"` / `value2="stop_motion"`。
- 但 `setsetting&type=drivemode&value=stopmotion_interval&value2=interval` **回 `ok`，读回仍是 `normal`** —— 又是物理拨盘压制（与 `recmode`、`focusmode` 同类）。而且 `allmenu` 的 `cmd_type` 全集里**没有"间隔秒数"这一类设置**，协议层只能选模式名，参数全在机身菜单。
- 因此机身原生路线对第三方 App 不可用；**App 侧定时 `camcmd&value=capture` 才是可落地方案**，还顺便获得"可边拍边取图 / 可随时改间隔 / 可断点续拍"的优势。

### 13.2 连拍速度上限（关键实测）

| 节拍策略 | 结果 |
|---|---|
| 固定间隔 3.0 s × 5 张 | **5/5 落盘** |
| 固定间隔 1.5 s × 4 张 | **0/4 落盘** |
| 固定间隔 1.0 s × 4 张 | **0/4 落盘** |
| 固定间隔 0.5 s × 4 张 | **0/4 落盘** |
| 轮询 `sd_access` 回落再拍 × 6 张 | **6/6 落盘，平均 2.32 s/张** |

- 单张 JPEG（约 6.3 MB）写卡耗时实测 **2.17–2.20 s ≈ 2.9 MB/s**，这是相机侧物理下限。
- **间隔小于写卡时间时，`capture` 依然回 `ok`，但照片被静默丢弃** —— 又一次证明 `ok` 不等于拍成。
- `operate` 字段在拍摄全程恒为 `enable/enable`，**不能用来判"可以拍下一张"**。
- 可用信号是 **`sd_access`**：拍下后它翻 `on`，写完回落 `off`（约 t+2 s）。**正确节拍 = 拍完轮询 `sd_access` 回 `off` 再拍下一张，最小间隔取 2.5 s 留余量。**

### 13.3 又一个自主行为：相机会自己掉回 play 模式

- 在一次 `recmode` 之后、没有发任何 `playmode` 的情况下，下一轮操作时 `cammode` 已经变回 `play`，导致连续 5 发快门全部空放（全回 `ok`，目录不增）。
- **所以连拍循环里必须逐张确认 `cammode == rec`，不是只在开头切一次。** 掉回 play 就地重切 + 等 3 s。

### 13.4 由此确定的 App 设计参数

- 延时最短间隔：**2.5 s**（UI 上不要提供比这更小的档位；提供也因为相机会丢）
- 20 MP JPEG fine 下理论最长连续拍摄 ≈ 0.4 fps
- 界面必须显示：**已拍张数 / 下一张倒计时 / 写卡中状态（`sd_access`）**，这三项是 13.2 直接倒推出来的，不是"设计好看"
- 拍摄循环结构：确认 cammode → capture → 轮询 `sd_access` 回落 → 记 TotalMatches → 睡眠剩余间隔 → 下一张

## 14. 监看 / 传数据分屏与文件服务 404 根因（2026-12-21，v1.1–v1.2.1 实测）

### 14.1 职责边界（用户口径，已定稿）
监看是监看，传数据是传数据：
- **监看页**只做推流 + 快门。按快门**不切模式、不停流**，只发 `capture`，UI 只陈述"快门已发"，
  不冒充"已落盘"；落盘真伪去相册页用文件数核对。
- **相册页**是独立 Activity：进页 ensurePlay → `content_info` → `enable raw_img_send` → 列一页 →
  缩略图网格勾选 → 下载。返回监看时切回 rec 并重推图传。
- 不在监看里插"即时回传最新一张"（会逼着每次按快门切 play、断流十秒，属于设计倒置）。

### 14.2 推流与快门可共存
推流 29.9–30 fps 期间发 `capture` 正常落盘（App 内多次复测），**不需要停流再拍**。

### 14.3 文件服务只认 play 模式，且失败方式是 404
| 场景 | 结果 |
|---|---|
| `cammode=rec` 下取 `.../DO01151600.JPG` | **404**（50001 端口活着、只回 404） |
| `camcmd&value=playmode` 后同一 URL | **200，6,320,640 字节** |
| `.../DT01151600.JPG`（play 下） | 200，2,371 字节 |

**相机还会自己从 play 漂回 rec**（80 秒静默观察可见）。因此"进相册切一次 play"不够，
必须**每次列目录、每张下载前**复读 `cammode`，掉回 rec 就重切。

### 14.4 列目录与体积
- 先 `mode=content_info&type=number`（相机建索引期间给 `-1`，`err_db` 表示媒体库坏），再 DLNA 单页 `Browse`。
- **不要批量翻页**：37 页连发会把相机噎死、上电卡 LUMIX logo（事故已复现，只能抠电池）。
- `<res protocolInfo="…PANASONIC.COM_PN=CAM_ORG" size="6320640">http://192.168.54.1:50001/DO01151600.JPG</res>`
  —— `PANASONIC.COM_PN` 判类型（`CAM_ORG/CAM_RAW/CAM_TN/CAM_LRGTN/CAM_AVC_MP4_ORG`…），
  `size` 直接当列表体积显示，无需额外请求；URL 必须从 `<res>` 原样取，拼路径一律 404。
- ≥4GB 文件相机根本不发。

### 14.5 会话判活与踢流间隔
`err_busy` ≠ 会话丢失，判死活只看 `getstate` 是否回 ok。两次 `startstream` 间隔 <3s 会
`err_busy` 并拖死会话，App 内把看门狗冷却定为 **≥8s**。

### 14.6 官方 App 的做法（参考，不是照抄）
LUMIX Sync 拆成「远程拍摄」与「图片导入」两个入口：远程拍摄只推流+控制，图片导入是多图缩略图→勾选→传输，
从不把即时回传塞进监看。下载请求带 `User-Agent: LUMIX Sync` 与 `X-SESSION_ID`，响应头 `X-FILE_SIZE` 给体积。
另有 GENA `SUBSCRIBE` + NOTIFY `@X_Panasonic_Cam_*`（`mod_Play/mod_Rec`、`SD_wr_fin`、`err_SDfull…`）
可主动推状态，是替代轮询 `cammode` 的正解；**G9 是否支持尚未实测**。

---

## 15. 录像启停与「怎么证明真在录」（2026-12-21 真机验收，v1.3.1）

### 15.1 结论：判「正在录」只看 `progress_time`，`rec` 字段不可信

`video_recstart` / `video_recstop` 两个命令本身是好的，回 `<result>ok</result>` 就真启停。
坑在**判定信号**上：

| 字段 | 录像中 | 停止后 | 能不能当判据 |
|---|---|---|---|
| `rec` | `on` | **仍是 `on`** | **不能**。它是「相机处在可录状态/拨盘在录像档」，不是「正在录」 |
| `progress_time` | `7` / `14` / `35`（秒，按秒递增） | `0` | **能**，唯一可靠判据 |
| `sd_access` | `on`（写卡中） | `off` | 能判"在写卡"，但拍照也 on，不能区分 |

标定实测（用秒表对齐）：真实 **24.1 s** ↔ 自报 **24**；真实 33.5 s ↔ 自报 30（读数是轮询快照，有 3 s 粒度误差）。
单位就是秒，无需换算。

**正确判据：`progress_time.toIntOrNull() > 0`**。
写成 `progressTime.isNotEmpty()` 会在停止后误报——`recstop` 后该字段回落成字符串 `"0"`，不是消失。

### 15.2 录前必须补 `recmode`（照 pylumix）

pylumix 的 `video_recstart()`：

```python
def video_recstart(self):
    self.cam_cmd("recmode")        # 每次录制前强制切 rec
    return self.cam_cmd("video_recstart")
```

裸发 `video_recstart` 在 play 位会被冷处理（可能回 ok 但不真录）。
v1.3.1 起 `toggleRecording()` 录前先 `ensureRecMode()` 并读 `cammode` 确认。

### 15.3 反面教训：**不要用被降权通道给相机能力下结论**

本节是花了半天踩出来的，写给以后的我：

- 裸 `adb shell curl`（无官方 UA / 无会话）打 `cam.cgi` 会被判成**非官方客户端**：
  `get_content_info` → `err_unsuitable_app`，`http://192.168.54.1:50001/DO01151600.JPG` 连**确定存在**的文件也 404。
  于是"基于裸 curl 的结论"全部不可信——包括曾经写下的"录像是落照片"。
- **DLNA 根目录（ObjectID=0）只列图片**：27 个条目 class 全是 `object.item.imageItem`，
  视频不出现在这里；换 ObjectID=1/2/3/4 返回的还是同一份列表（相机不区分 ObjectID）。
  所以 **DLNA 条目数变化不能判视频有无**，只能判照片。
- 用户实机经验（"M 档点录制也会录、卡里确实有写"）是对的；错的是取证方法。
  **相机会自报状态，优先信相机自报，别信外部旁证。**

### 15.4 rec / play 的 `getstate` 字段集不同

- **rec 模式**：`cammode / batt / sdcardstatus / sd_memory / rec / progress_time / remaincapacity /
  video_remaincapacity / burst_interval_status / interval_status / temperature / lens / current_sd / batt_grip` …
- **play 模式（精简集）**：只有 `batt / cammode / sdcardstatus / sd_memory / version / play / temperature /
  sd_access / lens / add_location_data / sd2_* / current_sd / batt_grip / sd_full`，
  **没有 `rec`、没有 `progress_time`**（`play=stop`）。
- 推论：判录像只能在 rec 模式下判；一旦切到 play 读状态，`progress_time` 必然为空——
  代码里别把"切 play 后读不到时序"误判成"录像停了"。

### 15.5 秒表：怎么把机身的 `00:00:14` 搬到手机上（v1.3.2 实测）

- `progress_time` **单位就是秒**，逐秒采样核对：真实 22.0 s ↔ `20`、64.7 s ↔ `63`、124 s ↔ `122`、
  169.7 s ↔ `168`，误差 2–4 s（起录延迟 + 读取滞后）。格式化 `HH:MM:SS` 即与机身屏幕一致。
- **轮询间隔要小于 `getstate` 自身耗时**：单次 `getstate` 实测约 1.03 s，间隔取 1000 ms 会周期性漏一秒
  （实测 `t=1..6,8,9,10,11`，7 被吞）。改 **800 ms** 后 `t=1,2,3,4,5,6,6,7,8,9`，只重复不跳号。
- **压力结论**：连续录像 194 s 期间保持每秒一次 `getstate`，相机未回 `err_busy`、未掉会话、图传仍 30 fps。
  即"1 秒级轮询"在录像同时是可承受的（仍需注意同一时刻只能有一个 HTTP 请求在飞）。
- **采样别用 `uiautomator dump`**：推流+录像时单次 dump 要 10–12 s，读到的不是当时的值，
  曾据此误判"progress_time 会跳到 27"。要测节奏用 App 自己的 logcat。
## 16. play 模式的真实脾气：会话、节奏、被吞（2026-12-21 晚，v1.7.x 实测）

这一节全部是本机实测，外加 PanaControl 源码里留下的实测注释作为交叉验证（不是网上抄的结论）。

### 16.1 `playmode` 回 `ok` 不等于进了 play

| 请求 | 回应 | 实际 `cammode` |
|---|---|---|
| `playmode`（图传刚停就发） | `ok` | **rec**（不变） |
| `recmode` → `playmode`（连刷） | 两次 `ok` | **rec** |
| `accctrl` 握手 | **空响应** | — |
| 再发 `playmode` | **`err_reject`** | — |

同期 ping 通（3–5 ms）、`cam.cgi` 曾正常返 200、`:60606` DLNA 也活着 → 不是网络死，是**相机在拒绝服务**。

### 16.2 根因：会话没释放，相机会一直拒到断电

PanaControl `lumixremote/app.py` 的 `stop()` 注释（他们用 GH6 实测出来的）：

> 不发 `stopstream`，相机会一直占着远程会话，之后每条命令都回 `err_busy`，**直到断电**。

他们还有一条更细的坑：一次 `err_busy` 之后 `session_id` 变成 None，`stopstream` 被跳过 ——
偏偏那一刻最需要发，所以抠下旧 session id 补发。

**本机验证**：相机断电重启（拨 OFF 等 10 秒再 ON）后，干净会话下**一次 `playmode` 就进 play**
（`result=ok`，6 秒后 `cammode>play`）。反向证明确实是会话被占，不是固件不认这个命令。

**App 侧对策（v1.7.x 已实装）**：`onDestroy` 走阻塞版 `releaseSessionBlocking()` 补发 `stopstream`。
调试期反复 `am force-stop` 是造僵尸会话的主要来源 —— 硬杀进程不会跑 `onDestroy`。

### 16.3 节奏：两次尝试之间要 8 秒，不是 2.5 秒

PanaControl 实测常量（GH6；G9 上我们的成功样本与之一致）：

| 常量 | 值 | 含义 |
|---|---|---|
| `PLAYMODE_RETRY` | 8 s | 两次 `playmode` 最小间隔 |
| `SETTLE_RETRY` | 8 s | 两次 `recmode` 最小间隔 |
| `RESTART_COOLDOWN` | 8 s | 两次 `startstream` 最小间隔（3 秒内连发必 `err_busy` 并拖死会话） |
| `SETTLE_POLL` / `STABLE` / `TIMEOUT` | 0.5 / 2 / 40 s | 等状态不等时钟 |

**要等状态，不要等时钟**：`recmode` 实测 3.3 s 到 5 s 以上才被确认，固定 `delay(2500)` 必然误判。
本机按"0.8 s 轮询 `cammode`，`rec` 稳定 2 s 才算到位"改完后，冷启动日志变成
`切 rec 第 1 次 → rec`、`切 play 第 1 次 → play`，都是一次成。

### 16.4 切 play 之前必须先 `stopstream`

图传占着会话时 `playmode` 会被吞（回 `ok` 但模式不变）。所以流程是
**先 `stopstream` → 等 800 ms → 再 `playmode` → 轮询 `cammode`**。
另外 `accctrl` 注册后相机会**自己掉进 play**（PanaControl 实测 2.3 s），
所以"刚连上看到 play"不能当作切换成功，必须靠 `getstate` 判定。

### 16.5 媒体页要"持续维持 play"，不是切一次就完

PanaControl 的 `_hold_playback()`：媒体页只要开着，每次轮询发现不在 play 就再发一次，
间隔受 `PLAYMODE_RETRY` 限制，发之前先 `stop_stream()`；UI 上不报错，只显示"等相机进回放"。
本机相册页已改成同一模型（`ensurePlayMode` 内循环 + 8 s 间隔 + 90 s 上限）。
