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

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
@SuppressWarnings({"rawtypes", "unchecked"})
public class DashboardController {

    private final SerialService serialService;
    private final List alerts = new CopyOnWriteArrayList();
    private final Object frameLock = new Object();
    private volatile boolean cameraRunning = true;
    private volatile byte[] latestJpeg = null;
    private volatile long frameSeq = 0;
    private volatile long lastAlertTimestamp = 0;
    private volatile long lastVisionCheck = 0;
    private volatile String cameraStatus = "Scanning for ESP32-CAM...";
    private volatile Thread readerThread = null;
    private int[] prevFullGray = null;
    private int prevPrevDim = 0;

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
        startCameraWorker();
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

    private void checkRedLineCrossing(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        int posPct = Integer.parseInt(String.valueOf(settings.getOrDefault("linePos", 50)));
        String orient = String.valueOf(settings.getOrDefault("orientation", "vertical"));
        int sens = Integer.parseInt(String.valueOf(settings.getOrDefault("sensitivity", 45)));

        int[] rgb = img.getRGB(0, 0, w, h, null, 0, w);
        int[] gray = new int[rgb.length];
        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            gray[i] = (((p >> 16) & 0xFF) + ((p >> 8) & 0xFF) + (p & 0xFF)) / 3;
        }

        int dim = w * 10000 + h;
        if (prevFullGray != null && prevPrevDim == dim) {
            int thresh = Math.max(12, 58 - sens);
            int minX = w, minY = h, maxX = 0, maxY = 0, movedCount = 0;
            for (int y = 0; y < h; y += 2) {
                int row = y * w;
                for (int x = 0; x < w; x += 2) {
                    if (Math.abs(gray[row + x] - prevFullGray[row + x]) > thresh) {
                        movedCount++;
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }

            if (movedCount > Math.max(10, (w * h) / 650)) {
                boolean crossed;
                if ("horizontal".equalsIgnoreCase(orient)) {
                    int lineY = (posPct * h) / 100;
                    crossed = (minY <= lineY + 18 && maxY >= lineY - 18);
                } else {
                    int lineX = (posPct * w) / 100;
                    crossed = (minX <= lineX + 18 && maxX >= lineX - 18);
                }

                long now = System.currentTimeMillis();
                if (crossed && (now - lastAlertTimestamp) > 2500) {
                    lastAlertTimestamp = now;
                    saveIntrusionAlertFromFrame(img, posPct, orient);
                }
            }
        }
        prevFullGray = gray;
        prevPrevDim = dim;
    }
private void saveIntrusionAlertFromFrame(BufferedImage src, int posPct, String orient) {
        try {
            int w = Math.max(320, src.getWidth());
            int h = Math.max(240, src.getHeight());
            BufferedImage annotated = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = annotated.createGraphics();
            g.drawImage(src, 0, 0, w, h, null);

            g.setColor(new Color(255, 46, 76));
            g.setStroke(new BasicStroke(3f));
            if ("horizontal".equalsIgnoreCase(orient)) {
                int y = (posPct * h) / 100;
                g.drawLine(0, y, w, y);
            } else {
                int x = (posPct * w) / 100;
                g.drawLine(x, 0, x, h);
            }

            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            g.setColor(new Color(0, 0, 0, 185));
            g.fillRect(0, h - 24, w, 24);
            g.setColor(Color.WHITE);
            g.setFont(new Font("Monospaced", Font.BOLD, 12));
            g.drawString("RED LINE CROSSED | " + timestamp, 8, h - 8);
            g.dispose();

            String fileName = "alert_" + System.currentTimeMillis() + ".png";
            ImageIO.write(annotated, "png", Paths.get("alerts_photos", fileName).toFile());

            Map record = new LinkedHashMap();
            record.put("time", timestamp);
            record.put("reason", "Red Line Crossed");
            record.put("photoUrl", "/alert-images/" + fileName);
            alerts.add(0, record);

            serialService.triggerHardwareAlarm();
        } catch (Exception ignored) {}
    }

    private void publishFrame(byte[] jpg, String status) {
        synchronized (frameLock) {
            latestJpeg = jpg;
            frameSeq++;
            frameLock.notifyAll();
        }
        cameraStatus = status;
        long now = System.currentTimeMillis();
        if (now - lastVisionCheck > 120) {
            lastVisionCheck = now;
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpg));
                if (img != null) checkRedLineCrossing(img);
            } catch (Exception ignored) {}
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
            settings.put("cameraIp", serialIp);
            ips.add(serialIp);
        }
        ips.add(String.valueOf(settings.get("cameraIp")).trim());
        ips.add("192.168.4.1");

        String prefix = getLocalSubnetPrefix();
        ExecutorService pool = Executors.newFixedThreadPool(48);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            final String candidate = prefix + i;
            futures.add(pool.submit(() -> {
                for (int port : new int[]{80, 81}) {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(candidate, port), 220);
                        return candidate;
                    } catch (Exception ignored) {}
                }
                return null;
            }));
        }
        pool.shutdown();
        for (Future<String> f : futures) {
            try {
                String found = f.get(400, TimeUnit.MILLISECONDS);
                if (found != null) ips.add(found);
            } catch (Exception ignored) {}
        }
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
                    String[] candidates = {
                        "http://" + ip + ":81/stream",
                        "http://" + ip + "/stream",
                        "http://" + ip + "/mjpeg/1",
                        "http://" + ip + "/"
                    };

                    for (String targetUrl : candidates) {
                        if (!cameraRunning) break;
                        HttpURLConnection conn = null;
                        try {
                            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
                            conn.setConnectTimeout(900);
                            conn.setReadTimeout(3000);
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
                                        publishFrame(encodeFastJpeg(img, 0.78f), "LIVE RGB (" + targetUrl + ")");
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
        cameraRunning = Boolean.TRUE.equals(body.get("running"));
        if (cameraRunning) startCameraWorker();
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
        prevFullGray = null;
        cameraRunning = true;
        startCameraWorker();
        return Map.of("ok", true, "cameraIp", settings.get("cameraIp"), "wifiSsid", settings.get("wifiSsid"), "message", "Connected to " + ip);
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
        prevFullGray = null;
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
