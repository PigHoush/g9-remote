# G9 Remote — 更新日志

> **版本纪元**
> 2026-12-21 起本工程进入 **1.x 纪元**：`android-app` 整个目录重建，只保留协议层 `G9Client.kt`，
> 其余（应用层、资源、构建脚本、清单）全部从零重写；版本号重置为 `versionCode 1 / versionName 1.0.0`。
> `0.1.x – 0.3.x` 是已作废的历史纪元（v0.2.0 曾把大疆 X5R 的延时需求错搬到松下，整体废弃），
> 其记录已随旧目录送回收站，**不参与功能对比与追溯**。

---

## v1.0.0（2026-12-21）

首个正式基线：松下 LUMIX DC-G9 的相机远程面板。

### 保留的唯一资产：协议层 `G9Client`
设备 ID 固化、两次握手、串行请求 + `Connection: close`、cam.cgi 命令封装、
UDP 图传（前 512 字节搜 `FF D8 FF`）、DLNA 单页列目录、原图下载。

### 重建内容
- 应用层 `MainActivity`：单一 `Screen` 快照 + 单一 `render()` 出口，`Phase` 状态机
  （`OFFLINE / CONNECTING / READY / SHOOTING / TRANSFERRING`）。不存在第二处改 UI 的地方。
- 快门流程：`play 取总数 → 停图传 → 复核 rec → capture(最多 3 次) → 等 sd_access 回落
  → play 再取总数 → 增量判定`。修正旧版在 rec 下取总数得 -1、把拍成功误判成没落盘的 bug。
  判定失败时明确报「无法判定」，不冒充成功也不冒充失败。
- 相机面板状态上界面：`REC/PLAY`、`电量 x/4`、`SD 可写 / 写卡中 / SD <原值>`，3 秒轮询，
  拍摄与传输期间停止轮询，不去挤相机的 HTTP 栈。
- 图传看门狗：READY 且一帧未到时重启图传。
- 相册与「回传最新」都先确保 play（列目录的前提）。
- 资源从零画：纯黑底、半透明胶囊/坞/面板、白色细环快门、矢量图标、镜头环应用图标；
  无系统控件样式、无阴影。

### 构建
- AGP 7.4.2 + Gradle 7.6.4 + JDK 17，compileSdk 33 / minSdk 24，仅依赖 `kotlinx-coroutines-android`。
- 首次全量 `assembleDebug` 41 秒通过，APK 1.29 MB。

## v1.1.0 / v1.1.1（2026-12-21，监看与传数据分屏）

### 模型定稿（用户口径）
**监看是监看，传数据是传数据。** 监看页只做推流 + 快门；传数据另开独立相册页，在缩略图里挑再传。

### 改动
- `shoot()` 重写：**不切模式、不停图传**，只发 `capture`（最多 3 次）；界面只报
  「快门已发 · 本次会话已按 N 次」，落盘真伪交给相册页核对。
- 移除监看页的即时回传（`pullLatest`）与页内相册抽屉（`galleryPanel`）。
- `client` 提到 `companion object`，相册页共用同一会话（相机只认一个客户端）。
- 新增 `GalleryActivity` + `activity_gallery.xml`：4 列网格、DT 缩略图异步加载、✓ 选中、
  下载落 MediaStore（`Pictures/G9Remote` / `Movies/G9Remote`）。
- 协议层增补：`fetchBytes` / `contentInfo` / `enableRawSend` / `oneShotAf` / `touchFocus` /
  `touchShutter` / `focusStep`；下载带官方 `User-Agent: LUMIX Sync` + `X-SESSION_ID`；
  `<res>` 按 `PANASONIC.COM_PN` 判原图/缩略图，并取 `size` 存体积。
- 看门狗加 ≥8s 冷却（实测两次 `startstream` 间隔 <3s 会 `err_busy` 并拖死会话）。

### 真机结果（v1.1.1）
快门后画面**不断**、30 fps 保持、SD 胶囊跳「写卡中」；相册页列出 20 个文件、缩略图正常。
**下载失败**：`FileNotFoundException .../DO01151600.JPG` ——详见 v1.2.0 根因。

## v1.2.0（2026-12-21，下载 404 根因修复）

### 根因（本轮实测新结论，参考项目文档里没有）
`DO/DS/DT` 三档、乃至 50001 根路径，在 **rec 模式下服务器活着但一律回 404**；
用 `camcmd&value=playmode` 切到 `play` 后，同一 URL 立刻 **200 / 6,320,640 字节**。
而相机**会自己从 play 漂回 rec**，所以"进相册时切一次 play"不够。

### 改动
- 相册 `load()` 与**每一张下载前**都校验 `cammode != play → ensurePlayMode`。
- 列表格子显示体积（`<res size="…">`，如 `115-1600 · 6.0 MB`）。
- `versionName` 归位（先前误写成 1.0.3）。
- 真机验证：下载 `115-1600.jpg` **6,320,640 字节**，与列表体积一字节不差。

## v1.2.1（2026-12-21，返回监看不续流修复，全闭环通过）

### Bug
`openGallery()` 把 `phase` 置成 `TRANSFERRING`，而 `onResume()` 只在 `phase == READY` 时恢复
→ 从相册返回后**恢复分支根本不执行**，画面停在残留帧、`-- fps`、状态行永远是「打开相册 …」。

### 修法
改用显式标志 `resumeAfterGallery`：进相册成功后置 true，`onResume` 见标志就
`delay(600) → ensureRecMode → startPreview(force=true) → READY`，不再用 `phase` 判据。

### 全闭环真机结果（版本 1.2.1 / versionCode 7）
1. 启动握手两次 → 会话建立 → 画质 fine → 全屏监看 30 fps
2. 按快门：画面不断、SD「写卡中」、目录与卡上文件数 21→22
3. 进相册：`共 22 个`、缩略图 + 体积齐全
4. 勾选 1 张 → 下载：`完成：成功 1 个`，落盘 6,320,640 字节
5. 返回监看：`已连接 / REC / SD 可写 / 30 fps`、「已就绪 · 本次会话已按 1 次」，画面实时刷新
