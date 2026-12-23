package com.biligrab.downloader;

import android.content.Context;
import android.util.Log;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * YouTube 解析引擎。
 *
 * <p><b>为什么这里要挂一个 Python 解释器。</b>
 * B 站是纯 HTTP + 几个哈希签名就能解决的（见 {@link WbiSigner}），
 * 但 YouTube 不是：它的每个媒体地址都包在 {@code signatureCipher} 里，
 * 要跑一段每次发布都重新混淆过的 JavaScript 才能还原出真实 URL。
 * 实测 {{@code https://www.youtube.com/watch?v=...}} 的
 * {@code ytInitialPlayerResponse}，27 个格式**全部**是 signatureCipher，
 * 没有一个带明文 {@code url} 字段；InnerTube 的 player 接口也被挡
 * （WEB 返回 UNPLAYABLE，ANDROID 返回 400，TVHTML5 提示客户端不再受支持）。</p>
 *
 * <p>所以这里的做法是：不自己重写解密，而是把 yt-dlp 当作**解析器**用，
 * 让它把已经解好签的地址吐出来，下载和合流仍然走本应用自己的
 * {@link Http} + {@link MuxUtil} 管线。这样做的两个好处：
 * YouTube 改混淆时不需要跟着改代码，而且不需要打包 ffmpeg
 * （那正是同类应用动辄 60 MB 的原因）。</p>
 *
 * <p><b>刻意不使用 {@code YoutubeDL.getInfo()}。</b>
 * 那个方法走 Jackson 反序列化，而 Jackson 并不在 AAR 里（是 Maven 的传递
 * 依赖）。用它就得再塞进来约 2.5 MB 的 jackson-databind/core/annotations。
 * 这里改用 {@code execute()} 取原始 JSON，交给系统自带的 {@code org.json}
 * 解析 —— dex 里仍然引用着 ObjectMapper，但没有任何代码路径会去碰它。</p>
 */
public final class YouTubeEngine {

    private static final String TAG = "BiliGrab/YouTube";

    /**
     * yt-dlp 的 vcodec 字段形如 {@code avc1.640028} / {@code vp09.00.51.08} /
     * {@code av01.0.08M.08}，取点号前的部分判断编码族。
     */
    private static final String CODEC_AVC = "avc1";
    private static final String CODEC_VP9 = "vp9";
    private static final String CODEC_AV1 = "av01";

    private YouTubeEngine() {
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private static volatile boolean sInited;
    private static volatile String sInitError = "";
    /** 已解压出来的解释器版本，如 {@code 2025.11.12}。空串表示还没问过。 */
    private static volatile String sVersion = "";

    /**
     * 确保 Python 运行时与 yt-dlp 已就绪。
     *
     * <p>第一次调用会把 {@code res/raw/ytdlp}（约 3 MB）解压到应用私有目录，
     * 在千元机上是秒级但绝不适合主线程，务必放到后台线程调用。
     * 之后每次调用都只是读一个 volatile 标记。</p>
     *
     * @return 初始化失败时返回原因，成功返回空串
     */
    public static String ensureReady(Context ctx) {
        if (sInited) {
            return "";
        }
        synchronized (YouTubeEngine.class) {
            if (sInited) {
                return "";
            }
            if (!sInitError.isEmpty()) {
                return sInitError;
            }
            try {
                long t0 = System.currentTimeMillis();
                YoutubeDL.getInstance().init(ctx.getApplicationContext());
                long ms = System.currentTimeMillis() - t0;
                sInited = true;
                // 必须先置 sInited 再调：version() 会反过来走 ensureReady，
                // 顺序反了就是无限递归。
                syncBundledEngine(ctx);
                Log.i(TAG, "Python 运行时初始化完成，耗时 " + ms + "ms");
                return "";
            } catch (Throwable t) {
                // 这里必须吞 Throwable 而不是 Exception：
                // 原生库缺失会抛 UnsatisfiedLinkError（Error 而非 Exception），
                // 如果让它逃出去会直接崩掉整个应用。
                sInitError = describe(t);
                Log.e(TAG, "初始化失败: " + sInitError, t);
                return sInitError;
            }
        }
    }

    /** 引擎是否可用（会触发一次初始化）。 */
    public static boolean isAvailable(Context ctx) {
        return ensureReady(ctx).isEmpty();
    }

    /**
     * 已解压的 yt-dlp 版本，形如 {@code 2025.11.12}。
     *
     * <p>直接问解释器要，而不是查库的 SharedPreferences：库只在自己执行过更新
     * 之后才把版本号写进 prefs，全新安装时那个键是空的，界面会显示成空白。
     * 跑一次 {@code --version} 无论哪种情况都拿得到真值。</p>
     */
    public static String version(Context ctx) {
        if (!isAvailable(ctx)) {
            return "";
        }
        if (!sVersion.isEmpty()) {
            return sVersion;
        }
        try {
            YoutubeDLRequest req = new YoutubeDLRequest("--version");
            // --version 不是 URL，用这个重载可以避免把 "--version" 当地址解析
            YoutubeDLResponse resp = YoutubeDL.getInstance().execute(req);
            String out = resp == null ? null : resp.getOut();
            if (out != null) {
                for (String line : out.split("[\\r\\n]+")) {
                    String s = line.trim();
                    // yt-dlp 的版本号形如 2025.11.12 / 2025.11.12.232819(nightly)
                    if (s.matches("\\d{4}\\.\\d{2}\\.\\d{2}.*")) {
                        sVersion = s;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 yt-dlp 版本失败: " + t);
        }
        return sVersion;
    }

    /**
     * 覆盖安装新 APK 之后，把内置引擎同步到已经解压的那份上。
     *
     * <p><b>这是一个真实踩到的坑。</b>youtubedl-android 的 {@code init_ytdlp}
     * 只在目标文件**不存在**时才从 {@code res/raw} 解压。也就是说覆盖安装后，
     * 旧版解压出来的 yt-dlp 会一直留着：新 APK 里明明放了新引擎，用户跑的还是
     * 几个月前的旧引擎，升级看起来「没生效」。1.9.9 就撞上了这件事 ——
     * 出厂内置 2026.12.12，机器上却还在跑 2026.08.19。</p>
     *
     * <p>这里在初始化后比一次版本：内置的比已解压的新才重新解压；
     * 反之（用户点过「更新引擎」拿到更新的版本）保留用户的，绝不回退。</p>
     */
    private static void syncBundledEngine(Context ctx) {
        String bundled = bundledVersion(ctx);
        if (bundled.isEmpty()) {
            return;
        }
        String installed = version(ctx);
        if (!installed.isEmpty() && compareVersions(bundled, installed) <= 0) {
            return;
        }
        Log.i(TAG, "内置引擎 " + bundled + " 比已解压的 "
                + (installed.isEmpty() ? "（读不到版本）" : installed) + " 新，重新解压");
        if (installBundledEngine(ctx)) {
            sVersion = "";
            Log.i(TAG, "内置引擎已解压，当前版本 " + version(ctx));
        }
    }

    /** 把 APK 里的 {@code res/raw/ytdlp} 写到库使用的解压路径上。 */
    private static boolean installBundledEngine(Context ctx) {
        File dir = new File(new File(ctx.getNoBackupFilesDir(), YoutubeDL.baseName),
                YoutubeDL.ytdlpDirName);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "无法创建引擎目录 " + dir);
            return false;
        }
        File target = new File(dir, YoutubeDL.ytdlpBin);
        File tmp = new File(dir, YoutubeDL.ytdlpBin + ".bundled");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        try (InputStream in = ctx.getResources().openRawResource(R.raw.ytdlp);
             OutputStream out = new FileOutputStream(tmp)) {
            long n = Http.copy(in, out, null, -1L);
            if (n < 100_000L) {
                Log.w(TAG, "内置 yt-dlp 只有 " + n + " 字节，放弃替换");
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "解压内置 yt-dlp 失败: " + t);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
        if (!tmp.renameTo(target)) {
            Log.w(TAG, "替换 yt-dlp 失败");
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return true;
    }

    /**
     * 读 {@code res/raw/ytdlp} 里写的版本号。读不出来返回空串。
     *
     * <p>为什么要在运行时解析 zip 而不是写一个 Java 常量：常量会和
     * {@code scripts/fetch-vendor.ps1} 里的版本号各写一份，早晚会漂。
     * zipapp 前面还有一行 shebang，ZipInputStream 要求从本地文件头开始，
     * 所以得先跳过第一行。</p>
     */
    private static String bundledVersion(Context ctx) {
        try (InputStream raw = new BufferedInputStream(
                     ctx.getResources().openRawResource(R.raw.ytdlp))) {
            int b;
            while ((b = raw.read()) != -1) {
                if (b == '\n') {
                    break;
                }
            }
            try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(raw)) {
                java.util.zip.ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (!"yt_dlp/version.py".equals(e.getName())) {
                        continue;
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                    }
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("__version__\\s*=\\s*'([^']+)'")
                            .matcher(bos.toString("UTF-8"));
                    return m.find() ? m.group(1) : "";
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取内置 yt-dlp 版本失败: " + t);
        }
        return "";
    }

    /** 只比数字段：{@code 2026.12.12} 对比 {@code 2026.8.19} 也要正确。 */
    private static int compareVersions(String a, String b) {
        String[] x = a.split("[^0-9]+");
        String[] y = b.split("[^0-9]+");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int vx = versionSegment(x, i);
            int vy = versionSegment(y, i);
            if (vx != vy) {
                return vx < vy ? -1 : 1;
            }
        }
        return 0;
    }

    private static int versionSegment(String[] parts, int i) {
        if (parts == null || i >= parts.length || parts[i].isEmpty()) {
            return 0;
        }
        String s = parts[i];
        if (s.length() > 9) {
            s = s.substring(0, 9);
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 从 GitHub 拉取最新稳定版 yt-dlp 并替换本地本体。
     *
     * <p><b>为什么不直接用库的 {@code updateYoutubeDL}。</b>
     * 那个实现走 Jackson 的 {@code readTree(url)} 和
     * {@code FileUtils.copyURLToFile}，两者都用 JDK 默认网络栈，
     * <b>完全不认我们传进来的代理</b>。而需要更新的场景恰恰就是被墙的场景，
     * 所以它在这台机器上必然失败。这里改用本应用自己的 {@link Http} 下载，
     * 代理自然跟着走。</p>
     *
     * <p><b>为什么不查 GitHub 的 releases API。</b>
     * 那个接口未认证时每小时只有 60 次，按出口 IP 计算，实测直接返回 403。
     * 这里改成请求 {@code /releases/latest} 并**关闭自动重定向**，
     * 从 302 的 {@code Location} 头里解析出版本号 —— 同样是官方途径，
     * 但走的是网页而非 API，没有那个限流。</p>
     *
     * <p>替换的是 {@code <noBackupFilesDir>/youtubedl-android/yt-dlp/yt-dlp}
     * 这一个文件 —— 与库 {@code init_ytdlp} 使用的是同一个路径。</p>
     *
     * @return 更新后的版本号
     */
    public static String updateYtDlp(Context ctx, String proxySpec) throws IOException {
        String err = ensureReady(ctx);
        if (!err.isEmpty()) {
            throw new IOException(err);
        }
        java.net.Proxy proxy = Http.parseProxy(proxySpec);
        String current = version(ctx);

        // 1) 请求 /releases/latest，只看它把我们指到哪里
        String latestPage = "https://github.com/yt-dlp/yt-dlp/releases/latest";
        String tag;
        HttpURLConnection c = Http.open(latestPage, null, false, proxy);
        // Http.open 默认开着重定向，这里必须关掉，否则拿不到 Location
        c.setInstanceFollowRedirects(false);
        try {
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            if (loc == null || loc.isEmpty()) {
                throw new IOException("GitHub 没有返回跳转地址（HTTP " + code + "）。"
                        + hintFor(code, proxySpec));
            }
            tag = loc.replaceAll("/+$", "");
            int slash = tag.lastIndexOf('/');
            if (slash >= 0) {
                tag = tag.substring(slash + 1);
            }
            if (!tag.matches("[0-9][0-9.]*.*")) {
                throw new IOException("无法从 " + loc + " 解析出版本号");
            }
        } finally {
            c.disconnect();
        }

        // 已经是最新就不用白下 3 MB
        if (tag.equals(current)) {
            Log.i(TAG, "yt-dlp 已是最新（" + tag + "），无需更新");
            return current;
        }

        // 2) 下到缓存目录，成功后再替换，避免下到一半把能用的版本毁掉
        String downloadUrl = "https://github.com/yt-dlp/yt-dlp/releases/download/"
                + tag + "/yt-dlp";
        File cache = new File(ctx.getCacheDir(), "yt-dlp.new");
        HttpURLConnection d = Http.open(downloadUrl, null, false, proxy);
        try {
            int code = d.getResponseCode();
            if (code >= 400) {
                throw new IOException("下载 yt-dlp 失败：HTTP " + code + "。" + hintFor(code, proxySpec));
            }
            long expected = d.getContentLength();
            try (InputStream in = d.getInputStream();
                 OutputStream out = new FileOutputStream(cache)) {
                long n = Http.copy(in, out, null, expected);
                if (expected > 0 && n < expected) {
                    throw new IOException("下载不完整：期望 " + expected + " 字节，实际 " + n);
                }
                if (n < 100_000L) {
                    // 正常情况下是 3 MB 左右的 zipapp。太小说明下到的是
                    // 一个错误页面，装上去会让引擎彻底不能用。
                    throw new IOException("下载到的文件只有 " + n + " 字节，不是有效的 yt-dlp");
                }
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            cache.delete();
            throw e;
        } finally {
            d.disconnect();
        }

        // 3) 替换。路径与库的 init() 完全一致，它下次启动就会用新文件。
        File ytdlpDir = new File(new File(ctx.getNoBackupFilesDir(), YoutubeDL.baseName),
                YoutubeDL.ytdlpDirName);
        if (!ytdlpDir.exists() && !ytdlpDir.mkdirs()) {
            throw new IOException("无法创建目录 " + ytdlpDir);
        }
        File binary = new File(ytdlpDir, YoutubeDL.ytdlpBin);
        File old = new File(ytdlpDir, YoutubeDL.ytdlpBin + ".old");
        //noinspection ResultOfMethodCallIgnored
        old.delete();
        if (binary.exists() && !binary.renameTo(old)) {
            throw new IOException("无法备份现有 yt-dlp");
        }
        if (!copyFile(cache, binary)) {
            // 替换失败就把旧的换回来，不要留下一个半残的状态
            //noinspection ResultOfMethodCallIgnored
            binary.delete();
            //noinspection ResultOfMethodCallIgnored
            old.renameTo(binary);
            //noinspection ResultOfMethodCallIgnored
            cache.delete();
            throw new IOException("写入 yt-dlp 失败，已回滚到原版本");
        }
        //noinspection ResultOfMethodCallIgnored
        old.delete();
        //noinspection ResultOfMethodCallIgnored
        cache.delete();

        sVersion = "";
        String v = version(ctx);
        Log.i(TAG, "yt-dlp 已更新到 " + tag + "（解释器报告 " + v + "）");
        return v.isEmpty() ? tag : v;
    }

    /** 把 HTTP 状态码翻译成「怎么办」，而不是只丢一个数字给用户。 */
    private static String hintFor(int code, String proxySpec) {
        boolean noProxy = proxySpec == null || proxySpec.trim().isEmpty();
        if (code == 403 || code == 429) {
            return "GitHub 暂时拒绝了这个出口 IP，过几分钟再试。";
        }
        if (code == 404) {
            return "发布页面不存在，可能上游改了发布方式。";
        }
        if (noProxy) {
            return "GitHub 在部分网络下无法直连，请在设置里填代理后重试。";
        }
        return "请确认代理 " + proxySpec + " 可用。";
    }

    private static boolean copyFile(File src, File dst) {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            Http.copy(in, out, null, -1L);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "复制 yt-dlp 失败: " + e);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    /**
     * 解析结果。
     *
     * <p>YouTube 的元数据和流是同一趟取回来的，分两个对象返回只是为了让
     * 上层能直接复用 B 站那套「{@code Model.Video} + {@code PlayInfo}」渲染路径。</p>
     */
    public static final class Result {
        public final Model.Video video = new Model.Video();
        public final Model.PlayInfo play = new Model.PlayInfo();
    }

    /**
     * 解析一个 YouTube 链接，返回可下载的流。
     *
     * <p>返回的 {@link Model.PlayInfo} 复用 B 站那套结构，但 {@code quality}
     * 字段的语义不同：B 站是 qn 枚举（16/32/64/80/112…），YouTube 这边直接
     * 用**画面高度**（144/240/360/480/720/1080/1440/2160）。两者不会混淆，
     * 因为 B 站 qn 最大到 127，而 YouTube 的最低档是 144。</p>
     *
     * <p>阻塞调用，必须放在后台线程。</p>
     *
     * @param proxySpec {@code host:port} 形式的代理，空串表示直连。
     *                  YouTube 在中国大陆无法直连，不填会以
     *                  {@code [Errno 110] Connection timed out} 失败。
     */
    public static Result resolve(Context ctx, String url, String proxySpec) throws IOException {
        String err = ensureReady(ctx);
        if (!err.isEmpty()) {
            throw new IOException(err);
        }

        final Prefs prefs = new Prefs(ctx);
        final String cookiePath = writeCookieFile(ctx, prefs.youtubeCookie());
        final int profiles = PLAYER_CLIENT_LADDER.length;
        // 上次成功的档位优先。失败过的档位记忆没有意义 ——
        // 换网络 / 换节点之后，"哪一档能用"会变，所以只记成功不记失败。
        int start = prefs.youtubeClientProfile();
        if (start < 0 || start >= profiles) {
            start = 0;
        } else if (start > 0) {
            Log.i(TAG, "上次解析成功的是第 " + start + " 档客户端，本次先从它试");
        }

        IOException first = null;
        IOException firstClientRelated = null;
        IOException last = null;
        for (int n = 0; n < profiles; n++) {
            // 从记住的档位开始，绕一圈把其余档位都覆盖到
            int i = (start + n) % profiles;
            String clients = PLAYER_CLIENT_LADDER[i];
            try {
                Result r = resolveOnce(ctx, url, proxySpec, clients, cookiePath);
                r.play.youtubeClientProfile = i;
                if (n > 0) {
                    Log.i(TAG, "换用播放器客户端 " + clients + " 后解析成功");
                }
                if (i != prefs.youtubeClientProfile()) {
                    prefs.setYoutubeClientProfile(i);
                }
                return r;
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
                last = e;
                boolean related = clientRelated(e.getMessage());
                if (related && firstClientRelated == null) {
                    firstClientRelated = e;
                }
                boolean more = n < profiles - 1;
                // 只有看着像风控 / 客户端问题时才继续往下试。
                // 真正私有的视频回的是 "Private video. Sign in ..."，
                // 不在 clientRelated 的名单里，不会触发这条重试链。
                if (!more || !related) {
                    throw e;
                }
                Log.w(TAG, "客户端 " + clients + " 解析失败（" + shorten(e.getMessage(), 120)
                        + "），改用 " + PLAYER_CLIENT_LADDER[(i + 1) % profiles] + " 重试");
            }
        }

        // 全试完了还是不行。报**风控那一次**的错，因为那才是有话可说的那个。
        //
        // 后面的客户端有时会给出误导性的说法 —— 实测中 player_client=all 在同一个
        // 被风控的 IP 上返回的是 "Video unavailable"，而视频本身明明没问题。
        // 照原样报出去，用户会以为视频坏了，跑去换链接，白费功夫。
        if (firstClientRelated != null) {
            Log.w(TAG, "所有播放器客户端都被拒绝，以首次的判断为准");
            throw firstClientRelated;
        }
        throw first != null ? first : (last == null ? new IOException("yt-dlp 解析失败") : last);
    }

    /**
     * 阶梯式尝试的播放器客户端组合。第一项为 {@code null}，表示不干预、用 yt-dlp 自己的选择。
     *
     * <p>为什么要阶梯，而不是一次就传一组"好"的：</p>
     *
     * <p>先纠正一个曾经写在这里的错误结论：<b>本应用是有 JS 运行时的。</b>
     * youtubedl-android 0.18.1 的 {@code executeImpl} 会给每次调用自动追加
     * {@code --js-runtimes quickjs:<nativeLibraryDir>/libqjs.so}，而 libqjs.so
     * 是随 APK 的 JNI 目录下发的 QuickJS 2025-04-26（见 vendor/jni/&lt;abi&gt;/libqjs.so），
     * 正好满足 yt-dlp 的 quickjs provider 要求的版本。所以 n-sig 是解得开的，
     * 默认客户端也不是 {@code JSLESS} 那一档。</p>
     *
     * <p>yt-dlp 2026.12.12 在 JS 运行时可用时的默认客户端是
     * {@code tv_samsung,visionos}（旧版 2026.08.19 是 {@code visionos,web}）。
     * 机房 IP（机场、云主机上的 VPN）一旦被 YouTube 风控，这些客户端给出的
     * 结果是极具误导性的：可能是「Video unavailable. This video is not available」，
     * 也可能是解析成功但直链带 PO token 校验 —— 表现为**画质列表正常、一下载就 403**，
     * 而 CDN 还会报「签名失效」。同一个视频换一个客户端往往就正常了，
     * 所以不能把第一档的失败当成结论。</p>
     *
     * <p>换客户端往往能绕开：{@code web_embedded} / {@code tv} / {@code mweb}
     * 对同一个 IP 的容忍度并不一样。所以先试默认（干净 IP 上最快），
     * 失败且原因与客户端有关时再往下走。</p>
     *
     * <p>客户端名取自该版本 yt-dlp 的 {@code INNERTUBE_CLIENTS}，不是凭记忆写的：
     * {@code web, web_safari, web_embedded, web_music, web_creator, android, android_vr,
     * ios, ios_producer, visionos, mweb, tv, tv_downgraded, tv_samsung, tv_simply}。
     * 第三档刻意只放免 JS 解签的客户端（{@code REQUIRE_JS_PLAYER=False}），
     * 万一某台设备上 QuickJS 没被识别出来，还有一档能走。
     * 末项 {@code all} 是 yt-dlp 自己支持的取值，会把允许的客户端全试一遍。</p>
     */
    private static final String[] PLAYER_CLIENT_LADDER = {
            null,
            "tv_samsung,tv_downgraded,tv",
            "web_embedded,mweb,web_safari",
            "android_vr,ios_producer,ios,visionos",
            "all",
    };

    /**
     * 这个失败原因是否可能靠换客户端解决。
     *
     * <p>认识两类特征：一是风控与播放器相关的（换客户端真的可能变好），
     * 二是「Video unavailable」这种<b>同名不同因</b>的文案 —— 它既可能是视频
     * 真的没了，也可能是出口 IP 被风控时客户端随口给的一句话。
     * 后者必须重试：否则一个正常的视频会被判死，用户只能拿到一句
     * 「已被删除、设为私有」的错误结论（1.9.8 之前的真实投诉就是这样来的）。
     * 代价是确实被删的视频要多跑几档客户端、多等十几秒 ——
     * 用「报错误结论」换这点时间不划算。</p>
     */
    private static boolean clientRelated(String msg) {
        if (msg == null || msg.isEmpty()) {
            return false;
        }
        String m = msg.toLowerCase(Locale.US);

        // 403 / 410 单独认，不看它们前面写的是什么。
        //
        // 这一条是踩出来的，而且代价很大：原来是靠 "http error 403"、
        // "403 forbidden" 这类**词组**去认，结果两种真实文案一个都命不中：
        //
        //   应用自己的文案（CDN 直接拒绝）：
        //       "YouTube CDN 返回 HTTP 403。"     ← 是 "http 403"，没有 error
        //   代理隧道被拒（走代理时的常见形态）：
        //       "Unexpected response code for CONNECT: 403"  ← 没有 http，也没有 forbidden
        //
        // 也就是说那两条重试分支从来没触发过 —— 用户看到的「重新解析一次再下载」
        // 提示里承诺的事，代码一次都没做过。
        //
        // 教训是：靠措辞去认错误，漏掉的写法只会越来越多；状态码本身才是稳定的。
        //
        // 410 一并认下：googlevideo 的地址过期时回的就是 Gone，
        // 而「重新解析换一条新地址」恰好正是那种情况该做的事。
        if (hasStatus(m, "403") || hasStatus(m, "410")) {
            return true;
        }

        String[] marks = {
                "not a bot",              // Sign in to confirm you're not a bot
                "sign in to confirm",     // 年龄门 / 机器人门的其它写法
                // 被风控的客户端对一个正常视频也会回这句（见 resolve() 的说明）
                "video unavailable",
                "this video is not available",
                // 区域限制：换个客户端 / 换个出口有时就能拿到流
                "not available in your country",
                "po token", "po_token", "potoken",
                "unable to extract", "failed to extract",
                "player response",
                "nsig",
                "forbidden",              // 有些路径只回这个字，不带码
                "content is not available",
                "only images are available",
                "requested format is not available",
                "no formats",
        };
        for (String k : marks) {
            if (m.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code m} 里是否出现了独立的状态码 {@code code}。
     *
     * <p>要求两侧都不是数字，否则 {@code 403} 会命中 {@code 1403} 或
     * {@code 4031} 这类无关数字 —— 那样判断就变成瞎猜了。</p>
     */
    private static boolean hasStatus(String m, String code) {
        int from = 0;
        while (true) {
            int i = m.indexOf(code, from);
            if (i < 0) {
                return false;
            }
            int end = i + code.length();
            boolean leftOk = i == 0 || !Character.isDigit(m.charAt(i - 1));
            boolean rightOk = end >= m.length() || !Character.isDigit(m.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = i + 1;
        }
    }

    /** 阶梯里一共有几档播放器客户端。下载阶段靠它判断还有没有下一档可换。 */
    public static int clientProfiles() {
        return PLAYER_CLIENT_LADDER.length;
    }

    /** 第 {@code index} 档客户端的可读名字，仅用于日志。 */
    public static String clientProfileName(int index) {
        if (index < 0 || index >= PLAYER_CLIENT_LADDER.length) {
            return "(" + index + ")";
        }
        String c = PLAYER_CLIENT_LADDER[index];
        return c == null ? "默认" : c;
    }

    /**
     * 这个失败原因是否与播放器客户端有关。
     *
     * <p>下载阶段用它判断「是要换客户端重来，还是这个视频本来就没戏」。</p>
     */
    public static boolean isClientRelated(String message) {
        return clientRelated(message);
    }

    /**
     * 用指定档位的播放器客户端解析。
     *
     * <p>给下载阶段用：某条流在 CDN 那边栽了，换一档客户端重新拿一次直链。
     * 注意这里**不做阶梯循环** —— 调用方自己决定往哪走，否则很容易
     * 变成「重试里套重试」，一次失败要跑十几遍 Python。</p>
     */
    public static Result resolveWithClient(Context ctx, String url, String proxySpec,
                                           int profile) throws IOException {
        String err = ensureReady(ctx);
        if (!err.isEmpty()) {
            throw new IOException(err);
        }
        if (profile < 0 || profile >= PLAYER_CLIENT_LADDER.length) {
            throw new IOException("播放器客户端档位越界：" + profile);
        }
        String cookiePath = writeCookieFile(ctx, new Prefs(ctx).youtubeCookie());
        Result r = resolveOnce(ctx, url, proxySpec, PLAYER_CLIENT_LADDER[profile], cookiePath);
        r.play.youtubeClientProfile = profile;
        return r;
    }

    /**
     * 用指定的播放器客户端组合解析一次。
     *
     * @param playerClients {@code --extractor-args youtube:player_client=} 的取值，
     *                      {@code null} 表示不加这个参数
     */
    private static Result resolveOnce(Context ctx, String url, String proxySpec,
                                      String playerClients, String cookiePath) throws IOException {
        YoutubeDLRequest req = new YoutubeDLRequest(url);
        // --dump-single-json：把解析结果整个吐成一行 JSON，不下载任何字节。
        // 这是把 yt-dlp 当「纯解析器」用的关键。
        req.addOption("--dump-single-json");
        req.addOption("--skip-download");
        // 一个播放列表链接不该变成几十个解析任务
        req.addOption("--no-playlist");
        req.addOption("--no-warnings");
        // 不要加 --no-call-home：那是 youtube-dl 时代的遗留选项，
        // 现行 yt-dlp 已标记为 deprecated，传了只会在 stderr 多一行警告。
        req.addOption("--socket-timeout", "20");
        req.addOption("--retries", "3");

        // 代理必须通过 --proxy 传给 Python。Android 的「全局 HTTP 代理」
        // 只对 Java 层的网络栈生效，Python 的 urllib 完全不看那个设置，
        // 所以光在系统设置里配代理是没用的。
        if (proxySpec != null && !proxySpec.trim().isEmpty()) {
            String p = proxySpec.trim();
            req.addOption("--proxy", p.startsWith("http") ? p : "http://" + p);
        }

        // 指定播放器客户端。不加就等于让 yt-dlp 走默认，
        // 而在没有 JS 运行时的 Android 上那份默认只有一个 visionos。
        if (playerClients != null && !playerClients.isEmpty()) {
            req.addOption("--extractor-args", "youtube:player_client=" + playerClients);
        }

        // Cookies 是可选的一档退路：出口 IP 被风控时，匿名请求会吃
        // "Sign in to confirm you're not a bot"，而带登录态的请求能走到
        // 已登录客户端。这里传的是临时文件路径 —— yt-dlp 只读不改。
        if (cookiePath != null) {
            req.addOption("--cookies", cookiePath);
        }

        YoutubeDLResponse resp;
        try {
            // 这个重载不带进度回调，因此不会碰到 kotlin.jvm.functions.Function3。
            // 下载进度由本应用自己的管线负责，本来也不需要它。
            resp = YoutubeDL.getInstance().execute(req);
        } catch (Throwable t) {
            throw new IOException("调用 yt-dlp 失败：" + describe(t), t);
        }

        if (resp == null) {
            throw new IOException("yt-dlp 没有返回结果");
        }
        String out = resp.getOut();
        if (resp.getExitCode() != 0 || out == null || out.trim().isEmpty()) {
            String e = resp.getErr();
            // 界面上只显示前 300 字，排查时需要完整那一段 ——
            // JS 运行时有没有被识别、YouTube 到底回了哪句 playability 状态，
            // 都只在完整 stderr 里。logcat 里留一份，省得下次再复现一遍。
            if (e != null && !e.trim().isEmpty()) {
                Log.w(TAG, "yt-dlp 解析失败（客户端=" + (playerClients == null ? "默认" : playerClients)
                        + (cookiePath != null ? "，带 cookies" : "")
                        + "）：\n" + shorten(e, 4000));
            }
            throw new IOException("yt-dlp 解析失败：" + shorten(e == null ? "" : e, 300));
        }

        JSONObject root;
        try {
            // --dump-single-json 正常输出一行，但个别版本会带额外的日志前缀，
            // 所以从第一个 '{' 开始截。
            int brace = out.indexOf('{');
            if (brace < 0) {
                throw new IOException("yt-dlp 输出里没有 JSON");
            }
            root = new JSONObject(out.substring(brace));
        } catch (Exception e) {
            throw new IOException("yt-dlp 输出的 JSON 无法解析：" + shorten(out, 200), e);
        }

        return build(root, url);
    }

    // ------------------------------------------------------------------
    // JSON → Model
    // ------------------------------------------------------------------

    private static Result build(JSONObject root, String pageUrl) throws IOException {
        Result result = new Result();
        Model.PlayInfo info = result.play;
        info.fromYouTube = true;

        info.videos.clear();
        info.audios.clear();
        info.qualities.clear();

        String title = root.optString("title", "");
        if (title.isEmpty()) {
            title = root.optString("fulltitle", "未命名视频");
        }
        long duration = root.optLong("duration", 0L);

        // 填视频元数据。字段名沿用 B 站的叫法，好让界面上的渲染路径完全复用：
        // owner 对应频道名，cover 对应封面图，pages 塞一个占位分 P。
        result.video.title = title;
        result.video.owner = root.optString("uploader", root.optString("channel", ""));
        result.video.cover = root.optString("thumbnail", "");
        result.video.desc = root.optString("description", "");
        result.video.duration = (int) duration;
        String vid = root.optString("id", "");
        result.video.bvid = vid;
        Model.Part part = new Model.Part();
        part.index = 1;
        part.title = title;
        part.duration = (int) duration;
        result.video.pages.add(part);

        JSONArray formats = root.optJSONArray("formats");
        if (formats == null || formats.length() == 0) {
            throw new IOException("yt-dlp 没有返回任何可用格式，视频可能被限制或需要登录");
        }

        // 同一个高度会有多种编码，按「MediaMuxer 能不能封装」排序取优。
        // H.264 在 MP4 里是铁定能封的；VP9 从 API 24 起可以；AV1 要 API 29。
        // 所以同一分辨率优先选 avc1 —— 画质档位再多，合不出文件也没意义。
        LinkedHashMap<Integer, Model.Stream> pickVideo = new LinkedHashMap<>();
        LinkedHashMap<Integer, Integer> pickRank = new LinkedHashMap<>();
        // 两种容器各留一条最佳音轨。MP4 收 AAC 不收 Opus，WebM 反过来，
        // 所以必须分开挑 —— 只留一条会让高画质那一档没有可用的音轨。
        Model.Stream bestAudioMp4 = null;
        Model.Stream bestAudioWebm = null;
        int bestMp4Rank = -1;
        int bestWebmRank = -1;
        // 已经合体的渐进式 MP4（itag 18 之类），预览要用它
        Model.Stream progressive = null;

        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null) {
                continue;
            }
            // m3u8/直播清单不是直链，本应用的下载管线处理不了，跳过
            String proto = f.optString("protocol", "");
            if (proto.contains("m3u8") || proto.startsWith("rtmp")) {
                continue;
            }
            String fileUrl = f.optString("url", "");
            if (fileUrl.isEmpty()) {
                // 走到这里说明签名没解出来。不静默跳过：这通常意味着
                // 内置的 yt-dlp 版本已经过期，用户需要知道并去更新。
                Log.w(TAG, "格式 " + f.optString("format_id", "?") + " 没有解出直链，已跳过");
                continue;
            }

            String vcodec = f.optString("vcodec", "none");
            String acodec = f.optString("acodec", "none");
            boolean hasVideo = !"none".equals(vcodec) && !vcodec.isEmpty();
            boolean hasAudio = !"none".equals(acodec) && !acodec.isEmpty();

            Model.Stream s = new Model.Stream();
            s.url = fileUrl;
            readHeaders(f, s);
            s.mimeType = f.optString("ext", "");
            s.height = f.optInt("height", 0);
            s.width = f.optInt("width", 0);
            // quality 用画面高度填充。PlayInfo.videoByQuality() 是按 quality
            // 匹配的，不设就会永远匹配不到（真机上表现为每条流都显示 0P）。
            s.quality = s.height;
            s.bandwidth = f.optLong("tbr", 0L);
            if (s.bandwidth <= 0) {
                s.bandwidth = f.optLong("abr", 0L);
            }
            s.codecId = codecIdOf(vcodec);
            // filesize 是精确值，个别格式只给 filesize_approx。两者都没有就留 0，
            // 界面会退化成不显示体积而不是显示 0 B。
            s.size = f.optLong("filesize", 0L);
            if (s.size <= 0) {
                s.size = f.optLong("filesize_approx", 0L);
            }

            if (hasVideo && !hasAudio) {
                if (s.height <= 0) {
                    continue;
                }
                int rank = videoRank(vcodec);
                Integer prev = pickRank.get(s.height);
                if (prev == null || rank < prev) {
                    pickRank.put(s.height, rank);
                    pickVideo.put(s.height, s);
                }
            } else if (hasAudio && !hasVideo) {
                long abr = f.optLong("abr", 0L);
                s.quality = (int) abr;
                boolean webm = "webm".equalsIgnoreCase(f.optString("ext", ""));
                if (webm) {
                    int rank = audioRank(acodec, "webm", abr);
                    if (rank > bestWebmRank) {
                        bestWebmRank = rank;
                        bestAudioWebm = s;
                    }
                } else {
                    int rank = audioRank(acodec, f.optString("ext", ""), abr);
                    if (rank > bestMp4Rank) {
                        bestMp4Rank = rank;
                        bestAudioMp4 = s;
                    }
                }
            } else if (hasVideo && hasAudio) {
                // 音视频已经合体，可以直接给 MediaPlayer 播
                if (progressive == null || s.bandwidth > progressive.bandwidth) {
                    progressive = s;
                }
            }
        }

        if (pickVideo.isEmpty()) {
            throw new IOException("没有拿到任何视频直链。多半是内置的 yt-dlp 版本已过期，"
                    + "请在设置里更新后重试。");
        }

        info.videos.addAll(pickVideo.values());
        // MP4 音轨排前面：界面上的「仅音频」行和 1080P 及以下的下载都用它
        if (bestAudioMp4 != null) {
            info.audios.add(bestAudioMp4);
        }
        if (bestAudioWebm != null) {
            info.audios.add(bestAudioWebm);
        }
        // 只有 MP4 音轨时，WebM 那条路没有音轨可配。记下来，
        // 好让界面在用户点 1440P/2160P 时给出准确的解释。
        info.webmAudioAvailable = bestAudioWebm != null;

        // 档位表按画质从高到低，界面直接照着渲染
        List<Integer> heights = new ArrayList<>(pickVideo.keySet());
        heights.sort((a, b) -> b - a);
        for (Integer h : heights) {
            info.qualities.put(h, describeHeight(h));
        }

        info.qualityDesc = heights.isEmpty() ? "" : describeHeight(heights.get(0));
        info.audioOnlySupported = bestAudioMp4 != null || bestAudioWebm != null;

        if (progressive != null) {
            info.preview = new Model.PreviewSource();
            info.preview.url = progressive.url;
            info.preview.quality = progressive.height;
            info.preview.format = progressive.mimeType;
            info.preview.durationMs = duration > 0 ? duration * 1000L : 0L;
            info.preview.size = progressive.size;
        }

        result.video.desc = result.video.desc == null ? "" : result.video.desc;
        Log.i(TAG, "解析完成：" + title + " (" + pageUrl + ")"
                + "  时长 " + duration + "s  视频档 " + heights.size()
                + " 个  最高 " + info.qualityDesc
                + "  音轨 AAC " + (bestAudioMp4 != null ? "有" : "无")
                + " / Opus " + (bestAudioWebm != null ? "有" : "无")
                + "  渐进式预览 " + (progressive != null ? "有" : "无"));
        return result;
    }

    /**
     * 把 yt-dlp 为这个 format 声明的 {@code http_headers} 抄进流对象。
     *
     * <p>这些头不是可有可无的装饰。googlevideo 的直链签名和解析时的客户端绑定，
     * yt-dlp 回传 {@code http_headers} 正是为了让下载端原样复现那个客户端。
     * 换成别的 User-Agent 会被 CDN 当成另一个客户端，直接 403 ——
     * 这正是「YouTube 能解析但一下载就 403」的成因。</p>
     *
     * <p>只收文本头。{@code Cookie} 之类带状态的、以及 {@code Range}
     * （由下载管线自己控制）都跳过，避免把解析阶段的一次性凭据带到下载流量里。</p>
     */
    private static void readHeaders(JSONObject format, Model.Stream s) {
        JSONObject h = format.optJSONObject("http_headers");
        if (h == null) {
            return;
        }
        java.util.Iterator<String> keys = h.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k == null || k.isEmpty()) {
                continue;
            }
            String lower = k.toLowerCase(java.util.Locale.US);
            if ("cookie".equals(lower) || "range".equals(lower)
                    || "content-length".equals(lower) || "host".equals(lower)) {
                continue;
            }
            Object v = h.opt(k);
            if (v == null) {
                continue;
            }
            String sv = String.valueOf(v);
            if (!sv.isEmpty()) {
                s.headers.put(k, sv);
            }
        }
    }

    /** 编码族 → 本应用内部使用的 codecid。 */
    private static int codecIdOf(String vcodec) {
        if (vcodec.startsWith(CODEC_AVC)) {
            return 7;   // AVC/H.264 → 能进 MP4
        }
        if (vcodec.startsWith(CODEC_VP9)) {
            return Model.CODEC_VP9;  // → 只能进 WebM
        }
        if (vcodec.startsWith(CODEC_AV1)) {
            return 13;  // AV1
        }
        return 0;
    }

    /**
     * 同一分辨率下选哪个编码：数字越小越优先。
     * 排序依据是 MediaMuxer 的兼容性，不是压缩率。
     */
    private static int videoRank(String vcodec) {
        if (vcodec.startsWith(CODEC_AVC)) {
            return 0;
        }
        if (vcodec.startsWith(CODEC_VP9)) {
            return 1;
        }
        if (vcodec.startsWith(CODEC_AV1)) {
            return 2;
        }
        return 9;
    }

    /**
     * 音轨选哪个：数字越大越优先。
     *
     * <p>同一容器内的编码分开排：MP4 这边 m4a(AAC) 最前，WebM 那边是
     * opus/vorbis。两条线不互相比较 —— 它们压根不会出现在同一次封装里。</p>
     *
     * <p>编码分占主导，码率只作为同编码内的次级排序，这样不会出现
     * 「选了个码率略高但容器装不进去的流」。</p>
     */
    private static int audioRank(String acodec, String ext, long abr) {
        int r;
        if ("webm".equals(ext)) {
            r = (acodec.startsWith("opus") || acodec.startsWith("vorbis")) ? 4 : 0;
        } else {
            r = 0;
            if (acodec.startsWith("mp4a")) {
                r += 4;
            }
            if ("m4a".equals(ext)) {
                r += 2;
            }
        }
        // 编码分放大到远超码率量级，码率只在同编码内起作用
        return r * 100000 + (int) Math.min(abr, 99999L);
    }

    /** 高度 → 展示名。 */
    public static String describeHeight(int h) {
        switch (h) {
            case 2160:
                return "2160P 4K";
            case 1440:
                return "1440P 2K";
            case 1080:
                return "1080P 高清";
            case 720:
                return "720P 高清";
            case 480:
                return "480P 标清";
            case 360:
                return "360P 流畅";
            case 240:
                return "240P 极速";
            case 144:
                return "144P 最低";
            default:
                return h > 0 ? h + "P" : "未知画质";
        }
    }

    // ------------------------------------------------------------------
    // 匹配
    // ------------------------------------------------------------------

    /** 这个链接看起来是不是 YouTube。 */
    public static boolean isYouTubeUrl(String raw) {
        if (raw == null) {
            return false;
        }
        String u = raw.trim().toLowerCase();
        if (u.isEmpty()) {
            return false;
        }
        return u.contains("youtube.com/watch")
                || u.contains("youtube.com/shorts/")
                || u.contains("youtube.com/live/")
                || u.contains("youtube.com/embed/")
                || u.contains("m.youtube.com/")
                || u.startsWith("youtu.be/")
                || u.contains("//youtu.be/");
    }

    // ------------------------------------------------------------------
    // 自检
    // ------------------------------------------------------------------

    /** 自检输出回调。实现方负责切回 UI 线程。 */
    public interface DiagSink {
        void line(String text);
    }

    /**
     * 自检用的控制视频。
     *
     * <p>选它是因为：全球可用、公开、无年龄限制，而且被缓存得到处都是。
     * 连它都解析不了，问题就在网络出口或引擎上，而不是用户那条链接 ——
     * 这是自检里最有信息量的一次对照。</p>
     */
    private static final String DIAG_CONTROL_URL =
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ";

    /**
     * 把「引擎 / 运行时 / 五档客户端 / 控制视频 / 目标视频」一次跑完，
     * 结果按行吐给 {@code sink}。
     *
     * <p>存在的理由：YouTube 的失败在界面上永远只剩一句转述，而真正的判据
     * （JS 运行时有没有被识别、每一档客户端各自的报错）只存在于 yt-dlp 的
     * stderr 里。没有 adb 的时候，让用户点一下「自检」再截图，
     * 比隔着屏幕猜十轮快。</p>
     *
     * <p>阻塞调用，必须在后台线程执行；一次约 30–90 秒。</p>
     */
    public static void diagnose(Context ctx, String proxySpec, String targetUrl, DiagSink sink) {
        emitLine(sink, "=== BiliGrab YouTube 自检 ===");
        try {
            String initErr = ensureReady(ctx);
            if (!initErr.isEmpty()) {
                emitLine(sink, "引擎初始化失败：" + initErr);
                return;
            }
            Prefs prefs = new Prefs(ctx);
            String cookieText = prefs.youtubeCookie();
            // 内置版与已解压版分开写：两者不一致正是「升级了却没生效」的现场
            String running = version(ctx);
            String bundled = bundledVersion(ctx);
            emitLine(sink, "已解压引擎：" + (running.isEmpty() ? "（读不到）" : running)
                    + "　APK 内置：" + (bundled.isEmpty() ? "（读不到）" : bundled));
            emitLine(sink, "代理：" + (isBlank(proxySpec) ? "直连（跟随系统 VPN）" : proxySpec.trim()));
            emitLine(sink, "出口 IP：" + geoSummary(proxySpec));
            emitLine(sink, "Cookies：" + (cookieText.isEmpty()
                    ? "未设置" : "已设置（" + cookieText.length() + " 字符）"));
            String cookiePath = writeCookieFile(ctx, cookieText);

            emitLine(sink, "");
            emitLine(sink, "--- 运行时（决定播放器 JS 能不能解） ---");
            try {
                List<String> runtime = runtimeSummary(ctx, proxySpec, cookiePath);
                if (runtime.isEmpty()) {
                    emitLine(sink, "（没读到 yt-dlp 的调试输出）");
                } else {
                    for (String l : runtime) {
                        emitLine(sink, l);
                    }
                }
            } catch (Throwable t) {
                emitLine(sink, "读取运行时信息失败：" + oneLine(t.getMessage(), 240));
            }

            // QuickJS 到底能不能在这台机器上被执行，只能实跑一次才知道：
            // 二进制在、路径对，都不等于 SELinux 允许 exec。
            emitLine(sink, "");
            emitLine(sink, "--- 内置 QuickJS 执行 ---");
            emitLine(sink, qjsExecTest(ctx));

            String target = targetUrl == null ? "" : targetUrl.trim();
            if (!target.isEmpty()) {
                emitLine(sink, "");
                emitLine(sink, "--- 目标链接的 yt-dlp 调试行 ---");
                try {
                    List<String> dbg = verboseTargetLines(target, proxySpec, cookiePath);
                    if (dbg.isEmpty()) {
                        emitLine(sink, "（没有可用的调试行）");
                    } else {
                        for (String l : dbg) {
                            emitLine(sink, l);
                        }
                    }
                } catch (Throwable t) {
                    emitLine(sink, "抓取失败：" + oneLine(t.getMessage(), 240));
                }
            }

            emitLine(sink, "");
            emitLine(sink, "--- 控制视频（全球可用；连它都失败 = 出口/引擎问题） ---");
            int okProfile = -1;
            for (int i = 0; i < PLAYER_CLIENT_LADDER.length; i++) {
                String tag = "档位" + i + " [" + clientProfileName(i) + "]";
                long t0 = System.currentTimeMillis();
                try {
                    Result r = resolveOnce(ctx, DIAG_CONTROL_URL, proxySpec,
                            PLAYER_CLIENT_LADDER[i], cookiePath);
                    long ms = System.currentTimeMillis() - t0;
                    emitLine(sink, tag + " 成功：" + r.play.videos.size() + " 个画质，" + ms + "ms");
                    if (okProfile < 0) {
                        okProfile = i;
                    }
                } catch (Throwable t) {
                    long ms = System.currentTimeMillis() - t0;
                    emitLine(sink, tag + " 失败（" + ms + "ms）：" + rawErrorLine(t));
                }
            }

            if (!target.isEmpty()) {
                emitLine(sink, "");
                emitLine(sink, "--- 你的链接 ---");
                emitLine(sink, target);
                int p = okProfile >= 0 ? okProfile : 0;
                long t0 = System.currentTimeMillis();
                try {
                    Result r = resolveOnce(ctx, target, proxySpec,
                            PLAYER_CLIENT_LADDER[p], cookiePath);
                    emitLine(sink, "档位" + p + " 成功：" + r.play.videos.size() + " 个画质，"
                            + (System.currentTimeMillis() - t0) + "ms");
                } catch (Throwable t) {
                    emitLine(sink, "档位" + p + " 失败（" + (System.currentTimeMillis() - t0) + "ms）："
                            + rawErrorLine(t));
                }
            }

            emitLine(sink, "");
            emitLine(sink, "--- 结论怎么读 ---");
            emitLine(sink, "· 控制视频全部失败 → 网络出口被 YouTube 风控：换节点，或填 Cookies");
            emitLine(sink, "· 控制视频成功、你的链接失败 → 这条视频本身有限制（年龄 / 地区），需要 Cookies");
            emitLine(sink, "· 运行时里 JS Challenge 全是 unavailable → 引擎的 QuickJS 没被识别，属于应用问题");
            emitLine(sink, "· 自检结束，把这段截图或复制给作者即可");
        } catch (Throwable t) {
            emitLine(sink, "自检异常中止：" + oneLine(t.getMessage(), 240));
        }
    }

    /**
     * 跑一次带 {@code -v} 的解析，把 yt-dlp 自己报告的环境信息挑出来。
     *
     * <p>最要紧的是 {@code JS runtimes} 与 {@code JS Challenge Providers} 两行：
     * 它们直接回答「QuickJS 有没有被识别」。这一条在 Android 上从来没法只靠
     * 读代码确定 —— 二进制在、路径对，不等于解释器能被执行。</p>
     */
    private static List<String> runtimeSummary(Context ctx, String proxySpec, String cookiePath)
            throws Exception {
        YoutubeDLRequest req = new YoutubeDLRequest(DIAG_CONTROL_URL);
        req.addOption("-v");
        req.addOption("--simulate");
        req.addOption("--no-playlist");
        if (!isBlank(proxySpec)) {
            String p = proxySpec.trim();
            req.addOption("--proxy", p.startsWith("http") ? p : "http://" + p);
        }
        if (cookiePath != null) {
            req.addOption("--cookies", cookiePath);
        }
        // 这个库在 exitCode != 0 时会把 stderr 原样塞进异常消息抛出 ——
        // 而 -v 的调试行恰恰就在 stderr 里，所以两种来源都要接住。
        String err = null;
        try {
            YoutubeDLResponse resp = YoutubeDL.getInstance().execute(req);
            err = resp == null ? null : resp.getErr();
        } catch (Throwable t) {
            err = t.getMessage();
        }
        List<String> out = new ArrayList<>();
        if (err == null) {
            return out;
        }
        // 只留和「JS 能不能解」直接相关的行：输出是给用户截图用的，越长越没人看
        String[] keys = {
                "yt-dlp version", "Python ", "JS runtimes", "JS Challenge Providers",
                "PO Token Providers",
        };
        for (String line : err.split("\n")) {
            String l = line.trim();
            for (String k : keys) {
                if (l.contains(k)) {
                    out.add(oneLine(l, 400));
                    break;
                }
            }
            if (out.size() >= 8) {
                break;
            }
        }
        return out;
    }

    /**
     * 直接跑一次内置 QuickJS 的 {@code --help}。
     *
     * <p>为什么值得单独测：yt-dlp 判断 JS 运行时可用性的方式就是执行它并解析
     * 版本行。二进制存在、路径正确、SELinux 允许 exec —— 三件事缺一不可，
     * 而前两件在代码里看不出来任何问题。这一行直接给出退出码与首行输出，
     * 是「JS 运行时到底有没有起来」的硬证据。</p>
     */
    private static String qjsExecTest(Context ctx) {
        File qjs = new File(ctx.getApplicationInfo().nativeLibraryDir, "libqjs.so");
        if (!qjs.exists()) {
            return "文件不存在：" + qjs.getAbsolutePath();
        }
        try {
            Process p = new ProcessBuilder(qjs.getAbsolutePath(), "--help")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && sb.length() < 4000) {
                    sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
            }
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroy();
                return "超时（5s 未退出）";
            }
            String out = sb.toString().trim();
            String first = out.isEmpty() ? "（无输出）" : oneLine(out, 180);
            return "exit=" + p.exitValue() + "　" + first;
        } catch (Throwable t) {
            return "执行失败：" + oneLine(t.getMessage(), 180);
        }
    }

    /**
     * 抓目标链接在 yt-dlp 里的关键调试行。
     *
     * <p>要的是三样东西：每个客户端各自的 {@code playability status}、
     * JS 挑战的求解过程、以及最后的 ERROR/WARNING。它们合起来能回答
     * 「YouTube 用哪句话拒绝、在哪一步拒绝」—— 界面上的转述回答不了。</p>
     */
    private static List<String> verboseTargetLines(String url, String proxySpec, String cookiePath)
            throws Exception {
        YoutubeDLRequest req = new YoutubeDLRequest(url);
        req.addOption("-v");
        req.addOption("--simulate");
        req.addOption("--no-playlist");
        req.addOption("--socket-timeout", "20");
        if (!isBlank(proxySpec)) {
            String p = proxySpec.trim();
            req.addOption("--proxy", p.startsWith("http") ? p : "http://" + p);
        }
        if (cookiePath != null) {
            req.addOption("--cookies", cookiePath);
        }
        String err = null;
        try {
            YoutubeDLResponse resp = YoutubeDL.getInstance().execute(req);
            err = resp == null ? null : resp.getErr();
        } catch (Throwable t) {
            err = t.getMessage();
        }
        List<String> out = new ArrayList<>();
        if (err == null) {
            return out;
        }
        String[] keys = {
                "playability status", "JS challenge", "nsig", "PO Token", "ERROR", "WARNING",
        };
        for (String line : err.split("\n")) {
            String l = line.trim();
            for (String k : keys) {
                if (l.contains(k)) {
                    out.add(oneLine(l, 320));
                    break;
                }
            }
            if (out.size() >= 14) {
                break;
            }
        }
        return out;
    }

    /**
     * 查一次出口 IP 与归属地。
     *
     * <p>YouTube 的区域限制与风控都跟着出口 IP 走，而用户往往只知道
     * 「我开了 VPN」。这一行能直接回答「你从哪个国家出去的」——
     * 例如结果落在机房段，前面那些 Video unavailable 就有解释了。</p>
     */
    private static String geoSummary(String proxySpec) {
        java.net.HttpURLConnection c = null;
        try {
            java.net.Proxy proxy = null;
            if (!isBlank(proxySpec)) {
                String p = proxySpec.trim().replaceFirst("^https?://", "");
                int colon = p.lastIndexOf(':');
                if (colon > 0) {
                    proxy = new java.net.Proxy(java.net.Proxy.Type.HTTP,
                            new java.net.InetSocketAddress(p.substring(0, colon),
                                    Integer.parseInt(p.substring(colon + 1))));
                }
            }
            java.net.URL u = new java.net.URL("https://ipinfo.io/json");
            c = (java.net.HttpURLConnection) (proxy == null ? u.openConnection() : u.openConnection(proxy));
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "BiliGrab-self-test");
            int code = c.getResponseCode();
            if (code != 200) {
                return "获取失败（HTTP " + code + "）";
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            }
            JSONObject j = new JSONObject(bos.toString("UTF-8"));
            return j.optString("ip", "?") + "　" + j.optString("country", "?")
                    + " / " + j.optString("org", "?");
        } catch (Throwable t) {
            return "获取失败：" + oneLine(t.getMessage(), 100);
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static void emitLine(DiagSink sink, String text) {
        if (sink != null) {
            sink.line(text == null ? "" : text);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 从异常里挑出最能说明问题的那一行（通常是 yt-dlp 的 ERROR 行）。 */
    private static String rawErrorLine(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        if (m == null || m.isEmpty()) {
            return t.getClass().getSimpleName();
        }
        for (String line : m.split("\n")) {
            if (line.contains("ERROR")) {
                return oneLine(line, 320);
            }
        }
        return oneLine(m, 320);
    }

    private static String oneLine(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /**
     * 把偏好里的 Cookies 原文转成 yt-dlp 能吃的临时文件。
     *
     * <p>两种输入都收：直接粘贴的 {@code Cookie: a=b; c=d} 请求头，
     * 或浏览器扩展导出的 Netscape {@code cookies.txt} 原文（含制表符）。
     * 前者按 YouTube / Google 两个域展开 —— 只写 {@code .youtube.com}
     * 会漏掉 {@code .google.com} 上的登录态 cookie，反之亦然。</p>
     *
     * <p>文件落在 {@code cacheDir}，不写外部存储：cookie 是账号凭据，
     * 不该出现在任何别的应用扫得到的位置。</p>
     *
     * @return 临时文件绝对路径；未配置或写失败时返回 {@code null}（退回匿名请求）
     */
    private static String writeCookieFile(Context ctx, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String text = toNetscape(raw);
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            File f = new File(ctx.getCacheDir(), "yt-cookies.txt");
            try (OutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            Log.i(TAG, "已挂载 YouTube cookies（" + text.length() + " 字节）");
            return f.getAbsolutePath();
        } catch (IOException e) {
            Log.w(TAG, "写入 cookies 文件失败: " + e);
            return null;
        }
    }

    /** 把两种常见 Cookies 写法统一成 Netscape cookies.txt 格式。 */
    private static String toNetscape(String raw) {
        String s = raw.trim();
        // 已经是 Netscape 格式：域 / 包含子域 / 路径 / secure / 过期 / 名 / 值
        // 用制表符分隔。原样透传，不重新拼 —— 浏览器导出的属性比我们猜的准。
        if (s.indexOf('\t') >= 0) {
            return s.endsWith("\n") ? s : s + "\n";
        }
        // 请求头形态：Cookie: a=b; c=d
        if (s.regionMatches(true, 0, "cookie:", 0, 7)) {
            s = s.substring(7).trim();
        }
        StringBuilder sb = new StringBuilder("# Netscape HTTP Cookie File\n");
        long expire = 2147483647L;  // 会话 cookie 容易被当成已过期，给一个远期时间
        for (String part : s.split("[;\\r\\n]")) {
            String p = part.trim();
            if (p.isEmpty() || p.startsWith("#")) {
                continue;
            }
            int eq = p.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = p.substring(0, eq).trim();
            String value = p.substring(eq + 1).trim();
            if (name.isEmpty()) {
                continue;
            }
            // YouTube 的登录态横跨 youtube.com 与 google.com 两个域，
            // 少写一边就会表现成「明明配了 cookie，yt-dlp 还是匿名」。
            appendCookie(sb, ".youtube.com", name, value, expire);
            appendCookie(sb, ".google.com", name, value, expire);
        }
        return sb.length() > "# Netscape HTTP Cookie File\n".length() ? sb.toString() : null;
    }

    private static void appendCookie(StringBuilder sb, String domain, String name, String value,
                                     long expire) {
        sb.append(domain).append('\t')
                .append("TRUE").append('\t')
                .append('/').append('\t')
                .append("TRUE").append('\t')
                .append(expire).append('\t')
                .append(name).append('\t')
                .append(value).append('\n');
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        String name = t.getClass().getSimpleName();
        if (m == null || m.isEmpty()) {
            return name;
        }
        // yt-dlp 的报错是英文的、很长，而且读起来像是应用自己坏了。
        // 已知的常见情况先换成一句能照着做的话，原文附在后头备查。
        String friendly = explain(m);
        if (friendly != null) {
            return friendly + "\n\n原始报错：" + shorten(m, 200);
        }
        return name + ": " + shorten(m, 240);
    }

    /**
     * 把 yt-dlp 最常撞上的几类英文报错翻成能照着做的中文。
     *
     * @return {@code null} 表示不是已知类型，交给调用方原样显示
     */
    private static String explain(String msg) {
        String m = msg.toLowerCase(Locale.US);
        if (m.contains("not a bot")) {
            return "YouTube 判定这个网络出口是机器人，拒绝了本次解析。\n"
                    + "通常是因为代理 / VPN 的出口 IP 落在机房地址段（机场、云主机多半如此）。\n"
                    + "换一个住宅 IP 的节点再试。";
        }
        if (m.contains("po token") || m.contains("po_token") || m.contains("potoken")) {
            return "YouTube 要求这条流地址附带 PO token。\n"
                    + "内置的 QuickJS 只负责解播放器的 JS 签名，生成不了 PO token ——\n"
                    + "那需要一个被 YouTube 认可的登录会话。换一个出口 IP 通常可以绕开；\n"
                    + "仍然不行时，在设置里点一次「更新引擎」再试。";
        }
        if (m.contains("video unavailable") || m.contains("this video is not available")) {
            return "YouTube 没给出可用的流地址。这句话有两种读法：\n"
                    + "  ① 视频真的不可用（已删除 / 私有 / 地区限制）；\n"
                    + "  ② 当前网络出口被 YouTube 风控 —— 它对一个正常的视频也会回\n"
                    + "     \"Video unavailable. This video is not available\"，属于误导性文案。\n"
                    + "播放器客户端逐档都试过仍然如此，②的可能性更大：换一个住宅 IP 的节点，\n"
                    + "或先在设置里点一次「更新引擎」。";
        }
        if (m.contains("private video") || m.contains("no longer available")) {
            return "这个视频不可用 —— 可能已被删除、设为私有，或限制了地区。";
        }
        if (hasStatus(m, "403") || hasStatus(m, "410")) {
            // 走到这里说明四档客户端都试过了，问题不在客户端选择上。
            return "YouTube 的 CDN 拒绝了这条下载地址。\n"
                    + "地址本身带着签发时的客户端与网络出口信息，换了出口就对不上 ——\n"
                    + "代理 / VPN 中途切换节点，或者解析和下载走了不同的出口，都会这样。\n"
                    + "确认代理稳定后重新解析一次再下载。";
        }
        if (m.contains("errno 110") || m.contains("timed out")) {
            return "连不上 YouTube。请确认代理 / VPN 正在工作，"
                    + "并且设置里的代理地址填写正确。";
        }
        return null;
    }

    private static String shorten(String s, int max) {
        if (s == null) {
            return "";
        }
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
