# BiliGrab 1.9.11

一句话：**自检面板加两项硬证据 —— 目标链接在 yt-dlp 里的逐客户端调试行，
以及内置 QuickJS 到底能不能被执行的实测结果。**

---

## 为什么要加

1.9.10 修好引擎同步后，用户确认「解析引擎 2026.12.12」，但同一个视频仍然
`Video unavailable. This video is not available`。

2026 年 YouTube 的已知行为是：**当 yt-dlp 解不动播放器 JS 挑战时，它会返回
一句误导性的 "This video is not available"**，而视频本身是好的。所以现在
需要把「JS 运行时到底起没起来」和「YouTube 对每个客户端分别回了什么」
变成屏幕上的事实，而不是靠猜。

## 自检面板新增

### 1. 内置 QuickJS 执行实测

直接以进程方式执行 `<nativeLibraryDir>/libqjs.so --help`，输出：

```
exit=0　QuickJS version 2025-04-26 ...
```

或

```
执行失败：Permission denied
文件不存在：/data/app/.../lib/arm64/libqjs.so
```

三种结果对应三种完全不同的修法，以前在界面上根本区分不出来。

### 2. 目标链接的 yt-dlp 调试行

对当前输入链接跑一次 `-v`，过滤出：

- 每个播放器客户端各自的 `playability status`
- `JS challenge` / `nsig` / `PO Token` 相关行
- 最后的 `ERROR` / `WARNING`

最多 14 行，够截图、不啰嗦。

## 怎么读

| 自检结果 | 结论 |
|---|---|
| `JS runtimes: none` 或 JS Challenge 全 unavailable | 内置 QuickJS 没被 yt-dlp 识别 → 应用侧问题 |
| `exit=0　QuickJS version …` 但目标仍失败 | JS 通了，是出口 IP 或视频本身限制 |
| 各客户端 `playability status` 全是 `LOGIN_REQUIRED` | 出口 IP 被风控：换住宅节点或填 Cookies |
| 出现 `UNPLAYABLE` 且 reason 含国家/年龄 | 视频本身限制：需要对应账号的 Cookies |

## 安装

```powershell
adb install -r BiliGrab-1.9.11.apk
```

同签名（`5F:71:50:AA…`），可直接覆盖 1.9.10。
