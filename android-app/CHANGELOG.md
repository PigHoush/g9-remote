## v1.18.32（2026-12-26）—— 对焦框照官方改成「四角括号」并常驻

- **动因**：用户指出"官方 App 对焦框是可以看到的"。我们的框是完整方框、且合焦后只亮 400ms 就淡出，视觉上等于"看不见框"。
- **取证（真机 Mi 10 Pro + G9 fw3.00）**：
  1. 官方 Image App 反编译 `s.java:60` 用的是与我们同一条 `startstream&value=%d`，OSD/框差异不在请求。
  2. 官方在 **M 档点屏**发的是 `camctrl&type=touch&value=577/500&value2=on` 紧跟 `value2=off`（不是 `touch_trace`），logcat 实录；点后官方画面里的四角框从原位置移到点击处。
  3. 反过来在我们 App 的 MF 会话里用 curl 发同一条 `touch ... on/off`，回 `ok`，**画面一个框都没出**（对比截图确认）→ 结论：**机身不往流里画 AF 框**，官方那个四角括号 + 中央十字是官方 App 自己绘制的图层。
- **改法（只动框的样式与生命周期，协议一行未改）**：
  1. `res/drawable/focus_reticle.xml` / `focus_reticle_locked.xml`：由 rectangle `shape` 改成 `vector`，只画四个角（中间不封口），白 / 绿两版同几何，照官方观感。
  2. `MainActivity.markFocusLocked()`：删掉 400ms 淡出，绿框**常驻**，只由下一次点屏或 `hideFocusReticle()` 收框。
  3. `MainActivity.mfResetFocus()`：重设回中的框也不再 700ms 自收，与点屏后一致。
  4. 版本 `versionCode 82 / versionName 1.18.32`。
- **真机验收**：点屏 (800,500) / (700,560) / (600,300) / (1000,700) 四组，逐张按绿像素包围盒量：框中心分别 800,500 / 699,559 / 599,300 / 999,699（**框中心 = 手指点，误差 ≤1px**），框尺寸 196~198px，7 秒后仍在画面上。
- **遗留**：App 暂未画官方那颗常驻「中心十字准星」；官方 M 档点屏走 `touch`，我们仍走 `touch_trace + oneshot_af`（实测同样能移框并单次合焦，故不动）。
## v1.18.31（2026-12-26）—— MF 三颗回到同一列：峰值在上 / AF 居中 / 重设在下

- **动因**：用户定稿口径"我是要 AF 在中间，峰值在上面，重设在下面"，并指出前几版把简单事做复杂了（"我感觉你做事很复杂化"）。
- **改法（纯布局，零补丁）**：
  1. `activity_main.xml`：`mfPeakBtn` / `mfAfBtn` / `mfResetBtn` 三颗**重新回到同一个 `mfTools` 竖列**，顺序 峰值 → AF → 重设；AF 上下各一颗 8dp 缝隙。
  2. 峰值那颗的 `marginTop` 由 8dp 改 0dp —— 保证 AF 上下两侧内容等高（各 22px + 87px），AF 中心正好落在列的几何中心 = 屏中线 = 拍照键中心，不用任何补偿位移。
  3. `MainActivity.alignCornerButtons()`：删掉 v1.18.28～v1.18.30 期间的 `translationY` 位移补丁，只保留"列右缘 = 拍照键左缘 − 12dp（按 k 每轮重算）"。
  4. `syncMfTools()`：恢复为只控制父列 `mfTools` 的显隐（三颗都在列内）。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：
  - 拍照键 `[2164,471][2301,608]` 中心 y=539.5
  - 峰值 H `[1980,381][2136,468]` → AF `[2005,490][2111,589]`（中心 y=539.5，与拍照键**逐像素同高**）→ 重设 `[1992,611][2124,698]`
  - 点 AF：`MF 对焦[oneshot_af] -> <result>ok</result>`；点屏：`MF 移框+对焦[touch_trace] (451/648) start/continue/stop -> ok,449,647` + `oneshot_af -> ok`
- **注**：v1.18.28 / v1.18.29 / v1.18.30 是这套布局的中间试错版本（AF 独立、峰值重设被抬到上方 / 被整体下移），均已被本版取代，不单独记。
- 版本 `versionCode 81 / versionName 1.18.31`。
## v1.18.27（2026-12-26）—— MF 列加「重设」键：对焦点复位到画面中心

- **动因**：用户指出官方 Image App 有颗「重设」键，可以把对焦点复位居中，要求照做（"我打开了，你看看"）。
- **官方实录（logcat 抓官方 App 点该键）**：`camctrl&type=focus&value=wide-normal`，回包 `ok,348,1024`，随后官方自己跟一条 `getstate` 刷界面。
- **真机核对结论**：单独发 `focus wide-normal` **不会**让画面上的框自己跳回中心（逐帧比过）；它复位的是机身对焦位置。所以 App 侧做成"官方命令 + 补一次 touch_trace 回中"的组合，用户看到的效果才和官方那颗键一致。
- **改法**：
  1. `G9Client` 新增 `focusWideNormal()`，注释写清官方 URL 与"它不移动框"这个实测结论。
  2. `activity_main.xml`：`mfTools` 加第三颗 `mfResetBtn`「重设」，列顺序变为 **AF / 峰值 / 重设**（重设放最下，低频操作不占手）。
  3. `MainActivity.mfResetFocus()`：`focus wide-normal` → 60ms → `touch_trace start/continue/stop` 到有效区中点 (499/499) → 本地框画回中心、700ms 后淡出 → 回执「对焦点已复位到中心」。
  4. 判据修正：`camctrl` 类命令回的是纯文本 `ok,x,y`，**不是** XML `<camrply><result>ok</result></camrply>`。第一版拿 XML 判据去匹配，导致明明成功却回执"机身拒绝了这次重设"（v1.18.26 的 bug，v1.18.27 修）。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：先把框点到右上 (1500,300)，再按「重设」→ `MF 重设[focus wide-normal] -> ok,344,1024 / 移框回中(499/499) start -> ok,0,0 / continue -> ok,498,497 / stop -> ok,498,497`，回执「对焦点已复位到中心」，框回画面中心。
- 版本 `versionCode 77 / versionName 1.18.27`。
## v1.18.25（2026-12-26）—— MF 档点屏合焦后框也变绿（补上 markFocusLocked）

- **动因**：用户"既然都可以点击屏幕对焦了，这样点击框还是不能绿色"——MF 档点屏已经合焦，但框只有白色，看不出机身到底合没合上。
- **改法**：`tapFocus()` 的 MF 分支里，`oneshot_af` 回 `<result>ok</result>` 后调 `markFocusLocked()`（与 AF 档同一套确认：绿描边 + 一次轻震 + 缩放回弹 + 停 400ms 再淡出）。合焦被拒时框保持白色并红字回执。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：点前景白盒 → `MF 移框+对焦[touch_trace] (507/703) start -> ok,0,0 / continue -> ok,506,701 / stop -> ok,506,701 / oneshot_af -> ok`，框变绿、白盒合焦、背景虚化、不弹放大、右侧 AF / 峰值两颗保持在位。
- 版本 `versionCode 75 / versionName 1.18.25`。
## v1.18.24（2026-12-26）—— 界面栏常驻（点画面/点黑边/双击都不再切栏）、MF 列删掉「收放大」

- **动因**：两条用户口径。①"不要切 UI 显隐，需要的时候我可以滑动锁屏"；②"现在已经解决了点屏幕可以对焦也不会自动放大，收放大的按钮就没必要了"。
- **改法 1（界面栏常驻）**：
  1. `handleStageTap()` 点黑边分支里那条 `toggleChrome()` 删掉，改为直接 return（面板开着时仍只关面板）。
  2. `onDoubleTap()` 不再 `toggleChrome()`，只吞掉事件（避免双击穿透成一次对焦）。
  3. 界面栏从此只有两条路变：`setLocked(true)` 收、`setLocked(false)` 放——也就是右下角那颗滑槽，用户自己控制。
- **改法 2（删「收放大」键）**：
  1. `activity_main.xml` 的 `mfZoomBtn` 整块删除，`mfTools` 现在只剩「AF」「峰值」两颗竖排。
  2. `MainActivity` 删掉 `mfZoomBtn` 字段、点击绑定、`mfCollapseZoom()` 整个函数。
  3. `G9Client.mfAssistOff()` 保留（`latchFocus()` 里还用着做保险），只是不再有按钮直接调它。
  4. 理由：点屏现在只移框 + 单次合焦，机身不再弹 MF 辅助放大窗，这颗键没有用武之地；留着反而让人以为"点屏会放大"。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：
  1. 首屏：右侧列 AF / 峰值 H 两颗，位置仍贴拍照键左侧、垂直居中，界面栏常驻。
  2. 点前景白盒：`MF 移框+对焦[touch_trace] (507/703) start -> ok,0,0 / continue -> ok,506,701 / stop -> ok,506,701 / oneshot_af -> ok`，白盒合焦、背景虚、不弹放大、右侧列保持在位。
  3. 点黑边 (200,540)：界面栏保持显示，未被收走。
- 版本 `versionCode 74 / versionName 1.18.24`。
## v1.18.23（2026-12-26）—— MF 档点屏修好：补上官方漏发的 `continue`，并单次合焦

- **动因**：v1.18.22 装机后用户实测"MF 档下现在点屏幕也不放大，相机也没反应"——点屏只有本地白框动、机身完全不理。上一版只发 `touch_trace start → stop`，机身在那个序列下照样回 `ok`，但框不动。
- **定位方式（不猜协议，用 curl 直连逐条对照）**：手机端 `/system/bin/curl` 打 `cam.cgi`（App 在握会话也不冲突），逐条试：
  1. 只发 `start` + `stop`：`ok,0,0` / `ok,0,0`，画面毫无变化，**回包里 start 那段一律回显 0,0**——说明坐标根本没送进去。
  2. 补一条 `continue`：立刻回 `ok,500,500`（**带回了真实坐标**），画面开始响应。
  3. 结论：`continue` 才是真正把坐标写进机身的那一条，官方拖动流程中间会连发它，我们上一版把它漏了。
- **对焦有效区实测（G9 fw3.00 / 4:3）**：机身只接受归一 `x,y ∈ [296,703]` 这块区域，越界一律钳住——发 `200` 回 `296`，发 `900` / `999` / `1000` 回 `703`，x 与 y 边界完全一致。所以本地点击要先钳到这里，保证"屏幕上的框"和"机身的框"不分离。
- **合焦怎么做**：移完框补一条 `camcmd&value=oneshot_af`，机身就按**框的位置**单次合焦，不放大。真机对照：框压前景白盒 → 白盒实、背景虚；框压左上背景 → 背景实、前景虚。全程不弹、不放大，那条 MF 辅助放大窗根本不会被触发。
- **改法**：
  1. `MainActivity.tapFocus()` MF 分支重写：算完 `nx/ny` → 钳到 `[MF_AF_MIN, MF_AF_MAX]` → 按钳位后的值画本地框 → `touch_trace start → 40ms → continue → 40ms → stop → 120ms → oneshot_af`，回执「已移框并单次合焦」（失败才报红）。
  2. 新增常量 `MF_AF_MIN = 296` / `MF_AF_MAX = 703`，注释写清实测依据。
  3. `G9Client.touchTrace` 注释补上"`continue` 不能省"与有效区钳位，避免以后又有人只发 start+stop。
  4. AF 档（非 MF）路径完全不动，仍是原 `touch + af_ae_lock` 半按式。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：
  1. 点画面中心 (451/500)：`MF 移框+对焦[touch_trace] (451/500) start -> ok,0,0 / continue -> ok,449,500 / stop -> ok,449,500 / oneshot_af -> ok`，框落到点按处，回执「已移框并单次合焦」。
  2. 点前景白盒：`(507/703)`（y 被机身钳到 703 上限）→ `continue -> ok,506,701`，白盒合焦、背景虚化。
  3. 界面栏展开态点画面 (590/324)：`continue -> ok,588,322`，右侧工具列（收放大 / AF / 峰值 H）保持显示，未被收走。
- 版本 `versionCode 73 / versionName 1.18.23`。
## v1.18.22（2026-12-26）—— MF 工具列：收放大 / AF / 峰值三档，命令全部抄官方 logcat

- **动因**：用户指出官方 Image App 在 MF 档有两件我们没做的事——①点屏幕会弹 MF 辅助放大窗，官方另给一颗「退出」键把它收掉；②右侧有一颗 PEAK 键，OFF / L / H 三档循环。要求"还是试试官方是怎么解决的"。
- **取证方式（唯一可信来源，先看官方发什么）**：`adb logcat` 过滤 `cam.cgi`，只读官方 Image App 1.10.26 自己的请求，不靠 adb curl 探协议：
  1. MF 档点屏幕：`camctrl&type=touch_trace&value=start|continue|stop&value2=x/y`（x/y 为 0–1000 归一；拖动过程连发 `continue`，抬手 `stop`）。
  2. 官方点「退出」收放大：`camctrl&type=asst_disp&value=off&value2=mf_asst/0/0`。
     这条同时解释清 v1.18.21 为什么收不掉放大：当时试的 `camcmd&value=touchaf_magnify_off` 是**另一个菜单体系**的命令名，G9 固件只回 `err_param`，所以一直以为"G9 不支持收放大"。
  3. 官方 PEAK 键：`setsetting&type=peaking&value=off|low|high`，逐次循环 OFF → L → H → OFF；档位可读回来 `<settingvalue peaking="high">`。
- **关键认知（本次推翻前一版口径）**：MF 档点屏幕时弹 MF 辅助放大窗是**机身行为**——官方 App 同样弹（重启官方 App 进 MF 直接就是 3.0X 放大态），官方也拦不住，只提供一颗键去收。所以"MF 档点屏幕绝不放大"这个目标本身不成立，正确做法是"允许放大 + 给一颗收放大键"。
- **改法**：
  1. `G9Client` 新增 `touchTrace(phase,x,y)`、`mfAssistOff()`、`mfAssistOn(x,y)`、`setPeaking(v)`，注释里固化上面三条官方 URL。
  2. `MainActivity.tapFocus()`：MF 档改走官方那套——`touch_trace start → 40ms → stop`，**只移框、不驱对焦、不做 af_ae_lock**（档位是物理拨杆定的，锁不住也不该锁）；AF 档保持原半按式 `touch + af_ae_lock` 不变。
  3. 原「MF 档 AF 键」扩成 **MF 工具列** `mfTools`（`LinearLayout` 竖排、贴拍照键左侧同一条右缘、`rightMargin` 由 `alignCornerButtons()` 按 k 实时重算），三颗：
     · `收放大` = `asst_disp&value=off&value2=mf_asst/0/0`（`err_reject` 视为"本来就没有放大窗"，给中性回执不报红）
     · `AF` = `camcmd&value=oneshot_af`（沿用 v1.18.21）
     · `峰值` = `setsetting&type=peaking&value=…`，键面显示当前档（OFF / L / H）
  4. 峰值档位持久化到 `prefs: peaking_level`，并在进 MF 时用 `getsetting&type=peaking` 回读校正（官方是点完都跟一条 `getinfo&type=curmenu`，我们走 getsetting，实测可读）。
  5. 把 `pollFocusMode()` / `latchFocus()` 里两条 `touchaf_magnify_off` 全部换成官方的 `asst_disp off`。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆 MF）**：
  1. 点画面 (451/500)：`MF 移框[touch_trace] (451/500) start -> ok,0,0 / stop -> ok,0,0`，白色对焦框落在点按处、画面清晰、无放大窗。
  2. 点「收放大」：`MF 收放大[asst_disp off] -> err_reject,off,0,0,0` → 回执「当前没有放大窗」（无放大窗时的正常回包）。
  3. 点「峰值」：`峰值[peaking=low] -> ok` → `[peaking=high] -> ok` → 画面出现蓝色峰值描边，键面 `峰值 H`，回执「峰值 HIGH」。
  4. 点 AF：`MF 对焦[oneshot_af] -> ok`。
  5. 重启 App 后进 MF：`峰值回读 -> <camrply><result>ok</result><settingvalue peaking="high">`，键面直接显示 `峰值 H`，与实际一致。
- 版本 `versionCode 72 / versionName 1.18.22`。
## v1.18.21（2026-12-26）—— MF 档「AF」键：点一次让机身合一次焦（oneshot_af）

- **动因**：用户要的是"机身拨杆在 MF 时，点一下这颗 AF 键 = 半按快门那种对焦"。此前两版都错：先做成官方"MF 放大辅助"（`asst_disp` 让机身画放大窗），用户明确"不用放大"；再改成 `pushaf` 三级兜底，而 G9 fw3.00 在真 MF 档下对 `pushaf` 一律 `err_critical`，按下只剩一条"被拒"回执。用户判定"按钮本来就是错的、点它是放大界面"。
- **取证方式（关键，别再猜）**：不再拿 adb curl 摸底，直接读**官方 App 自己的 logcat**。官方 Image App 1.10.26（`com.panasonic.avc.cng.imageapp`）连 G9 时，logcat 里每条请求都打在 tag `D/a` 上（`[EXECUTED] a#execute: URL = …`）。在 MF 档点它右下角那颗 `[AF]` 键，只出现**一条**命令：
  `GET http://192.168.54.1/cam.cgi?mode=camcmd&value=oneshot_af`
  同状态本机复核：`oneshot_af` → `ok`，`pushaf` → `err_critical`。所以"半按式对焦"在 MF 下走的是 `oneshot_af`，不是 `pushaf`。
- **改法**：
  1. `G9Client.oneshotAf()` 新增（`camcmd&value=oneshot_af`）。
  2. `MainActivity` 新增「MF 档 AF 键」段：`mfAfBtn`（画面左侧中部、`text="AF"`、默认 gone）、`syncMfAfBtn()`（显隐唯一判据 = 已连接 && 界面栏展开 && 未锁屏 && `focusmode=mf`）、`mfFireOnce()`（单击发 `oneshot_af`；`ok` → 回执「机身对焦中」，被拒 → 红字「机身拒绝了这次对焦」，不假装成功）、`pollFocusMode()`（2 秒一次**只读** focusmode，跟得住物理拨杆，不给相机 HTTP 栈添负担）。
  3. **删干净**：整套 `asst_disp` 放大逻辑（开/关/挪框/倍率/拖动）、`pushaf` 三级兜底、长按诊断 `probeMfAfChain`、以及 XML 里旧的放大键块（含残留的 `content-desc="MF 放大辅助"`）全部移除——不留会放大界面的入口。
  4. 同版含握手修复：`handshake()` 改 12 次 × 900ms 容忍 `ok_under_research`（原 3 次 × 1.5s 会撞在"相机还没交出会话"上直接判失败，表现就是"未连接"）。
- **真机实测（Mi 10 Pro + G9 fw3.00，拨杆物理在 MF）**：
  1. 启动：`会话建立：getstate ok（第 2 次请求）` → `对焦模式 = mf` → `mfAfBtn bounds [33,490][139,589]`（tap 86,539）出现。
  2. 点一次：日志 `MF 对焦[oneshot_af] -> <camrply><result>ok</result></camrply>`，屏幕底部出「机身对焦中」回执，**没有任何放大窗**。
  3. 客观量：取景画面中心区梯度方差 59.17 → 61.07（点前/点后），画面有重新合焦的位移。
- **同版两项界面/交互修正（用户当轮追加）**：
  1. **AF 键挪到拍照键左侧**：改前在画面左侧中部（`[33,490][139,589]`），右手单手持机时要跨屏去点。现改 `layout_gravity="end|center_vertical"`，由 `alignCornerButtons()` 按 `rightMargin = dp(14) + btnPx + pxOf(12f)` 实时重算，与拍照键同一水平线、间隙 28px≈10dp；实测 bounds `[2032,490][2138,589]`，快门 `[2166,473][2301,608]`，中心 539.5 / 540.5，与屏高中线一致（随缩放系数 k 一起移动，不脱列）。
  2. **MF 档点屏幕与其它档位一致：完整的"半按快门"式对焦**（用户口径："实在不行就按照非 MF 其他模式下点击了就自动半按快门那种效果"）：删掉 MF 档的早退分支，`tapFocus()` 恢复统一流程——冷却窗 → `focusAndLock()` → `latchFocus()`（`touch` 移框让机身自己合焦 → 850ms → `af_ae_lock=on` 锁 AF+AE），锁不上才回退老四步 `focusAt()`。另在锁焦成功后若处于 MF 档，补发一次 `camcmd&value=touchaf_magnify_off` 尝试收掉机身 MF 辅助放大窗（本机回 `err_param`，即 G9 不认这条命令；实测这一轮也没弹放大）。- **MF 档点按的协议实测（Mi 10 Pro + G9 fw3.00，拨杆 MF，全部当真机跑过）**：
  1. `camctrl&type=touch&value=x/y&value2=on` → **`ok`**（相机不忙时一次就过；此前几次 `err_reject` 都是紧跟在别的失败命令之后的忙态）
  2. `camctrl&type=touchaf&value=x/y` → `err_critical`
  3. `camctrl&type=touchaf_chg_pos&value=x/y` → `err_reject`（官方 `Y0/t.java` 第 181 行：只用于拖动**已激活**的框，单发必拒）
  4. `camcmd&value=touchaf_magnify_off` → `err_param`（G9 不认这条命令名）
  结论：MF 档能走 `touch`，所以它和其它档一样做完整半按对焦；"只挪框不合焦"这条通路在 G9 上不存在，别再试。- **真机实测（最终版，2026-12-26 16:21）**：拨杆 MF，点画面 (313/463) → `移框 (313/463) 用 touch -> ok` → `af_ae_lock=on -> ok` → `MF 档锁焦后收放大 -> err_param`；截图画面清晰、重新合焦、**无放大窗**、无残留框。AF 档同流程复测通过（点哪锁哪）。- 版本 `versionCode 71 / versionName 1.18.21`。## v1.18.20（2026-12-26）—— 未连接也能点开设置（遮罩层级）+ 取景时常亮开关

- **动因一（遮罩层级）**：v1.18.19 之前，全屏「未连接」遮罩 `mask` 在 XML 里排在 `settingsPanel` / `gearPanel` **之后**，既吃掉齿轮的点击、又把面板画在自己下面。结果是"没连相机时齿轮点不开 App 设置"，此前还把它误判成 CrystalSky 屏休眠。
- **改法一**：把 `mask` 整块从 panel 之后剪切到 `stage` 之后、顶栏之前，层级变成 `lockTrack/flashBar > gearPanel/settingsPanel/顶栏 > mask > stage` —— 遮罩只压取景画面，齿轮点得到、面板画在遮罩之上。
  （注：v1.18.19 当天那次剪贴只完成了"剪切"，未落下"粘贴"，工程处于 `R.id.mask` 找不到的编译不过状态；本版一并补回。）
- **附带修一处观感**：遮罩到了面板下层后，面板是半透明深色底，「未连接」标题与提示会透上来显脏。新增 `syncMaskText()`：有任何面板开着时把遮罩三行文字设 `INVISIBLE`（整块深色底照留，仍挡取景面），面板关掉再恢复；调用点覆盖 `closePanels()`、参数/设置/诊断三处开合、`render()` 里遮罩重建、收起界面栏。
- **动因二（常亮）**：`onCreate` 里无条件 `addFlags(FLAG_KEEP_SCREEN_ON)`，等于"App 一开就一直亮"，断开只剩遮罩时也亮着白耗电；CrystalSky 又因自己待机后 `keyevent` 叫不醒，长期是隐患。
- **改法二**：新增设置项「取景时常亮」开关（`Switch`，默认开，存 `prefs: keep_awake`），并把常亮的**唯一入口**收敛到 `applyKeepAwake()`：生效条件 = `开关 && camReady`。`syncActionChrome()` 每次改 `camReady` 后调一次，开关拨动也调；状态只在翻转时打日志（`屏幕常亮：已生效（取景中）` / `已放开（未取景）` / `开（仅取景时生效）` / `关`）。只动本 Activity 的 Window 标志：不改系统息屏时间、不拦电源键、退后台随生命周期失效。
- **小米 Mi 10 Pro 实测（2340×1080，Android 14）**：
  1. 断 WiFi 断连启动 → 遮罩在、**齿轮可点**、设置面板在遮罩之上完整显示（截图 t2/t3，版本行 `v1.18.20`）。
  2. 面板开着拖滑条到 `×0.80`（日志 `界面缩放：×0.80（手动）`）→ 关面板：`settingsPanel / moreBtn / shutterBtn / recBtn / galleryBtn / lockTrack` 全部不在 dump 里（五件套没被"拖出来"，证实 `showKeys = camReady && …` 那道门有效）。
  3. 离线日志：启动即 `屏幕常亮：已放开（未取景）`；拨开关 `关` → `开（仅取景时生效）`，均无"已生效"，说明离线不常亮。
  4. 连相机热点（`G9-32151E`，手机 `192.168.54.10`）后自动握手：`屏幕常亮：已生效（取景中）`；`dumpsys window` 里该窗口 `fl=` 含 `KEEP_SCREEN_ON`。关闭后再断开即回"已放开"。
  5. 连机态五件套照旧：`缩放 ×0.89（自动），按钮 137，参数键 93，列顶 297，列高 486，上限 ×0.89（列余量 10px），快门中心 540（屏中 540），槽 235，图标 89，行程 106，槽底 1053，带 131~1053，整组 885`，与 v1.18.19 一致。
- **未验**：CrystalSky / 诺基亚 N1 本版未上机（未接线），4:3 上"面板加了一行开关后高度是否仍放得下"待插线复验（面板在 1080 高手机上约占 904px，底部余 45px，4:3 的 1536 逻辑高有充足余量）。
- 版本 `versionCode 70 / versionName 1.18.20`。
## v1.18.19（2026-12-23）—— 作者行紧贴地址下方、左对齐

- **动因**：v1.18.18 里作者那行用了 `gravity=end`，在 4:3 面板上直接飘到面板右缘、和左边那串地址隔了小半个面板，看着像两条无关的信息。用户要求「把作者这一行直接放在网站下面」。
- **改法**：`authorText` 的 `gravity` 从 `end` 改回 `start`，`layout_marginTop` 从 3dp 收到 2dp，让「https://github.com/PigHoush/g9-remote」和「作者 PigHoush（Lemonkalily）」成为紧挨着的两行左对齐文本块。
- **CrystalSky 实测（v1.18.19）**：面板内地址一行、作者紧贴下一行、同起于左缘，`v1.18.19`。截图 s18。
- **小米 Mi 10 Pro 复验（v1.18.19，2340×1080）**：设置面板里 `https://github.com/PigHoush/g9-remote` 完整不截断、下一行紧贴 `作者 PigHoush（Lemonkalily）`；滑条右上 `×0.87 · 自动 · 屏高限制`，右下 `大 89%（本机上限）`，版本行 `v1.18.19`。几何日志：`缩放 ×0.87（自动），按钮 134，参数键 91，列顶 300，列高 480，上限 ×0.89（列余量 10px），快门中心 540（屏中 540），槽 230，图标 88，行程 104，槽底 1044，带 131~1053，整组 869`——与 v1.18.14 一致，缩放/锚点/上限三项在手机上均未回归。
- 版本 `versionCode 69 / versionName 1.18.19`。

## v1.18.18（2026-12-23）—— 设置面板开源信息：完整网页地址 + 作者「PigHoush（Lemonkalily）」

- **动因**：v1.18.17 先把地址和作者塞进了设置面板，但地址写的是 `github.com/PigHoush/g9-remote`（没 scheme），作者只写 `作者 PigHoush`。用户要求：地址给**完整网页格式**；作者按 GitHub 主页显示的姓名口径，**括号里的英文名也带上**。
- **改法**：
  1. `repoLink` 文案改成 `https://github.com/PigHoush/g9-remote`（完整 URL，`autoLink="none"` 防止系统再拆成两个链接、点击统一走 `Intent.ACTION_VIEW` + `REPO_URL`）。
  2. `authorText` 文案改成 `作者 PigHoush（Lemonkalily）`（口径 = GitHub 主页 name 字段 `PigHoush (Lemonkalily)`）。
  3. **排版从"一行左右并排"改成"两行右对齐"**：完整 URL 37 个字符在 4:3 面板里一行放得下，但手机上（415dp 宽、面板约 330dp）和 URL 一起挤会把地址截断；改成地址独占一行（`singleLine`）、作者另起一行 `gravity=end`，任何比例下都不裁字。
- **CrystalSky 实测（v1.18.18，相机已连）**：面板内 `https://github.com/PigHoush/g9-remote` 完整显示、accent 色；下一行右对齐 `作者 PigHoush（Lemonkalily）`；版本行 `v1.18.18`。截图 s17。
- **踩坑记录**：CrystalSky 屏进入自身待机后，`mWakefulness` 能在 `keyevent 224/26` 下变 Awake、`Display Power: state=ON`，但 `screencap` 连续多次返回**同一帧**（md5 全等、45,376 B）、`input tap` 也全无效果（uiautomator dump 看不到面板控件）——真机屏体没亮就没触摸。解法：`am force-stop` + `am start` 强制重新合成一次，帧缓冲立刻恢复（App 重连相机后画面正常出帧），随后点齿轮即出面板。
- 版本 `versionCode 68 / versionName 1.18.18`。小米 Mi 10 Pro 本版**未验**（未插线）。v1.18.17 的界面当时因屏休眠**从未截到图**，其改动一并在本版验证。

## v1.18.16（2026-12-23）—— 缩放滑条上限跟随"本机真能用的 k"

- **动因**：滑条一直是死量程 80%~140%。手机上受"拍照键对准屏中 + 可用带夹紧"两头顶着，实际只能到 ×0.87，拖到 140% 那一大截全是空转，看着像没生效。
- **改法**：新增 `computeUsableMaxK()` —— 与 `alignCornerButtons` **同一套判据**，从 ×1.40 往下每 1% 试，第一个"整组不超可用带 && 参数键不顶顶栏 && 锁槽不压屏底"的 k 就是本机上限；滑条 `max` 改成对应档位，右下角标签从写死的"大 140%"变成"大 87%（本机上限）"（到 140% 时不带后缀）。
- **列高建模**：列高 = 三键+两缝 **+ 固定余量**（列自身 padding，不随 k 变）。一开始按比例推，手机上算成 ×0.91 而实际只能收敛到 ×0.87（比例把余量放大了），改固定余量后两者对齐（小米实测余量 +6px，CrystalSky −22px）。
- `effectiveScale()` 与 `progressToScale()` 都夹到本机上限；换设备/转屏后量程自动重算，`SeekBar` progress 被夹时同步刷新面板文案。
- **CrystalSky 实测**：`上限 ×1.40（列余量 -22px）`，滑条顶格、标签"大 140%"，与改前一致（4:3 屏本来就该到顶）。面板显示 `×1.40 · 自动`、`v1.18.16`。
- 版本 `versionCode 66 / versionName 1.18.16`。小米 Mi 10 Pro 本版**未验**（未插线）。
## v1.18.15（2026-12-23）—— 锁屏时锁槽不再"飘到屏底又弹回"

- **现象**：下拉锁定的一瞬间，右下角锁槽先跳到屏幕最底部（= XML 里 `layout_gravity="end|bottom"` 的原位），过一下又回到操作列下方。
- **根因**：`syncRightChrome()` 里那句 `v.translationY = 0f`。它是 v1.18.11 时代留下的"显隐只走 alpha、不跟 slide 抢"的写法，但 v1.18.13 起参数键与锁槽的位置**就是靠 translation 摆的**（`alignCornerButtons` 算出 `moreBaseTy` / `lockBaseTy`）。锁定会触发 `syncRightChrome` → 一句归零把槽打回 XML 原位 → 下一轮 `alignCornerButtons` 再摆回来，于是"飘到底又复原"。
- **改法**：删掉归零。显隐只走 alpha；位置一律归 `alignCornerButtons` 管，`syncRightChrome` 不碰 translation。
- **CrystalSky 实测**：连接态 `×1.40 / 按钮 157 / 快门中心 768 = 屏中`；下滑 `锁屏：滑块到底 → 锁定`，锁定态只剩锁槽、稳稳停在操作列下方（槽顶 1070、槽底 1339），不再闪到屏底；再下滑 `锁屏：已解锁`，五件套原位回来。
- 版本 `versionCode 65 / versionName 1.18.15`。小米 Mi 10 Pro 本版**未验**（测试时已拔线）。
## v1.18.14（2026-12-23）—— 以拍照键为缩放中心：放大后快门仍钉在屏中线上

- **动因**：v1.18.13 为对准屏中把按钮压到 43dp（`×0.78`），手机上按键偏小、滑条大半空转，用户要求"以拍照键为中心放大缩小"。
- **改法一（腾空间）**：可用带上沿改成 `topBar.height − topBar.paddingBottom + 4dp`。顶栏那 `26dp paddingBottom` 是渐变遮罩留白、无人使用，算进来等于白丢 26dp，缩放上限被死死压住。小米可用带 208~1053 → **131~1053**。
- **改法二（底沿也算约束）**：v1.18.13 的"锚点优先降 k"只判了上沿（`stackTopWant < bandTop`）。实测 `×0.93` 时整组正好顶到带底（槽底 1053 = 带底），底部反而成了瓶颈、锚点被让位，快门落到 518（屏中 540）。改成两沿都判：`stackTopWant < bandTop` **或** `stackTopWant + 整组 > 带底` 都按 1% 降 k 重排，直到参数键在顶栏下沿之下、锁槽不压屏底、快门稳在屏中。
- **收敛实测（Mi 10 Pro 2340×1080）**：`缩放 ×0.87，按钮 134(49dp)，参数键 91，列顶 300，列高 480，快门中心 540 = 屏中 540，槽 229，图标 87，行程 104，槽底 1042，带 131~1053，整组 866`。比 v1.18.13 的 43dp 大了一圈，且快门精确对准屏中。
- **CrystalSky 2048×1536（4:3）实测**：自动 `×1.40`（上限），按钮 157px(78dp)，参数键 106，列顶 504，列高 527，**快门中心 768 = 屏中 768**，槽 269，行程 119，槽底 1339（离带底 1516 还有 177px），整组 980。4:3 上这块屏的自动值本来就该顶到 1.40，按钮比旧版（106px/53dp）大了近一半，边缘触控也宽松了。
- 版本 `versionCode 64 / versionName 1.18.14`。

## v1.18.13（2026-12-23）—— 拍照键对准屏高中线（= 横握时正对充电口），不再"整组居中"

- **用户原话**：「以拍照键对准手机充电口，就是对应竖屏的时候中间」。即横屏下充电口在短边正中，
  拍照键中心应落在 `屏高 / 2`，而不是"参数键 + 三键 + 锁槽"整组在可用带里居中。
- **改前实测偏差**：Mi 10 Pro 屏高 1080、屏中 540，拍照键中心 **568**（偏下 28px≈10dp）；
  CrystalSky 1536/768 时只偏 4.5px，所以那台屏上看不出来。
- **定位改法**：`alignCornerButtons` 的锚点从"整组在带内居中"改成 `colTop = 屏高/2 − 列高/2`
  （列高 = 3 键 + 2 缝，几何中心就是中间那颗快门键），再用 `coerceIn(bandTop, 带底 − 整组)` 只挪最小量。
- **踩到的两层坑（都已在代码里堵掉）**：
  1. `k` 原来按“理论 dp 358”算，五个部件各自 `roundToInt` 后整组实际高十几 px，
     理论放得下其实塞不进（小米上整组 857 vs 可用带 845）→ 改成 `stackPxOf(k)` 按取整后的真实高度算，
     每次降 0.5% 直到真能塞进；
  2. 手机上顶栏 191px（含 90px 状态栏），可用带只剩 208~1053；想对准屏中就会把参数键顶到顶栏下沿，
     于是 `coerceIn` 把整块往下推、快门又偏 → 改成**锚点优先**：够不着屏中就把 `k` 每次降 1% 再排，
     直到参数键落在顶栏下沿之下且快门稳在屏中（压到 MIN_SCALE 0.75 为止）。
- **实测（Mi 10 Pro）**：`缩放 ×0.78，按钮 119，参数键 81，列顶 322，列高 435，快门中心 540（屏中 540），
  槽 205，行程 94，槽底 992，带 208~1053` —— 快门正对屏中；几何日志新增「快门中心/屏中/带/整组」四项便于复测。
- **代价（须知情）**：手机上为了对准屏中，按钮从 132px(48dp) 缩到 119px(43dp)；
  4:3 满屏设备（CrystalSky）本来就近中线，基本无变化。
- `versionCode 63 / versionName 1.18.13`；备份 `_bak-20261223-0110-v11813`。

## v1.18.12（2026-12-23）—— 锁定态锁槽不再跟着消失（v1.18.11 回归：锁上后无槽可滑 = 把自己锁死）+ 缩放数值显示实际生效值

- **回归从哪来**：v1.18.11 把锁槽并进"五件套一套显隐"，条件写成 `camReady && chromeOn && !screenLocked`。
  而 `setLocked(true)` 里会 `toggleChrome()` 把 `chromeOn` 置 false —— 于是**锁定那一刻槽也被淡掉了**。
  实测（Mi 10 Pro）：锁定后屏幕上只剩画面 + 一行提示「把右下角的锁往下滑到底解锁」，右下角**没有槽**；
  槽的 alpha 是 0 但 View 仍吃触摸，等于"摸黑滑"才能解锁。CrystalSky 上同理。
- **修法**：`syncRightChrome` 拆成两组条件，仍然同一个函数、同一帧、同一 duration（用户要的"一个机制"不变）：
  - 参数键 + 三颗圆键：`camReady && chromeOn && !screenLocked`；
  - 锁槽：`camReady && (screenLocked || chromeOn)` —— **锁定态只留槽**，它既是状态指示也是唯一解锁入口。
  缓存字段由 `lastChromeShown` 拆成 `lastKeysShown` / `lastSlotShown`。
- **顺手修的面板口径**：手机上自动值算出 ×1.00，但可用带放不下 358dp，`alignCornerButtons` 会压到 ×0.86，
  面板却仍显示「×1.00 · 自动」——显示值和手上摸到的按钮不是一回事。现在 `alignCornerButtons` 把实际用的
  `appliedScale` / `appliedLimited` 记下来，`syncScaleUi` 显示**实际值**并在被屏高压低时补一句「· 屏高限制」；
  拖动滑条改成下一轮 layout 算完再回写文案。实测小米：面板「×0.86 · 自动 · 屏高限制」，拉到 140% 显示「×0.86 · 屏高限制」。
- **真机验证（Mi 10 Pro，2340×1080@440dpi）**：锁定 → 顶栏/参数键/三键全隐、**右下角槽仍在**（滑块锁图标 + 槽底解锁图标）；
  再下滑 → `锁屏：滑块到底 → 解锁` → 全栏恢复；`版本号 v1.18.12`。
- `versionCode 62 / versionName 1.18.12`；备份 `_bak-20261223-0020-v11812`（MainActivity.kt / build.gradle）。

## v1.18.11（2026-12-22）—— 参数键 / App 设置语义分开 + 界面可缩放（内外等比）+ 相册列数收到 6 以内 + 五件套一套显隐

- **用户原话起点**：①「滑条是很好用的。按钮长按才不确定……长按的时候经常不知道按到什么时候又重新锁了」；
  ②「相机的参数应该是参数按钮，设置按钮应该是这个 App 的设置」；③「装在 Crystal Sky，就有点偏小……有没有什么办法，
  或者在设置里面做一个按比例缩放」；④「你放大也要所有的控件组件按比例放大，有一些又大，有一些又小，不统一」；
  ⑤「未连接相机之前参数的按钮以及锁定的，整一个模块也显示出来了，这个隐藏回去」；
  ⑥「这五件套消失或者呈现的时机应该是一样才对，现在会先看见参数第 1，然后其他才出现」。
- **语义拆分**：右侧那颗键从 ⚙ 图标改成**文字「参数」**（38dp 圆、11sp），点它只开**相机参数面板**；
  App 自己的设置挪到**顶栏最右齿轮 `settingsBtn`**（新建 `ic_gear.xml`）。**删掉"长按 ⚙ 开诊断"整段**（长按在监看屏判不准）。
- **界面缩放（单一系数 k，不再分宽松/紧凑两套硬分支）**：
  - 默认自动 `k = clamp(最短边dp / 393, 1.0, 1.40)`：手机 393dp→1.00，CrystalSky 4:3 屏 768dp→1.40；
  - 设置面板里 `SeekBar` 80%~140%、步进 5%（13 刻度）覆盖自动值，存 `prefs "ui_scale"`（float，缺失/0 = 自动）；
    `恢复自动` = 删键；面板实时显示 `×1.40 · 自动` / `×1.05`；
  - 整组基准 `BASE_STACK_DP = 358`（38 参数键 + 14 + 56×3 + 14×2 + 14 + 96 锁槽），`pxOf(baseDp) = baseDp*k*density`；
    整组超出可用带时 `k = band/density/358` 等比压，夹在 0.75~1.40；
  - **内外等比**：新增 `applyCornerContentScale(k, density)`，只在 k 变化时重建——参数键字号 `11*k` sp、
    三颗圆键 padding `15*k`、锁定/解锁图标 padding `10*k`、描边 1.0~1.5k、锐槽圆角 `23*k`、
    快门用 `LayerDrawable`（外环 3k + 内芯内缩 7k）、`moreBtn/galleryBtn/lockHint` 的 `GradientDrawable` 一并重建。
    **只有外框放大、内部元素还是原尺寸 = 用户判定的"不统一"，必须同一系数一起走**。
- **相册列数收到 6 以内**：横屏 `columnOptions()` 从 `6/8/10/12` 改成 **`4/5/6`**（6 是上限，用户「6×6 已经很大了，
  6×6 之后那些都不要了」；6 之前原来一档都没有，补 4、5 两档大格子）。默认值 8 → **6**；
  `applyColumns` 里对旧版本存过的 8/10/12 做 `coerceIn(opts.first(), opts.last())` 夹值并回写 prefs，
  同时修掉"夹值后列宽/`numColumns`/按钮文字仍用入参 c"的隐患，统一改成 cc。竖屏仍 3/4/5。
- **右侧五件套（参数键 / 录制 / 拍照 / 相册 / 锁槽）只有一套显隐机制**：
  - 显示条件唯一：`camReady(Phase.READY) && chromeOn && !screenLocked`；
  - 一个函数 `syncRightChrome(force, dur)` 里对三棵子树的 View 循环（`moreBtnView`、`actionColumn`、`lockTrack`）
    同帧改 alpha，`CHROME_FADE_MS = 160` 共用；收起界面栏时跟着顶栏 `dur = 190`；
  - 原来参数键单独 `animate` 淡入、三颗键与锁槽直接改 visibility（瞬时），所以会"参数先到"；
    现在谁的 alpha 都不许单独动；`toggleChrome()` 里删掉 `slide(actionColumn, …)`
    （同一个 `ViewPropertyAnimator` 上 translation 与 alpha 互相覆盖），位置只由 k 与`translationY = 0` 决定。
  - 没就绪时（OFFLINE / CONNECTING / 进相册的 TRANSFERRING）整块不露，黑色占位页只剩顶栏读数 + 右上齿轮。
- **实测（大疆 CrystalSky ZS600B，2048×1536@320dpi，Android 5.1.1）**：
  - 自动 ×1.40：`按钮 157，参数键 106，列顶 489，列高 527，槽 269，图标 106，行程 119，槽底 1324`；
    ×0.95：`106/72/592/374/182/70/82/1175`；×0.80：`90/61/625/326/154/58/70/1127`；`恢复自动` 回 1.40。
  - 滑条拖动即时生效并落盘，重开 App 保持。
  - 相册列数键连点：`6 列 → 4 列 → 5 列 → 6 列`（uiautomator 读 `galleryCols` 文本确认）。
  - 未就绪 / 进相册过渡：右侧整块**全空**（参数键、三键、锁槽都不在）；从相册返回 `已回到取景` 后原样恢复。
  - 五件套同步性（返回瞬间连抓 4 帧测区域亮度）：f1/f2 参数 2.7 / 录制 1.7 / 相册 2.5 / 锁槽 6.9，
    f3/f4 = 30.8 / 51.4 / 37.2 / 63.9 —— **没有任何一帧出现"参数亮、三键暗"**。
- **未在本版验证**：双击画面收起/展开界面栏这条路（adb 两次 `input tap` 间隔 > 300ms 达不到双击判定），
  `toggleChrome` 只做了代码走通；小米 Mi 10 Pro 与诺基亚 N1 未装本版。
- **改动文件**：`MainActivity.kt`（缩放字段/`syncRightChrome`/`applyCornerContentScale`/设置面板事件/删除长按 ⚙/锁文案改"把滑块往下滑到底解锁"）、
  `activity_main.xml`（新增 `settingsPanel` 整段、顶栏 `settingsBtn`、`moreBtn` 改 TextView「参数」）、
  新建 `ic_gear.xml`、`GalleryActivity.kt`（列数 4/5/6 + 夹值）、`build.gradle`（versionCode 61 / versionName 1.18.11）。
- **教训**：
  1. 同一功能组的控件只要**分属不同父容器**，就一定会有人各写一套显隐；必须收敛到一个入口 + 一个时长；
  2. 用同一份"尺寸基准"缩放时，外框和内部（字号/描边/内边距/圆角）必须同一系数，否则用户一眼看出"不统一"；
  3. 同一个 `ViewPropertyAnimator` 上同时动 alpha 和 translation 会互相覆盖，两件事要拆开或合并。

## v1.18.10（2026-12-22）—— 4:3 监看屏右侧列"宽松/紧凑"两套排法（**已被 v1.18.11 取代，未单独发布**）

- 目的：让 CrystalSky 这种 4:3 屏与手机窄屏各自有一套手工调过的右侧列尺寸，而不是一套尺寸硬套。
- 做法：按"屏短边 dp / 是否宽松"分两支，各写死按钮 112/刻度、列顶 572、列高 392、槽 192（4:3 支），
  手机支沿用旧紧凑值；几何日志按分支打印。
- 真机（CrystalSky）：`右侧列几何：屏 2048x1536，宽松，按钮 112，列顶 572，列高 392，槽 192，图标 76，行程 84，槽底 1184`，
  与 v1.18.6 逐像素一致；`uiautomator dump` 量到 topBar 0–141、moreBtn 468–544、actionColumn 572–964
  （rec 572–684 / shutter 712–824 / gallery 852–964）、lockTrack 992–1184，间距 28px 无重叠。
- **为什么被取代**：两套硬分支只解决"两个已知屏"，第三个屏比例又是一次手调；而且它只改外框不改内部，
  用户装到 CrystalSky 上的感受是"偏小、而且有些控件大有些小"。v1.18.11 换成单一系数 k + 内外等比 + 用户可拖滑条，
  同一份代码覆盖 16:9 手机 / 4:3 监看屏 / 未知比例平板。**这条分支代码已不存在，不留半截。**

## v1.18.9（2026-12-22）—— 改正：G9 的"半按"就是 touch + af_ae_lock，之前的 err_reject 是我时机发错

- **推翻 v1.18.8 的结论**：v1.18.8 写"`af_ae_lock` 在 G9 上用不了、官方口径不成立"是**错的**。
  错因不是命令不支持，而是**我总在相机忙的时候发**：focusmode=mf 时必拒、已经锁着再锁必拒、AFS 正忙时必拒。
  用户四次坚持"那一版点下去机身确实出绿框并响"，是对的；我此前用"绿色像素=0"否定用户观察也是错的
  （绿框只在点击瞬间闪，几秒后采样当然为 0）。
- **真机对照（小米 Mi 10 Pro + G9 固件 V3.00，一次点按只动一个变量）**：
  - 相机平时 focusmode 停在 `aff`；`camctrl&type=touch&value=x/y` → `ok`，**机身自己在该点合焦**（绿框 + 响声）；
  - touch 后 **900ms** 发 `af_ae_lock=on` → **`ok`**（能锁住 AF+AE = 半按态）；用户当场确认"可以半按快门了"；
  - touch 后 **2500ms** 发同一命令 → `err_reject`（此时已锁着，重复锁被拒）；
  - `pushaf` 仍然一律 `err_critical`，与半按无关，继续只作别型号备用。
- **改法（`focusAndLock` → `latchFocus`）**：
  1. 若 `afAeLatched` → 先 `af_ae_lock=off` 解锁（换点必先解，否则新 touch 与重复锁都被拒）；
  2. `touch` 移框，让机身 AFF 自己合焦（失败按 450ms 重试一次）；
  3. `delay(FOCUS_LATCH_MS=850)` → `af_ae_lock=on` 锁住 AF+AE，成功则 `markFocusLocked()`；
  4. 锁不上 → 回退老四步 `focusAt()` 兜底（保旧机型/相机忙的情况）；
  5. 连上相机后**无条件** `af_ae_lock=off` 一次（清上次残留，修"进去点不动"）；
  6. `onDestroy` 里 `afAeLockOffBlocking()` 阻塞解锁，不把相机留在锁态；
  7. 删掉已失效的 `FOCUS_AF_MS` 常量；`G9Client.afAeLock` 注释改成实测事实，新增 `afAeLockOffBlocking()`。
- **实测（小米 Mi 10 Pro + G9）**：
  `移框 (174/648) 用 touch -> ok` → `af_ae_lock=on -> ok`（键盘实、音箱虚）
  → 再点 `换点取景：先解 AF/AE 锁 -> ok` → `移框 (590/389) -> ok` → `af_ae_lock=on -> ok`（音箱实、键盘虚）。
- **改动文件**：`MainActivity.kt`（`focusAndLock`/新增 `latchFocus`/新增 `afAeLatched` 字段/连接后解锁/onDestroy 解锁/新增 `FOCUS_LATCH_MS`、删 `FOCUS_AF_MS`）、
  `G9Client.kt`（`afAeLock` 注释重写 + `afAeLockOffBlocking`）、`build.gradle`（versionCode 59 / versionName 1.18.9）。
- **教训**：
  1. 私有协议命令"被拒"要先怀疑**时机与设备状态**（档位、是否已锁、是否正在合焦），别直接判"不支持"；
  2. 机身灯光/声音这类瞬时反馈，只能在点击瞬间连抓帧/让用户当场确认，事后采样不能当反证；
  3. 用户对手感的描述（"跟半按快门一样")比我的回包推断可靠——回包只说明命令收下了，手感才说明效果。
## v1.18.8（2026-12-22）—— 对焦"官方口径"真机证伪，收敛回唯一稳定的四步（附逆向结论）

- **起点**：用户问「是不是没有半按快门那种对焦？你看看官方 app 是怎么实现的」，并接上小米 10 Pro
  （装的是官方 LUMIX Sync 1.10.26）要求逆向。已把官方包拉到 `_re\panasonic-1.10.26\base.apk`、
  jadx 全量反编译到 `_re\pana-src\`（2382 个 java），命令集中在 `Y0/t.java` / `Y0/C1105g.java` / `Y0/D.java`。
- **逆向结论（有效部分）**：
  - `camcmd&value=pushaf` = 官方 AF-ON（`Y0/t.java:94`）；
  - `camctrl&type=af_ae_lock&value=on|off` = 官方 AF/AE 锁（`Y0/C1105g.java:184/192`）；
  - `camctrl&type=touch&value=x/y&value2=on`（新口径）/ `type=touchaf&value=x/y`（老口径），按 capability ≥"2.0" 分叉；
  - `touchaf_chg_pos`、`touchaf_chg_area`、`touchae_ctrl`、`touchafrelease`、`touch_af_cancel`、`af_area_reset`；
  - 触摸坐标 0–1000 归一化；**全 App 没有 s1/halfpress 半按命令** —— 官方自己也没真半按。
- **真机证伪（G9 固件 V3.00，小米 Mi 10 Pro）**：
  - `pushaf` → 一律 `<result>err_critical</result>`。focusmode 换 **mf / afs / afc 三种都试过**，
    先 `af_ae_lock=on` 再 `pushaf`（官方 `enterAfMfAssist` 的顺序）也一样被拒；
  - `af_ae_lock=on` → 时 `ok` 时 `err_reject`（MF 冻焦后、AFS 合焦中都复现过），不能当功能用。
  - 结论：**这两条官方命令 G9 这代机身不认**，官方 App 对 G9 走的是别的分支（静态逆向看不出来是哪个）。
- **改法**：删掉 v1.18.7 引入的"官方口径分支 / fallback 记忆 / pushaf 重试"，对焦收敛回唯一一条实测零失败的路径，
  函数改名为 `focusAt()`（四步：MF 停自发 AF → `touch` 移框 → AFS 合焦 → MF 冻住）；
  `G9Client` 里 `pushAf()` / `afAeLock()` / `touchAfRelease()` **保留但不再被对焦流程调用**，
  注释写明"G9 不支持，留给 S1/S5 等型号备用"。同时删掉 `afAeLocked` 字段与 `onDestroy` 里的解锁块。
- **实测（小米 Mi 10 Pro + G9）**：`对焦 (500/463) 用 touch -> ok` → `锁焦 ok：MF → touch → AFS 合焦 → MF 冻住`，
  取景框绿描边 + 轻震，画面清晰；UI 未动（⚙ 与锁槽仍关于操作列对称）。
- **改动文件**：`MainActivity.kt`（`focusAndLock` 只调 `focusAt`、`officialFocus` 删除、`legacyFocus`→`focusAt`、
  `afAeLocked` 与 onDestroy 解锁块删除）、`G9Client.kt`（`pushAf`/`afAeLock`/`touchAfRelease` 注释改成"G9 不支持"）、
  `build.gradle`（versionCode 58 / versionName 1.18.8）。
- **教训**：逆向拿到命令名 ≠ 机身支持。任何协议结论必须过真机回包，`err_critical` 要按"不支持"处理而不是"参数错"。

## v1.18.6（2026-12-22）—— 锁键变"可见的滑槽"：滑块在槽顶，槽底摆着"滑下去会变成的状态"

- **问题（用户原话）**：「做一个往下滑动的槽，槽的另外一边是锁的logo，这样才有，反之是解开锁的logo」。
  v1.18.5 的锁键虽然能下滑切换，但**只有一颗圆键、屏幕上看不出"可以往下滑"**，也没提示"滑下去会怎样"。
- **改法**：
  1. 布局里新增 `FrameLayout lockTrack`（46dp × 96dp，竖向胶囊 `bg_lock_track`，上下各 8dp 内边距），
     里面两颗 38dp 图标：**滑块 `lockHint` 在槽顶**（圆形 `bg_lock_hint`）、**目标 `lockTarget` 在槽底**（无圆底、alpha 0.3）。
  2. **图标语义 = 状态**：滑块画"现在是什么状态"，槽底画"滑到底会变成什么" ——
     未锁：滑块=解锁图标、槽底=锁图标；已锁：滑块=锁图标、槽底=解锁图标。
     新增 `ic_unlock.xml`（与 `ic_lock` 同风格 24dp vector，锁梁抬起）。
  3. `alignCornerButtons()` 改成定位**整条槽**：槽顶落在相册键下沿 `CORNER_GAP_DP`(14dp) 处，中轴沿用操作列中轴；
     槽内行程在 layout 后算一次 `lockTravel = 槽高 − 上下内边距 − 滑块高`（42dp）。
  4. 手势：触摸监听挂**整条槽**（不只那颗圆，监看屏上手粗也压得住），滑块 `translationY` 在 0…`lockTravel` 跟手；
     拖得越近槽底那颗图标越亮（alpha 0.3 → 1.0）当进度提示；`ACTION_UP` 时位移 ≥ `SLIDE_TOGGLE_DP`(26dp)
     先动画滑到底再 `setLocked(!screenLocked)` 并把滑块复位到槽顶（不回 0 会跳位，这里是槽内 0，安全）。
     滑不够弹回槽顶 + 轻震，未锁态再补一句"按住锁块往下滑到底：锁定"。
- **实测（CrystalSky + G9，2048×1536）**：槽落 y≈992~1184（相册键正下方 28px，离屏底还有 350px，不再贴边）；
  下滑 200px → `锁屏：滑块到底 → 锁定`，界面栏收起、滑块变锁图标、槽底变解锁图标；
  同位置再下滑 → `→ 解锁`；只滑 44px（< 26dp=52px）**不切换**、弹回槽顶。
- **改动文件**：`activity_main.xml`（lockHint 换成 lockTrack + lockHint/lockTarget）、
  `drawable/bg_lock_track.xml`（新增）、`drawable/ic_unlock.xml`（新增）、`MainActivity.kt`
  （`lockTrack`/`lockTarget`/`lockTravel` 字段、`alignCornerButtons` 改定位槽、手势重写、`setLocked` 换图标、
  常量 `SLIDE_HINT_DP` 删除、版本 1.18.6）。

## v1.18.5（2026-12-22）—— 4:3 屏按钮落地：⚙ 与锁键对齐操作列，锁定/解锁改成"往下滑"

- **问题（用户原话）**：「大疆 CrystalSky 按钮跟锁定按钮太靠近边缘，触控不方便」「设置往录制按钮靠近一点，
  锁定按钮靠近相册按钮一点，这两个按钮位置对立」「锁定跟解锁弄个滑动解锁往下滑动」。
  CrystalSky 是 4:3（2048×1536），顶/底边到右侧操作列的空档比手机小得多：⚙ 原来贴在顶栏最右（y 20~96）、
  锁键贴在屏幕最下（y 1440~1516），手指要够到屏幕边角，握持时根本压不准。
- **布局改法**：
  1. **⚙ 搬家**：从 `topBar`（LinearLayout）里拿出来，变成根 FrameLayout 的独立子视图。
     留在顶栏里就不可能往下移 —— 移出父容器会被裁掉。
  2. 新增 `alignCornerButtons()`：运行时把 ⚙ 与锁键**对齐到右侧操作列的同一条中轴**，
     ⚙ 在录制键上方 `CORNER_GAP_DP`(14dp)、锁键在相册键下方同样间距，
     两键关于操作列中心**上下对称**（用户说的"位置对立"）。几何用根布局尺寸算（列是 `center_vertical`，
     高度 = 3×56dp + 2×14dp），不读 view 坐标，所以锁定时操作列 GONE 也不会算错。
     落点用 `translationX/Y` 而不是 margin：屏幕比例一变，margin 得重算，translation 是相对当前布局的稳定偏移。
     根布局 layout 变化（横竖屏 / 比例不同）时自动重算。
  3. 新增 `syncMoreBtn()`：⚙ 不再属于顶栏，收起界面栏（双击画面）或锁屏时必须自己藏 —— 否则会孤零零留在画面上。
- **手势改法**：锁键的"点一下锁上 / 长按 0.8s 解锁"整段废掉（`LOCK_HOLD_MS`、`lockHoldAt`、`lockHoldJob` 全删）。
  现在**按住锁图标往下滑 ≥ 26dp 就切换**（锁定、解锁同一个动作），滑不够弹回原位只轻震一下。
  拖动过程中图标跟着手指走（最多 34dp）并放大 1.08 倍，给"正在滑"的反馈。
- **实测（CrystalSky + G9，2048×1536）**：⚙ 落 `[946,468]-[1022,544]` 附近（中轴 x≈982dp…，实机 1964px），
  锁键落 `[992,1068]` 区间，两键对称；点 ⚙ 面板正常弹出；下滑两次 = 锁定 → 解锁，logcat 分别打
  `锁屏：向下滑动 → 锁定 / 解锁`；双击画面收起界面栏后 ⚙ 一并消失、锁键留在原位。
- **改动文件**：`activity_main.xml`（moreBtn 移出 topBar 变根子视图）、`MainActivity.kt`
  （`alignCornerButtons` / `syncMoreBtn` / 锁键手势重写 / `setLocked` 复位基线 / 常量 `SLIDE_TOGGLE_DP`、
  `SLIDE_HINT_DP`、`CORNER_GAP_DP` / 版本 1.18.5）。

## v1.18.4（2026-12-22）—— ISO 行只列这台真能写的档：改成读相机自报的 enable 白名单（零探测）

- **问题**：v1.18.3 把 ISO 行退回 `allmenu` 全集后，1EV 机身下面板又摆出 4000 / 5000 / 1250 这些点不动的档。
- **关键发现（真机采集两遍，见 v1.18.3 段）**：`getinfo&type=curmenu` 的 sensitivity 组**恒为 62 个子项（全集）**，
  但每个子项带 `enable="yes|no"`，且**这个属性跟着机身「ISO 增量」变**：
  - 1/3EV：`enable=yes` 32 个（含 4000 / 5000 / 1250 / 10000 这些 1/3 档）
  - 1EV：`enable=yes` 只剩 13 个（auto / L50 / L100 / 200 / 400 / 800 / 1600 / 3200 / 6400 / 12500 / 12800 / 25000 / 25600）
  → 运行期不需要写死两张步进表，更不需要试写，**读一次属性即可**。
- **改法**：
  1. 新增 `isoAllowedList()`：读 `curmenu`，取 `menu_item_id_sensitivity_*` 里 `enable="yes"` 的子项，
     去掉 `L`/`H` 前缀后就是可直接回写的值。纯只读，一次网络往返。
  2. `gearOptions("iso")` 改为优先用这张白名单；读不到（老固件 / 断连）才退回 `allmenu` 全集，
     由既有的 `err_reject` 黑名单兜底。台账里的旧档也按白名单过一遍，不再把失效档带回来。
  3. `ISO_ALIAS`：相机把 `12500/12800`、`25000/25600` 都标 `enable=yes`，实测两者都能写、
     读回各回各的原样（不是被吸附），属同曝光双编码；面板上并排两颗只会让人点错，统一归到大的那档。
  4. 长按档位状态行的动作从"只读采集"换成 `verifyIsoWrites()`：把白名单里每档写一次、回读比对，
     `ISO-VERIFY … ACCEPT/REJECT` 打进 logcat，最后把原值写回。排障用，不是日常动作。
     （只读打印的 `captureIsoTable()` 保留在代码里，注释说明何时临时改调用。）
- **真机验证（CrystalSky + G9 V3.00）**：
  - 1EV：13 档全 ACCEPT、0 REJECT；面板 ISO 行 = `AUTO 50 100 200 400 800 1600 3200 6400 12800 25600`，4000/5000/1250 消失。
  - 1/3EV：29 档全 ACCEPT、0 REJECT（含 4000 / 5000 / 1250 / 10000）；面板 ISO 行从 `AUTO 50 64 80 100 125 160 200 250 320 400 500 640 …` 递升。
- **改动文件**：`MainActivity.kt`（`isoAllowedList` / `ISO_ALIAS` / `verifyIsoWrites` / `gearOptions("iso")` / 长按改绑 / 版本 1.18.4）。
  `G9Client.kt` 的 `rawCurMenu()` 沿用 v1.18.3。

## v1.18.3（2026-12-22）—— 撤掉"打开面板就试写 ISO"的探测，改成一次性只读采集

- **背景（用户原话）**：「为什么还要用户在用的时候打开新 App 还要重新测一次，那我之前测的那一次是为了什么？」
  v1.18.2 的 `ensureIsoStep()` 会在面板展开时试写 `iso=250` 反推步进，**会动用户曝光**，
  且把"某一台机身某一次设置"的结果当持久结论 —— 设计缺陷，整段删除。
- **改法**：
  1. 删除 `ensureIsoStep()` 及其调用、`filterIsoByStep()`、`ISO_ALWAYS` / `ISO_STEP_1EV` 两张常量表、
     `GearStore.isoStep()/setIsoStep()/KEY_ISO_STEP`。
  2. 新增 `G9Client.rawCurMenu()`（`getinfo&type=curmenu`，不做解析，采集用）。
  3. 新增 `MainActivity.captureIsoTable()`：长按档位状态行触发，读当前 iso、`curmenu`、`allmenu` 的 iso 列表，
     把计数 / 子项 id / 带 value 的 / 带 cmd_value 的 / allmenu 27 档 / sensitivity 段原文全部打 `ISO-DUMP A~F` 行。
- **教训**：验协议一律走 App 自身 + logcat，**不要直连 cam.cgi 做写探测** —— 会把相机会话打成
  `ok_under_research` / `err_unsuitable_app`，必须把相机 Wi-Fi 关一次再开才恢复。
  另外：在机身上进菜单改设置（如 ISO 增量）后相机可能停在菜单态，同样会握手失败，需退回拍摄画面或关开 Wi-Fi。

## v1.18.2（2026-12-22）—— 只列这台真能写的档：ISO 按步进过滤 + 拒写即删

- **问题（用户原话）**：「一直都没有4000的吧」「别把没有的档位放进去就可以」。
  v1.18.1 拿 `allmenu` 的 iso 全集打底（27 档），但 `allmenu` 是**菜单全集**，
  不反映机身「ISO 增量」设置：增量 1EV 时机身只有 200 / 400 / 800 / 1600 / 3200 / 6400 / 12800 / 25600，
  `4000` / `5000` / `1250` 这些 1/3 档写进去一律回 `err_reject` —— 面板上却摆着，点了没反应。
- **同时发现的真 bug**：档位写入**不看 setsetting 的回包**，只比对回读（`applyGear` 的 `when`），
  于是"相机拒写"被报成「相机把 4000 改成了 3200」，把不存在的档说得像是存在。
- **改法**：
  1. **探测 ISO 步进**（`ensureIsoStep`）：协议里没有「ISO 增量」这个可读项（37 个 cmd_type 无此项），
     只能试写一次反推 —— 写 `250`（1EV 档下没有这个值）→ 回读是否为 `250`，
     是则步进 1/3，否则 1EV；**立刻把原档写回去**，结论存 `GearStore.isoStep()`，一台机器只测一次。
     被 `err_reject`（录像档 / 相机没放开设置）就**不下结论**，下次展开面板再试。
  2. **按步进过滤**（`filterIsoByStep`）：步进 1EV 时只列 `auto/i_iso/100/125/160` + 那 8 个主档；
     步进未知（未连接 / 没测出来）**不过滤** —— 宁可多列，不凭空删档。
  3. **拒写即删**：`applyGear` 见到 `err_reject` 就把这档记进 `GearStore.block(type, value)` 并重建面板，
     flash「这台机身没有 4000，已去掉」。被吸附（回 ok 但值变了）仍按旧逻辑报「相机把 A 改成了 B」，
     两条路彻底分开。当前值永远保留在行里（相机停在那档，说明它是活的）。
- **改动文件**：`GearStore.kt`（新增 `block/blocked/clearBlocked` + `isoStep/setIsoStep`）、
  `MainActivity.kt`（`ensureIsoStep` / `filterIsoByStep` / `gearOptions` 过滤 / `applyGear` 拒写分支 / 版本 1.18.2）。
- **验收状态**：编译通过并已装到 CrystalSky。**待真机复验**——本轮探测时相机会话被我直连 HTTP 搞坏
  （`accctrl` 恒回 `ok_under_research`、`getstate` 转 `err_reject`，App 三次握手全失败），
  需相机 Wi-Fi 关一次再开，再按"展开 ⚙ → 看日志 `ISO 步进探测` → 点 4000 看是否被删"的顺序验证。

## v1.18.1（2026-12-22）—— 档位表不再"从零学起"：ISO / 快门一打开就是全档

- **问题（用户原话）**：「新APP参数都要重读吗？看ISO快门这些都没有，都要重新按一次才有」。
  大疆 CrystalSky 实测：⚙ 面板里 **ISO 行只剩 3200 / 6400 两颗**、快门行只有之前踩过的十档，
  换台新设备（或清数据）就得一档一档点过去才补齐。
- **根因**：档位来自本机台账 `GearStore`（SharedPreferences），而 `gearOptions()` 对 **iso / shtrspeed 只认台账**，
  其余类型是「allmenu 顺序 + 台账补全」。台账是**边用边学**（读到 / 写到才记一档），
  从来没有"一次性补全全集"的动作 —— 于是台账从"补全用的缓存"变成了"唯一数据源"，换设备即归零。
  当年只认台账的理由是 allmenu 的 ISO 是全集、含机身未必有的档（1250 这类）。
- **改法**：
  1. **ISO 改用 allmenu 打底**：`allmenu` 的 iso 段就是相机自己列的 27 档
     （`auto` / `i_iso` / `100` `125` `160` / `200` … `25600`），拿它打底、台账补全，顺序天然是相机升序、稳定不乱跳。
     代价：allmenu 不反映机身「ISO 增量」设置，写 1250 这类档会被就近吸附 —— 由写入后的回读对比如实提示（v1.10.1 已有）。
  2. **快门用 Apex 标准 1/3 档序列打底**：**allmenu 里没有 `shtrspeed` 这个 cmd_type**
     （2026-12-21 探底数据：37 个 cmd_type 全表无此项，`getsetting` 只回当前值），
     所以没法像 ISO 那样直读。新增 `Apex.shutterRawList()`：按 `TV_TOP=13`、每档 1/3、`raw = Tv*256`
     反算出 `1/8000 … 60"` 共 58 档的相机编码（1 秒以上仍走 16 位补码，和相机上报格式一致）。
     **这不是替相机宣布能力**：写入后依旧只认回读，机身不支持的档会被吸附并在 flash 里说明。
  3. **打开面板自动定位到当前档**：档位行从"两三颗"变成 27 / 58 颗之后，当前档很可能在可视区外，
     一打开看到的是最快档那一头。现在展开面板 / 换页时按索引把当前档滚进可视区（左边留 24dp），
     拨盘引起的重建仍沿用记住的横滑位置，不跳回最左。`scrollTo` 一律延后到 layout 之后执行（否则宽度还是 0、被夹回 0，实测踩过）。
- **真机验收（CrystalSky ZS600B / Android 5.1.1 / 2048×1536@320dpi，`pm clear` 后全新台账）**：
  ISO 行 `AUTO iISO 100 125 160 200 250 320 400 500 640 800 1000 … 25600`、
  快门行 `1/8000 … 60"` 全在；展开即滚到 `3200` / `1/100` 并高亮。
  写入实测：点 `1/50` → 顶栏 `1/50`、chip 高亮、flash「快门 → 1/50」（生成的 APEX 编码相机认）；
  点 ISO `4000` → flash「ISO：相机把 4000 改成了 3200」（回读对比如实报吸附）。
- **未做的**：没有做"写不进去的档自动置灰黑名单"——吸附已经由回读提示兜住，先不加状态。

## v1.18.0（2026-12-22）—— 支持老设备：minSdk 24 → 22（诺基亚 N1 / 大疆 CrystalSky）

- **动机**：用户原话「我还想支持老设备，比如诺基亚 N1，大疆 CrystalSky」。两台都是 Android 5.1（API 22），
  而工程原本 `minSdk 24`，**连安装都过不去**（`INSTALL_FAILED_OLDER_SDK`）。
- **只降 minSdk 到 22，不引 appcompat、不改架构**：清单里 `sdkVersion:'22'`、`targetSdk 33` 不变，
  Android 14 上的行为一个字节没改（已装机回归：坐标、布局、图传全对）。
- **逐条把"API 23+ 才有的调用"补成按版本分支**（降 minSdk 后这些都会在 5.1 上抛 `NoSuchMethodError` / `NoClassDefFoundError`）：
  1. `Context.getColor(id)`（**API 23**）→ 私有 `col(id)`：`>=M` 走 `getColor`，否则 `resources.getColor`。
     全文件 14 处调用点统一换成 `col(...)`（顶栏颜色、电量红字、卡片 chip、flash 文字、齿轮面板开关态等）。
  2. `VibrationEffect.createOneShot`（**API 26**）→ 私有 `buzz(ms, amplitude)`：`>=O` 用 VibrationEffect，否则 `vibrate(ms)`。
     原来是 `runCatching { ... }` 直接吞异常，**在 5.1~7.1 上等于完全不震**，不是崩，是没反馈。
     4 处调用（锁焦成功、锁上、短按拒绝、长按解锁）统一走 `buzz`。
  3. 振动器获取本来就分了 `VibratorManager`（API 31）/ `VIBRATOR_SERVICE`（老口）两路，未动。
  4. 全屏/挖孔/沉浸式原本就有 `>=R` / `>=P` 分支与 `systemUiVisibility` 兜底，未动。
- **布局里 API 26 才认的简写全换成标准属性**（老设备上那些属性会被**静默忽略**，不崩但内边距丢失、观感变形）：
  `paddingHorizontal` → `paddingStart` + `paddingEnd`、`paddingVertical` → `paddingTop` + `paddingBottom`、
  `layout_marginHorizontal` → `layout_marginStart` + `layout_marginEnd`（`activity_main.xml` / `activity_gallery.xml` 共 30 处）。
- **APK 里没有 native 库**，所以诺基亚 N1 的 x86（Atom Z3580）与 CrystalSky 的 ARM 都装得上，不需要拆 ABI。
- **未验证（重要）**：本机只有一台 Android 14 小米真机，**N1 与 CrystalSky 都没有实机跑过**。
  能确定的是"装得上、不会因缺 API 直接崩"；不能确定的是：UDP 图传在 Atom Z3580 / CrystalSky 上的解码帧率、
  5.1 老系统的手势与挖孔表现、以及 CrystalSky 是否把这套 DLNA/50001 端口放行。这三项要实机点一遍才算数。

## v1.17.0（2026-12-22）—— 锁屏键：点一下当单监视器，长按 0.8s 解锁

- **由来**：用户原话「多加一个按钮就是锁定屏幕，长按按钮才解锁，作为单监视器使用，不怕误触」。
  摆三脚架/桌上当大监视器时，顶栏与右侧三键总被手心蹭到（擦屏、搬机器都会）。
- **锁屏键（只有一颗，位置永远不动）**：38dp 半透明锁键（`bg_lock_hint.xml` + `ic_lock.xml`），
  **放在右侧操作列最下面那颗「相册」键的正下方、右下角**，与顶栏右上角那颗 ⚙（设置/日志）**上下对立、完全同规格**
  （都是 38dp / padding 10dp）：`end|bottom` + `marginEnd 16dp` + `marginBottom 10dp`。
  实测 ⚙ [2191,28]-[2296,133]、锁 [2191,947]-[2296,1052] —— 左右边缘像素级对齐，距顶 / 距底同为 28px，是屏幕点对称。
  **锁上和没锁都在这一个位置**：没锁 → 点一下锁上；锁上 → 长按 0.8s 解锁。
  位置一共改了三轮才定：①"顶栏 `⚙` 左边一颗锁 + 左下角一颗解锁"（原话「锁定解锁同一个位置就好」，
  而且离 `⚙` 只隔 10dp 容易误碰）②"左侧与相册键齐平"（原话「挪到相册按钮的下方」）③最终＝相册键正下方 +
  与 ⚙ 上下对立 + 同尺寸（原话「我的意思是挪到相册按钮的下方，然后这个锁键的位置刚好是跟上方的菜单按钮的位置对立」）。
  **不要塞进 `actionColumn`**：那样整列会重新居中，录制/拍照/相册三颗全部被顶上去。
- **锁上之后**：`setLocked(true)` → `closePanels()` + `hideFocusReticle()` + `toggleChrome()`
  把顶栏与右侧操作列一起滑出，锁图标原地变得不透明（`alpha 0.75 → 1.0`），画面不留任何其它可操作控件。
- **解锁只认长按 0.8s**（`LOCK_HOLD_MS = 800L`）：按下放大到 1.14 给反馈，满 0.8s 就 `setLocked(false)`；
  短按只横向抖 5dp + 10ms 轻振，**不解锁**。系统默认长按约 500ms，擦拭时手掌掠过很容易凑满，所以拉长。
- **锁定态的直达拦截**（不是靠藏按钮，而是每条入口都挡）：
  `onSingleTapConfirmed` / `onDoubleTap` 直接 return（点画面既不对焦也不切栏）、
  `handleStageTap` 首行守卫、`onBackPressed` 首行吞掉并提示「已锁定：长按右下角的锁解锁」。
  录像红框与 REC 秒数**照常显示**——那是取景的一部分，监视器要看得到在不在录。
- **修一个真 bug：长按解锁后被自己的松手又锁回去**。800ms 时已经解锁、顶栏恢复，手指抬起（UP）落在同一颗键上，
  走"没锁 → 点一下锁上"分支，屏幕停回锁定态（日志顺序：`已解锁` → `点击锁定键` → `已锁定`）。
  修法：解锁时记 `unlockedAt`，UP 分支里 600ms 内的点击一律当余波吞掉（日志「刚解锁，忽略这次锁定」）。
- **相机侧一条命令都不发**：锁定纯属本地 UI 层，图传/录像/对焦状态全部不动。
- **顺带收拾两处相册口径**：
  ① 条目超过 200（`maxItems`）时，标题写「共 N 个 · 显示最新 200」，底栏「图 x / 视频 y」
  过去只按已取的 200 条统计、两处数字对不上；现在底栏补「（仅最新 200）」，与标题同口径。
  ② `TotalMatches` 在带 `StartingIndex` 的请求里不可信的结论，注释里补上适用范围：
  **只在 G9 / 固件 V3.00 实测过**，S5、GH5 等未验证，换机型前不可当通用结论。
- **验收**（真机 130e6814 + 相机 G9-32151E）：
  点左侧锁键 → `锁屏：点击锁定键` → `锁屏：已锁定（长按左侧锁图标 800ms 解锁）`，画面只剩取景 + 左侧那颗锁（变实）；
  短按锁图标无解锁日志、仍锁定；锁定态点画面无 `对焦` 日志（对焦被拦）；
  长按 1.1s → `锁屏：已解锁` → `锁屏：刚解锁，忽略这次锁定`，顶栏与右侧三键恢复、锁图标回到半透明；
  锁定态按返回键 → App 不退出、显示「已锁定：长按左侧的锁解锁」；
  进相册 `共 88 个 · 可传 56 · 已存 32`、底栏「图 56 / 视频 32」，返回后正常切回 rec。

## v1.16.1（2026-12-22）—— 删掉 AF 键，对焦改成"绿框确认"，并修锁焦中途被打断

- **删掉 AF 键（连同整条底栏）**：用户实拍后判定「点画面对焦」与「AF 键半按松手锁住」观感一致。
  底栏里只有这一个键，删键就剩条空的渐变条，索性整块移除：布局 `dock` 整块、
  `afBtn` 字段与 `find()`、`setOnTouchListener`（含按下缩 0.9 动效）、`halfPressDown()` / `halfPressUp()`、
  `afDownAt` / `afDownJob` / `afUpJob`、`slide(dock, …)`、`afBtn.alpha`、
  `G9Client.touchHold()`（唯一调用者是半按那两个函数）、孤儿 drawable `scrim_bottom.xml`。
  锁焦失败文案从「按一下 AF 键恢复」改成「点一下画面重试」。
- **锁焦成功改成绿框 + 轻震**：新增 `focus_reticle_locked.xml`（2dp `#3DDC84` 描边 + 8% 绿底）。
  `markFocusLocked()` 换绿底、缩 1.12→1、`VibrationEffect.createOneShot(18ms, 90)`、停 400ms 后淡出。
  **不再弹「焦点已锁」文字**：那句气泡正压在框心挡住主体，绿框本身就是"可以按了"的确认。
  对焦被拒 / 锁焦失败仍走红色 flash。
- **对焦框不再 700ms 自己消失**：以前整条锁焦要 ~1.2s，框早在 700ms 就淡完了，等于永远看不到"锁住"的瞬间。
  现在框留到 `markFocusLocked()` 或 `hideFocusReticle()` 收尾，并留 4s 超时兜底（网络卡住不会一直挂在画面上）。
- **修一个真 bug：锁焦中途再点会把焦点丢在 AFS**。冷却窗只有 500ms，而整轮要 ~1.2s；
  700ms 时再点 → `focusJob.cancel()` 正好卡在"已切 AFS、还没切回 MF"之间 → 焦点留在 AFS 自己漂，
  表现为"点了一下反而糊了"。现在整轮未跑完一律不受理（日志「上一轮锁焦还没走完，忽略这次点击」）。
- **查到并写死的协议结论**：官方的半按在 G9 的 Wi-Fi 上**不存在**——
  ① 社区维护的 cam.cgi 命令表里没有 halfpress，只有 `camcmd&value=capture` 与 `camctrl&type=touchcapt`；
  ② 官方 LUMIX SDK 的「AF/AE lock (half-press)」是 USB/PTP 的库；
  ③ 端口实测 15740/15741（PTP/IP）在 Wi-Fi 上**关闭**，只有 80 / 60606 / 50001 开着；
  ④ LUMIX Sync 的蓝牙快门遥控支持表里没有 G9 一代（只到 G9II）。
  所以这条线不做，现在的"MF 冻住"就是上限，成片结果与机身半按+全按一致。
- **验收**：`对焦 (486/648) 用 touch -> ok` → 0.97s 后 `锁焦 ok`，绿框 400ms 后淡出；
  750ms 时再点被守卫拦下、第一轮照常锁完；拍照 `capture ok`、剩余 5098→5097；
  进相册 `total=87，取到 87 条（2 页）`、返回后图传恢复并提示「已回到取景」；crash buffer 与 `E G9Remote` 全空。

## v1.16.0（2026-12-22）—— 迭代残余大扫除：删 EXIF 链路与 8 个死函数

- **由来**：v1.15.1 把"拍照必读 EXIF"改成"curmenu 读不到才读"，但**整条 EXIF 兜底链路的代码还在**。
  档位从 v1.12.12 起就是 curmenu 实时直读，EXIF 这条永远不会再走到，属于净占体积和阅读成本的残余。
  实测代价还在：只要走到它，就是一次 DLNA `Browse` → 相机切 play → 图传断 3 秒。**整条删掉。**
- **删掉的代码（MainActivity）**：`modeFromExif` 字段、`readModeFromLatestPhoto()`、`unlockFocus()`
  （AF 键早在 v1.15.0 改半按，长按解锁已无入口）、`addGearReadonly()`（无调用）、`ExifInterface` import。
- **删掉的代码（G9Client）**：`fetchHead()`（只为读 EXIF 而写）、`oneShotAf()`（G9 恒 err_reject）、
  `touchFocus()` / `touchShutter()`（被 `touchHold` / `touchFocusAt` 取代）、`focusStep()`
  （MF 步进，G9 在 AFC 与 MF 下均 err_reject）、`totalMatches()`、`detectNewItems()` + `listItems()`、
  `download()`（被 `downloadResume` 完全取代）、`isCardWriting()` + `waitCardIdle()`、`liveViewSize()`。
  全部经引用计数复核：**定义之外零调用点**。
- **删掉的代码（Apex）**：`shutterOptions` + `shutterRaw()` —— 给"点选快门档"预留的写回表，UI 从没做过。
- **删掉的资源**：`bg_pill_red.xml`（停止键旧底色，现用 `bg_circle_red`）、`ic_download.xml`（无引用）；
  `GalleryActivity` 两个未用 import（`GradientDrawable`、`LinearLayout`）。
- **保留的判断**：`isCardWriting` 用的 `sd_access` 仍是 G9 上唯一可靠的"写卡完成"信号，协议事实记在
  `g9-remote-android` 技能里，需要时三行可重写，不留代码。
- **验收（真机 130e6814，接 G9 V3.00）**：启动 → 点对焦 `touch ok` + `锁焦 ok`；AF 键按 1203ms →
  `半按 down touch on` / `半按 up touch off`；按快门 → `capture ok`，t+2s `cammode=rec / sd_access=on /
  remaincapacity 5101→5100`，t+7s `cammode=rec / sd_access=off`，零看门狗重启；进相册 → 共 50 个、
  可传 47、首格就是刚拍的 `115-1603`，底栏 `图 36 / 视频 14`。
- **附带修掉一个数字谎报（v1.14.0 埋的）**：相册标题 `共 N 个` 用的是 DLNA 回包的 `TotalMatches`，
  而 G9 在分页请求里只回**当前窗口**的条数（`total=50`），不是卡上真总数；列表也只取一页 50 个。
  实测相机真实总数 84，界面却说"共 50 个"。改成：
  - 总数只认 `get_content_info` 的 `total_content_number`（=84，相机媒体库真值），失败才退回 `TotalMatches`；
  - 列表从最新那页起**逐页往后取到"本页不足 50 条"为止**（`TotalMatches` 不能判有没有下一页），
    上限 200 条，超了标题写 `共 84 个 · 显示最新 200`。
  - 验收日志：`目录：content_info total=84，取到 84 条（2 页，起始 0）`；界面 `共 84 个 · 可传 54 · 已存 30`、底栏 `图 60 / 视频 24`。
- **视频被当成照片（v1.7.0 埋的判定漏洞）**：旧规则 `isVideo = 没有任何 <res>` 只对 2026-12-21 那批裸 MOV 成立；
  新录的视频会带 `CAM_TN`（`DTxxxx.JPG` 首帧）+ 原片 `DOxxxx.MP4` 三四个 res，且 PN 标的是 `CAM_ORG` 而不是
  `CAM_AVC_MP4_ORG`，于是被当成照片 —— 表现就是"视频格没有首帧、没有播放键"，`size` 却是十几 MB。
  改成三条取或：`res 出现 CAM_AVC_*_ORG` / `原片 URL 以 .MOV/.MP4 结尾` / `org 与 thm 都为空`。
  缩略图优先用相机给的 DT 小图（`thumbConvert` 留空），裸条目才用原片 + `X-CONVERT: SmallSize` 问首帧；
  落盘扩展名与 MIME 跟原片走（`.MP4`→`video/mp4`），不再一律 `.MOV`。
  实测：`115-1685 video=true`、首格出首帧 + ▶；下载落 `/sdcard/Movies/G9Remote/115-1685.MP4`
  12,922,997 字节（与相机 size 一致），相册标"已存"。
- 共 **-8 个函数 / -2 个 drawable / -2 个 import**，编译 0 warning（除 `retry`/`tries` 两个既有的冗余初始化提示，未动逻辑）。

## v1.15.1（2026-12-22）—— 拍照不再"请稍后、进 play、图传断 3 秒"

- **现象**：按一次快门，相机机身显示「请稍后」，然后自己进 play，几秒后才回 rec，期间 App 图传黑掉。
- **真因**：`shoot()` 拍完会 `delay(2000)` → `readModeFromLatestPhoto()` → **DLNA `browse`** 列目录找最新那张
  → `fetchHead` 读 256KB 头判 ExposureProgram。而 **G9 一收到 Browse 就认为你在浏览相册，主动切 play**
  （机身显示"请稍后"），浏览完约 3 秒才自己漂回 rec —— 不是 App 发 `playmode`，是相机自己切的。
  实测日志：`快门已发` → 5s 后 `机身 cammode = play` → 再 3s `cammode = rec` → `图传超时：3 秒内没有收到帧`。
- **判断**：这段是 v1.12.9「读照片 EXIF 拿真档位」留下的。但档位从 v1.12.12 起已由
  `getinfo&type=curmenu` 的 `value` **实时直读**，`showMode()` 的优先级是 curmenu > EXIF，
  EXIF 只是兜底却要每拍一张付 3 秒黑屏 —— 净亏。
- **改法**：拍照后**不再每张必读 EXIF**，只在 `modeFromCurMenu` 与 `modeFromExif` 都为空
  （curmenu 一次都没读成功）时才走那条重路。`readModeFromLatestPhoto()` 保留，随时可手动用。
- **顺带补**：相机按快门那一下会掐断推流，原来靠读 EXIF 之后那句 `startPreview(force)` 顺带恢复；
  现在单独补一次 `startPreview(force = true)`（只重绑本地 UDP，不碰相机模式），
  否则图传看门狗要等 9 秒才自愈。
- 验收：拍一张 → 日志只有 `快门已发：capture ok`，**cammode 全程为 `rec`、零看门狗重启**，
  图传画面连续、档位仍显示 M。

## v1.15.0（2026-12-22）—— AF 键改成真·半按快门

- **AF 键语义重做**：原来是"点一下 = 中心锁焦"（走一遍 MF 三明治），手感不像半按。
  现在**按下 = 半按（相机开始合焦）**、**松手 = 抬起（焦点冻住）**，按钮按下去还会缩一下。
- **关键发现（来自开源实现，不是自己试出来的）**：`camctrl&type=touch` 的 `value2`
  不是一个恒定的 `on`，而是一对开关：
  - `value2=on` → 把对焦框放到该点并开始 AF（按住不放 = 半按）
  - `value2=off` → 抬起 / 释放这次触摸 AF
  依据：安卓开源遥控 App **MRSa/PKRemote** 的 `PanasonicAutoFocusControl.halfPressShutter(isPressed)`
  就是 `camctrl&type=touch&value=500/500&value2=on|off` 成对下发；它的 `unlockAutoFocus()`
  也是发 `value2=off`。另一个同类项目 **Rambalac/GMaster**（Lumix 遥控，C#）对焦侧只有
  `oneshot_af` / `touch` / `touchaf` / `touchafrelease`，**没有 halfpress 之类命令**
  —— 结论：**协议层根本没有"半按"这条命令，半按就是用 touch 的 on/off 模拟的**。
- 本项目此前只发过 `value2=on`，从来没发过 `off`。G9 实测：`on` 和 `off` 都回 `ok`。
- 按下流程沿用 v1.13.3 验证过的顺序（MF 停掉自由 AF → `touch on` 移框到中心 → 切 AFS 合焦），
  差别只在**按住期间不再切回 MF**，留在 AFS 持续合焦（这就是半按的观感），松手才冻住。
- **快速点一下也能合焦**：松手时会按"按住时长"补齐 `ARM + SETTLE` 再切 MF，
  避免手指刚点就切 MF、合焦被掐在半路。
- 长按 AF 解锁的入口取消 —— 半按按下时本来就会把上次留下的 MF 恢复成 AFS，不再需要单独的解锁动作。
- 真机日志（按住 1306ms）：`半按 down -> touch on ok` → `半按 up -> touch off ok` → `半按松开：焦点已锁`；
  快速点击 199ms 与点画面锁焦同样零 err。

## v1.14.0（2026-12-22）—— 相册终于能看见刚拍的东西

- **现象**：拍完进相册，看不到新文件，以为"相册不会自动更新"。
- **真因不是没刷新，是取错了页**：相机 DLNA 目录**按文件名升序**返回（115-1600 → 115-1611 → …），
  而 `browse` 一直写死 `StartingIndex=0` —— 拿到的永远是**最老的 50 个**，新拍的排在第 51 个往后，
  一辈子进不了第一页。截图证据：修前首格 `115-1600`（最老），修后首格 `115-1674`（最新）；
  当时卡上共 75 个，最新 25 个从来没有出现在 App 里过。
- **改法**：`G9Client.browse(count, startIndex)` 增加起始偏移；相册 `load()` 先问总数，
  从 `total - 50` 开始取最后一页，再整页 `reversed()` —— 新 → 旧，最新的在左上角第一格。
- **兜底**：`contentInfo()` 回 `err_busy`（相机被图传/轮询占着）时 `total` 拿不到，
  这时改用 `browse(1, 0)` 的 `TotalMatches` 探总数，避免退回"只取第 0 页"的老行为。
- 每进一次相册都会重新走这套流程，所以"拍完 → 进相册"即可看到新文件，不必重启 App。
- **底部状态栏砍成纯计数**：原来那句「只取最新一页 50 个（共 75，不翻页以免相机撑死）· 图 x / 视频 y」
  整句删掉，只留 `图 x / 视频 y`；空目录时只报「卡上没有文件」。

## v1.13.3（2026-12-22）—— 点哪锁哪（真正锁住焦点）

- **点画面 = 对到那个点并锁住**，不再是"对一下就被相机收回去"。
- 实现是固定四步，顺序不能换：
  1. 先切 `MF` ——— 把相机自己的自由 AF 停掉；
  2. `MF` 下发 `camctrl&type=touch` 移框（这一步只移框、不合焦）；
  3. 切 `AFS`，让它按刚移好的框合一次焦；
  4. 等 900ms 后切回 `MF`，把焦点冻住。
- **为什么必须先 MF**：AFS 下相机一直在自己找焦点，那期间发 touch 一律 `err_reject`。
  实测同一条 touch，AFS 里连点两下都拒、MF 里一次就过。这解释了"偶尔点一下完全没反应"。
- **为什么必须切回 MF**：AFS 不半按就不锁焦。实测点完 0.6 秒画面确实切到了该点，2.6 秒后又糊回
  远处主体 —— 手上感觉就是"对不上"。协议里 `halfpress` / `af_lock` / `aflock` / `focus_lock` /
  `ae_lock` / `af_on` 全部 `err_param`，`oneshot_af` 恒 `err_reject`，**MF 是这台机器唯一能锁住焦点的开关**。
- 第一次 touch 被拒时自动隔 450ms 重试一次（失败也只会是相机真忙，不再静默无反应）。
- **底栏 AF 键**：原来是 `camcmd&value=oneshot_af`，G9 恒 `err_reject` —— 一直是个空键。
  现在改成"对画面中心按上面的流程锁焦"；**长按 AF = 解锁**（把对焦模式还给相机的 AFS）。

## v1.13.2（2026-12-22）

- **真相查清**：`touch` 本来就会合焦，v1.13.1 补的 `oneshot_af` 是错的方向，反而把 AF 打断。
  证据来自绕过 App、手机直接 curl 相机的对照实验（截图三连）：
  基线（近处适配器清楚）→ `touch 500/220`（远景）= 远处衣物清楚、适配器糊 → `touch 500/560`（近景）= 铭文回来。
  **同一台机、同一个 afs 档，touch 改的是焦点，不只是框。**
- **G9 实测三条（都记下来，别再试）**：
  - `camctrl&type=touchaf&value=x/y` → `err_critical`，**老口径不支持**，代码里的 fallback 是死代码
  - `camcmd&value=touchrelease` → `err_param`，**不支持释放**
  - `camcmd&value=oneshot_af` → **恒定 `err_reject`**（静置 3s 单发同样拒），紧跟 touch 发会打断正在进行的 AF
- **去掉 `oneShotAf()` 调用**，点击只发一条 touch。
- **加 500ms 对焦冷却**：一次 AF 要 1~2s，期间相机拒收新 touch（err_reject），连点会让后面几下全被拒、
  看起来像"点了没用"。冷却窗内点击只记日志不发命令。
- 对焦失败不再弹红色 flash（连点被拒是正常现象，不该报错），只写日志 `对焦被拒：…`。
- 顺带记一笔：底栏的 AF 键用的也是 `oneshot_af`，在 G9 上同样无效，待改成 touch 中心点（下一版）。

## v1.13.1（2026-12-22）

- **修 v1.13.0 的"框动但对焦无效"**：真机观察是 AF 框跟着手指移动、画面不拉。
  lumix-remote 的协议文档写明 `camctrl&type=touch&value=x/y&value2=on` 的语义只是**移动 AF 区域**，
  真正驱动合焦的是 `camcmd&value=oneshot_af`。所以 `tapFocus()` 在 touch 回 ok 之后
  **再补一条 `oneShotAf()`**，让相机用刚挪过去的框做一次 AF。
- MF 档下发 oneshot_af 不会有反应，属正常（AFS/AFF/AFC 才有效）。日志新增 `合焦 oneshot_af -> …` 便于分辨。
- 上一版"回 ok 就算对焦成功"的判断也说清了：ok 只代表框挪了，不代表合焦。
- 未验：本次补发 AF 后是否真的拉焦，需在 AF 档 + 有反差场景再点一次确认。

## v1.13.0（2026-12-22）

- **点画面对焦**：点取景画面 = 对焦到该点（协议 `camctrl&type=touch&value=x/y&value2=on`，
  坐标 0–1000 归一），点处出现白色对焦框，缩一下后 700ms 淡出。只陈述"点到了这里"，
  不写"已合焦"——相机不回报合焦与否，App 不编。
- **写法自动定案**：G9 的 capability 只报 `touch_command_auto` / `af_size_change_pinch`，
  没说走哪一代写法。`touchFocusAt()` 先试 `type=touch`、不行再试 `type=touchaf`
  （老机型口径），命中哪种就写进 `SharedPreferences("g9remote")` 的 `touch_style`，之后只发这一种。
  实测 **G9 命中 `touch`**，两种写法回包都是 `<camrply><result>ok</result></camrply>`。
- **手势重排**：单击画面 = 对焦；**双击 = 收起/展开界面栏**（原来是单击，位置让给对焦）；
  点在画面黑边上仍按老行为切栏；面板开着时单击仍只收面板（v1.12.5 的退出路径不变）。
  用 `onSingleTapConfirmed` 而不是 `onSingleTapUp`——后者第一下抬手就触发，双击会先打一次对焦再切栏。
- **踩坑（重要）**：`preview` 原来挂了 `setOnClickListener`，于是 `preview.clickable=true`
  把触摸全吃掉，`stage` 的监听器一次也收不到——点画面既不切栏也不对焦（v1.12 及以前一直如此，
  只是原先切栏也挂在 preview 上所以没暴露）。而且 **`View.setOnClickListener(null)`
  内部会无条件 `setClickable(true)`**，所以必须**先摘监听器、再 `isClickable=false`**，
  顺序反了等于没改（实测踩过一次）。
- 真机（13:27）：点 (900,400) → `对焦 (313/370) 用 touch -> ok`；
  点 (1650,800) → `对焦 (833/741) 用 touch -> ok`。
- 未验：对焦框是否真的移动 —— 当时相机取景画面全黑，截图判不了，需在有反差的场景点一下看机身取景屏。

## v1.12.12（2026-12-22）

- **档位改成实时直读**：`getinfo&type=curmenu` 里父 item 直接带当前值 ——
  `<item id="menu_item_id_recmode" enable="no" value="manual_exposure"/>` = M。
  走 cam.cgi、不碰 50001 文件端口，所以**不断流、不用拍照、无滞后**。
- 之前判"recmode 只写不读"是查错了地方：`getsetting&type=recmode` 确实 `err_critical`，
  but allmenu 没有 current 机制 ≠ curmenu 没有。curmenu 用的是**父项 `value` 属性**。
  同时段 `menu_item_id_recmode_manual_exposure` 的 `enable="yes"` 作二次印证。
- 顺带拿到 45 项**当前值**（`sensitivity=3200` / `whitebalance=auto` / `asprat=4:3` /
  `quality=fine` / `lightmet=multi` / `videoformat=mov` / `v_quality=mov_50p_100mbps` …），
  和 564 个 `enable` 标志 —— 面板高亮当前值与灰化不可用项以后都用这一条，不再靠账本猜。
- 连接流程里**删掉读 EXIF 那一步**（它要访问 50001，会让相机停推流、还慢 4 秒）。
  EXIF 与行为观察降级为兜底，优先级：curmenu → EXIF → 观察。
- 轮询节流：curmenu 回包 37 KB，3 秒拉一次（曝光轮询仍是 1.1 秒）。
- 真机：档位 curmenu → M（recmode=manual_exposure），启动即显示 M，图传正常。
- 12-22 02:15 一圈全档实测：M→S→A→P→iA→C→C3→C2→C1→V→M，每档 3.4s 内跟上（recmode=shutter_ae/aperture_ae/program_ae/ia/creative_ctrl/c3/c2/c1/creative_movie/manual_exposure）。

## v1.12.11（2026-12-22）

- 修 v1.12.10 的图传全黑：读 EXIF 要访问相机 50001 文件端口，**相机会停掉推流**
  （与打开相册页同一机制）。`connect()` 里把 `readModeFromLatestPhoto()` 挪到
  `startPreview()` 之前；`shoot()` 里读完补 `startPreview(force = true)`。
- 实测仍有约 30 秒的"图传中断，正在重连…"才恢复（读 256 KB 让相机忙一阵）。

## v1.12.10（2026-12-22）

- 装机后画面全黑 + "图传中断，正在重连…" 持续不恢复的**事故版本**，事故原因见 v1.12.11。

## v1.12.9（2026-12-22）

- 档位改读**照片原片 EXIF 的 ExposureProgram（0x8822）**：1=M / 2=P / 3=A / 4=S。
  相机自己写的真值，但滞后到"最近一次拍摄"。
- 新增 `G9Client.fetchHead(url, 262144)`：`Range: bytes=0-262143` 只取文件头
  （EXIF 的 APP1 段在最前面），不为读一字节档位拉 6 MB 原片。
- **坑**：`browse()` 列表是**升序**的，第一项是最旧的（115-1600），
  必须按标题「目录号-序号」取最大值，`firstOrNull` 会永远读到上一次开机的照片。

## v1.12.7（2026-12-22）

- 顶栏加回「档位」格，显示 **M / A / S / P**。相机不给读 `recmode`（只写不读），
  所以这一格是**行为推断**：最近 12 秒里快门在自动变 → A；光圈在自动变 → S；
  两个都在变 → P；两个都不动 → M。刚启动 5 秒内显示「—」不下结论。
- 自己在 App 里改快门/光圈/ISO 时清推断窗口，避免把"我改的"当成"相机自己在改"。
- 录像中不采样。

## v1.12.8（2026-12-22）

- 修「剩余」永远显示视频时长。原来靠 `cammode == "rec"` 决定报张数还是报时长，
  而 `cammode` 在这台机身上恒为 `rec`，导致拍照时看不到 5125 张。
  改成两个都报：`5125 张 · 00:29:59`，不猜模式。



## v1.12.6（2026-12-22）

- 删掉顶栏的「模式 REC」格。它不是 P/A/S/M —— 那是 `getstate` 的 `cammode`（拍照/录像），
  而这台机身上 `cammode` 实测恒为 `rec`（连切 3 次都不变），等于一格永远不变的假值。
- 真曝光模式走 `recmode`（allmenu 里 19 个候选：`program_ae` / `aperture_ae` / `shutter_ae` /
  `manual_exposure` / `creative_movie` + 子档 / `c1c2c3` / `creative_ctrl` / `ia`），**只能写不能读**：
  - `getsetting&type=recmode` → `err_critical`
  - `getmenu&type=recmode` → `err_param`
  - 同轮对照 `getsetting&type=creativectrl` → `ok` + `noeffect`（通道与鉴权都正常）
- 原始 `cammode` 不再上界面，只在变化时打一行日志，留作排查。


## v1.12.5（2026-12-22）

- 修：面板打开后没法返回（只能绕回右上角再点一次 ⚙）。现在两条路都能收起：
  - **返回键**：面板开着先关面板，再按才退出 App（`onBackPressed` 接管）
  - **点画面**：面板盖住大半个取景，点一下画面就收起
- 收口：开合逻辑集中到 `panelsOpen()` / `closePanels()`，不在各个 listener 里各写一份 toggle
# G9 Remote — 更新日志


> **版本纪元**
> 2026-12-21 起本工程进入 **1.x 纪元**：`android-app` 整个目录重建，只保留协议层 `G9Client.kt`，
> 其余（应用层、资源、构建脚本、清单）全部从零重写；版本号重置为 `versionCode 1 / versionName 1.0.0`。
> `0.1.x – 0.3.x` 是已作废的历史纪元（v0.2.0 曾把大疆 X5R 的延时需求错搬到松下，整体废弃），
> 其记录已随旧目录送回收站，**不参与功能对比与追溯**。

---

## v1.12.4（2026-12-22）

删两行按了没反应的键。用户："对焦那一行删掉，拨杆压制的，没法调"、"驱动那一行也是同样道理，删掉就可以"。

### 为什么删
G9 的对焦模式（AFS/AFF/AFC/MF）和驱动模式（单张/连拍/6K-4K/自拍）都是**机身拨杆直接压制**的。
`setsetting` 会回 `ok`，但回读还是原值——v1.12.2 实测写 `afc` 回读 `afs` 就是这样。
这种键摆在面板上不是"功能"，是**骗人**：点了没反应，还让人以为写成功了。

### 现在的两页
- **常用页（4 行）**：ISO / 快门 / 白平衡 / 测光
- **更多页（录像档，4 行）**：AF区域 / 照片风格 / 视频格式 / 视频画质
- **更多页（拍照档，4 行）**：AF区域 / 画幅 / 照片风格 / 画质

### 一条判据（写进 SKILL）
**"能不能写"要在设计时判定，不是摆上去让用户试。** 判定方法只有一个：写一次、回读、看变没变。
回 `ok` 但回读不变 = 拨杆压制 = 不该出现在远程面板上（除非改成纯只读灰字展示）。
本次删除后常用页少一个请求（`focusmode`），轮询也轻了一点。

### 验收（真机）
- 常用页只剩 ISO / 快门 / 白平衡 / 测光四行，ISO 3200、白平衡自动、测光多点高亮正常。
- 更多页四行：AF区域 / 照片风格 / 视频格式 / 视频画质，`MOV` 高亮，画质行全 MOV 档。
- versionCode 31 / versionName 1.12.4。

---

## v1.12.3（2026-12-22）

补上视频编码。用户："你还有个视频编码格式没做进去"。

### 放在哪：更多页按模式换内容，不加行
"更多"页已经 5 行满了（一屏 1080px 只放得下状态行 + 5 行 + 分页键）。再加行就得滚，
而纵向滚动会和行内横滑抢手势——这条 v1.12.1 已经定过。

所以按相机档位换内容，`gearTypes()` 跟随 `getstate` 的 `cammode`：
- **录像档**：AF区域 / 驱动 / 照片风格 / **视频格式** / **视频画质**
- **拍照档**：AF区域 / 驱动 / 画幅 / 照片风格 / 画质

理据：录像档下视频画幅由 `videoquality` 决定，`aspectratio` 在那儿基本没用；
而 `quality` 是照片格式（精细/RAW+精细），录像时要看的显然是 `videoformat` + `videoquality`。
`render()` 里比对 `cammode` 变化就重建面板，拨盘一动相机自己报模式，不用手动刷新。

### 视频画质这一行的三个坑
1. **隔行是 `i` 不是 `p`**：AVCHD 的档是 `avchd_60i_17mbps`，只认 `p` 会漏一半。
2. **4K 档尾巴还挂东西**：`mp4hevc_24p_72mbps_4k_10bit`，正则必须允许可选后缀。
3. **allmenu 把四种容器的档全列在一起**。只显示帧率+码率会出现两颗一模一样的 `50P 28M`
   （MOV 一颗 MP4 一颗），用户根本分不出点哪个。→ 两处一起解决：
   - 标签带容器名：`MOV 60P 150M 4K` / `AVCHD 60I 17M` / `HEVC 30P 72M 4K 10bit`；
   - **按当前 `videoformat` 前缀过滤**，MOV 下只列 `mov_*`，别让人去点 AVCHD 的档被拒。
     过滤后为空就退回全表（防止某些机身 allmenu 只列了一部分）。

### 验收（真机）
- 视频格式四档：`AVCHD / MP4 / MP4 HEVC / MOV`，当前 `MOV` 高亮。
- 视频画质行全是 MOV 档，当前 `MOV 50P 100M` 高亮，无重复标签、无原始编码外露。
- **联动实测**：点 `MP4` → logcat `档位 视频格式 写 mp4 → 回读 mp4`，视频画质行立刻换成
  `MP4 30P 100M 4K / MP4 25P 100M 4K / MP4 24P 100M 4K / MP4 60P 28M …`，
  且高亮**自动跟到 `MP4 60P 28M`**——相机切容器时自己改了画质档，回读如实反映。
  点回 `MOV` → `写 mov → 回读 mov`。
- versionCode 30 / versionName 1.12.3。

---

## v1.12.2（2026-12-22）

修「点一颗 chip，它自己换位置」。用户报："点击常用参数里面，点击具体按钮之后会变位置"。

### 根因：排序规则本身在变，界面就不该按排序结果排
`GearStore.list()` 对非 `iso` / `shtrspeed` 的 type 用**字典序**（`1area` < `225area` < `aftracking`）。
而 `gearOptions()` 又把台账排在 allmenu 前面。于是某颗 chip 一旦被点、被 `learn()` 记进台账，
它就从 allmenu 的原位跳到台账那一段——AF区域行实测：点「225区」后，它从第 4 位跳到第 2 位。
**台账是用来"记住有哪些值"的，不是用来"决定谁排前面"的。**

### 顺带查出一个铁律违例
ISO 行原来也是 `台账 + allmenu` 两段拼接，所以 allmenu 里那批机身根本没有的档
（`i_iso`、100/125/160/250/320…）被拼进了 ISO 行，显示成 `AUTO 200 400 800 1600 3200 6400 12800 25600 | iISO 100 125 160 250 320 …`。
这直接违反"档位只认相机读回值"。本次一并修掉。

### 改法
```kotlin
when (type) {
    "iso", "shtrspeed" -> ordered += learned        // 只认台账：allmenu 的 iso 是全集，含假档
    else -> { ordered += menuOrder(type); ordered += learned }   // allmenu 顺序为基准，台账只补全
}
```
- **allmenu 顺序 = 相机自己发布的菜单顺序，天然固定**，点谁都不动位置。
- 台账里 allmenu 没列到的值追加末尾——学习只是补全，不改顺序。
- 新增 `menuOrder()` 按 type 缓存 allmenu 结果：229KB XML 不能每次重建都正则扫五遍（拨盘时 800ms 重建一次）。
- 顺手把 `buildGear()` 里快门过滤那个分支从"调两次 `gearOptions`"改成调一次。

### 验收（真机）
- ISO 行回到 9 档：`AUTO 200 400 800 1600 3200 6400 12800 25600`，allmenu 假档不再出现。
- 白平衡行改为相机菜单顺序（自动/自动冷/自动暖/日光/阴天/阴影/白炽灯/闪光灯/自定义…），比字典序合理。
- 点「AFC」→ `档位 对焦 写 afc → 回读 afs`，**对焦行四颗 chip 位置完全没动**，AFS 仍高亮，
  flash 如实报 `对焦：相机把 AFC 改成了 AFS`（相机拒绝，不假装成功）。
- versionCode 29 / versionName 1.12.2。

---

## v1.12.1（2026-12-22）

版面重构。起因是用户一句「你觉得这个版面可以这么加交互逻辑合理吗？还是说做个其他参数调节可以做个二级菜单？
另外直方图，声音电平也做进去」，随后又明确「直方图，声音电平不做了，但是版面得优化」。
所以这版只做版面，不加图表。

### 乱在哪
原来点 ⚙ 弹出来的是一个面板，里面同时塞着 **IP、连接/完整/日志、日志区、四条档位行**。
拍摄时根本不需要看见 IP 和连接按钮，这才是"版面乱"的真正来源——不是行数不够。

### 改法（拆 + 分页 + 状态行）
- **拆两个面板**：点 ⚙ = 拍摄参数面板 `gearPanel`；**长按 ⚙** = 连接诊断面板 `diagPanel`
  （只留 IP、连接、完整、日志、日志区）。探底从"长按 ⚙"挪到"长按日志键"——它本来就是诊断动作。
- **两层分页，不做纵向滚动**：一屏塞不下 10 行，但纵向滚动会和每行里的横滑条抢手势。
  所以分页：**常用 5 行**（ISO / 快门 / 白平衡 / 对焦 / 测光）⇄ **更多 5 行**
  （AF区域 / 驱动 / 画幅 / 照片风格 / 画质），右下角一颗 `更多参数 ▸` / `‹ 常用参数` 切换。
- **顶部只读状态行**：`EV 0.0（只读） · 5125 张 · 视频 00:29:59 · SD 可写 · 温度 低 · V3.00`。
  EV 从原来单独占一行改成并进状态行——它只读，占一整行太浪费。
- **面板宽 680dp**（1870px）。先做 760dp，真机截图发现右缘压住右侧竖排按钮（按钮从 x=2147px 起），
  居中后右缘落在 2105px，留 42px 间隙。
- **每行右端加渐隐**（`isHorizontalFadingEdgeEnabled` + 24dp 淡出），比 chip 硬切在面板圆角上干净。

### 新档位行的数据来源（这条是分寸）
**台账在前、allmenu 候选在后**：
```kotlin
ordered += gearStore.list(type)                                   // 真读回来过的
ordered += client.settingValues(type)                             // 菜单项枚举
```
allmenu 只是"这台机身发布的菜单项"，不代表每项都能写；所以点下去照样**只认回读**，
被吸附或被拒会在 flash 上明说。台账攒久了，排前面的就是这台机器真有的那几档。
`labelFor()` 只做协议值 → 中文的**翻译**（`multi`→多点、`normal`→单张），**不是档位表**，不参与"有没有这一档"的判断。

### 踩到的两个坑
1. **切页后整页没有高亮**：`gearPageBtn` 只调 `buildGear()` 没调 `refreshGearValues()`，
   新页的"当前值"是空的，看着像所有档位都没选中。改成先量再搭。
2. **只读当前页**：两页各 5 项，一起读就是每秒 10 个 `getsetting`，拨盘时太重。`refreshGearValues()` 只遍历 `gearTypes()`。

### 验收（真机）
- 面板与右侧三颗按钮不再重叠；一屏正好放下状态行 + 5 行 + 分页按钮，无需滚动。
- 第 2 页五项高亮与探底值完全吻合：AF区域 `1area`、驱动 `normal`、画幅 `4:3`、照片风格 `standard`、画质 `fine`。
- 写入链路实测：点「225区」→ logcat `档位 AF区域 写 225area → 回读 225area｜set=<result>ok</result>`，
  chip 高亮跟着移动，flash 提示 `AF区域 → 225区`。
- versionCode 28 / versionName 1.12.1（`dumpsys package` 核对）。

---

## v1.12.0（2026-12-22）

只读探底：先搞清楚"这台机身在非官方客户端下到底能读出哪些项"，再决定界面放什么。
不写相机、不猜表，纯 `getsetting` 扫一遍。

### 做了什么
- `G9Client.probeReadable(types, gapMs = 260, perTimeoutMs = 4000)`：逐项 `getsetting`，
  标好 `OK / REJ / TIMEOUT`，收尾汇总。**只读，绝不 `setsetting`。**
- `MainActivity` 加 `probeTypes`（40 项）+ `probeGearTypes()`，结果写 `PROBE <type> :: OK value=<v>`
  与 `REJ <原始回包>` 到 logcat，再做一次 flash 汇总。

### 结果
**40 项里 36 项可读**，4 项被拒（`err_critical`）：`fnumber`、`lens`、`recmode`、`bracket_focus_shoot_num`。
可读项里对界面有价值的一批：`focusmode`、`lightmetering`、`afmode`、`drivemode`、`aspectratio`、
`colormode`、`quality`、`pictsize`、`peaking`、`flash`、`videoformat`、`videoquality`、`prerec`。

### 顺带确认的边界
- `capability` 全文没有任何 audio / sound / mic 字段；图传 UDP 帧全是纯 JPEG（`FFD8…FFD9`），**无音频轨**
  → **声音电平这条做不到**，不是"没做"而是"相机不给"。
- 因此直方图与声音电平两项一起否掉（用户最终决定），本轮不碰。

---

## v1.11.2（2026-12-22）

档位行不再溢出面板。起因是我误报"末位 chip 被切边是 bug"，用户让我按建议修，
动手前先滑到底验证，发现 `paddingEnd` 其实是生效的（滑到底末位完整），
真正的问题是**行宽写死 760dp、比面板内部可用宽度还宽**。

### 根因
`addGearRow` / `addGearReadonly` 里 `row` 的宽度写死 `dp(760)`（= 2090px），
而面板内部可用宽度约 660dp（1815px）。行比父宽 → 尾端整截溢出面板被裁，
同时 `HorizontalScrollView` 的 `weight=1` 在"比父容器还宽"的行里不生效，
滚动范围也跟着算歪。表现就是"最后几颗 chip 永远露半截"。

### 改法
- `row` 宽度 `dp(760)` → `MATCH_PARENT`（两处：`addGearRow`、`addGearReadonly`）。
- `activity_main.xml` 的 `gearRows` 宽度 `wrap_content` → `match_parent`，
  否则子项 MATCH_PARENT 又会被父的 wrap_content 顶成"内容宽度"。
- `paddingEnd` 保留 18dp（实测够用，不动）。

### 验收（真机）
改动前：快门行末位 `1/` 露一半；改动后单屏能多显示 1 颗（`1/4000` 之后多出 `1/500`）。
横滑到最右：快门行末位 `60"` **完整**、白平衡行末位 `自定义4` **完整**。
快门行慢门段 `1" 1.3" 1.6" 2" 2.5" 3.2" 4" 5" 6" 8" 10" 13" 15" 20" 25" 30" 40" 50" 60"` 顺序正确。
versionCode 26 / versionName 1.11.2。

### 勘误
v1.11.1 段记的"versionName 1.11.1"与实物不符：那版 `build.gradle` 的 `versionName`
当时仍是 `"1.10.2"`（`versionCode 25` 是对的）。本版已改成 `1.11.2` 并在真机 `dumpsys package`
核对为 `versionName=1.11.2`。

---

## v1.11.1（2026-12-22）

慢门补码破案 + 档位行去噪。用户原话："重新来，我回拨数字就乱了"。

### 根因：G9 慢门用无符号 16 位补码报回
1 秒以上的 `shtrspeed` 返回 `64256/256` 这类 6 万多的值，我按正数解析，全部落在换算表外，
界面于是直接甩原始码。实测对照：`65366/256`=1.6″、`65195/256`=2.5″、`65110/256`=3.2″、
`65024/256`=4″、`64854/256`=6.3″、`64768/256`=8″、`64598/256`=12.7″、`64512/256`=16″、
`64427/256`=20.1″、`64256/256`=32″。

### 改法
- `Apex.signedNum(raw)` 公开，`>32767 → v-65536`；`numerator()` 走它，换算表补上全部慢门。
- `GearStore.numericKey("shtrspeed")` 改用 `-Apex.signedNum(v)`——**负号是为了让 Comparator 升序
  得到"快→慢"**（1/8000 的 signed 是 3328，取负后最小，排最前）。
- `GearStore.list()` 每次返回前 `sortedWith(comparatorFor(type))`，把历史里存乱的顺序也纠正。
- `buildGear()` 加 `gearScrollPositions()` / `restoreGearScroll()`：重建时按 HSV `tag=cmdType`
  记住每行横滑位置，否则重建跳回最左，看着也像"乱"。

### 表外编码：只滤不猜
`16384/256` 是唯一一个换算表外的值，位置在 60″ 之后，**疑似 T 门标志位但未获机身确认**。
`mapNotNull` 把它从档位行滤掉，只打一条日志"遇到表外编码 … 已从档位行跳过（含义未确认）"，
原始值仍留在台账里。**不标成任何门，不发明含义。**

### 验收（真机）
快门行 `1/8000 1/6400 1/5000 1/3200 1/2000 1/1300 1/1000 1/640 1/320 1/200 1/160 1/125 1/100…`，
无原始码、快→慢顺序正确；日志有 `遇到表外编码 16384/256，已从档位行跳过`。
versionCode 25 / versionName 1.11.1。

---

## v1.11.0（2026-12-22）

档位数据源从"我推的表"换成"相机读过什么就记什么"。用户原话：
"不要踩这些坑，你明明可以读出来的这些东西，为什么一个一个去试呢？"、
"它不仅仅是ISO档。快门这些。另外其他数值，你也要根据相机它有哪些就是哪些。"

### 新增 `GearStore.kt`：档位台账
SharedPreferences `gear_ledger`，分隔符 `|`，三个方法：`learn(type, raw)` 去重记录、
`list(type)` 读取、`clear(type)` 清空。

### 采集方式：观察式，不写值试探
- `readExposure()` 读完顺带 `learn("iso", iso)` / `learn("shtrspeed", sh)`——常驻轮询自动学，
  用户拨机身拨盘就把档位喂进来。
- `moreOpen` 时额外读一次 `whitebalance` 并 learn（不给常驻轮询加请求）。
- `applyGear` 最后把相机停留的 `got` 也 learn。
- `maybeRebuildGear()`：学到新档且面板开着时重建，800ms 节流。

### 删掉的
- allmenu 的 27 档 ISO 源（**含 1250，而这台机器没有 1250，写必被弹**）。
- Apex 的 58 项快门自推表当档位用（换算保留，表废弃）。

### 验收（真机）
面板三行各只剩当前值（ISO 1600 / 1/100 / 日光）——不是 bug，是台账还没学到别的档。
versionCode 24 / versionName 1.11.0。

---

## v1.10.1（2026-12-22）

写入判定改成"只认回读"。用户原话："你有没有想过这台机器ISO只有1000 1300，1600 2000。
这种真实的数值。"

### 实证：相机回 ok 但会就近吸附
从 1600 起逐个干净通道写：`auto`→auto ✓、`800`→800 ✓、`3200`→3200 ✓、
**`2000`→回读 1600**、**`1000`→回读 800**、**`1250`→回读 1600**。
`ok` 只代表命令收下了，不代表值生效。

### 改法
- `applyGear` 写入后按回读判定；最多读 3 轮（600ms + 350ms×2），读到即停。
- 被吸附时提示"相机把 X 改成了 Y"（橙色 flash），选中高亮跟到相机实际值。
- 加 1.5 秒复检（观察到写入后相机又会自己改回去）。
- flash 回执在面板展开时 `translationY = dp(132)` 下移到屏底，不再压住白平衡行。
- 横向 strip 加 `setPadding(0,0,dp(18),0)`，防末位 chip 切边。

### 验收（真机）
`v1101-01-snap.png`：橙色"ISO：相机把 2000 改成了 1600"，1600 绿高亮。versionCode 23。

---

## v1.10.0（2026-12-22）

⚙ 面板加三行可点改档位（ISO / 快门 / 白平衡），EV 只读。用户要求原话：
"接着做 ⚙ 面板让档位可点改（ISO 27 档、WB 16 值、快门序列都能写；EV 只读灰字）"。

### 界面
面板内 `gearRows` 容器（按钮行之后、`logPanel` 之前），每行 = 左侧类型名 + 可横滑的 chip 条。
`bg_chip.xml` / `bg_chip_on.xml` 做底与选中态。当前值绿框高亮。
EV 行灰字 + "相机不接受 EV 写入"（`exposure` 写任何值 `err_reject`，只读）。

### 破案：`set=` 后面为空不是没回包
`G9Client.get()` 用 `body.substringAfter("?>", body)`，相机回包以换行开头，
Logcat 把它当新行断开，所以 `set=` 后面永远是空串。
干净通道（先 BACK 退出 App 再两步握手）实证：`setsetting&type=iso&value=2000`
实回 `HTTP/1.1 200 OK` + `<camrply><result>ok</result></camrply>`。
日志改成 `set.replace(Regex("\\s+"), " ").trim().take(120)`。

### 验收（真机）
`v1100-01-panel.png`：ISO 27 档（1600 高亮）、快门序列、白平衡 12+ 项、EV 灰字。
versionCode 22 / versionName 1.10.0。**此版的 27 档 ISO 与快门序列在 v1.11.0 被判定为错源并删除。**

---

## v1.9.2（2026-12-21）

右侧竖排改顺序并改成垂直居中。用户原话："从上往下应该是录制照片相册。然后要居中。
你要按照上下间距对齐才行。"

### 顺序：录制 → 拍照 → 相册（推翻 v1.8.1 的"相册→录像→拍照"）
从上往下改成 录制 / 拍照 / 相册。v1.8.1 把相册放最上是因为"拍照离拇指最近"，
现在录制在最上——录制是这个 App 的第一动作，放顶部不用低头找。

### 位置：贴底 → 垂直居中
容器从 `layout_gravity="end|bottom"` + `marginBottom=72dp` 改成 `end|center_vertical`。
贴底会让这列看着"被压在角落"，居中后与取景框的中轴一致。

### 间距：三颗一律 14dp，靠每颗的 marginTop 累加
第一颗不带 marginTop，第二、三颗各 `layout_marginTop="14dp"`——
用逐颗累加而不是容器 `divider`，是为了以后增删按钮时不会多出一截空白。

### 验收（真机，uiautomator 量 geometry）
`actionColumn` 270–810，中心 y=540 = 屏高 1080 的正中（**整列垂直居中**）；
三颗 bounds 均为 154×154px（56dp），中心 x 全 2224（**同中轴**）；
间距 424→463、617→656 均为 39px（14dp，**等间距**）；
`recBtn.content-desc="开始录像"`（未录态，图标为白圆点）。
versionCode 21 / versionName 1.9.2。

---

## v1.9.1（2026-12-21）

曝光跟随从"约 6 秒"压到"约 1.1 秒"。用户原话："确实在跟随，这个时间可以缩短？"

### 先量再调
原实现是 `delay(5s)` 在前、读在后，作者还把"三项一轮"估成"不到 1 秒"。加了耗时日志后实测：
**三项串行一轮只要 104–112ms**，比估计快 9 倍——真正的大头是那 5 秒干等。
- 平时：`delay(1s)`，周期 ≈ 1.1 秒，拨盘一动下一拍就变；
- 录像中：`delay(2s)`（录像时相机在写卡，读太密会互相拖）；
- `delay` 移到**读之后**，让周期 = 读耗时 + 等待，和"几秒一刷"的直觉一致。

### 加一条慢轮告警，别让"跟随不灵"变成哑巴 bug
`曝光读取偏慢 Nms，相机可能正忙`：超过 1200ms 才打。相机写卡、出图、会话发卡时读会变慢，
那时再压间隔没有意义——先让人看见。首轮实测 3600ms（刚连机 + 正在准备推流），之后稳定在 100ms 级。

### 验收（真机）
连机后 60 秒：**0 条慢轮告警、0 个 err_**，单轮 104ms，图传稳定 640×480；
用户拧拨盘后快门 `1/125 → 1/100` 自动跟随。versionCode 20 / versionName 1.9.1。

---

## v1.9.0（2026-12-21）

顶栏从"原始编码"改成"相机屏显的语言"：快门 `1792/256` → `1/125`、新增光圈 `f/4.0`，
并修掉图传自己掉到 320×240 没人管的老毛病。

### 起因：照着 GitHub 上别人的判断做，不搬代码
用户要求"去 GitHub 看看别人怎么做档位显示、相机其他参数和交互"，读完 `Tom-Joad/PanaControl`、
`abichinger/pylumix`、`BorisPatloch/lumix-monitor`、libgphoto2 `camlibs/lumix/lumix.c` 后定下：
**换算口径用 APEX（1/256），算完必须吸附到标准 1/3 档序列**——这才是相机屏上那个数。
代码全部自写（新增 `Apex.kt`），只吸收三个判断：换算公式、档位合法值来自 `allmenu`、只读项不伪装可写。

### 探底：三条旧结论被自己的实测推翻
- `getsetting&type=all` → **`err_critical`**。旧 SKILL 写的"type=all 可一次读全部"作废，只能逐项读。
- `focal=1024/256` → `2^2` = **f/4.0**，与 8-18/F2.8-4.0 长端吻合。旧记录"1451/256 = f/5.6"实为 f/7.13，错。
- `shtrspeed` 写 `2048/256` 回读即 `2048/256`，**精确无吸附**。旧记录"写 51200 读回 64000 吸附"不成立。
- 新实证：`exposure` 写任何值都 `err_reject`（**G9 上 EV 只读**）；`recmode`、`photostyle` → `err_critical`；
  `liveviewsize` 只有 `vga|qvga` 两档，且**无推流时读它会 err_critical**。

### 换算实现（`Apex.kt`）
- 快门：`Tv = raw/256`，`t = 2^-Tv`，再按 `idx = round((13 - Tv) * 3)` 查 58 项标称表（1/8000 … 60"）。
- 光圈：`Av = raw/256`，`N = 2^(Av/2)`，吸附 37 项 f 序列；个位档留一位小数（f/4.0），两位以上取整。
- 表外值返回空串，由调用方**原样显示原始编码**——宁可露出 `1792/256`，也不编一个像样的假数。

### 顶栏：加"光圈"
`activity_main.xml` 在「快门」与「电量」之间插入 `apertureValue`，顺序变为
已连接 / 模式 / ISO / 快门 / 光圈 / 电量 / 剩余。曝光改由独立协程 5 秒一轮（录像中 10 秒），
避开 800ms 的状态轮询。

### 修掉"图传一直是糊的"
连机后日志一直是 `图传尺寸 320x240`。实测推流前设 `liveviewsize=vga` 并回读确认，
得到 `640x480`：**相机自己会掉到 qvga，而 App 原来不纠正**。新增 `ensureLiveViewSize()` 接在
`ensureJpegQuality` 之后。

### 修掉一个自己写出来的坑
`emit()` 重建 `Screen` 时漏了 `aperture`，导致每次状态轮询都把光圈清回 `—`，顶栏周期闪烁。
改成 `screen.copy(...)` 只改状态机字段，曝光字段各由自己的更新点负责；同时加"值真变了才打"的
`曝光变化` 日志，用于验收拨盘跟随。

### 验收（真机）
日志 `图传档位拉 vga：set=ok read=liveviewsize="vga"` → `图传尺寸 640x480`；
顶栏实测 `ISO 1600 | 快门 1/125 | 光圈 f/4.0 | 电量 2/4 | 剩余 00:29:59`；
连续 20 秒只打一条 `曝光变化`（值稳定不闪）。versionCode 19 / versionName 1.9.0。

---

## v1.8.1（2026-12-21）

监看页按钮重排：拍照 / 录像 / 相册 收进右侧竖排；录像键一键两态。

### 布局：右侧竖排操作列
用户原话："拍照录制相册按钮统一放右边竖排吧"，随后"按钮大小不一，有歪歪扭扭，太敷衍了"。
- 三项全收到屏幕右侧一列，`layout_gravity="end|bottom"`、`marginEnd=14dp`、`marginBottom=72dp`；
  顺序 上 相册 → 中 录像 → 下 拍照（拍照最常用、离右手拇指最近）。
- **一排三等大圆、同一中轴**：全部 56dp、间距 14dp、容器 `gravity="center_horizontal"`。
  第一版做成 52/52/68 且 `gravity="end"`，右对齐导致中轴不齐、大小跳档，被否掉。
  拍照不再用"更大"抢戏，改用 `bg_shutter` 白色细环区分层级。
- 底栏 `dock` 只留 AF（对焦属辅助操作，未随三项一起挪）；空出来的横向空间让给画面。

### 录像键一键两态（推翻 v1.0 的铁律）
用户原话："其实停止没必要，录制按钮再点就是停止"。原第 1 条铁律「录/停必须是两个独立键」作废。
- 删 `stopBtn`（XML 节点 + 字段 + 点击 + render 三行），`recBtn` 改 `ImageView`。
- 未录：`bg_circle_red` + `ic_rec`（红点）；录制中：`bg_circle` + 新增 `ic_stop`（白方块）。
  `contentDescription` 同步「开始录像 / 停止录像」，`isEnabled` 随可用性走，点击只认手指。
- 防误触改靠：图标语义（红点↔白方块）+ `isEnabled` + 只认真实触摸，不再靠加一颗键。

### 修掉一个既有误报
停止录像后必现「录像已结束 · 不是在这台手机上停的」告警：轮询在 `stopRecording` 复位
`lastRecActive` 之前又读到一次 `recActive=true`，下一拍回落即误判。加 `selfStoppedAt` 时间窗，
本机停止后 5 秒内不做「别处停的」判断。

### 验收（真机）
三颗按钮 geometry 实测 宽 154px（56dp）、中心 x 全为 2224、间距 39px（14dp）；
点录像 → 红点变白方块 + 红框 + `REC 00:00:03`；再点 → 红点回位、红框消失、日志 `录像停止 -> ok`、
**无「不是在这台手机上停的」误报**。versionCode 18 / versionName 1.8.1。

---
## v1.8.0（2026-12-21）

相册页从「行式列表」改为「网格 + 格内状态」，并修掉取消下载收不到的问题。

### 形制：为什么是网格
横屏监看器是"宽而矮"（850×390dp）。行式列表一屏只能放 4 个、右侧大片空白，实际被浪费；
网格 8 列一屏约 28 格，同一屏看到的东西多 7 倍。行式才装得下的信息（传到哪、失败原因、是否已存）
压进格子：**底部 3dp 进度细线 + 四角角标**。

格子子 View 索引契约（代码注释同步写明）：
`[0] 缩略图  [1] 底部文件名条  [2] 底部进度细线  [3] 右上 ✓  [4] 中心 ▶  [5] 左上角标`

交互：单击 = 勾选（已存/传中弹 toast），长按 = 直接传这一格。
状态机 `St { IDLE, QUEUED, RUNNING, SAVED, FAILED }`，角标文案 `排队 / 已存 / 已取消 / 中断，可重试 / 超过 4 GB 只能拔卡用读卡器`。

### 一屏列数可切换
顶栏「N 列」按钮循环：横屏 6 → 8 → 10 → 12，竖屏 3 → 4 → 5；写 `SharedPreferences(gallery_cols)`，
切换时 toast「一屏 N 列」并重挂 adapter 让格子按新宽度重建。
实测：8 列约 28 格、10 列约 40 格、**12 列一屏装下全部 50 个**、6 列约 15 格。

### 修掉的三个真 bug
1. **「已存」永不命中**：相机 DLNA `dc:title` 不带扩展名（`115-1600`），落进媒体库被系统补成
   `115-1600.jpg`；按完整文件名比对永远不中。改为**只比基名**：`baseName()` 去扩展名并剥掉 ` (n)`
   重名后缀，`savedNameOf()` 落库时按类型补 `.jpg` / `.MOV`。
2. **取消下载不生效**（两次踩）：`HttpURLConnection` 阻塞读不会响应协程取消，需在拷贝循环里每 chunk
   `currentCoroutineContext().ensureActive()`；更隐蔽的是 `saveToGallery` 的 `catch (e: Exception)`
   把 `CancellationException` 一起吞成"下载失败→继续下一项"，必须单独 catch 后**原样抛出**；
   同理 `runCatching{}` 也吞取消，改成 `try/catch`；领下一项前再 `ensureActive()` 一次。
3. **顶栏被挤出屏**：取消按钮出现后总宽 2301+140 > 2340，把「刷新」推到屏外。
   改为下载中把「全部下载」设为 GONE，结束/取消时恢复 VISIBLE。

### 其他
- 取消后收尾文案按 `dlCancelled` 区分：「已取消：已存 N 个 · 未成 M 个（点格子可重传）」/「完成：已存 N 个」。
- `load()` 重载列表时一并 `dlJob?.cancel()` 并清 `cellSt/cellMsg/cellFrac/cellViews/thumbs`，避免旧状态残留。

### 验收（真机）
网格回归、6/8/10/12 四档循环与记忆、勾选 ✓ 与「下载所选 (n)」联动、长按单传、
照片/视频落库成功、「已存」基名判定生效（可传 47 · 已存 3 → 传完 29）、
**点取消后 5 秒内无任何新落库、21 格转「已取消」、界面停在「已取消下载」**。
versionCode 17 / versionName 1.8.0。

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

## v1.3.0（2026-12-21，录像启停 + B 门 + 参考项目回查；已真机验收）

### 新增能力（来自回查参考项目后落到协议层）
- `recStart()` / `recStop()` → `camcmd&value=video_recstart` / `video_recstop`
- `captureCancel()` → `capture_cancel`（B 门长曝光结束）
- `liveViewSize()` → 读 `getsetting&type=liveviewsize`（vga / qvga）
- 官方请求头补齐：`User-Agent: LUMIX Sync`、`X-SESSION_ID`、`X-FILE_SIZE`
- 类型判定按 `PANASONIC.COM_PN` + `<res size>`，不再靠扩展名猜原图/缩略图
- `touchFocus` / `touchShutter` / `oneShotFocus` / `focusStep` 协议函数（界面未接）

### 界面
- 操作坞新增录像按钮 `recBtn`（`bg_circle_red` + `ic_rec`），点按切换录像启停。
- 快门改 `setOnTouchListener`：单击=拍照，按住 ≥700ms 进 B 门，松手发 `capture_cancel`。

### 曝光可写实测（协议层，本轮新结论）
- `getsetting&type=all` 全部可读：`iso`、`shtrspeed`、`focal`、`afmode`、`liveviewsize`、
  `whitebalance`、`focusmode`、`exposure`、`ex_tele_conv`、`mf_asst`。
- `setsetting` **真生效**：`iso` 800/3200/1600 写读一致；`shtrspeed` 写 `51200/256` 读回
  `64000/256`（1/250s，相机吸附标准档）；`focal` 写 `1434/256` 读回 `1451/256`（f/5.6）。
- **值格式硬约束**：必须「分子/256」，写十进制数字一律 `err_param`；写后必须回读，用相机返回的值显示。

### 未做（明确保留）
- 电动变焦 `tele-normal` / `wide-normal` / `zoomstop`：命令回 `ok`，但当前挂 LEICA DG 8-18（非 PZ 头）
  无法判别是否真动，**等 14-50 PZ 头到手再验**，代码不写死也不否定。
- 曝光参数界面、触摸对焦界面入口：协议已通，UI 未做。

### 状态（2026-12-21 真机验收后修订）
v1.3.0 已装机真机验收：握手 → 30 fps 监看 → 录像启停（相机侧写卡、`rec` 状态）链路全部正常，
APK 1,371,051 字节 / versionCode 8。

**但这一版的"是否真在录"判定是错的**，两项问题在 v1.3.1 修正：

1. 拿 `rec` 字段当判据 → `video_recstop` 之后 `rec` 仍回报 `on`，界面会误报"还在录"；
   正确的判据只有 `progress_time`（录像时按秒递增，停止后回落 `"0"`）。
2. 裸发 `video_recstart` 没有先 `recmode` → play 位下会被冷处理（pylumix 的实现是录前强制切 rec）。

### 取证教训（写进协议文档 §15.3）
本轮为了判"录像有没有落卡"，先后用裸 `adb curl` + DLNA 列目录取证，得出"成了照片没录像"的
**错误结论**，被用户当场否定（M 档点录制确实会录、卡里确实有写）。根因是取证通道失效，不是相机不行：
- 裸 curl 被相机判为非官方客户端（`err_unsuitable_app`），连确定存在的文件也 404；
- DLNA 根目录只列图片（class 全 `object.item.imageItem`），条目数变化只能判照片、判不了视频。
**结论：给相机能力下判断，只用 App 自己的会话 + 相机自报字段，不用外部旁证。**

---

## v1.3.1（2026-12-21，录像判据修正，真机闭环）

只改"怎么知道相机真在录"，不加新功能。versionCode 9。

### 修正
1. **判据换成 `progress_time > 0`**（`CamState.recActive`）。
   实测标定：真实 24.1 s ↔ 相机自报 24；`recstop` 后回落字符串 `"0"`（不是消失，所以不能判空）。
   `rec` 字段 recstop 后仍是 `on`，不再当判据（协议文档 §15.1）。
2. **录前强制 `ensureRecMode()`**，与 pylumix 的 `video_recstart()` 一致；进不去就记日志并仍尝试发命令。
3. 录像中状态行改为显示相机自报秒数：`录像中 · 相机自报 14 秒`；
   停止后再等 1.5 s 读一次，回 `录像已停止 · 相机已不报进度`；
   连两次读到 0 则明确告警 `⚠ 相机没在录（progress_time=0，查机身拨盘是否在录像档）`。

### 真机验收（2026-12-21 17:55）
| 步骤 | 结果 |
|---|---|
| 启动 | `已连接 / REC / 电量 3/4 / SD 可写 / 30 fps / 已就绪` |
| 点录像 | `SD 胶囊：写卡中`，状态行 `录像中 · 相机自报 7 秒` → `14 秒` |
| 点停止 | `SD 可写`，状态行 `录像已停止 · 相机已不报进度` |
| 相机日志 | `17:55:49 录像开始 -> ok`、`17:56:07 录像停止 -> ok` |

`assembleDebug` 37 s 通过，APK 1,372,655 字节，已装机（versionCode 9）。

### 仍未做
- 落卡文件的**文件名规则**未知，App 相册只列图片（DLNA 只暴露图片），视频暂不入相册。
  判"录到了"目前靠相机自报 `progress_time` + 机身回放，不靠 App。
- 变焦等 14-50 PZ 头；曝光/触摸对焦界面未接。

---
## v1.3.2（2026-12-21，录像秒数与机身对齐 + 画面红框）

### 改动（只动显示，不动协议）
1. **录像中状态轮询 3000ms → 800ms**。`getstate` 单次本身约 1.03 s，收进 800 ms 间隔才不漏秒。
   平时仍 3 秒一次；非 READY 期间照旧停轮询。
2. 状态行秒数改成机身同款格式：`REC 00:00:14`（由 `progress_time` 秒数格式化）。
3. **画面四周加录像红框**（`res/drawable/frame_rec.xml`，3dp `#FFFF3B30`，margin 6dp），
   照机身取景框变红的做法；出现条件是 `CamState.recActive`（`progress_time > 0`），停止后 1 秒内消失。
4. 起录后 `delay(1200)` 再读 `progress_time`（相机起录要一点时间才出该字段，立刻读会闪误报）；
   "连几次为 0 才判失败"的阈值 2 → 3（1 秒轮询后 2 次只有 2 秒，太急）。
5. 录像中每次 tick 打一行 `rec tick t=<秒>` 到 logcat，方便事后核对节奏。

### 标定与实测
- `progress_time` **单位就是秒**。用逐秒采样核对：真实 22.0s↔`00:00:20`、64.7s↔`00:01:03`、
  124s↔`00:02:02`、169.7s↔`00:02:48`，误差 2–4 s（含起录延迟与读取滞后）。
- 之前的"7 秒显示 27"是采样工具造成的假象：`uiautomator dump` 在推流+录像时单次耗时 10–12 s，
  读到的不是当时的值，不是字段跳变。
- logcat 节奏实测（800ms 采样）：`t=1,2,3,4,5,6,6,7,8,9`——无跳号，最多重复一帧。
- **压力侧**：连续录像 194 s 期间保持每秒一次 `getstate`，相机未出发 `err_busy`、未掉会话，图传仍 30 fps。

### 真机验收（2026-12-21 18:09）
| 状态 | 界面 |
|---|---|
| 录像中 | 四周红框亮、`写卡中`、状态行 `REC 00:00:08` |
| 停止后 | 红框消失、`SD 可写`、`录像已停止 · 相机已不报进度` |

`assembleDebug` 32 s 通过，APK 1,373,691 字节，已装机。截图 `verify/v132-02-idle.png`、`v132-03-rec.png`、`v132-04-stop.png`。

---
## 远端备份（2026-12-21 建立）

- 公开仓库：<https://github.com/PigHoush/g9-remote>（MIT）
- 首个提交 `a0d2433`，32 个文件；`verify/`、`probe/`、`_protocol-keep/`、APK、`local.properties`
  按 `.gitignore` 排除，不入库。
- 提交身份固定为唯一合法地址：`PigHoush <194829622+PigHoush@users.noreply.github.com>`。
- 推送通道：本机 `github.com:443` 直连被封，SSH over 443 在本机代理下认证无法完成
  （服务器 `Server accepts key` 但签名后被拒；主机指纹与官方一致，非中间人），
  最终改走 **HTTPS + classic PAT（仅 `public_repo`）**，凭据存 Windows 凭据管理器（DPAPI）。

---
## v1.4.0（2026-12-21，交互重排：照同类实现重做一遍界面）

用户口径："我感觉你现在做的这些不太合理"，要求先看 GitHub 上同类项目别人怎么做交互。参照对象选了
`Tom-Joad/PanaControl`——同一个 `cam.cgi` 协议、DC-GH6 真机验证过的浏览器端实现。
**只吸收交互判断，代码一行没抄**（它是 HTML/JS，我们是 Kotlin/原生 View，本来就搬不了）。

### 从 PanaControl 学到的、直接改掉的四处
| 它的做法 | 我原来的问题 | 现在 |
|---|---|---|
| Record / Stop 是**两个独立按钮**，Stop 只认真正的点击（键盘产生的 click `detail==0` 一律忽略） | 一个键既开又停，**手一滑就把正在录的停了** | 底栏 `●REC` 与 `停止` 两个键，位置固定；停止键只在录中亮红可点 |
| 全屏只留画面，**红框和 REC 保留** | 点画面刷 UI，但点画面正是误触来源 | 单击画面**不做任何事**，双击才切全屏；全屏保留红框 + REC |
| 异常用**整块遮罩**讲"现在怎么了 + 你该怎么办" | 一行小字常驻（"录像已停止 · 相机已不报进度"），是调试语言不是人话 | 遮罩：`未连接` / `相机在 PLAY` / `命令发了但相机没在录`，每条都带一句怎么办 |
| 正常操作不常驻文字；**失败才有提示** | 同上 | 成功回执走 3 秒淡出的 flash；异常才盖遮罩 |

### 布局重排
原来所有控件都**压在画面上**。现在三段式，画面整块让出来、不被任何按钮遮挡：
- **顶栏（只看不摸）**：`● 已连接 | 模式 | ISO | 快门 | 电量 | 剩余`，⚙ 才展开 fps / 卡状态 / 设置 / 日志
- **中间（画面）**：吃满剩余高度，录像时只描一圈红框 + 左上 `REC 00:00:04`
- **底栏（只干活）**：`相册 | AF | 快门(大圆) | ●REC | 停止`
- 可用性一律用透明度明说：不可用的键 α=0.25~0.3 且 `isEnabled=false`，不靠文字解释

### 新增能力
- **AF 独立键**：`camcmd&value=oneshot_af`，对焦和快门分开，各管一件事。
- **顶栏读曝光**：`getsetting iso` / `getsetting shtrspeed`，连接后读一次、串行、不跟 3 秒轮询。
- **剩余量两套单位**：录模式下显示相机报的还能录多久（`video_remaincapacity` 换算 `HH:MM:SS`），
  其余显示还能拍几张（`remaincapacity`）。
- **"录像在别处结束"提示条**：上一拍相机还在报 `progress_time > 0`、这一拍没了，而本机没点停止，
  就弹一条提示条等人确认（或下次开录自动作废）。原因**不猜**——相机只通过 GENA 事件说，G9 未测。
- `CamState` 增 `remain` / `videoRemain` 两个字段，都是 getstate 里本来就有的。

### 修掉的两个真 bug
1. **看门狗在录像时会踢流**。PanaControl 的原话：*"the app doesn't kick the stream while recording:
   that could stop the recording"*。原判据只看"READY 但一帧没来"，没排除录像中 → 加
   `if (recording || cam.recActive) continue`。宁可短暂没画面，不能为画面把录像弄停。
2. **进全屏收起 ⚙ 面板时 `moreOpen` 没复位**，退出全屏后第一次点 ⚙ 只是把 `true` 翻成 `false`，
   看着像"点了没反应"。

### getsetting 回包格式（实测，之前猜错过）
```
<camrply><result>ok</result><settingvalue iso="1600"></settingvalue></camrply>
<camrply><result>ok</result><settingvalue shtrspeed="1707/256"></settingvalue></camrply>
```
值是**属性**不是标签。原先按 `<iso>1600</iso>` 解析，结果顶栏一直显示 `—`。
**快门那一格先原样显示 `1707/256`**：这个分数的语义（分母是不是 1/x 的 x）没有档位对照表，不换算、不猜。
已知一次实测：写 `51200/256` 读回 `64000/256` ＝ 1/250s（写进去的值会被相机吸附到标准档，必须回读）。

### 真机验收（2026-12-21 18:23，Mi 10 Pro + G9 fw3.00）
| 状态 | 界面 |
|---|---|
| 已连接 | `● 已连接 / 模式 REC / ISO 1600 / 快门 1707/256 / 电量 3/4 / 剩余 00:29:59` |
| 点 ●REC 后 | 四周红框、左上 `REC 00:00:04`、`剩余 00:29:55`、录像键变暗、停止键变红、相册键变暗 |
| 点停止后 | 红框消失、键位回位、flash `录像已停止`、`剩余 00:29:59` |
| 双击画面 | 顶栏底栏收走，只剩画面（红框/REC 在录时保留） |

`assembleDebug` 35 s 通过，APK 1,384,030 字节，已装机（versionCode 12 / 1.4.0）。
截图 `verify/v140-01-launch.png`、`v140-03.png`（顶栏读数）、`v140-04-rec.png`、`v140-05-stop.png`、`v140-06-full.png`。

### 踩坑记录
- **备份文件不能放在 `res/` 下**：`activity_main.xml.bak-...` 会让 `mergeDebugResources` 报
  `The file name must end with .xml` 直接失败。备份统一挪到仓库根 `_backup/`（不入库）。

## v1.5.0（2026-12-21，沉浸式重排：画面是主体，界面是浮层）

诉求原话：「把整一个监视画面都压成太小了……界面栏都可以做成透明的，把相机的画面按比例最大拓展，不想看就点一下缩回去」。

### 布局改动
- `root` 下直接 `stage`（`match_parent`）承画面，`preview` 默认 `fitCenter`：保相机比例、高度吃满整屏。
  曾试 `centerCrop` 裁切填满，被否（「比例跟相机就不一样了」），改为面板里「完整 / 铺满」一键切换，默认完整。
- `topBar` 用 `scrim_top` 渐变、`dock` 用 `scrim_bottom` 渐变，浮在画面上；`noticeBar` / `diagPanel` / `mask` / `flashBar` 全是浮层。
- 单击画面 = 收起/展开界面栏（替代原双击全屏），`toggleChrome()` 做 alpha + translationY 190 ms，收起后 `GONE` 防挡点击。

### 顺带修掉的两个真 bug
- **红框跑到黑边上**：`recFrame` 原先是 `stage` 的 `match_parent`，4:3 画面只占屏宽 61%，红框画在了左右黑边外。
  新增 `stageRect(imgW, imgH)` 按 `scaleType` 反算画面真实矩形，`layoutStageOverlays()` 把红框贴到该矩形、`recTag` 按 `topBar.height` 让位；图传尺寸一变（`onJpeg` 里比对 `frameW/frameH`）自动重贴。
- **一次报错遮罩永久挂着**：`update()` 默认 `maskTitle=""`，但轮询走 `screen.copy(cam = cam)`，数据类 copy 保留旧 `maskTitle` → 遮罩永不消失。
  修法：轮询三处 copy 显式清 `maskTitle`/`maskHint`；并把所有 READY 态的一次性错误从遮罩改走 `flashBar`，遮罩只留给 `derived`（离线 / 连接中 / 无相机 / 相机在 PLAY）。

### 可读性
- 顶栏五个小标（模式 / ISO / 快门 / 电量 / 剩余）加 `shadowColor="#B3000000"` + `shadowDy` + `shadowRadius="5"`，颜色提一档、字号 9sp → 10sp。
- `syncBelowTopBar()` 把 `noticeBar` / `diagPanel` 的 `topMargin` 设成 `topBar.height + 8`（实测 topBar 205px、面板顶 213）。

### 本版引入并随即在 v1.6.0 修掉的崩溃
为让画面吃到挖孔短边，把 `layoutInDisplayCutoutMode` 改 `ALWAYS` 并前移到 `setContentView` 之前 →
`immersive()` 里的 `window.insetsController` 在 DecorView 未创建时 NPE，**启动即崩**。

---

## v1.6.0（2026-12-21，崩溃修复 + 全界面复查）

### 崩溃修复（两个都要）
1. **顺序**：`immersive()` 从 `setContentView` 之前挪到之后。
2. **入口**：不用 `window.insetsController`（MIUI / Android 14 上它内部是 `mDecor.getWindowInsetsController()`，
   `mDecor` 为空时**先 NPE 再轮到 `?.`**，拦不住），改用 `window.decorView.windowInsetsController`
   —— `decorView` 的 getter 自己会 `installDecor()`，是安全入口。

### 画面偏心修正
- 症状：画面偏右，左黑边 495px / 右 405px（差 45px）。
- 根因：横屏挖孔占掉左侧 90px，`root` 只从 x=90 起算，4:3 画面在剩余区域居中。
- 修法：`FLAG_LAYOUT_NO_LIMITS` + `SYSTEM_UI_FLAG_LAYOUT_STABLE` + `cutoutMode=ALWAYS`（`setContentView` 之前设）。
- 实测：`root` 变成 `[0,0][2340,1080]`，画面 `x=450..1889`，**左 450 / 右 450 完全对称**。

### 界面复查后改掉的五处
| 问题 | 实测证据 | 改法 |
|---|---|---|
| ⚙ 面板横跨全屏、覆盖整个画面 | `diagPanel` 宽 2250px，输入框被拉到 1400px，按钮间隙巨大 | 面板改 `wrap_content` + 顶部居中，输入框 176dp 定宽 |
| 读数压在亮画面上读不清 | 录像亮画面下「模式 / ISO / 快门」几乎消失 | `scrim_top` / `scrim_bottom` 改三段渐变（顶 `#E6000000` → 60% 处 `#99000000` → 透明） |
| 圆形键压画面时认不出 | `bg_circle` 用 12% 白，亮画面上几乎隐形 | 改 `#73000000` 底 + `#40FFFFFF` 描边；`bg_chip` 改 `#A6000000` |
| 顶底栏左右边缘错 22px | 顶栏 `paddingHorizontal 16dp` vs 底栏 24dp | 底栏统一 16dp，与顶栏「已连接」、右上 ⚙ 齐边 |
| **相册网格列宽算错** | 横向空隙 ~110px、右侧空一条、第二行文件名被裁 | GridView 不给 `columnWidth` 时 `MATCH_PARENT` 子项被测成整屏宽 → 改为按屏宽自算列数（横屏 6 / 竖屏 3）+ `columnWidth=1` 交给 `STRETCH_COLUMN_WIDTH` 均分，格高按实际列宽 4:3 动态算 |

### 验收（真机 Mi 10 Pro，Android 14，横屏 2340×1080）
| 操作 | 结果 |
|---|---|
| 冷启动 | 不再崩溃，18 秒内出画面 |
| 首屏 | 4:3 画面 1440×1080 居中，左 450 / 右 450 黑边 |
| 点 ⚙ | 面板按内容宽居中，输入框 176dp，不再横跨全屏 |
| 点画面 | 顶底栏收走，只剩画面；再点回来 |
| 点 ●REC | 相机切 16:9（640×360），画面等比铺开，红框贴画面四边，`REC 00:00:05` 让开顶栏 |
| 点停止 | 回 4:3，红框消失，flash `录像已停止` |
| 「完整 / 铺满」切换 | 铺满态画面 0..2339 全屏、红框贴四边；切回完整恢复 450 对称 |
| 相册页 | 6 列 ×349px + 11px 间距，正好铺到 GridView 右边界 2290，每格都带「文件名 · MB」 |

`assembleDebug` 39 s 通过，APK 1,387,230 字节，已装机（versionCode 14 / 1.6.0）。
截图：`verify/v160-09-idle.png`（首屏居中）、`v160-10-rec.png`（录像红框）、`v160-06-panel2.png`（新面板）、
`v160-15-gallery4.png`（相册网格）、`v160-17-fill-rec.png`（铺满态）。

### 踩坑记录
- **`window.insetsController` 在 MIUI + Android 14 上会先 NPE**：就算 `setContentView` 已调用过也一样，
  安全入口是 `window.decorView.windowInsetsController`。
- **`FLAG_LAYOUT_NO_LIMITS` 是画面吃满挖孔的关键**：只改 `cutoutMode=ALWAYS`，`root` 仍从 x=90 起算（实测 495/405 偏心不变），
  加上这个 flag 才变成 `[0,0][2340,1080]`。
- **`GridView` 不设 `columnWidth` 时列宽会算错**：`MATCH_PARENT` 的 cell 被量成整屏宽，导致横向空隙、格高对不上、文件名被裁。

---

## v1.7.0 / v1.7.1（2026-12-21 晚，视频进相册 + 会话根因）

### v1.7.0：视频第一次被列出来、能下

- **`isVideo` 判定**：G9 的 DLNA 会列视频 `<item>` 但**既没有 `<upnp:class name=...>` 也没有任何 `<res>`**，
  照片必有 `<res>`。所以"无 res 即视频"是当前固件下唯一可用判据。
- **视频 URL 要自己拼**：`http://<cam>:50001/DO<8位id>.MOV`（id 形如 `01151622`，不带 DO 前缀）。
  `.MP4` 后缀 → 404（G9 只录 MOV）。
- **`X-CONVERT: SmallSize` 对 MOV 有效**（本轮最重要的协议发现）：
  同一地址带这个头，相机把**首帧当 JPEG** 吐出来 —— `640×360 / 44,251 字节`；
  `MediumSize` → `1920×1080 / 232,217 字节`。不带 → `X-FILE_SIZE` 是原片 110 MB。
  这就是官方 App 那张预览图的真身，G9 也认。
- `downloadResume()`：按已落盘字节发 `Range: bytes=<written>-`，遇 404/403 就 `toPlayMode()` + 重试。
- 缩略图改串行单 Job（30 个并发能把相机 HTTP 栈打死）。

### v1.7.1：治根因，整条链路跑通

**1. 僵尸会话（决定性）**
`playmode` 回 `ok` 但 `cammode` 一直是 `rec`，后来直接 `err_reject`，连 `accctrl` 都空响应。
根因：调试期反复 `am force-stop` 硬杀进程 → `onDestroy` 跑不到 → `stopstream` 从未发出 →
相机把会话一直占着。PanaControl 在 `stop()` 里写死过这条："不发 stopstream，之后每条命令都 err_busy 直到断电"。
- 新增 `releaseSessionBlocking()`（阻塞 + 3 s 超时），`onDestroy` 调用；保存 `staleSessionId`，即使相机已清空当前 ID 也拿旧 ID 补发。
- 验证：相机断电重启后，干净会话下**一次 `playmode` 就进 play**（`ok` + 6 s 后 `cammode>play`）。

**2. 模式切换节奏全错** → 改 PanaControl 实测值：两次尝试间隔 **8 s**；不再固定 `delay` 猜，
改 **0.8 s 轮询 `cammode` 等状态**，`rec` 稳住 2 s 才算到位。冷启动从反复失败变成一次成。

**3. 切 play 前先 `stopstream`**（+ 800 ms）：图传占着会话时 `playmode` 会被吞。

**4. 错误提示分类**：`err_reject`/`err_busy` → 提示断电重启相机；回 `ok` 模式不变 → 提示重试；其他 → 显示相机原文。

**5. 缩略图"滚到哪取到哪"**
原来取 `items.take(18)` —— 永远是最前 18 张照片，视频排在 1642 之后**永远轮不到**，所以视频格一直空。
改为串行队列 + GridView 滚动监听（前后各备 6 格），同一时刻只有一个请求在飞。

**6. play 看门狗（关键）**
实测相机进 play 后约 **10 秒**就自己漂回 rec，而列目录 + 串行取 18 张缩略图轻松超过 10 秒 ——
于是整页缩略图全空、外部 `curl` 同一个 URL 也回 **404**。
现在每 5 s 查 `cammode`，不在 play 就补一次，并把 404 过的格子排回队列重取（最多 3 次）。

### 真机验收（全部实跑）

| 项 | 结果 |
|---|---|
| 冷启动 | `accctrl #1 → ok_under_research_no_msg`、`#2 → ok`；`切 rec 第 1 次 → rec` |
| 进相册 | `切 play 第 1 次 → play`，一页 52 个文件列全 |
| 照片缩略图 | 首屏 18 格全有图 |
| 视频首帧 | 视频区 8 格（1642–1649）**全部出真画面** + ▶ |
| 照片下载 | `115-1600 (1).jpg`，6,320,640 字节 |
| **视频下载** | `115-1642.MOV` **146,893,056 字节 / 45 秒**；atom 链 `ftyp(24)+moov(204949)+free(57171)+mdat(146630912)`，末位与文件长度**差 0** |
| 返回监看 | `切 rec 第 1 次 → rec`，图传立即恢复 |

### 待办

- 相册页尚未做整体进度条 / Cancel 整批 / 单行 Try again（PanaControl Cards 页那套，已列入下一轮）。
- 同名不同大小加 `-2`、4 GB+ 标"只能读卡器"、`.part` 跨重启续传，均未做。
- 视频点开看 `MediumSize` 1080p 大图未做。


