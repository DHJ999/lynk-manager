package com.duan.lynkmanager;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * 极简 HTTP 服务器：GET / 返回上传页，POST /upload 接收 multipart 文件，
 * GET /dl 返回车机侧文件列表（上传的文件 + 导出的 APK），GET /get 下载单个文件。
 * 不依赖第三方库，只在局域网内使用。
 */
public class SimpleHttpServer {

    public interface Listener {
        void onEvent(String msg);
    }

    /** 流式落盘不再受内存数组限制，允许到 1 GB（兼容高德/微信等大型 APK）。 */
    private static final long MAX_BODY = 1024L * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30_000;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_PART_HEADER_BYTES = 16 * 1024;
    private static final byte[] HEADER_END = {'\r', '\n', '\r', '\n'};
    private static final byte[] HEADER_END_LF = {'\n', '\n'};
    private static final Pattern P_FILENAME_STAR = Pattern.compile(
            "(?:^|[;\\s])filename\\*\\s*=\\s*(?:\"([^\"]*)\"|([^\\r\\n;]*))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern P_FILENAME = Pattern.compile(
            "(?:^|[;\\s])filename\\s*=\\s*(?:\"([^\"]*)\"|([^\\r\\n;\\s]+))",
            Pattern.CASE_INSENSITIVE);

    private final File dir;
    private final File exportDir;
    private final Object fileLock = new Object();
    private final AtomicInteger tempSeq = new AtomicInteger(0);
    private volatile Listener listener;
    private ServerSocket server;
    private Thread acceptThread;
    private ExecutorService pool;
    private volatile boolean running;

    public SimpleHttpServer(File dir, File exportDir, Listener listener) {
        this.dir = dir;
        this.exportDir = exportDir;
        this.listener = listener;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void start() throws IOException {
        cleanupStaleTemps();
        IOException last = null;
        for (int port = 8080; port <= 8090; port++) {
            try {
                // 优先尝试双栈通配绑定（:: 覆盖 IPv4+IPv6），不支持 IPv6 时回退 0.0.0.0。
                // 车机同时有多个网卡（wlan0 连热点、ap0 开热点、eth 内部链路），
                // 绑通配地址可一次覆盖全部。
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                try {
                    ss.bind(new InetSocketAddress(port));
                } catch (IOException ipv6Err) {
                    ss.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), port));
                }
                server = ss;
                break;
            } catch (IOException e) {
                last = e;
            }
        }
        if (server == null) {
            throw last == null ? new IOException("没有可用端口") : last;
        }
        pool = new ThreadPoolExecutor(
                2, 16, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(32),
                new ThreadFactory() {
                    private final AtomicInteger idx = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "lynk-http-" + idx.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "lynk-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
        log("服务已启动，端口 " + getPort());
    }

    public void stop() {
        running = false;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        server = null;
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        cleanupStaleTemps();
        log("服务已停止");
    }

    public boolean isRunning() {
        return running && server != null;
    }

    public int getPort() {
        return server == null ? -1 : server.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = server.accept();
                handleAsync(socket);
            } catch (IOException e) {
                if (running) {
                    log("接受连接失败：" + e.getMessage());
                }
            }
        }
    }

    private void handleAsync(final Socket socket) {
        ExecutorService exec = pool;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    handle(socket);
                } catch (Throwable t2) {
                    log("请求异常：" + t2.getClass().getSimpleName());
                } finally {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        };
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(task);
                return;
            } catch (Throwable rejected) {
                try {
                    respond(socket, 503, "text/plain; charset=utf-8",
                            "server busy".getBytes(StandardCharsets.UTF_8), false);
                } catch (Throwable ignored) {
                }
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                return;
            }
        }
        Thread t = new Thread(task, "lynk-http-fallback");
        t.setDaemon(true);
        t.start();
    }

    private void handle(Socket socket) throws IOException {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
        } catch (Throwable ignored) {
        }
        // 关闭 Nagle：小包立即发出，请求头/响应不必等凑满一包
        try {
            socket.setTcpNoDelay(true);
        } catch (Throwable ignored) {
        }
        // 缓冲从默认 8KB 提到 64KB：
        // 传几十 MB 的 APK 时，8KB 缓冲意味着几千次内核往返，
        // 在车机这种 CPU 不强的设备上会明显拖慢整体吞吐。
        InputStream in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isEmpty()) {
            return;
        }
        String[] parts = requestLine.split(" ");
        String method = parts.length > 0 ? parts[0].toUpperCase(Locale.US) : "";
        String rawPath = parts.length > 1 ? parts[1] : "/";
        String path = rawPath;
        String query = "";
        int qi = rawPath.indexOf('?');
        if (qi >= 0) {
            query = rawPath.substring(qi + 1);
            path = rawPath.substring(0, qi);
        }

        Map<String, String> headers = new HashMap<>();
        String line;
        int hdrCount = 0;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            if (++hdrCount > 128) {
                respond(socket, 431, "text/plain; charset=utf-8",
                        "too many headers".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            int idx = line.indexOf(':');
            if (idx > 0) {
                headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US),
                        line.substring(idx + 1).trim());
            }
        }

        boolean isHead = "HEAD".equals(method);
        if ("GET".equals(method) || isHead) {
            Map<String, String> params = parseQuery(query);

            if (path.equals("/") || path.isEmpty()) {
                byte[] page = PAGE.getBytes(StandardCharsets.UTF_8);
                respond(socket, 200, "text/html; charset=utf-8", page, isHead);
                return;
            }
            if (path.equals("/dl")) {
                respond(socket, 200, "text/html; charset=utf-8", dlPage(), isHead);
                return;
            }
            if (path.equals("/get")) {
                File f = resolve(params.get("d"), params.get("f"));
                if (f == null) {
                    respond(socket, 404, "text/plain; charset=utf-8",
                            "not found".getBytes(StandardCharsets.UTF_8), isHead);
                } else {
                    if (!isHead) {
                        log("下载 " + f.getName() + "（" + (f.length() / 1024) + " KB）");
                    }
                    respondFile(socket, f, isHead);
                }
                return;
            }
            if (path.equals("/files")) {
                respond(socket, 200, "text/plain; charset=utf-8",
                        listFiles().getBytes(StandardCharsets.UTF_8), isHead);
                return;
            }
            respond(socket, 404, "text/plain; charset=utf-8",
                    "not found".getBytes(StandardCharsets.UTF_8), isHead);
            return;
        }

        if ("OPTIONS".equals(method)) {
            respond(socket, 204, "text/plain; charset=utf-8", new byte[0], true);
            return;
        }

        if ("POST".equals(method) && "/upload".equals(path)) {
            String contentType = headers.get("content-type");
            String te = headers.get("transfer-encoding");
            boolean chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");
            String lenStr = headers.get("content-length");
            long len = -1;
            if (lenStr != null) {
                try {
                    len = Long.parseLong(lenStr.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            // 把实际收到的请求形态打到界面日志：下次手机端再出问题，
            // 一眼就能看出是缺 Content-Length、还是边界没带上。
            log("上传请求 TE=" + te + " CL=" + len
                    + " CT=" + (contentType == null ? "(无)" : contentType));

            if (!chunked) {
                if (len <= 0) {
                    respond(socket, 400, "text/plain; charset=utf-8",
                            "empty body（既没有 Content-Length，也不是 chunked）"
                                    .getBytes(StandardCharsets.UTF_8), false);
                    return;
                }
                if (len > MAX_BODY) {
                    respond(socket, 413, "text/plain; charset=utf-8",
                            ("too large: limit " + (MAX_BODY / 1048576) + " MB")
                                    .getBytes(StandardCharsets.UTF_8), false);
                    return;
                }
            }

            String boundary = extractBoundary(contentType);
            if (boundary == null) {
                respond(socket, 400, "text/plain; charset=utf-8",
                        "ERROR 缺少 multipart 边界".getBytes(StandardCharsets.UTF_8), false);
                return;
            }

            String expect = headers.get("expect");
            if (expect != null && expect.toLowerCase(Locale.US).contains("100-continue")) {
                OutputStream out = socket.getOutputStream();
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            InputStream bodyStream = chunked
                    ? new ChunkedInputStream(in, MAX_BODY)
                    : new FixedLengthInputStream(in, len);

            List<File> saved = new ArrayList<>();
            List<String> rejected = new ArrayList<>();
            try {
                parseMultipart(bodyStream, boundary, saved, rejected);
            } catch (PayloadTooLargeException e) {
                deleteAll(saved);
                respond(socket, 413, "text/plain; charset=utf-8",
                        ("请求体超限：" + e.getMessage()).getBytes(StandardCharsets.UTF_8), false);
                return;
            } catch (MalformedRequestException | EOFException e) {
                deleteAll(saved);
                respond(socket, 400, "text/plain; charset=utf-8",
                        ("上传未完成或格式错误：" + e.getMessage()).getBytes(StandardCharsets.UTF_8), false);
                return;
            } catch (IOException e) {
                deleteAll(saved);
                respond(socket, 500, "text/plain; charset=utf-8",
                        ("保存失败：" + e.getMessage()).getBytes(StandardCharsets.UTF_8), false);
                return;
            }

            StringBuilder sb = new StringBuilder();
            for (File f : saved) {
                sb.append("OK ").append(f.getName()).append('\n');
            }
            for (String r : rejected) {
                sb.append("SKIP ").append(r).append('\n');
            }
            if (saved.isEmpty() && rejected.isEmpty()) {
                sb.append("ERROR 没有解析到文件\n");
            }
            for (File f : saved) {
                log("收到 " + f.getName() + "（" + (f.length() / 1024) + " KB）");
            }
            respond(socket, 200, "text/plain; charset=utf-8",
                    sb.toString().getBytes(StandardCharsets.UTF_8), false);
            return;
        }

        respond(socket, 404, "text/plain; charset=utf-8",
                "not found".getBytes(StandardCharsets.UTF_8), false);
    }

    // ---------------- multipart（流式解析，避免大包 OOM） ----------------

    private String extractBoundary(String contentType) {
        if (contentType == null) {
            return null;
        }
        for (String seg : contentType.split(";")) {
            String s = seg.trim();
            int eq = s.indexOf('=');
            if (eq > 0 && "boundary".equalsIgnoreCase(s.substring(0, eq).trim())) {
                String b = s.substring(eq + 1).trim();
                if (b.startsWith("\"") && b.endsWith("\"") && b.length() >= 2) {
                    b = b.substring(1, b.length() - 1);
                }
                return b.isEmpty() ? null : b;
            }
        }
        return null;
    }

    private void parseMultipart(InputStream in, String boundary,
                                List<File> saved, List<String> rejected) throws IOException {
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] buf = new byte[Math.max(128 * 1024, delim.length * 4 + 4096)];
        int pos = 0;
        int len = 0;
        boolean eof = false;

        // 1. 定位首个 --boundary
        int preambleRead = 0;
        while (true) {
            int found = indexOf(buf, delim, pos, len);
            if (found >= 0) {
                pos = found;
                break;
            }
            if (eof) {
                throw new MalformedRequestException("未找到 multipart 边界");
            }
            int keep = Math.min(len - pos, delim.length);
            int drop = (len - pos) - keep;
            preambleRead += drop;
            if (preambleRead > 64 * 1024) {
                throw new MalformedRequestException("multipart 前导数据过长");
            }
            if (keep > 0) {
                System.arraycopy(buf, len - keep, buf, 0, keep);
            }
            pos = 0;
            len = keep;
            int n = fillBuffer(in, buf, len);
            if (n < 0) {
                eof = true;
            } else {
                len += n;
            }
        }

        // 2. 逐段流式读取并落盘
        while (true) {
            while (len - pos < delim.length + 4 && !eof) {
                if (pos > 0) {
                    System.arraycopy(buf, pos, buf, 0, len - pos);
                    len -= pos;
                    pos = 0;
                }
                int n = fillBuffer(in, buf, len);
                if (n < 0) {
                    eof = true;
                } else {
                    len += n;
                }
            }
            int after = pos + delim.length;
            if (after > len) {
                throw new EOFException("multipart 边界不完整");
            }
            if (after + 1 < len && buf[after] == '-' && buf[after + 1] == '-') {
                // 结束边界 --boundary--：消费剩余末尾（通常为 \r\n）以确认请求完整到达
                byte[] drain = new byte[256];
                while (in.read(drain) >= 0) {
                    // 验证底部没有中断
                }
                break;
            }
            if (after + 1 < len && buf[after] == '\r' && buf[after + 1] == '\n') {
                pos = after + 2;
            } else if (after < len && buf[after] == '\n') {
                pos = after + 1;
            } else {
                throw new MalformedRequestException("multipart 边界后缺少换行");
            }

            // 读段头直到 \r\n\r\n（兼容 \n\n）
            int hdrEnd = -1;
            int sepLen = 4;
            while (true) {
                int h1 = indexOf(buf, HEADER_END, pos, len);
                int h2 = indexOf(buf, HEADER_END_LF, pos, len);
                if (h1 >= 0 && (h2 < 0 || h1 <= h2)) {
                    hdrEnd = h1;
                    sepLen = 4;
                    break;
                }
                if (h2 >= 0) {
                    hdrEnd = h2;
                    sepLen = 2;
                    break;
                }
                if (len - pos > MAX_PART_HEADER_BYTES) {
                    throw new MalformedRequestException("分段头过长");
                }
                if (eof) {
                    throw new EOFException("multipart 分段头不完整");
                }
                if (pos > 0) {
                    System.arraycopy(buf, pos, buf, 0, len - pos);
                    len -= pos;
                    pos = 0;
                }
                int n = fillBuffer(in, buf, len);
                if (n < 0) {
                    eof = true;
                } else {
                    len += n;
                }
            }

            String partHeaders = new String(buf, pos, hdrEnd - pos, StandardCharsets.ISO_8859_1);
            pos = hdrEnd + sepLen;

            // 将段体直接流式写入临时文件，只保留尾部 keepTail 字节防边界被截断
            File tmp = createTempFile();
            int keepTail = delim.length + 2;
            boolean ok = false;
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(tmp);
                while (true) {
                    if (len - pos < keepTail && !eof) {
                        if (pos > 0) {
                            System.arraycopy(buf, pos, buf, 0, len - pos);
                            len -= pos;
                            pos = 0;
                        }
                        int n = fillBuffer(in, buf, len);
                        if (n < 0) {
                            eof = true;
                        } else {
                            len += n;
                        }
                    }

                    int next = indexOf(buf, delim, pos, len);
                    if (next >= 0) {
                        int dataEnd = next;
                        if (dataEnd - 2 >= pos && buf[dataEnd - 2] == '\r' && buf[dataEnd - 1] == '\n') {
                            dataEnd -= 2;
                        } else if (dataEnd - 1 >= pos && buf[dataEnd - 1] == '\n') {
                            dataEnd -= 1;
                        }
                        if (dataEnd > pos) {
                            fos.write(buf, pos, dataEnd - pos);
                        }
                        fos.flush();
                        pos = next;
                        break;
                    }

                    if (eof) {
                        throw new EOFException("上传中途断开，未收到结束边界");
                    }

                    int safeEnd = len - keepTail;
                    if (safeEnd > pos) {
                        fos.write(buf, pos, safeEnd - pos);
                        pos = safeEnd;
                    }
                    if (pos > 0) {
                        System.arraycopy(buf, pos, buf, 0, len - pos);
                        len -= pos;
                        pos = 0;
                    }
                    int n = fillBuffer(in, buf, len);
                    if (n < 0) {
                        eof = true;
                    } else {
                        len += n;
                    }
                }
                fos.close();
                fos = null;
                finalizePart(tmp, partHeaders, saved, rejected);
                ok = true;
            } finally {
                if (fos != null) {
                    try {
                        fos.close();
                    } catch (IOException ignored) {
                    }
                }
                if (!ok || tmp.exists()) {
                    tmp.delete();
                }
            }
        }
    }

    private void finalizePart(File tmp, String partHeaders,
                              List<File> saved, List<String> rejected) throws IOException {
        String name = extractFilename(partHeaders);
        String hdrsLower = partHeaders.toLowerCase(Locale.US);
        boolean hasFilenameAttr = P_FILENAME.matcher(partHeaders).find()
                || P_FILENAME_STAR.matcher(partHeaders).find();
        boolean hasBinaryCt = hdrsLower.contains("application/octet-stream")
                || hdrsLower.contains("application/vnd.android.package-archive")
                || hdrsLower.contains("application/zip")
                || hdrsLower.contains("application/x-zip");
        if (name == null && !hasFilenameAttr && !hasBinaryCt) {
            return; // 普通表单字段，忽略
        }

        // 没解析出文件名时不再直接丢弃：iOS 选文件时，
        // 有的系统版本会把 filename 发成空串，或者干脆只给 Content-Type。
        boolean noName = (name == null || name.trim().isEmpty());
        if (noName) {
            name = "upload-" + System.currentTimeMillis() + ".apk";
            log("分段没有文件名，将按内容校验后收下：" + tmp.length() + " 字节");
        }

        String safe = sanitize(name);
        String lower = safe.toLowerCase(Locale.US);
        if (!lower.endsWith(".apk")) {
            if (lower.matches(".*\\.apk\\.[0-9]{1,3}$")) {
                // iOS Safari / 微信多次下载常追加 .1 / .2
                safe = safe.replaceFirst("\\.[0-9]{1,3}$", "");
            } else if (lower.endsWith(".bin")) {
                // 部分 iOS App / 网盘导出会把 apk 改名为 .bin
                safe = safe.substring(0, safe.length() - 4) + ".apk";
            } else if (lower.matches(".*\\.[a-z0-9]{1,6}$")) {
                rejected.add(safe + " 不是 apk，已忽略");
                log("拒绝非 APK：" + safe);
                return;
            } else {
                safe = safe + ".apk";
                log("扩展名缺失，将校验后按 APK 收下：" + safe);
            }
        }

        if (tmp.length() == 0) {
            rejected.add(safe + " 为空文件（0 字节），已忽略");
            log("拒绝空文件：" + safe);
            return;
        }

        if (!isValidApkFile(tmp)) {
            rejected.add(safe + " 不是有效的 APK 安装包，已忽略");
            log("拒绝无效 APK（未包含 AndroidManifest.xml）：" + safe);
            return;
        }

        File out = moveToUniqueFile(tmp, safe);
        saved.add(out);
    }

    /** 校验文件确为 APK（ZIP 魔数 PK\x03\x04 且根目录存在 AndroidManifest.xml）。 */
    private static boolean isValidApkFile(File f) {
        if (f == null || !f.isFile() || f.length() < 30) {
            return false;
        }
        byte[] magic = new byte[4];
        try (FileInputStream fis = new FileInputStream(f)) {
            if (fis.read(magic) < 4) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        if (magic[0] != 'P' || magic[1] != 'K' || magic[2] != 0x03 || magic[3] != 0x04) {
            return false;
        }
        try (ZipFile zf = new ZipFile(f)) {
            return zf.getEntry("AndroidManifest.xml") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private File createTempFile() throws IOException {
        if (dir != null && !dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, ".part-" + System.currentTimeMillis() + "-"
                + tempSeq.incrementAndGet() + ".tmp");
    }

    private void cleanupStaleTemps() {
        if (dir == null) {
            return;
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            return;
        }
        for (File f : fs) {
            if (f.isFile() && f.getName().startsWith(".part-") && f.getName().endsWith(".tmp")) {
                f.delete();
            }
        }
    }

    private static void deleteAll(List<File> files) {
        for (File f : files) {
            if (f != null && f.exists()) {
                f.delete();
            }
        }
        files.clear();
    }

    /**
     * 从 multipart 分段头里取出文件名。
     *
     * 关键点：整段头是按 ISO-8859-1 解出来的（这样 1 字节 = 1 字符，二进制安全），
     * 但浏览器发的中文文件名是 UTF-8 字节流。直接用上面那个字符串就会变成乱码
     * （"微信.apk" 会变成 "å¾®ä¿¡.apk"）。
     * 所以这里要把字符串按 ISO-8859-1 还原回字节，再按 UTF-8 解一次。
     *
     * 另外兼容 RFC 5987 的 filename*=UTF-8''%E5%BE%AE... 形式，以及大小写与无引号写法。
     */
    private String extractFilename(String headers) {
        // ① 优先 RFC 5987：filename*=UTF-8''<percent-encoded>
        Matcher mStar = P_FILENAME_STAR.matcher(headers);
        if (mStar.find()) {
            String raw = mStar.group(1) != null ? mStar.group(1) : mStar.group(2);
            if (raw != null) {
                raw = raw.trim();
                int qq = raw.indexOf("''");
                if (qq >= 0) {
                    String charset = raw.substring(0, qq).trim();
                    String enc = raw.substring(qq + 2);
                    try {
                        // RFC 5987 中 '+' 是字面加号而非空格，不能让 URLDecoder.decode 误转
                        String safeEnc = enc.replace("+", "%2B");
                        return java.net.URLDecoder.decode(safeEnc,
                                charset.isEmpty() ? "UTF-8" : charset);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // ② 普通 filename="..." 或无引号 filename=...
        Matcher m = P_FILENAME.matcher(headers);
        if (!m.find()) {
            return null;
        }
        String raw = m.group(1) != null ? m.group(1) : m.group(2);
        return raw == null ? null : decodeUtf8Bytes(raw);
    }

    /**
     * 把「被 ISO-8859-1 误解的 UTF-8 字节」修回正确字符串。
     * 纯 ASCII 名字经这一步完全不变；非法 UTF-8 序列则原样返回，不破坏原有行为。
     */
    private String decodeUtf8Bytes(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        boolean ascii = true;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) > 0x7F) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            return raw;
        }
        try {
            byte[] bytes = raw.getBytes(StandardCharsets.ISO_8859_1);
            java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            return dec.decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (Throwable t) {
            // 不是合法 UTF-8（可能是 GBK 等），保持原样
            return raw;
        }
    }

    private String sanitize(String name) {
        String base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        base = base.replaceAll("[\\x00-\\x1f<>:\"|?*]", "_").trim();
        if (base.isEmpty() || base.equals(".") || base.equals("..")) {
            base = "upload-" + System.currentTimeMillis();
        }
        return base;
    }

    private File moveToUniqueFile(File tmp, String name) throws IOException {
        synchronized (fileLock) {
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            File target = uniqueFileLocked(name);
            if (tmp.renameTo(target)) {
                return target;
            }
            // 跨挂载点时退回拷贝
            try (FileInputStream in = new FileInputStream(tmp);
                 FileOutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            tmp.delete();
            return target;
        }
    }

    private File uniqueFileLocked(String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File c = new File(dir, stem + "(" + i + ")" + ext);
            if (!c.exists()) {
                return c;
            }
        }
        return new File(dir, System.currentTimeMillis() + "-" + name);
    }

    private String listFiles() {
        File[] fs = dir.listFiles();
        StringBuilder sb = new StringBuilder();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && !f.getName().startsWith(".")) {
                    sb.append(f.getName()).append("\t").append(f.length()).append('\n');
                }
            }
        }
        return sb.toString();
    }

    // ---------------- 工具 ----------------

    private static int fillBuffer(InputStream in, byte[] buf, int offset) throws IOException {
        int space = buf.length - offset;
        if (space <= 0) {
            return 0;
        }
        return in.read(buf, offset, space);
    }

    private static int indexOf(byte[] hay, byte[] needle, int from, int limitLen) {
        if (needle.length == 0) {
            return -1;
        }
        byte first = needle[0];
        int limit = limitLen - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= limit; i++) {
            if (hay[i] != first) {
                continue;
            }
            for (int j = 1; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static String readLine(InputStream in) throws IOException {
        return readLine(in, MAX_LINE_BYTES);
    }

    private static String readLine(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                if (bos.size() >= maxBytes) {
                    throw new MalformedRequestException("单行长度超限");
                }
                bos.write(c);
            }
        }
        if (c == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static final class PayloadTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
        PayloadTooLargeException(String msg) {
            super(msg);
        }
    }

    private static final class MalformedRequestException extends IOException {
        private static final long serialVersionUID = 1L;
        MalformedRequestException(String msg) {
            super(msg);
        }
    }

    private static final class FixedLengthInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        FixedLengthInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n < 0 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                throw new EOFException("请求体未传完（连接中断）");
            }
            remaining -= n;
            return n;
        }
    }

    /**
     * 流式解码 chunked 请求体，不把整个文件缓冲进堆内存。
     *
     * 为什么需要：iOS 的部分 WebView 内核、微信内置浏览器，以及开了流式代理的
     * Wi-Fi 网关，会把上传请求改写成 Transfer-Encoding: chunked 且不带 Content-Length。
     */
    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private final long maxBytes;
        private long totalRead;
        private long chunkRemaining;
        private boolean needChunkCrlf;
        private boolean eof;

        ChunkedInputStream(InputStream in, long maxBytes) {
            this.in = in;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n < 0 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) {
                return -1;
            }
            while (chunkRemaining == 0) {
                if (needChunkCrlf) {
                    String tail = readLine(in, 64);
                    if (tail == null) {
                        throw new EOFException("chunk 结尾缺少 CRLF");
                    }
                    if (!tail.isEmpty()) {
                        throw new MalformedRequestException("chunk 结尾格式错误");
                    }
                    needChunkCrlf = false;
                }
                String sizeLine = readLine(in, 4096);
                if (sizeLine == null) {
                    throw new EOFException("chunked 请求体不完整");
                }
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) {
                    sizeLine = sizeLine.substring(0, semi);
                }
                sizeLine = sizeLine.trim();
                if (sizeLine.isEmpty()) {
                    throw new MalformedRequestException("chunk 长度为空");
                }
                long size;
                try {
                    size = Long.parseLong(sizeLine, 16);
                } catch (NumberFormatException e) {
                    throw new MalformedRequestException("chunk 长度无法解析：" + sizeLine);
                }
                if (size < 0) {
                    throw new MalformedRequestException("chunk 长度为负：" + sizeLine);
                }
                if (size == 0) {
                    String t;
                    while ((t = readLine(in, 4096)) != null && !t.isEmpty()) {
                        // 忽略 trailer
                    }
                    if (t == null) {
                        throw new EOFException("chunked trailer 不完整");
                    }
                    eof = true;
                    return -1;
                }
                if (totalRead + size > maxBytes) {
                    throw new PayloadTooLargeException("超过 " + (maxBytes / 1048576) + " MB 上限");
                }
                chunkRemaining = size;
                needChunkCrlf = true;
            }
            int toRead = (int) Math.min(len, chunkRemaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                throw new EOFException("chunked 数据未传完");
            }
            chunkRemaining -= n;
            totalRead += n;
            return n;
        }
    }

    private static void respond(Socket socket, int code, String contentType,
                                byte[] body, boolean headOnly) throws IOException {
        OutputStream out = socket.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : code == 204 ? "No Content" : "ERROR") + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (!headOnly && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private void log(String msg) {
        Listener l = listener;
        if (l != null) {
            l.onEvent(msg);
        }
    }

    // ---------------- 下载（GET /dl、GET /get） ----------------

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(urlDecode(k), urlDecode(v));
        }
        return map;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    /** d=up 取上传目录，d=ex 取导出目录；拒绝带路径分隔符或 .. 的文件名。 */
    private File resolve(String which, String name) {
        if (name == null) {
            return null;
        }
        String clean = name.replace('\\', '/');
        if (clean.contains("/") || clean.contains("..")) {
            return null;
        }
        File base = "ex".equals(which) ? exportDir : dir;
        if (base == null) {
            return null;
        }
        File f = new File(base, clean);
        return f.isFile() ? f : null;
    }

    private static void respondFile(Socket socket, File f, boolean headOnly) throws IOException {
        String encoded = urlEncode(f.getName()).replace("+", "%20");
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + f.length() + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + asciiName(f.getName())
                + "\"; filename*=UTF-8''" + encoded + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (headOnly) {
            out.flush();
            return;
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    private static String asciiName(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append(c > 31 && c < 128 && c != '"' && c != '\\' ? c : '_');
        }
        return sb.toString();
    }

    private byte[] dlPage() {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
          .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
          .append("<title>车机文件下载</title><style>")
          .append("*{box-sizing:border-box}")
          .append("body{margin:0;padding:20px;background:#101418;color:#e8edf2;")
          .append("font-family:-apple-system,BlinkMacSystemFont,\"PingFang SC\",\"Microsoft YaHei\",sans-serif}")
          .append("h1{font-size:20px;margin:0 0 6px}")
          .append(".sub{color:#8a97a6;font-size:13px;margin-bottom:18px}")
          .append("h2{font-size:14px;color:#8a97a6;margin:22px 0 10px;font-weight:400}")
          .append(".card{background:#1b2128;border-radius:12px;padding:14px;margin-bottom:10px;")
          .append("display:flex;align-items:center;justify-content:space-between;gap:12px}")
          .append(".n{font-size:14px;word-break:break-all}")
          .append(".m{color:#8a97a6;font-size:12px;margin-top:4px}")
          .append("a.dl{flex:none;padding:9px 16px;border-radius:9px;background:#4caf50;color:#fff;")
          .append("text-decoration:none;font-size:13px}")
          .append(".empty{color:#5c6874;font-size:13px;padding:10px}")
          .append("a.back{display:inline-block;margin-top:22px;color:#4caf50;font-size:13px;text-decoration:none}")
          .append("</style></head><body>")
          .append("<h1>车机文件下载</h1>")
          .append("<div class=\"sub\">点右侧「下载」直接存到电脑或手机</div>");
        appendGroup(sb, "上传的文件", dir, "up");
        appendGroup(sb, "导出的 APK", exportDir, "ex");
        sb.append("<a class=\"back\" href=\"/\">← 返回上传页</a></body></html>");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void appendGroup(StringBuilder sb, String title, File folder, String key) {
        sb.append("<h2>").append(title).append("</h2>");
        List<File> files = new ArrayList<>();
        File[] fs = folder == null ? null : folder.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && !f.getName().startsWith(".")) {
                    files.add(f);
                }
            }
        }
        if (files.isEmpty()) {
            sb.append("<div class=\"empty\">暂无文件</div>");
            return;
        }
        files.sort(new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (File f : files) {
            sb.append("<div class=\"card\"><div><div class=\"n\">").append(esc(f.getName()))
              .append("</div><div class=\"m\">").append(sizeText(f.length())).append("</div></div>")
              .append("<a class=\"dl\" href=\"/get?d=").append(key).append("&amp;f=")
              .append(urlEncode(f.getName())).append("\">下载</a></div>");
        }
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String sizeText(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1048576) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    // ---------------- 上传页 ----------------

    private static final String PAGE = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>传到车机</title>
            <style>
              *{box-sizing:border-box}
              body{margin:0;padding:20px;background:#101418;color:#e8edf2;
                   font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif}
              h1{font-size:20px;margin:0 0 6px}
              .sub{color:#8a97a6;font-size:13px;margin-bottom:20px}
              .card{background:#1b2128;border-radius:14px;padding:18px;margin-bottom:14px}
              /* 选择区：input 用透明覆盖在整块上，而不是 display:none。
                 iOS Safari 对「隐藏的 input + label for」组合并不可靠 ——
                 点下去要么没反应，要么选择器里所有文件都是灰的。
                 把 input 真实铺满这块区域后，点到的就是 input 本身，
                 一定是用户手势，iOS 和安卓都稳定。 */
              .pickWrap{position:relative;overflow:hidden;border-radius:12px}
              .pickWrap input[type=file]{position:absolute;top:0;left:0;width:100%;height:100%;
                   opacity:0;font-size:100px;cursor:pointer;z-index:2;margin:0;padding:0;border:0}
              .pickWrap.uploading{pointer-events:none;opacity:.72}
              .pickWrap.uploading input[type=file]{pointer-events:none}
              label.file{display:block;border:2px dashed #3d4854;border-radius:12px;
                   padding:24px 16px;text-align:center;cursor:pointer;
                   transition:border-color .15s,background .15s}
              label.file:hover{border-color:#4caf50;background:#1a2420}
              label.file:active{background:#20302a}
              .pickIcon{font-size:34px;line-height:1;color:#4caf50;font-weight:300;margin-bottom:8px}
              .pickTitle{font-size:16px;color:#e8edf2;font-weight:600;margin-bottom:4px}
              .pickHint{font-size:12px;color:#8a97a6;line-height:1.6}
              .tips{margin-top:12px;font-size:11px;color:#788595;line-height:1.6}
              .alt{margin-top:12px;text-align:center;font-size:12px;color:#6b7785}
              .alt a{color:#4caf50;text-decoration:underline}
              .btn{display:block;width:100%;margin-top:16px;padding:16px;border:0;border-radius:12px;
                   background:#4caf50;color:#fff;font-size:17px;font-weight:600;
                   transition:background .15s,transform .1s}
              .btn:active{transform:scale(.98)}
              .btn:disabled{background:#242a31;color:#5c6874;font-weight:400}
              .btn.ready{background:#4caf50;box-shadow:0 4px 12px rgba(76,175,80,.35)}
              .bar{height:6px;background:#0c1014;border-radius:3px;overflow:hidden;margin-top:14px;display:none}
              .bar i{display:block;height:100%;width:0;background:#4caf50;transition:width .2s}
              .log{font-family:ui-monospace,Consolas,monospace;font-size:12px;color:#a8b4c0;
                   white-space:pre-wrap;word-break:break-all;max-height:200px;overflow:auto}
              .ok{color:#9be08a}
              .err{color:#e05b5b}
              ul.files{list-style:none;margin:14px 0 0;padding:0}
              ul.files li{display:flex;align-items:center;gap:12px;background:#0f1418;
                   border:1px solid #2c343e;border-radius:10px;padding:10px;margin-bottom:8px}
              .thumb{width:40px;height:40px;flex:none;border-radius:8px;background:#232b34;
                   display:flex;align-items:center;justify-content:center;overflow:hidden;
                   font-size:10px;color:#8a97a6;font-weight:700;letter-spacing:.5px}
              .thumb img{width:100%;height:100%;object-fit:cover}
              .meta{flex:1;min-width:0}
              .fname{font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
              .fsize{font-size:11px;color:#8a97a6;margin-top:3px}
              .rm{flex:none;width:30px;height:30px;border:0;border-radius:8px;background:#2c343e;
                   color:#c8d2dc;font-size:17px;line-height:1;cursor:pointer}
              .rm:hover{background:#8f3a3a;color:#fff}
              .rm:disabled{background:#242a31;color:#5c6874;cursor:not-allowed}
              .rm:disabled:hover{background:#242a31;color:#5c6874}
              label.file.disabled{border-color:#242a31;color:#5c6874;cursor:not-allowed}
              .btn:disabled{background:#2c343e;color:#8a97a6;cursor:not-allowed}
              .empty{color:#5c6874;font-size:13px;text-align:center;padding:8px 0 0}
              label.file:hover{border-color:#4caf50;color:#9be08a}
            </style>
            </head>
            <body>
            <h1>传 APK 到车机</h1>
            <div class="sub">选好 APK 后点上传，同一个 Wi-Fi 下即可 · <a href="/dl" style="color:#4caf50;text-decoration:none">下载车机文件 →</a></div>

            <div class="card">
              <!-- 不要写 accept。iOS 文件选择器按 UTI 过滤、不认 .apk 扩展名，
                   application/vnd.android.package-archive 在 iOS 注册表里也没有对应项；
                   实测连补 application/octet-stream 也救不回来，个别 iOS 版本 / 文件来源
                   （iCloud、微信、第三方网盘导出的包）里 apk 仍然整片变灰点不动，
                   而安卓按扩展名匹配所以一直正常。
                   不写 accept 时所有文件都可选，选错由前端 collect() 和服务端内容校验
                   各拦一次非 APK，进不了车机。 -->
              <div class="pickWrap" id="pickWrap">
                <input id="f" type="file" multiple>
                <label class="file" for="f" id="pick">
                  <div class="pickIcon">＋</div>
                  <div class="pickTitle">点击这里选择 APK</div>
                  <div class="pickHint">可多选 · 可多次添加 · iPhone 在「文件」里选包</div>
                </label>
              </div>
              <ul class="files" id="list"></ul>
              <div class="empty" id="empty">尚未选择文件</div>
              <button class="btn" id="go" disabled>上传</button>
              <div class="bar" id="bar"><i id="fill"></i></div>
              <div class="tips">iPhone 提示：连车机热点若提示「无互联网连接」，请选「继续使用无线局域网」；第三方浏览器若弹「本地网络」权限请点允许；传大包期间请保持手机亮屏。</div>
            </div>

            <div class="card">
              <div class="log" id="log">等待选择文件…</div>
            </div>

            <script>
            var picked=[];
            var blobUrls=[];
            // uploading=true 期间：移除按钮禁用、选择文件禁用、上传按钮禁用。
            // 否则用户删掉正在上传的文件，XHR 里的 File 对象会失效，进度就卡死了。
            var uploading=false;
            var f=document.getElementById('f'),go=document.getElementById('go'),
                pick=document.getElementById('pick'),logEl=document.getElementById('log'),
                pickWrap=document.getElementById('pickWrap'),
                bar=document.getElementById('bar'),fill=document.getElementById('fill'),
                listEl=document.getElementById('list'),emptyEl=document.getElementById('empty');
            var staleInputs=[];

            function say(t,cls){var d=document.createElement('div');
              if(cls)d.className=cls; d.textContent=t;
              logEl.appendChild(d); logEl.scrollTop=logEl.scrollHeight;
              return d;}

            function sizeText(n){
              if(n<1024){return n+' B';}
              if(n<1048576){return (n/1024).toFixed(1)+' KB';}
              return (n/1048576).toFixed(1)+' MB';
            }

            function extOf(name){var i=name.lastIndexOf('.');
              return i>0?name.slice(i+1).toUpperCase().slice(0,4):'FILE';}

            function revokeUrls(){
              for(var i=0;i<blobUrls.length;i++){
                try{URL.revokeObjectURL(blobUrls[i]);}catch(e){}
              }
              blobUrls=[];
            }

            function render(){
              revokeUrls();
              listEl.innerHTML='';
              emptyEl.style.display=picked.length?'none':'block';
              if(!picked.length&&!uploading&&staleInputs.length){
                for(var s=0;s<staleInputs.length;s++){
                  if(staleInputs[s].parentNode){staleInputs[s].parentNode.removeChild(staleInputs[s]);}
                }
                staleInputs=[];
              }
              for(var idx=0;idx<picked.length;idx++){(function(file){
                var li=document.createElement('li');
                var th=document.createElement('div'); th.className='thumb';
                if(file.type&&file.type.indexOf('image/')===0){
                  var img=document.createElement('img');
                  var u=URL.createObjectURL(file);
                  blobUrls.push(u);
                  img.src=u;
                  th.appendChild(img);
                }else{
                  th.textContent=extOf(file.name);
                }
                var meta=document.createElement('div'); meta.className='meta';
                var nm=document.createElement('div'); nm.className='fname';
                nm.textContent=file.name||'(未命名文件)'; nm.title=file.name||'';
                var sz=document.createElement('div'); sz.className='fsize';
                sz.textContent=sizeText(file.size);
                meta.appendChild(nm); meta.appendChild(sz);
                var rm=document.createElement('button'); rm.className='rm'; rm.textContent='×';
                if(uploading){
                  // 上传期间禁止移除：正在传的文件被删掉会让 XHR 读到失效的 File 对象，
                  // 表现为进度卡死或抛异常。传完自动恢复可点。
                  rm.disabled=true;
                  rm.title='上传中，不能移除';
                  rm.style.opacity='0.35';
                  rm.style.cursor='not-allowed';
                }else{
                  rm.title='移除这个文件';
                  rm.onclick=function(){var k=picked.indexOf(file);
                    if(k>=0){picked.splice(k,1); render();}};
                }
                li.appendChild(th); li.appendChild(meta); li.appendChild(rm);
                listEl.appendChild(li);
              })(picked[idx]);}
              go.disabled=picked.length===0||uploading;
              if(uploading){
                go.textContent='上传中…';
                go.classList.remove('ready');
              }else if(picked.length){
                go.textContent='开始上传（'+picked.length+' 个）';
                go.classList.add('ready');
              }else{
                go.textContent='先选择 APK';
                go.classList.remove('ready');
              }
              // 选择区的三段文案，根据状态切换
              if(uploading){
                pick.innerHTML='<div class="pickIcon">…</div>'
                  +'<div class="pickTitle">上传中，请稍候</div>'
                  +'<div class="pickHint">传完可继续添加</div>';
                pick.className='file disabled';
                // 同时摘掉 label for 并拦截点击，避免 pointer-events 穿透 label 再次激活 input
                pick.removeAttribute('for');
                pick.onclick=function(e){e.preventDefault();return false;};
                pickWrap.className='pickWrap uploading';
              }else{
                pick.innerHTML='<div class="pickIcon">＋</div>'
                  +'<div class="pickTitle">'
                  +(picked.length?'继续添加 APK':'点击这里选择 APK')+'</div>'
                  +'<div class="pickHint">可多选 · 可多次添加 · iPhone 在「文件」里选包</div>';
                pick.className='file';
                pick.setAttribute('for','f');
                pick.onclick=null;
                pickWrap.className='pickWrap';
              }
            }

            // input 不带 accept（iOS 会把 apk 判灰），所以在这里先做一轮过滤：
            // 放行 .apk、无扩展名、.bin、.apk.1 等常见 iOS 改名包，具体包体合法性由服务端内容校验把关。
            function collect(fileList){
              if(uploading){return;}
              var skipped=[],skippedEmpty=[],skippedMayBeApk=[];
              for(var i=0;i<fileList.length;i++){
                var nf=fileList[i],dup=false;
                if(nf.size===0){skippedEmpty.push(nf.name||'(空文件)');continue;}
                var isApk=/\\.apk$/i.test(nf.name);
                var isDupNum=/\\.apk\\.[0-9]{1,3}$/i.test(nf.name);
                var isBin=/\\.bin$/i.test(nf.name);
                var hasExt=/\\.[a-z0-9]{1,6}$/i.test(nf.name);
                if(!isApk&&!isDupNum&&!isBin&&hasExt){skipped.push(nf.name);continue;}
                if(!isApk){skippedMayBeApk.push(nf.name||'(无文件名)');}
                for(var j=0;j<picked.length;j++){
                  if(picked[j].name===nf.name&&picked[j].size===nf.size){dup=true;break;}
                }
                if(!dup){picked.push(nf);}
              }
              render();
              if(skippedEmpty.length){say('已忽略空文件（0 字节）：'+skippedEmpty.join('、')
                +'（如在 iCloud 里请先点下载到本地）','err');}
              if(skipped.length){say('已忽略非 APK 文件：'+skipped.join('、'),'err');}
              if(skippedMayBeApk.length){say('注意：'+skippedMayBeApk.join('、')
                +' 将由车机端校验是否为有效 APK','err');}
            }

            function rotateInput(usedEl){
              if(!usedEl||!usedEl.files||!usedEl.files.length){return;}
              // iOS Safari 里清空 input.value 或从 DOM 移入 display:none 都可能影响已选 File 句柄。
              // 原 input 留在 pickWrap 内原地降层（不清空 value、不移出 DOM），
              // 并把全新空 input 盖到最上层，等本轮队列清空后统一清理。
              if(!picked.length){
                usedEl.value='';
                return;
              }
              usedEl.removeAttribute('id');
              usedEl.onchange=null;
              usedEl.style.pointerEvents='none';
              usedEl.style.zIndex='0';
              staleInputs.push(usedEl);
              var fresh=document.createElement('input');
              fresh.id='f';
              fresh.type='file';
              fresh.multiple=true;
              pickWrap.insertBefore(fresh,pick);
              f=fresh;
              bindInput(f);
            }

            function bindInput(el){
              el.onchange=function(){
                if(uploading){return;}
                collect(el.files);
                rotateInput(el);
              };
              el.addEventListener('click',function(e){
                if(uploading){e.preventDefault();return;}
              },false);
            }
            bindInput(f);

            go.onclick=async function(){
              if(!picked.length||uploading){return;}
              uploading=true;
              go.disabled=true; bar.style.display='block';
              render();
              var total=picked.length,done=0,allOk=true;

              // 用 XMLHttpRequest 而不是 fetch：
              // fetch() 在整个上传期间不提供任何回调，进度条只能停在 0%，
              // 传完才突然跳满 —— 看起来就是"卡住不动然后突然好了"。
              // XHR 的 upload.onprogress 能拿到真实已发送字节数。
              function uploadOne(file,onProgress){
                return new Promise(function(resolve,reject){
                  var xhr=new XMLHttpRequest();
                  xhr.open('POST','/upload',true);
                  xhr.upload.onprogress=function(e){
                    if(e.lengthComputable){onProgress(e.loaded,e.total);}
                  };
                  xhr.onload=function(){
                    var body=(xhr.responseText||'').trim();
                    if(xhr.status>=200&&xhr.status<300){
                      resolve(body);
                    }else{
                      reject(new Error(body||('HTTP '+xhr.status)));
                    }
                  };
                  xhr.onerror=function(){reject(new Error('网络错误'));};
                  xhr.ontimeout=function(){reject(new Error('超时'));};
                  xhr.onabort=function(){reject(new Error('已取消'));};
                  // 大文件给足时间：10 分钟
                  xhr.timeout=600000;
                  var fd=new FormData(); fd.append('file',file,file.name||'upload.apk');
                  xhr.send(fd);
                });
              }

              while(picked.length){
                var file=picked[0];
                // 整体进度 = 已完成文件数 + 当前文件的上传比例
                var base=done/total*100;
                var step=(1/total)*100;
                fill.style.width=base.toFixed(1)+'%';
                var progEl=say('上传 '+file.name+' … 0%');
                var lastPct=-1;
                try{
                  var t=await uploadOne(file,function(loaded,totalBytes){
                    var pct=totalBytes>0?(loaded/totalBytes):0;
                    var pctInt=Math.round(pct*100);
                    fill.style.width=(base+step*pct).toFixed(1)+'%';
                    if(pctInt!==lastPct){
                      lastPct=pctInt;
                      var mb=(loaded/1048576).toFixed(1);
                      var mbAll=(totalBytes/1048576).toFixed(1);
                      progEl.textContent='上传 '+file.name+' … '+pctInt+'%  ('+mb+'/'+mbAll+' MB)';
                      logEl.scrollTop=logEl.scrollHeight;
                    }
                  });
                  var ok=t.indexOf('OK')===0;
                  if(!ok){allOk=false;}
                  say(t||'服务端无响应',ok?'ok':'err');
                  // 无论 OK 还是服务端明确拒收（SKIP/ERROR），都从队列移除，避免死循环
                  picked.splice(0,1);
                  done++;
                  render();
                }catch(e){
                  allOk=false;
                  say('失败（'+file.name+'）：'+e.message,'err');
                  break;
                }
                fill.style.width=(done/total*100).toFixed(1)+'%';
              }
              if(allOk){fill.style.width='100%';}
              // 解锁：上传结束（成功或失败）都要恢复，否则 × 和按钮会永久变灰
              uploading=false;
              setTimeout(function(){bar.style.display='none';fill.style.width='0';},allOk?800:1500);
              render();
            };

            render();
            </script>
            </body>
            </html>
            """;
}
