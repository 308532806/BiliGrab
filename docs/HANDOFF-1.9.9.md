# BiliGrab 交接文档 —— 1.9.9（YouTube 修复轮）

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
- 修复已提交并推送到 `origin/main`（`e75c746`、`53e2892`），GitHub Actions
  run #81 构建通过；**尚未真机验证、尚未打 tag / 发布 Release**。
- 本地构建产物：`dist\BiliGrab-1.9.9.apk`（19,407,416 B，
  sha256 `a5a1a2a3ef732ec46b3bc7c426992ea85476d7548b8428d64ccaece71f925063`；
  2026-12-21 22:5x 构建，签名与 1.9.4~1.9.8 同证书 `5F:71:50:AA…`）。
  注意：同名 APK 重编一次哈希就变（zip 时间戳），这个值只能用来核对
  「是不是同一次构建」，不能用来判断源码有没有改动。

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

## 3. 当前状态

- `main`：`53e2892`（含 `e75c746` 与本轮 Cookies/记忆/日志改动），已推送。
- `dist\BiliGrab-1.9.9.apk` 已构建，**未装到任何设备**。
- GitHub 上的最新 release 仍是 1.9.8。

## 4. 需要补的验证（按顺序）

1. **真机装包**（root，同 1.9.2 文档的命令；别 `pm uninstall`）。
2. **同一个视频**（`https://youtu.be/uYxv5VMLoD4`）解析 → 下载 → 合流：
   - 预期：解析多花几秒（第一档可能仍被拒），然后某一档成功；
   - logcat 里应看到 `播放器客户端 … 解析成功` 与 `已挂载 YouTube cookies`（若填了）。
3. **设置面板视觉**：新增的多行 Cookies 输入框（`etYtCookie`）在玻璃面板里
   的凹陷/高度/滚动是否正常（本轮没有设备，未做视觉验收）。
4. **Cookies 通路**：粘贴真实 `cookies.txt` 后，logcat 应出现
   `已挂载 YouTube cookies（N 字节）`，且解析不再报 `Sign in to confirm…`。
5. **B 站回归**：解析 + 下载一个 BV（`BV1GJ411x7h7`）确认没被误伤。
6. **客户端记忆**：解析成功后 `shared_prefs/biligrab.xml` 应出现
   `youtube_client_profile`。

## 5. 如果真机仍然失败

按证据往下走，不要猜：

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
- 应用内「YouTube 自检」：引擎版本 + 代理连通性 + 测试视频逐档结果，
  一次性把现场信息收集齐（本轮因无设备，没加 UI）。
- 解析过程的取消（用户中途换链接时杀掉 Python 进程）。
