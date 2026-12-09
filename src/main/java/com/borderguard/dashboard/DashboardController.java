package com.borderguard.dashboard;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import javax.imageio.*;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
@SuppressWarnings({"rawtypes", "unchecked"})
public class DashboardController {

    private final SerialService serialService;
    private final List alerts = new CopyOnWriteArrayList();
    private final Object frameLock = new Object();
    private volatile boolean cameraRunning = false;
    private volatile long lastDashboardHeartbeat = 0L;
    private final ScheduledExecutorService sessionWatchdog =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "BORDERGUARD-Session-Watchdog");
            t.setDaemon(true);
            return t;
        });
    private volatile byte[] latestJpeg = null;
    private volatile long frameSeq = 0;
    private volatile long lastAlertTimestamp = 0;
    private volatile long lastVisionCheck = 0;
    private volatile String cameraStatus = "Scanning for ESP32-CAM...";
    private volatile Thread readerThread = null;

    // Latest-frame-only vision pipeline: stale frames are replaced, not queued.
    private static final class VisionFrame {
        final byte[] jpeg;
        final BufferedImage decoded;

        VisionFrame(byte[] jpeg, BufferedImage decoded) {
            this.jpeg = jpeg;
            this.decoded = decoded;
        }
    }

    private final AtomicReference<VisionFrame> pendingVisionFrame =
        new AtomicReference<>();

    private final ExecutorService visionExecutor =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "BORDERGUARD-Vision-Worker");
            t.setDaemon(true);
            return t;
        });

    private final ExecutorService alertPhotoWriter =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "BORDERGUARD-Photo-Writer");
            t.setDaemon(true);
            return t;
        });
    private int[] prevFullGray = null;
    private int prevPrevDim = 0;

    // Localized red-line motion detection state
    private boolean lineZoneArmed = true;
    private long lastLineMotionAt = 0L;
    private long lastMotionDetectedAt = 0L;
    private long lastVisionDiagnosticAt = 0L;
    private boolean redLineAlarmActive = false;

    private synchronized void resetMotionTracking() {
        if (redLineAlarmActive) {
            serialService.stopHardwareAlarm();
            redLineAlarmActive = false;
            System.out.println(
                "[BORDERGUARD ALARM] Tracking reset. Alarm OFF."
            );
        }

        prevFullGray = null;
        prevPrevDim = 0;
        lineZoneArmed = true;
        lastLineMotionAt = 0L;
        lastMotionDetectedAt = 0L;
    }

    private final Map settings = new ConcurrentHashMap();
    private final Map profile = new ConcurrentHashMap();

    public DashboardController(SerialService serialService) throws Exception {
        this.serialService = serialService;
        Files.createDirectories(Paths.get("alerts_photos"));
        settings.put("cameraIp", "10.139.184.168");
        settings.put("wifiSsid", "V Planet ");
        settings.put("wifiPassword", "26112007");
        settings.put("linePos", 50);
        settings.put("orientation", "vertical");
        settings.put("sensitivity", 45);

        profile.put("name", "Viswesh");
        profile.put("place", "Border Sector Outpost");
        profile.put("borderNumber", "BG-01");
        profile.put("role", "Perimeter Monitoring Operator");
        sessionWatchdog.scheduleAtFixedRate(() -> {
            if (cameraRunning && lastDashboardHeartbeat > 0 &&
                System.currentTimeMillis() - lastDashboardHeartbeat > 8000) {
                stopMonitoring();
            }
        }, 2, 2, TimeUnit.SECONDS);

        startVisionWorker();
    }

    private void startVisionWorker() {
        visionExecutor.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                VisionFrame frame = pendingVisionFrame.getAndSet(null);

                if (frame == null) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }

                if (!cameraRunning) continue;

                try {
                    BufferedImage img = frame.decoded != null
                        ? frame.decoded
                        : ImageIO.read(new ByteArrayInputStream(frame.jpeg));

                    if (img != null && cameraRunning) {
                        checkRedLineCrossing(img);
                    }
                } catch (Exception e) {
                    System.err.println(
                        "[BORDERGUARD VISION] Frame processing error: "
                        + e.getMessage()
                    );
                }
            }
        });
    }

    private synchronized void stopMonitoring() {
        cameraRunning = false;
        lastDashboardHeartbeat = 0L;
        pendingVisionFrame.set(null);
        resetMotionTracking();
        latestJpeg = null;
        synchronized (frameLock) {
            frameSeq++;
            frameLock.notifyAll();
        }
        serialService.stopHardwareAlarm();
        cameraStatus = "Monitoring stopped";
    }

    @PostMapping("/monitoring/session")
    public Map monitoringSession(@RequestBody Map body) {
        boolean active = Boolean.TRUE.equals(body.get("running"));

        if (active) {
            lastDashboardHeartbeat = System.currentTimeMillis();
            cameraRunning = true;
            startCameraWorker();
        } else {
            stopMonitoring();
        }

        return Map.of("running", cameraRunning, "status", cameraStatus);
    }

    private BufferedImage decodeRgb565(byte[] raw, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        int idx = 0;
        for (int i = 0; i < pixels.length; i++) {
            int b0 = raw[idx++] & 0xFF;
            int b1 = raw[idx++] & 0xFF;
            int rgb565 = (b0 << 8) | b1;
            int r = ((rgb565 >> 11) & 0x1F) * 255 / 31;
            int g = ((rgb565 >> 5) & 0x3F) * 255 / 63;
            int b = (rgb565 & 0x1F) * 255 / 31;
            pixels[i] = (r << 16) | (g << 8) | b;
        }
        return img;
    }

    private byte[] encodeFastJpeg(BufferedImage img, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);
        try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(baos)) {
            writer.setOutput(out);
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }


    private synchronized void checkRedLineCrossing(BufferedImage img) {
        if (!cameraRunning || img == null) return;

        int w = img.getWidth();
        int h = img.getHeight();
        if (w < 20 || h < 20) return;

        int posPct = Integer.parseInt(
            String.valueOf(settings.getOrDefault("linePos", 50)));
        String orient = String.valueOf(
            settings.getOrDefault("orientation", "vertical"));
        int sens = Integer.parseInt(
            String.valueOf(settings.getOrDefault("sensitivity", 45)));

        posPct = Math.max(5, Math.min(95, posPct));

        boolean horizontal = "horizontal".equalsIgnoreCase(orient);
        int axisLength = horizontal ? h : w;
        int line = (posPct * axisLength) / 100;
        int bandRadius = Math.max(2, axisLength / 40);
        int threshold = Math.max(18, 65 - sens);

        int[] rgb = img.getRGB(0, 0, w, h, null, 0, w);
        int[] gray = new int[rgb.length];

        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            gray[i] = (((p >> 16) & 0xFF)
                     + ((p >> 8) & 0xFF)
                     + (p & 0xFF)) / 3;
        }

        int dim = w * 10000 + h;

        if (prevFullGray != null && prevPrevDim == dim) {
            int movedCount = 0;
            int lineMotionCount = 0;
            int lineSampleCount = 0;

            int minX = w, minY = h, maxX = -1, maxY = -1;

            // Examine every pixel, especially the narrow red-line zone.
            for (int y = 0; y < h; y++) {
                int row = y * w;

                for (int x = 0; x < w; x++) {
                    boolean inLineZone = Math.abs(
                        (horizontal ? y : x) - line) <= bandRadius;

                    if (inLineZone) lineSampleCount++;

                    if (Math.abs(gray[row + x] - prevFullGray[row + x])
                            > threshold) {
                        movedCount++;

                        minX = Math.min(minX, x);
                        maxX = Math.max(maxX, x);
                        minY = Math.min(minY, y);
                        maxY = Math.max(maxY, y);

                        if (inLineZone) {
                            lineMotionCount++;
                        }
                    }
                }
            }

            long now = System.currentTimeMillis();

            double motionRatio = movedCount / (double) rgb.length;
            int minimumMotion = Math.max(8, rgb.length / 500);

            boolean enoughMotion = movedCount >= minimumMotion;
            boolean acceptableRatio = motionRatio <= 0.85;

            // Line-zone motion also keeps the alarm timing accurate for
            // small objects that do not produce large whole-frame motion.
            boolean lineTouched = lineMotionCount >= 2;

            if (lineTouched || (enoughMotion && acceptableRatio)) {
                lastMotionDetectedAt = now;
            }

            // Rearm only after movement in the line zone has stopped.
            if (!lineTouched && !lineZoneArmed
                    && now - lastLineMotionAt >= 800) {
                lineZoneArmed = true;
                System.out.println(
                    "[BORDERGUARD VISION] Red-line zone clear. Detector rearmed."
                );
            }

            if (lineTouched) {
                lastLineMotionAt = now;

                if (lineZoneArmed) {
                    lineZoneArmed = false;

                    // Trigger and snapshot the exact frame that detected
                    // movement. Image saving remains asynchronous.
                    if (!redLineAlarmActive) {
                        serialService.triggerHardwareAlarm();
                        redLineAlarmActive = true;
                        System.out.println(
                            "[BORDERGUARD ALARM] Red-line contact detected. Buzzer ON."
                        );
                    }

                    queueIntrusionAlertFromFrame(img, posPct, orient);
                    lastAlertTimestamp = now;

                    System.out.printf(
                        "[BORDERGUARD ALARM] Captured triggering frame. "
                        + "Line movement=%d, zone=±%d pixels.%n",
                        lineMotionCount, bandRadius
                    );
                }
            }

            if (now - lastMotionDetectedAt > 1800) {
                if (redLineAlarmActive) {
                    serialService.stopHardwareAlarm();
                    redLineAlarmActive = false;
                    System.out.println(
                        "[BORDERGUARD ALARM] Movement ended. Buzzer OFF."
                    );
                }
            }

            if (now - lastVisionDiagnosticAt >= 2000) {
                lastVisionDiagnosticAt = now;

                System.out.printf(
                    "[BORDERGUARD VISION] size=%dx%d moved=%d/%d "
                    + "ratio=%.4f lineMoved=%d/%d line=%s:%d%% "
                    + "band=±%d armed=%s box=%dx%d%n",
                    w, h, movedCount, rgb.length, motionRatio,
                    lineMotionCount, lineSampleCount,
                    orient, posPct, bandRadius, lineZoneArmed,
                    maxX - minX, maxY - minY
                );
            }
        } else {
            lineZoneArmed = true;
            lastLineMotionAt = 0L;
            lastMotionDetectedAt = 0L;
        }

        prevFullGray = gray;
        prevPrevDim = dim;
    }

    private void queueIntrusionAlertFromFrame(
            BufferedImage src, int posPct, String orient) {
        BufferedImage snapshot = new BufferedImage(
            src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);

        Graphics2D copyGraphics = snapshot.createGraphics();
        copyGraphics.drawImage(src, 0, 0, null);
        copyGraphics.dispose();

        try {
            alertPhotoWriter.execute(
                () -> saveIntrusionAlertFromFrame(snapshot, posPct, orient)
            );
        } catch (RejectedExecutionException e) {
            System.err.println(
                "[BORDERGUARD ALERT] Photo task could not be queued."
            );
        }
    }

    private void saveIntrusionAlertFromFrame(BufferedImage src, int posPct, String orient) {
        try {
            // Preserve the actual camera resolution; do not enlarge the source.
            int w = src.getWidth();
            int h = src.getHeight();

            BufferedImage annotated = new BufferedImage(
                w, h, BufferedImage.TYPE_INT_RGB);

            Graphics2D g = annotated.createGraphics();
            g.drawImage(src, 0, 0, null);

            g.setColor(new Color(255, 46, 76));
            g.setStroke(new BasicStroke(2f));

            if ("horizontal".equalsIgnoreCase(orient)) {
                int y = (posPct * h) / 100;
                g.drawLine(0, y, w, y);
            } else {
                int x = (posPct * w) / 100;
                g.drawLine(x, 0, x, h);
            }

            String timestamp = LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

            g.setColor(new Color(0, 0, 0, 190));
            g.fillRect(0, Math.max(0, h - 17), w, 17);
            g.setColor(Color.WHITE);
            g.setFont(new Font("SansSerif", Font.BOLD, 9));
            g.drawString("LINE CROSSING | " + timestamp, 3, h - 5);
            g.dispose();

            Files.createDirectories(Paths.get("alerts_photos"));

            String fileName = "alert_" + System.currentTimeMillis() + ".png";
            boolean written = ImageIO.write(
                annotated, "png",
                Paths.get("alerts_photos", fileName).toFile());

            if (!written) {
                throw new IOException("PNG writer unavailable");
            }

            Map record = new LinkedHashMap();
            record.put("time", timestamp);
            record.put("reason", "Red Line Crossed");
            record.put("photoUrl", "/alert-images/" + fileName);
            alerts.add(0, record);

        } catch (Exception e) {
            System.err.println("Could not save intrusion photo: " + e.getMessage());
        }
    }



    private void publishFrame(byte[] jpg, String status) {
        publishFrame(jpg, status, null);
    }

    // Reuse the already-decoded RGB565 image for vision processing.
    private void publishFrame(byte[] jpg, String status, BufferedImage decodedImage) {
        synchronized (frameLock) {
            latestJpeg = jpg;
            frameSeq++;
            frameLock.notifyAll();
        }

        cameraStatus = status;

        // Publish the newest frame for background vision processing.
        // The camera-reading thread does not decode or analyze this frame.
        if (cameraRunning) {
            pendingVisionFrame.set(new VisionFrame(jpg, decodedImage));
        }
    }

    private String getLocalSubnetPrefix() {
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (InterfaceAddress ia : nic.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (addr instanceof Inet4Address) {
                        String host = addr.getHostAddress();
                        if (!host.startsWith("127.") && !host.startsWith("172.17.")) {
                            return host.substring(0, host.lastIndexOf('.') + 1);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "10.139.184.";
    }

    private List<String> resolveCandidateIps() {
        LinkedHashSet<String> ips = new LinkedHashSet<>();

        String serialIp = serialService.getDetectedCameraIp();
        if (serialIp != null && !serialIp.isBlank()) {
            settings.put("cameraIp", serialIp.trim());
            ips.add(serialIp.trim());
        }

        String configuredIp = String.valueOf(settings.getOrDefault("cameraIp", "")).trim();
        if (!configuredIp.isBlank() && !"null".equalsIgnoreCase(configuredIp)) {
            ips.add(configuredIp);
        }

        // Fallback for direct ESP32 access-point mode.
        ips.add("192.168.4.1");

        return new ArrayList<>(ips);
    }

    private synchronized void startCameraWorker() {
        if (readerThread != null && readerThread.isAlive()) return;
        readerThread = new Thread(() -> {
            final int W = 160, H = 120, FRAME_BYTES = W * H * 2;
            while (true) {
                if (!cameraRunning) {
                    cameraStatus = "Camera stopped";
                    try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                    continue;
                }

                for (String ip : resolveCandidateIps()) {
                    if (!cameraRunning) break;
                    // RHYX M21-45: use the verified continuous RGB565 endpoint directly.
                    String[] candidates = {
                        "http://" + ip + ":81/stream"
                    };

                    for (String targetUrl : candidates) {
                        if (!cameraRunning) break;
                        HttpURLConnection conn = null;
                        try {
                            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
                            conn.setConnectTimeout(900);
                            conn.setReadTimeout(10000);
                            if (conn.getResponseCode() != 200) continue;

                            String ctype = String.valueOf(conn.getContentType()).toLowerCase();
                            if (ctype.contains("text/html")) continue;

                            settings.put("cameraIp", ip);
                            if (ctype.contains("multipart") || ctype.contains("jpeg") || ctype.contains("mjpeg")) {
                                try (BufferedInputStream bis = new BufferedInputStream(conn.getInputStream(), 65536)) {
                                    ByteArrayOutputStream jpegBuf = new ByteArrayOutputStream(32768);
                                    int prevB = -1, curB;
                                    boolean inJpeg = false;
                                    while (cameraRunning && (curB = bis.read()) != -1) {
                                        if (!inJpeg) {
                                            if (prevB == 0xFF && curB == 0xD8) {
                                                inJpeg = true;
                                                jpegBuf.reset();
                                                jpegBuf.write(0xFF);
                                                jpegBuf.write(0xD8);
                                            }
                                        } else {
                                            jpegBuf.write(curB);
                                            if (prevB == 0xFF && curB == 0xD9) {
                                                inJpeg = false;
                                                publishFrame(jpegBuf.toByteArray(), "LIVE MJPEG (" + targetUrl + ")");
                                            }
                                        }
                                        prevB = curB;
                                    }
                                }
                            } else {
                                try (DataInputStream din = new DataInputStream(new BufferedInputStream(conn.getInputStream(), 32768))) {
                                    byte[] frameBuf = new byte[FRAME_BYTES];
                                    while (cameraRunning) {
                                        din.readFully(frameBuf);
                                        BufferedImage img = decodeRgb565(frameBuf, W, H);
                                        publishFrame(encodeFastJpeg(img, 0.60f), "LIVE RGB (" + targetUrl + ")", img);
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    }

                    for (String snapPath : new String[]{"/capture", "/jpg"}) {
                        String snapUrl = "http://" + ip + snapPath;
                        try {
                            HttpURLConnection test = (HttpURLConnection) new URL(snapUrl).openConnection();
                            test.setConnectTimeout(800);
                            test.setReadTimeout(1500);
                            if (test.getResponseCode() == 200) {
                                byte[] first = test.getInputStream().readAllBytes();
                                test.disconnect();
                                if (first.length > 500) {
                                    settings.put("cameraIp", ip);
                                    publishFrame(first, "LIVE SNAPSHOT (" + snapUrl + ")");
                                    while (cameraRunning) {
                                        HttpURLConnection sc = (HttpURLConnection) new URL(snapUrl).openConnection();
                                        sc.setConnectTimeout(800);
                                        sc.setReadTimeout(1500);
                                        byte[] bytes = sc.getInputStream().readAllBytes();
                                        sc.disconnect();
                                        if (bytes.length > 500) {
                                            publishFrame(bytes, "LIVE SNAPSHOT (" + snapUrl + ")");
                                        }
                                        Thread.sleep(35);
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }

                cameraStatus = "Awaiting ESP32-CAM on Wi-Fi...";
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        }, "ESP32-CAM-FastTracker");
        readerThread.setDaemon(true);
        readerThread.start();
    }
   @GetMapping(value = "/sensors", produces = "application/json")
    public String getSensors() {
        return serialService.getLatestSensorJson();
    }

    @GetMapping("/debug")
    public Map getDebugInfo() {
        return Map.of(
            "sensors", serialService.getLatestSensorJson(),
            "detectedCameraIp", String.valueOf(serialService.getDetectedCameraIp()),
            "cameraStatus", cameraStatus,
            "hasFrame", latestJpeg != null,
            "portLogs", serialService.getPortLogs()
        );
    }

    @PostMapping("/camera/state")
    public Map setCameraState(@RequestBody Map body) {
        if (Boolean.TRUE.equals(body.get("running"))) {
            lastDashboardHeartbeat = System.currentTimeMillis();
            cameraRunning = true;
            startCameraWorker();
        } else {
            stopMonitoring();
        }
        return Map.of("running", cameraRunning, "status", cameraStatus);
    }

    @GetMapping("/camera/state")
    public Map getCameraState() {
        return Map.of(
            "running", cameraRunning,
            "hasFrame", latestJpeg != null,
            "lastAlertTime", lastAlertTimestamp,
            "status", cameraStatus,
            "cameraIp", settings.get("cameraIp"),
            "wifiSsid", settings.get("wifiSsid")
        );
    }

    @GetMapping("/camera/discover")
    public Map discoverCamera() {
        List<String> ips = resolveCandidateIps();
        String ip = ips.isEmpty() ? String.valueOf(settings.get("cameraIp")) : ips.get(0);
        return Map.of("found", true, "cameraIp", ip);
    }

    @PostMapping("/camera/wifi")
    public Map connectCameraWifi(@RequestBody Map payload) {
        String ssid = String.valueOf(payload.getOrDefault("wifiSsid", "")).trim();
        String pass = String.valueOf(payload.getOrDefault("wifiPassword", "")).trim();
        String ip = String.valueOf(payload.getOrDefault("cameraIp", settings.get("cameraIp"))).trim();
        if (!ssid.isEmpty()) settings.put("wifiSsid", ssid);
        if (!pass.isEmpty()) settings.put("wifiPassword", pass);
        if (!ip.isEmpty()) settings.put("cameraIp", ip);
        latestJpeg = null;
        resetMotionTracking();
        return Map.of("ok", true, "cameraIp", settings.get("cameraIp"), "wifiSsid", settings.get("wifiSsid"), "message", "Camera settings saved for " + ip);
    }

    @GetMapping("/stream")
    public void proxyStream(HttpServletResponse response) throws Exception {
        if (!cameraRunning) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        startCameraWorker();
        response.setContentType("multipart/x-mixed-replace; boundary=frame");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        OutputStream out = response.getOutputStream();
        long lastSentSeq = -1;
        while (cameraRunning) {
            byte[] jpg;
            synchronized (frameLock) {
                while (cameraRunning && frameSeq == lastSentSeq) {
                    frameLock.wait(200);
                }
                jpg = latestJpeg;
                lastSentSeq = frameSeq;
            }
            if (jpg != null) {
                String hdr = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.length + "\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(jpg);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        }
    }

    @GetMapping("/alerts")
    public List getAlerts() {
        return alerts;
    }

    @PostMapping("/alerts")
    public Map createAlert(@RequestBody Map payload) throws Exception {
        String imgData = String.valueOf(payload.get("image"));
        String base64Image = imgData.contains(",") ? imgData.split(",")[1] : imgData;
        byte[] imageBytes = Base64.getDecoder().decode(base64Image);
        String fileName = "alert_" + System.currentTimeMillis() + ".png";
        Files.write(Paths.get("alerts_photos", fileName), imageBytes);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        Map record = new LinkedHashMap();
        record.put("time", timestamp);
        record.put("reason", String.valueOf(payload.getOrDefault("reason", "Red Line Crossed")));
        record.put("photoUrl", "/alert-images/" + fileName);
        alerts.add(0, record);
        serialService.triggerHardwareAlarm();
        return record;
    }

    @GetMapping("/settings")
    public Map getSettings() {
        return settings;
    }

    @PostMapping("/settings")
    public Map updateSettings(@RequestBody Map newSettings) {
        settings.putAll(newSettings);
        resetMotionTracking();
        return settings;
    }

    @GetMapping("/profile")
    public Map getProfile() {
        return profile;
    }

    @PostMapping("/profile")
    public Map updateProfile(@RequestBody Map newProfile) {
        profile.putAll(newProfile);
        return profile;
    }
}
