# G9 Remote

[![platform](https://img.shields.io/badge/platform-Android%205.1%2B%20%28API%2022%29-3DDC84.svg)](#)
[![camera](https://img.shields.io/badge/camera-LUMIX%20DC--G9-000000.svg)](#)
[![protocol](https://img.shields.io/badge/protocol-cam.cgi%20%2B%20DLNA-6E56CF.svg)](g9-protocol.md)
[![license](https://img.shields.io/badge/license-MIT-3DA639.svg)](LICENSE)

一个自己写的安卓端 **Panasonic LUMIX DC-G9 远程面板**：手机当监看屏 + 遥控快门 + 卡上文件下载，绕开体验很差的官方 LUMIX Sync / Image App。

> 全部基于对相机自带 `cam.cgi` HTTP 接口与 DLNA 文件服务的实测逆向，**不包含任何厂商 SDK 或反编译代码**。
> 协议层面的实测结论整理在 [`g9-protocol.md`](g9-protocol.md)。

---

<img src="docs/screenshots/ui-monitor.webp" width="100%">

监看页：顶部一条实时参数（档位 / ISO / 快门 / 光圈 / 电量 / 剩余可拍 ＋ 已录制时长），右侧快门（红圈）＋ 录像 ＋ 卡上文件，左下 AF 独立键；画面是相机经 UDP MJPEG 推过来的实时取景。

<img src="docs/screenshots/ui-recording.webp" width="100%">

录制中：整屏红框 ＋ `REC 00:00:06` 计时，右侧录像键变成停止键。这个状态下按快门照样出片，不用先停止录像、也不用切模式。

<img src="docs/screenshots/ui-album.webp" width="100%">

卡上文件：相册网格，视频自动取首帧，可单选或全选下载到手机（`Pictures/G9Remote` / `Movies/G9Remote`）。

---

## 现在能做什么

| 功能 | 状态 | 依据 |
|---|---|---|
| 全屏横屏监看（UDP MJPEG，640×360 @30fps） | ✅ 真机验收 | `startstream&value=49152` |
| 遥控快门（**不停推流、不切模式**） | ✅ 真机验收 | `camcmd&value=capture` |
| 单次自动对焦（AF 独立键） | 已实现，待真机验收 | `camcmd&value=oneshot_af` |
| B 门长曝光（按住=开始曝光，松手=结束） | 已实现，待真机验收 | `capture` + `capture_cancel` |
| 录像启停（**录制与停止是两个独立键**） | ✅ 真机验收（v1.4.0） | `video_recstart` / `video_recstop`，判据 `progress_time > 0` |
| 录像红框 + 机身同款 `REC 00:00:04` 秒表 | ✅ 真机验收（v1.4.0） | `progress_time`，800ms 轮询 |
| 顶栏读数：模式 / ISO / 快门 / 电量 / 剩余 | ✅ 真机验收（v1.4.0） | `getstate` + `getsetting` |
| 双击画面切全屏（录像红框与 REC 保留） | ✅ 真机验收（v1.4.0） | — |
| 出错时整块遮罩讲「现在怎么了 + 你该怎么办」 | ✅ 真机验收（v1.4.0） | — |
| 卡上文件列表（缩略图网格 + 体积） | ✅ 真机验收 | DLNA `Browse` + `<res size>` |
| 原图下载到系统相册 | ✅ 真机验收（6,320,640 字节对齐） | `:50001/DO*.JPG` |
| 相机状态（半按/写卡/电量/SD/模式） | ✅ 真机验收 | `getstate` |
| ISO / 快门 / 光圈 / 曝光补偿 / 白平衡**写入** | 协议已实测可写，界面待接 | `setsetting`（值必须「分子/256」，写完回读） |
| 图传档位切换（vga ↔ qvga） | 协议已实测可写 | `setsetting&type=liveviewsize` |
| 触摸对焦 / 触摸快门 | 协议层已实现，界面待接 | `camctrl&type=touch` / `touchcapt` |
| 视频文件进相册 | 待做 | DLNA `<res>` 的 `PANASONIC.COM_PN=CAM_AVC_MP4_*` |
| 电动变焦（tele/wide/stop） | **保留未做**：需 PZ 镜头实机确认 | `camcmd&value=tele-normal` 等 |
| GENA 事件推送（替代轮询 / 拿录像结束原因） | 未实现，G9 是否支持未测 | `ConnectionManager` + NOTIFY |

设计上的一条硬规矩：**监看是监看，传数据是传数据**。监看页只推流 + 快门，只说“快门已发”不冒充“已拍好”；传数据是另一个独立相册页，挑缩略图再下载。官方 LUMIX Sync 的「远程拍摄 / 图片导入」两个入口也是这个结构。

---

## 构建

需要 JDK 17、Android SDK（build-tools 33.0.2）、Gradle 7.6.4。

```powershell
$env:JAVA_HOME="C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot"
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"; $env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
gradle.bat -p android-app assembleDebug --no-daemon --console=plain
adb install -r -t android-app\app\build\outputs\apk\debug\app-debug.apk
```

国内环境可在 `android-app/settings.gradle` 里换阿里云镜像；`local.properties` 自行生成（不入库）。

小米 / MIUI 装机需先在开发者选项打开「USB 安装」，否则会报 `INSTALL_FAILED_USER_RESTRICTED`。

---

## 使用前提

1. 相机菜单 → Wi-Fi → 新连接 → **遥控拍摄与查看**，手机/平板连上相机热点（默认 `G9-32151E`，相机 `192.168.54.1`）。
2. **同一台设备只能有一个客户端**：相机按设备 ID 认主，另一个客户端连进来会把前一个踢掉。
3. 相机热点是 2.4G 802.11n，且**连上热点就没有外网**（手机要联网请用数据流量，电脑请插网线）。

---

## 协议里几个反直觉的坑（都实测过，详见 `g9-protocol.md`）

- 授权握手要**发两次**：第一次回 `ok_under_research*`，隔 1–2 秒重发才 `ok`。
- 相机**会自己从 `play` 漂回 `rec`**，任何依赖模式的操作都要当场复读 `cammode`。
- **`rec` 模式下 `:50001` 文件服务一律 404**（端口活着、只回 404），必须切 `play`。
- 两次 `startstream` 间隔 <3 秒会 `err_busy` 并把会话拖死，踢流至少隔 8 秒。
- `err_busy` 不等于会话丢失，判会话死活只看 `getstate` 是否回 ok。
- 曝光参数值格式是「分子/256」（如 `focal=1024/256` = f/4.0），写十进制数字会 `err_param`；相机会吸附到标准档，**必须写完回读**。
- RAW 档远程快门会回 ok 但不写卡，需压到 `fine`。
- DLNA **绝不能批量翻页**，连发几十页会把相机噎死、上电卡 LUMIX logo，只能抠电池。

---

## 免责

纯个人自用工具，按现状提供。相机固件升级可能改变协议行为；不保证在其他 LUMIX 机型上可用（同代 Image App 机型理论上同族）。

## 参考与致谢

协议结论来自多个开源项目的交叉验证，代码为自行实现：

- [gphoto/libgphoto2](https://github.com/gphoto/libgphoto2) — `camlibs/lumix`，`cam.cgi` 命令映射（LGPL）
- [Tom-Joad/PanaControl](https://github.com/Tom-Joad/PanaControl) — protocol / media-transfer / phone-app-notes 三份文档，官方 App 行为的部分线索（MIT）
- [abichinger/pylumix](https://github.com/abichinger/pylumix) — Wi-Fi 授权握手与 UDP 流解析思路
- [davidkim9/LumixController](https://github.com/davidkim9/LumixController) — 心跳与 `sd_access` 判落盘
- [peci1/lumix-link-desktop](https://github.com/peci1/lumix-link-desktop) — 浏览器版遥控（BSD-3）
- [fibasile/lx100-api](https://github.com/fibasile/lx100-api) — 基础命令清单与触摸快门
- [totoantibes/LumixCameraAscomDriver](https://github.com/totoantibes/LumixCameraAscomDriver) — 20MP 组机型能力说明
- [velkilllmer/lumix-USB-tether-monitor-android](https://github.com/velkilllmer/lumix-USB-tether-monitor-android) — USB/PTP 路线与若干通用工程结论

## 许可

MIT，见 [LICENSE](LICENSE)。
