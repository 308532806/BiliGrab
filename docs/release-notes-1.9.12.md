# BiliGrab 1.9.12

一句话：**修好 1.9.11 自检里「目标链接的 yt-dlp 调试行」抓不到内容的问题**
（youtubedl-android 在 exitCode≠0 时把 stderr 原文塞在异常 message 里抛出，
原代码只接了正常 return 的 getErr）。同时记录 1.9.11 在真机上的实测结论。

---

## 修了什么

`YouTubeEngine.verboseTargetLines()` 与 `runtimeSummary()`：

```
try { resp = execute(req); err = resp.getErr(); }
catch (Throwable t) { err = t.getMessage(); }   // ← 新增这条
```

之前 `verboseTargetLines` 对目标链接（必然失败 exitCode=1）直接 `execute()` →
抛出的异常里就是完整的 `-v` stderr，但被上层的 catch 当「抓取失败:」截断成 240 字。
现在两种来源都接住并过滤，自检能正常显示：

```
[debug] [youtube] BaKnWm1TDXc: tv_samsung player response playability status: LOGIN_REQUIRED
[debug] [youtube] BaKnWm1TDXc: visionos player response playability status: LOGIN_REQUIRED
ERROR: [youtube] BaKnWm1TDXc: Sign in to confirm you're not a bot...
```

## 真机测试结论（1.9.11/1.9.12，OPPO PDPT00 / Android 12 / Magisk root）

- 从 1.9.7 覆盖安装 1.9.11：成功（同签名）。首次启动自动解压 2026.12.12；
  自检「已解压引擎 2026.12.12 / APK 内置 2026.12.12」一致。
- `JS runtimes: quickjs-2025-04-26`、`JS Challenge Providers: … quickjs`、直接执行
  `libqjs.so --help` 有版本行 → **QuickJS 正常运行**。
- 控制视频 `dQw4w9WgXcQ`：档位 0/1/3/4 成功（8 个画质），档位 2（web_embedded,
  mweb, web_safari）失败。
- 目标视频 `BaKnWm1TDXc`：档位 0 起全部 `LOGIN_REQUIRED` →
  `Sign in to confirm you're not a bot`；app 正常走完五档后报错。
- 控制视频 144P 全链路：解析 → 下载 → 5,539,542 B MP4（moov/avc1/mp4a）→
  `Movies/BiliGrab/…mp4`，界面显示「已保存到…」→ **整条管线 OK**。
- 换 CPE 手动节点 6 个（HK01/SG01/US01/UK01/TW01/JP-CTCU01）→ 全部 bot check；
  已恢复原选择（国外选择=Gemini自动优选）。
- 同一出口下 dQw4w9WgXcQ 可下、这条 ASMR 视频被要求登录 → **按视频风控**。
  要下这条视频需要登录态 Cookies 或更干净的出口。
