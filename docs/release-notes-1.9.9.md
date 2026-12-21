# BiliGrab 1.9.9

一句话：**修好「YouTube 下载不了」——内置 yt-dlp 更新到 2026.12.12，
播放器客户端按新版重排为五档重试，「Video unavailable」不再被当成「视频已删除」；
另外新增可选 Cookies 输入、记住上次成功的客户端档位、以及解析失败的完整日志。**

---

## 故障现象

1.9.8 被反馈：粘贴 YouTube 链接，解析直接失败，界面显示

```
无法连接到 YouTube
请检查网络连接或代理设置后重试
调用 yt-dlp 失败：这个视频不可用 —— 可能已被删除、设为私有，或限制了地区。

原始报错：ERROR: [youtube] uYxv5VMLoD4: Video unavailable. This video is not available
```

但同一时刻用 YouTube 官方 oEmbed 查这个视频，返回的是
`ASMR 失眠救星疯姐 1 小时宠溺耳朵…`（作者 Einfach ASMR）—— **视频根本没有被删**。

## 根因（三条，叠加在一起）

### 1. 内置 yt-dlp 落后四个月

1.9.8 的出厂内置版本是 `2026.08.19`，而 12 月上游已到 `2026.12.12`。
YouTube 侧每次调整播放器/签名，yt-dlp 都要跟着发版；这四个月的差距里
新增了 `tv_samsung` 客户端、改过默认客户端名单，也修了多处
「正常视频被回 Video unavailable」的解析路径。

### 2. 客户端阶梯不认识 `Video unavailable`

`YouTubeEngine.PLAYER_CLIENT_LADDER` 本来是四档重试，但只有
`clientRelated()` 认得出的错误才会往下走。名单里一直没有
`video unavailable` —— 尽管 `resolve()` 的注释里早就写着
「实测中 player_client=all 在同一个被风控的 IP 上返回的是 Video unavailable，
而视频本身明明没问题」。

结果就是：**第一档（默认客户端）一旦撞上这句话，阶梯直接终止**，
四档里另外三档从来没跑过。这不是"重试失败"，是"根本没重试"。

### 3. 错误文案把风控说成了删稿

`explain()` 把 `video unavailable` 翻成「可能已被删除、设为私有，或限制了地区」。
对于被风控的机房 / VPN 出口，这句话是错的 —— 用户会以为视频没了，
跑去换链接、换视频，问题永远修不掉。

### 附带纠正：本应用其实是有 JS 运行时的

旧注释断言「本应用没有 JS 运行时（Deno / Node）」，据此推断 yt-dlp 只会用
`visionos` 一个客户端。这条结论是错的：youtubedl-android 0.18.1 的
`executeImpl` 会给每次调用自动追加

```
--js-runtimes quickjs:<nativeLibraryDir>/libqjs.so
```

而 APK 的 `lib/arm64-v8a/libqjs.so` 就是 **QuickJS 2025-04-26**（满足 yt-dlp
的 quickjs provider 最低版本要求），n-sig 解得开。所以 2026.12.12 的默认客户端
是 `tv_samsung,visionos`，不是免 JS 那一档。注释已按事实改写。

## 改了什么

### 1. 内置 yt-dlp 更新到 2026.12.12

- `vendor/res/raw/ytdlp`：3,080,686 字节，sha256 `64dc23fc…`
- `scripts/fetch-vendor.ps1` 的 `$YtDlpVersion` 默认值同步
- CI 缓存 key 改为 `…-ytdlp-2026.12.12-v1`

### 2. 播放器客户端阶梯重排为五档（依据 2026.12.12 的 `INNERTUBE_CLIENTS`）

| 档位 | 客户端 | 用意 |
|---|---|---|
| 0 | 不干预（默认 `tv_samsung,visionos`） | 干净 IP 上最快 |
| 1 | `tv_samsung,tv_downgraded,tv` | TV 系：cookie / PO token 策略最宽松 |
| 2 | `web_embedded,mweb,web_safari` | Web 系：内嵌播放器对风控容忍度最高 |
| 3 | `android_vr,ios_producer,ios,visionos` | 免 JS 解签的移动系（QuickJS 万一失效也能走） |
| 4 | `all` | 全量兜底 |

### 3. `clientRelated()` 补上「同名不同因」的错误

新增命中：`video unavailable`、`this video is not available`、
`sign in to confirm`（年龄门/机器人门其它写法）、`not available in your country`。

**代价写在这里**：确实被删/私有的视频现在也会多跑几档客户端、多等十几秒。
用「报一个错误结论」换这点时间不划算，所以接受。

### 4. 错误文案改准

- `Video unavailable` → 明说「两种读法」，并指出风控也会回这句，
  提示换住宅 IP 节点、或先在设置里更新引擎；
- `PO token` → 纠正为「内置 QuickJS 只解 JS 签名，生成不了 PO token」，
  不再说「本应用没有 JS 运行时」。

### 5. 文档/资源同步

README、设置面板的预览串（`解析引擎 2026.12.12`）、空白版本说明一并更新。

## 顺带做的三件事（都是为「被风控」这条路径服务的）

### A. 可选 Cookies（设置 → YouTube → Cookies）

风控的根治手段是「让请求带上登录态」。设置里新增一个多行输入框，两种写法都收：

- 浏览器里复制的 `Cookie: SID=…; HSID=…` 请求头；
- 浏览器扩展导出的 Netscape `cookies.txt` 全文（含制表符，原样透传）。

请求头写法会按 `.youtube.com` / `.google.com` 两个域展开 —— 只写一边会出现
「配了 cookie 但 yt-dlp 还是匿名」。文件落在应用私有缓存目录，不写外部存储。
填了之后 yt-dlp 会切换到已登录客户端（`tv_downgraded,web`），
年龄限制视频、以及机房 / VPN 出口的通过率都更高。清空即恢复匿名。

### B. 记住上次成功的客户端档位

风控是按出口 IP 的：同一台设备在同一个网络上，往往「哪一档能用」是稳定的。
解析成功时记下档位，下次直接从那一档开始试，不再每次都从第一档撞过去 ——
每次失败都要起一次 Python，四五个来回就是十几秒。

### C. 解析失败时把完整 yt-dlp stderr 写进 logcat

界面上只显示前 300 字。JS 运行时有没有被识别、YouTube 到底回了哪句
playability 状态，只在完整输出里。现在失败日志会带客户端档位、是否带 cookies，
并保留最多 4000 字原文，方便远程排查。

## 验证记录

- 源码层：`git diff --stat` 见提交；`YouTubeEngine.java` 编译进 APK 通过（构建脚本 javac/d8 全绿）。
- 包内容：`res/raw/ytdlp` = 3,080,686 B / sha256 `64dc23fc…`，与 GitHub Release
  `2026.12.12` 的官方 zipapp 逐字节一致。
- 真机：见发布时的版本说明补充（解析 → 画质列表 → 下载 → 合流）。

## 下载与安装

见本页附件 `BiliGrab-1.9.9.apk`（versionCode 10909，minSdk 26）。

```powershell
adb install -r BiliGrab-1.9.9.apk
```

## ⚠️ 签名说明（重要）

1.9.9 继续使用 1.9.4 ~ 1.9.8 的同一把原始密钥（证书 SHA-256 前缀 `5F:71:50:AA…`）。

- 从 **1.9.4 ~ 1.9.8** 升级：直接覆盖安装；
- 从 **1.9.2 / 1.9.3** 升级：签名不匹配，需先卸载一次；
- 从 **1.9.1 及更早**（原始密钥）升级：直接覆盖安装。

## 如果更新后仍然失败

按这个顺序排查，别先怀疑视频：

1. **设置 → 「更新引擎」**：确认引擎版本显示 `2026.12.12` 或更新；
2. **换一个出口 IP**：机场/云主机的 IP 段被 YouTube 风控是常态，
   住宅 IP 节点成功率明显更高；解析和下载最好走同一个出口；
3. **把 logcat 里的原始报错发出来**：`ERROR: [youtube] ...` 这一行原文，
   比界面上的转述有用得多。
