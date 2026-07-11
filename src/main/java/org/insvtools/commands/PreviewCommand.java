package org.insvtools.commands;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves a local web UI to visually preview an insv file, select multiple segments to keep
 * and cut each of them in full quality (via {@link CutCommand}, so INSV metadata is preserved).
 *
 * Video playback is done by the browser itself (macOS Safari/Chrome decode HEVC natively).
 * Thumbnails for the filmstrip are extracted with ffmpeg if it is available on PATH.
 */
public class PreviewCommand extends AbstractCommand {
    private static final Pattern INSV_FILE_PATTERN = Pattern.compile("(\\w*)(VID|LRV)_(\\d{8}_\\d{6})_(\\d\\d)_(\\d+)\\.(\\w+)");
    private static final int THUMB_CACHE_SIZE = 512;

    private final int port;
    private final String ffmpegPath;
    private final String ffprobePath;
    private volatile File mainFile; // Can be null (no file opened yet) and can be switched from the UI.
    private final Gson gson = new Gson();
    private final Semaphore thumbSemaphore = new Semaphore(2);
    private final Map<String, byte[]> thumbCache =
            Collections.synchronizedMap(new LinkedHashMap<String, byte[]>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > THUMB_CACHE_SIZE;
                }
            });
    private final List<CutJob> jobs = Collections.synchronizedList(new ArrayList<CutJob>());
    private final Object cutLock = new Object();

    private static class CutJob {
        int id;
        transient File file; // Snapshot of the opened file at job creation, not exposed via JSON.
        double start;
        double end;
        String status = "running"; // running | done | error
        String error;
        List<String> files = new ArrayList<>();
    }

    public PreviewCommand(String fileName, int port, String ffmpegPath) {
        super(fileName);
        this.mainFile = fileName == null ? null : new File(fileName);
        this.port = port;
        this.ffmpegPath = ffmpegPath == null ? "ffmpeg" : ffmpegPath;
        this.ffprobePath = ffmpegPath == null ? "ffprobe" :
                new File(new File(ffmpegPath).getParentFile(), "ffprobe").getPath();
    }

    @Override
    public void run() throws Exception {
        if (mainFile != null && !mainFile.exists()) {
            throw new Exception("File " + fileName + " not found");
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);

        server.createContext("/", guard(exchange -> serveResource(exchange, "/preview.html", "text/html; charset=utf-8")));
        server.createContext("/info", guard(this::handleInfo));
        server.createContext("/video", guard(this::handleVideo));
        server.createContext("/thumb", guard(this::handleThumb));
        server.createContext("/cut", guard(this::handleCut));
        server.createContext("/jobs", guard(this::handleJobs));
        server.createContext("/open", guard(this::handleOpen));

        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        logger.info("Preview server started: " + url);
        logger.info("Press Ctrl+C to stop");

        openBrowser(url);

        // Block forever, the server works until the user stops the process.
        Thread.currentThread().join();
    }

    private void openBrowser(String url) {
        String os = System.getProperty("os.name", "").toLowerCase();
        String[] cmd = os.contains("mac") ? new String[]{"open", url} :
                os.contains("win") ? new String[]{"cmd", "/c", "start", url} :
                new String[]{"xdg-open", url};
        try {
            Runtime.getRuntime().exec(cmd);
        }
        catch (IOException e) {
            logger.debug("Can't open browser automatically: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- group files

    private List<File> groupFiles() {
        if (mainFile == null) {
            return Collections.emptyList();
        }

        Matcher matcher = INSV_FILE_PATTERN.matcher(mainFile.getName());

        if (!matcher.matches()) {
            return Collections.singletonList(mainFile);
        }

        String prefix = matcher.group(1);
        String dateTime = matcher.group(3);
        String num = matcher.group(5);
        String ext = matcher.group(6);

        if ("insv".equals(ext) || "lrv".equals(ext))
            ext = "(insv|lrv)";

        Pattern groupPattern = Pattern.compile(prefix + "(VID|LRV)_" + dateTime + "_\\d\\d_" + num + "\\." + ext);

        File dir = mainFile.getAbsoluteFile().getParentFile();
        File[] files = dir.listFiles(f -> groupPattern.matcher(f.getName()).matches());

        if (files == null || files.length == 0) {
            return Collections.singletonList(mainFile);
        }

        List<File> result = new ArrayList<>(Arrays.asList(files));
        result.sort((a, b) -> a.getName().compareTo(b.getName()));

        return result;
    }

    /**
     * The file used for playback and thumbnails: prefer the low-resolution (LRV) file
     * of the group if present, it is much lighter to decode and seek.
     */
    private File previewFile() {
        for (File file : groupFiles()) {
            if (file.getName().startsWith("LRV_")) {
                return file;
            }
        }

        return mainFile;
    }

    // ---------------------------------------------------------------- request guard

    /**
     * The server binds to loopback, but a browser can still reach it from any web page:
     * this guard blocks the two resulting attacks. Rejecting non-loopback Host headers
     * defeats DNS rebinding (which would otherwise let a remote site read local files via
     * /video); rejecting foreign Origins defeats cross-site requests (CSRF) to /open and /cut.
     */
    private HttpHandler guard(HttpHandler handler) {
        return exchange -> {
            if (!isLoopbackHost(exchange.getRequestHeaders().getFirst("Host"))
                    || !isAllowedOrigin(exchange.getRequestHeaders().getFirst("Origin"))) {
                sendText(exchange, 403, "Forbidden");
                return;
            }

            handler.handle(exchange);
        };
    }

    private static String hostOf(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }

        String host = hostHeader.trim();

        if (host.startsWith("[")) { // IPv6 literal, e.g. [::1]:8990
            int close = host.indexOf(']');
            return close > 0 ? host.substring(1, close) : host;
        }

        int colon = host.indexOf(':');
        return colon >= 0 ? host.substring(0, colon) : host;
    }

    private static boolean isLoopbackName(String host) {
        return "127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equalsIgnoreCase(host);
    }

    /** A missing Host header (HTTP/1.0) is allowed; a present one must name loopback. */
    private static boolean isLoopbackHost(String hostHeader) {
        return hostHeader == null || isLoopbackName(hostOf(hostHeader));
    }

    /**
     * Same-origin (and non-browser) requests carry no Origin or one pointing at loopback;
     * a cross-site request from another web page carries that page's origin and is rejected.
     * A literal "null" origin (sandboxed iframe, file://) is treated as foreign, our own
     * loopback page never sends it.
     */
    private static boolean isAllowedOrigin(String origin) {
        if (origin == null) {
            return true;
        }

        int schemeEnd = origin.indexOf("://");
        if (schemeEnd < 0) {
            return false;
        }

        return isLoopbackName(hostOf(origin.substring(schemeEnd + 3)));
    }

    // ---------------------------------------------------------------- handlers

    private void handleInfo(HttpExchange exchange) throws IOException {
        JsonObject info = new JsonObject();
        info.addProperty("fileName", mainFile == null ? null : mainFile.getName());
        info.addProperty("previewFileName", mainFile == null ? null : previewFile().getName());
        info.addProperty("duration", mainFile == null ? 0d : probeDuration());
        info.addProperty("ffmpeg", ffmpegAvailable());

        List<String> group = new ArrayList<>();
        for (File file : groupFiles()) {
            group.add(file.getName());
        }
        info.add("groupFiles", gson.toJsonTree(group));

        sendJson(exchange, 200, info);
    }

    private void handleVideo(HttpExchange exchange) throws IOException {
        if (mainFile == null) {
            sendText(exchange, 404, "No file opened");
            return;
        }

        File file = previewFile();
        long fileLength = file.length();
        String rangeHeader = exchange.getRequestHeaders().getFirst("Range");

        // Strong validators are required: without ETag/Last-Modified Chrome's media loader
        // refuses to combine multiple range responses into one stream and playback stalls.
        String etag = "\"" + file.getName().hashCode() + '-' + fileLength + '-' + file.lastModified() + '"';
        exchange.getResponseHeaders().set("ETag", etag);
        exchange.getResponseHeaders().set("Last-Modified", httpDate(file.lastModified()));
        // The file is served from local disk, browser-side caching only risks serving
        // stale/partial entries after the server or file changes.
        exchange.getResponseHeaders().set("Cache-Control", "no-store");

        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }

        long start = 0;
        long end = fileLength - 1;
        boolean partial = false;

        if (rangeHeader != null) {
            Matcher matcher = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(rangeHeader.trim());

            if (matcher.matches()) {
                partial = true;

                if (!matcher.group(1).isEmpty()) {
                    start = Long.parseLong(matcher.group(1));

                    if (!matcher.group(2).isEmpty())
                        end = Math.min(Long.parseLong(matcher.group(2)), fileLength - 1);
                }
                else if (!matcher.group(2).isEmpty()) {
                    // Suffix range: last N bytes.
                    start = Math.max(0, fileLength - Long.parseLong(matcher.group(2)));
                }
            }
        }

        if (start >= fileLength) {
            exchange.getResponseHeaders().set("Content-Range", "bytes */" + fileLength);
            exchange.sendResponseHeaders(416, -1);
            return;
        }

        long length = end - start + 1;

        logger.debug("Video request [range=" + rangeHeader + ", start=" + start + ", end=" + end + ']');

        exchange.getResponseHeaders().set("Content-Type", "video/mp4");
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");

        if (partial) {
            exchange.getResponseHeaders().set("Content-Range", "bytes " + start + '-' + end + '/' + fileLength);
            exchange.sendResponseHeaders(206, length);
        }
        else {
            exchange.sendResponseHeaders(200, length);
        }

        try (RandomAccessFile raf = new RandomAccessFile(file, "r");
             OutputStream out = exchange.getResponseBody()) {
            raf.seek(start);

            byte[] buffer = new byte[128 * 1024];
            long remaining = length;

            while (remaining > 0) {
                int read = raf.read(buffer, 0, (int)Math.min(buffer.length, remaining));

                if (read < 0)
                    break;

                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
        catch (IOException e) {
            // Browser aborted the request (usual for video seeking), nothing to do.
        }
    }

    private void handleThumb(HttpExchange exchange) throws IOException {
        if (mainFile == null) {
            sendText(exchange, 404, "No file opened");
            return;
        }

        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        double time;
        int height;

        try {
            time = Double.parseDouble(query.get("t"));
            height = query.containsKey("h") ? Integer.parseInt(query.get("h")) : 120;
        }
        catch (Exception e) {
            sendText(exchange, 400, "Expected parameters: t=<seconds>[&h=<height>]");
            return;
        }

        String cacheKey = String.format("%s/%.2f/%d", previewFile().getName(), time, height);
        byte[] jpeg = thumbCache.get(cacheKey);

        if (jpeg == null) {
            try {
                thumbSemaphore.acquire();

                try {
                    jpeg = extractThumb(time, height);
                }
                finally {
                    thumbSemaphore.release();
                }
            }
            catch (Exception e) {
                logger.debug("Thumbnail extraction failed at " + time + "s: " + e.getMessage());
                sendText(exchange, 500, "Thumbnail extraction failed: " + e.getMessage());
                return;
            }

            thumbCache.put(cacheKey, jpeg);
        }

        exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
        exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
        exchange.sendResponseHeaders(200, jpeg.length);

        try (OutputStream out = exchange.getResponseBody()) {
            out.write(jpeg);
        }
    }

    private void handleCut(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendText(exchange, 405, "POST expected");
            return;
        }

        if (mainFile == null) {
            sendText(exchange, 400, "No file opened");
            return;
        }

        JsonObject request = gson.fromJson(
                new InputStreamReader(exchange.getRequestBody(), StandardCharsets.UTF_8), JsonObject.class);

        final double start = request.has("start") ? request.get("start").getAsDouble() : 0d;
        final double end = request.has("end") ? request.get("end").getAsDouble() : 0d;

        if (start < 0 || (end != 0 && end <= start)) {
            sendText(exchange, 400, "Invalid segment times");
            return;
        }

        final CutJob job = new CutJob();
        job.id = jobs.size() + 1;
        job.file = mainFile;
        job.start = start;
        job.end = end;
        jobs.add(job);

        Thread worker = new Thread(() -> runCutJob(job), "cut-job-" + job.id);
        worker.setDaemon(true);
        worker.start();

        JsonObject response = new JsonObject();
        response.addProperty("job", job.id);
        sendJson(exchange, 200, response);
    }

    private void runCutJob(CutJob job) {
        // Cuts run one at a time: concurrent cuts of a multi-gigabyte file only thrash the disk.
        synchronized (cutLock) {
            try {
                File file = job.file;

                String ext = CutCommand.fileExtension(file);
                String nameWoExt = file.getName().replaceAll(Pattern.quote(ext) + "$", "");
                File dir = file.getAbsoluteFile().getParentFile();

                CutCommand cut = null;
                Map<File, File> filesToProcess = null;

                for (int n = 1; n < 1000; n++) {
                    File candidate = new File(dir, nameWoExt + ".cut" + n + ext);
                    CutCommand candidateCut = new CutCommand(file.getPath(), candidate.getPath(),
                            job.start, job.end, 0, true);
                    Map<File, File> candidateFiles = candidateCut.filesToProcess();

                    if (candidateFiles.values().stream().noneMatch(File::exists)) {
                        cut = candidateCut;
                        filesToProcess = candidateFiles;
                        break;
                    }
                }

                if (cut == null) {
                    throw new Exception("Can't find free output file name");
                }

                cut.run();

                for (File outFile : filesToProcess.values()) {
                    job.files.add(outFile.getName());
                }

                job.status = "done";
            }
            catch (Exception e) {
                job.status = "error";
                job.error = e.getMessage() == null ? e.toString() : e.getMessage();
                logger.error("Cut job " + job.id + " failed: " + job.error, e);
            }
        }
    }

    /**
     * Opens another file. Either an explicit path is passed in the request body
     * or the native file dialog is shown (macOS).
     */
    private void handleOpen(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendText(exchange, 405, "POST expected");
            return;
        }

        JsonObject request = gson.fromJson(
                new InputStreamReader(exchange.getRequestBody(), StandardCharsets.UTF_8), JsonObject.class);

        String path = request != null && request.has("path") && !request.get("path").isJsonNull() ?
                request.get("path").getAsString().trim() : null;

        JsonObject response = new JsonObject();

        if (path == null || path.isEmpty()) {
            try {
                path = chooseFileDialog();
            }
            catch (UnsupportedOperationException e) {
                sendText(exchange, 501, "No native file dialog available, pass the file path instead");
                return;
            }

            if (path == null) { // Dialog cancelled.
                response.addProperty("cancelled", true);
                sendJson(exchange, 200, response);
                return;
            }
        }

        File file = new File(path);
        String name = file.getName().toLowerCase();

        if (!file.isFile()) {
            sendText(exchange, 400, "File not found: " + path);
            return;
        }

        if (!name.endsWith(".insv") && !name.endsWith(".lrv") && !name.endsWith(".mp4")) {
            sendText(exchange, 400, "Expected an *.insv, *.lrv or *.mp4 file");
            return;
        }

        mainFile = file;
        thumbCache.clear();

        synchronized (jobs) {
            jobs.clear();
        }

        logger.info("Opened file " + file.getAbsolutePath());

        response.addProperty("fileName", file.getName());
        sendJson(exchange, 200, response);
    }

    /**
     * Shows the native macOS file dialog and returns the chosen path,
     * null if cancelled by the user.
     */
    private String chooseFileDialog() throws UnsupportedOperationException {
        if (!System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            throw new UnsupportedOperationException("Native dialog is implemented for macOS only");
        }

        try {
            Process process = new ProcessBuilder("osascript",
                    "-e", "tell application \"System Events\" to activate",
                    "-e", "POSIX path of (choose file with prompt \"Open Insta360 video\" of type {\"insv\", \"lrv\", \"mp4\"})")
                    .start();

            String output = new String(readFully(process.getInputStream()), StandardCharsets.UTF_8).trim();
            String errors = new String(readFully(process.getErrorStream()), StandardCharsets.UTF_8).trim();

            if (process.waitFor() != 0 || output.isEmpty()) {
                if (errors.contains("canceled") || errors.contains("cancelled") || errors.contains("-128")) {
                    return null;
                }

                throw new UnsupportedOperationException(errors.isEmpty() ? "osascript failed" : errors);
            }

            return output;
        }
        catch (UnsupportedOperationException e) {
            throw e;
        }
        catch (Exception e) {
            throw new UnsupportedOperationException(e.getMessage());
        }
    }

    private void handleJobs(HttpExchange exchange) throws IOException {
        List<CutJob> snapshot;

        synchronized (jobs) {
            snapshot = new ArrayList<>(jobs);
        }

        sendJson(exchange, 200, gson.toJsonTree(snapshot));
    }

    // ---------------------------------------------------------------- ffmpeg

    private Boolean ffmpegAvailableCached;

    private synchronized boolean ffmpegAvailable() {
        if (ffmpegAvailableCached == null) {
            try {
                Process process = new ProcessBuilder(ffmpegPath, "-version").start();
                readFully(process.getInputStream());
                ffmpegAvailableCached = process.waitFor() == 0;
            }
            catch (Exception e) {
                ffmpegAvailableCached = false;
            }

            if (!ffmpegAvailableCached) {
                logger.info("ffmpeg not found ('" + ffmpegPath + "'), filmstrip thumbnails will be unavailable");
            }
        }

        return ffmpegAvailableCached;
    }

    private double probeDuration() {
        try {
            Process process = new ProcessBuilder(ffprobePath, "-v", "error",
                    "-show_entries", "format=duration", "-of", "csv=p=0",
                    previewFile().getAbsolutePath()).start();

            String output = new String(readFully(process.getInputStream()), StandardCharsets.UTF_8).trim();

            if (process.waitFor() == 0 && !output.isEmpty()) {
                return Double.parseDouble(output);
            }
        }
        catch (Exception e) {
            logger.debug("ffprobe duration detection failed: " + e.getMessage());
        }

        return 0d; // Unknown, the browser player will report it instead.
    }

    private byte[] extractThumb(double time, int height) throws Exception {
        Process process = new ProcessBuilder(ffmpegPath, "-hide_banner", "-loglevel", "error",
                "-ss", String.format(java.util.Locale.ROOT, "%.3f", time),
                "-i", previewFile().getAbsolutePath(),
                "-frames:v", "1", "-vf", "scale=-2:" + height,
                "-f", "mjpeg", "pipe:1").start();

        byte[] jpeg = readFully(process.getInputStream());
        String errors = new String(readFully(process.getErrorStream()), StandardCharsets.UTF_8).trim();

        if (process.waitFor() != 0 || jpeg.length == 0) {
            throw new Exception(errors.isEmpty() ? "no frame produced" : errors);
        }

        return jpeg;
    }

    private static byte[] readFully(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int read;

        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }

        return out.toByteArray();
    }

    // ---------------------------------------------------------------- http helpers

    private void serveResource(HttpExchange exchange, String resource, String contentType) throws IOException {
        try (InputStream in = PreviewCommand.class.getResourceAsStream(resource)) {
            if (in == null) {
                sendText(exchange, 404, "Resource not found: " + resource);
                return;
            }

            byte[] body = readFully(in);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, body.length);

            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private void sendJson(HttpExchange exchange, int code, Object body) throws IOException {
        byte[] bytes = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);

        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendText(HttpExchange exchange, int code, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);

        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String httpDate(long millis) {
        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));

        return format.format(new java.util.Date(millis));
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> result = new LinkedHashMap<>();

        if (query == null)
            return result;

        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');

            if (eq > 0) {
                result.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }

        return result;
    }
}
