# BiliGrab 交接文档 —— 1.9.10（YouTube 修复轮）

> 接手对象：另一个 AI / 另一个开发者。
> 本文档是 `docs/HANDOFF-1.9.2.md` 的增量：1.9.2 里仍然有效的构建、安装、
> 设备、Git、领域知识不再重复，**先读那份，再读这份**。
> 工作副本：`E:\codex项目目录\BiliGrab-Glass-Optimization\repo`（git `main`）。
> 远端：`https://github.com/308532806/BiliGrab`。

---

## 0. 三十秒速览

- 本轮目标：修「YouTube 下载不了」。用户报错原文：
  `ERROR: [youtube] uYxv5VMLoD4: Video unavailable. This video is not available`，
  应用把它显示成「这个视频不可用 —— 可能已被删除、设为私有，或限制了地区」。
- 结论：**视频没被删**（oEmbed 能拿到标题），是出口 IP 被 YouTube 风控时
  客户端回的误导性文案，而旧版客户端阶梯根本没重试、错误文案还把它说成删稿。
- **1.9.9 用户实测仍然失败**，由此挖出第二个真坑：覆盖安装后
  youtubedl-android **不会**重新解压 `res/raw/ytdlp`（只在文件不存在时解压），
  所以机器上一直跑着 2026.08.19 的旧引擎，1.9.9 内置的 2026.12.12 从未生效。
  1.9.10 修掉了这个同步问题，并加了「网络自检」面板用于远程取现场。
- 1.9.9 与 1.9.10 均已推送到 `origin/main`；**尚未真机验证、尚未打 tag / 发布 Release**。
- 本地构建产物：`dist\BiliGrab-1.9.10.apk`（19,415,683 B，
  sha256 `63130c449c815e1df5e8f078f261c304d5c3b614d0662fdca7c947bd5f1c4209`，
  同名重编哈希会变）。
  签名与 1.9.4~1.9.9 同证书 `5F:71:50:AA…`，可直接覆盖安装。

## 1. 本轮改了什么

详细版见 `docs/release-notes-1.9.9.md`，概要：

| 项 | 内容 |
|---|---|
| 内置 yt-dlp | 2026.08.19 → **2026.12.12**（3,080,686 B，`res/raw/ytdlp`） |
| 客户端阶梯 | 按新版 `INNERTUBE_CLIENTS` 重排为五档：默认 → TV 系 → Web 系 → 免 JS 移动系 → all |
| 错误分类 | `clientRelated()` 新增 `video unavailable` / `this video is not available` / `sign in to confirm` / `not available in your country` |
| 错误文案 | `explain()` 把 `Video unavailable` 改成「两种读法」；PO token 文案按事实改写 |
| 可选 Cookies | 设置 → YouTube → Cookies：支持 `Cookie:` 请求头或 Netscape `cookies.txt` 全文，落 `cacheDir/yt-cookies.txt`，经 `--cookies` 传给 yt-dlp |
| 客户端记忆 | 记住上次成功的阶梯档位，下次从它开始试 |
| 诊断日志 | 解析失败时把完整 stderr（≤4000 字）+ 档位 + 是否带 cookies 写进 logcat |
| 同步项 | `scripts/fetch-vendor.ps1` 默认版本、CI 缓存 key、README、设置面板预览串 |

1.9.10 追加（详见 `docs/release-notes-1.9.10.md`）：

| 项 | 内容 |
|---|---|
| 引擎同步 | `ensureReady()` 新增 `syncBundledEngine()`：比「内置版本 vs 已解压版本」，内置更新才重解压，绝不回退用户的手动更新 |
| 网络自检 | 设置 → YouTube → 网络自检：引擎双版本、出口 IP/归属地、Cookies、JS 运行时、控制视频逐档结果、目标链接结果，可整段复制 |
| 版本读取 | 运行时解析 zipapp 里的 `yt_dlp/version.py`，不写死 Java 常量（避免和 `fetch-vendor.ps1` 各写一份而漂移） |

## 2. 一条必须记住的事实修正（1.9.8 之前写错了）

旧注释断言「本应用没有 JS 运行时（Deno / Node），yt-dlp 只会用 `visionos`」。
**这是错的。** youtubedl-android 0.18.1 的 `executeImpl` 每次调用都会自动追加：

```
--js-runtimes quickjs:<applicationInfo.nativeLibraryDir>/libqjs.so
```

而 `vendor/jni/arm64-v8a/libqjs.so` 是 **QuickJS 2025-04-26**（916,104 B，
ELF arm64），正好满足 yt-dlp quickjs provider 的最低版本要求（2023-12-09），
且 `--help` 输出能被 yt-dlp 的 `_jsruntime.py` 正确识别成 `quickjs`。
所以 n-sig 解得开，默认客户端也不是 `JSLESS` 那一档；2026.12.12 的默认是
`tv_samsung,visionos`（旧版 2026.08.19 是 `visionos,web`）。

验证方法（真机）：

```powershell
adb -s <serial> logcat -d | Select-String -Pattern 'JS Challenge Providers|js-runtimes|quickjs'
```

## 2.1 第二个真坑：覆盖安装不会换引擎

`youtubedl-android` 的 `init_ytdlp(ctx, dir)` 逻辑是「目标文件不存在才从
`res/raw/ytdlp` 解压」。覆盖安装 APK 不会删掉已解压文件，于是：

```
1.9.8 安装 → 解压 2026.08.19
升级 1.9.9（内置 2026.12.12）→ 文件已存在 → 不重新解压 → 继续跑 2026.08.19
```

这就是「装了新版还是不行」的直接原因。1.9.10 的 `syncBundledEngine()`
在每次进程初始化时比版本并覆盖。**以后每次更新内置 yt-dlp，这个机制自动生效，
不需要再提醒用户点「更新引擎」。**

## 3. 当前状态

- `main`：含 1.9.9 的两个提交 + 1.9.10 的同步/自检提交，已推送。
- `dist\BiliGrab-1.9.10.apk` 已构建，**未装到任何设备**。
- GitHub 上的最新 release 仍是 1.9.8。

> **1.9.11 追加**：用户确认引擎已是 2026.12.12 但仍报
> `Video unavailable. This video is not available`。2026 年 YouTube 的已知行为是
> 「解不动播放器 JS 挑战时回这句误导性文案」，所以自检面板又加了两项硬证据：
> ① 直接执行 `<nativeLibraryDir>/libqjs.so --help` 看退出码与版本行；
> ② 对目标链接跑 `-v`，过滤出每个客户端的 `playability status` 与
> `JS challenge` / `nsig` / `PO Token` / `ERROR` 行（≤14 行，便于截图）。
> 下一步动作：等用户把自检截图发来，按 §5 的顺序判断。

> **1.9.12 + 真机测试记录（2026-12-23，OPPO PDPT00 / Android 12 / Magisk root）**：
> 1.9.11 自检的「目标链接的 yt-dlp 调试行」抓不到内容 —— youtubedl-android 在
> exitCode≠0 时把 stderr 塞在异常 message 里抛出，已改为 try/catch 接 message。
> 真机结果：1.9.7→1.9.11 覆盖安装成功；引擎同步 2026.12.12 成功；
> JS runtimes quickjs-2025-04-26 / JS Challenge Providers quickjs（正常）；
> 控制视频 dQw4w9WgXcQ 档位 0/1/3/4 成功、144P 全链路下载 5,539,542 B MP4 成功；
> 目标 BaKnWm1TDXc 五档全 LOGIN_REQUIRED（Sign in to confirm you're not a bot）；
> 试 CPE 六个手动节点均 bot check（已恢复 Gemini自动优选）。
> 结论：同出口下 dQw4w9WgXcQ 可下、该 ASMR 视频被要求登录 → 按视频风控，
> 需登录 Cookies 或更干净出口。1.9.12 的 APK 与 1.9.11 同大小同签名。

## 4. 需要补的验证（按顺序）

1. **真机装包**（root，同 1.9.2 文档的命令；别 `pm uninstall`）。
2. **装完先进设置看「解析引擎」版本**：应为 `2026.12.12`。
   若仍显示 `2026.08.19`，说明 `syncBundledEngine()` 没生效，先查这个。
3. **同一个视频**（`https://youtu.be/uYxv5VMLoD4`）解析 → 下载 → 合流：
   - 预期：解析多花几秒（第一档可能仍被拒），然后某一档成功；
   - logcat 里应看到 `播放器客户端 … 解析成功` 与 `已挂载 YouTube cookies`（若填了）。
4. **网络自检面板**：设置 → YouTube → 网络自检，确认输出完整、可复制、
   滚动正常；重点看「已解压引擎 / APK 内置」两行是否一致、
   `JS Challenge Providers` 里 `quickjs` 是否 available。
5. **设置面板视觉**：新增的多行 Cookies 输入框（`etYtCookie`）在玻璃面板里
   的凹陷/高度/滚动是否正常（本轮没有设备，未做视觉验收）。
6. **Cookies 通路**：粘贴真实 `cookies.txt` 后，logcat 应出现
   `已挂载 YouTube cookies（N 字节）`，且解析不再报 `Sign in to confirm…`。
7. **B 站回归**：解析 + 下载一个 BV（`BV1GJ411x7h7`）确认没被误伤。
8. **客户端记忆**：解析成功后 `shared_prefs/biligrab.xml` 应出现
   `youtube_client_profile`。

## 5. 如果真机仍然失败

按证据往下走，不要猜：

0. **先让用户跑一次「网络自检」并复制结果** —— 没有 adb 时这是唯一的现场。
   一看「已解压/内置引擎」是否一致，二看控制视频是否全失败。
1. 从 logcat 拿完整 stderr（现在会完整落盘），看三件事：
   - `JS Challenge Providers:` 里有没有 `quickjs`;
   - 是不是所有档位都回同一句（那就是出口 IP 的问题）;
   - 有没有 `PO Token` 相关行。
2. 出口 IP 是机房段（机场/云主机）时，换住宅 IP 节点是唯一根治手段；
   Cookies 是次优解。
3. 仍要复现时，用桌面版同一份 yt-dlp 对照：
   `python dist\ytdlp-2026.12.12 --simulate -v --extractor-args "youtube:player_client=…" <url>`。

## 6. 下一步可做的优化（未做）

- Cookies 的获取引导：目前要用户自己从浏览器扩展导出，门槛偏高；
  可考虑「从剪贴板一键导入」的说明页或二维码传文件。
- 解析结果缓存（同一 URL 短时间内重复解析时省一次 Python 启动）。
- 解析过程的取消（用户中途换链接时杀掉 Python 进程）。
- 自检面板可以再补一项：直接判断目标视频是否 age-restricted / 地区限制
  （解析 `playabilityStatus` 的 reason，而不是只看报错文本）。
