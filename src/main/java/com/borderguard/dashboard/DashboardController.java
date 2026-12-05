package com.borderguard.dashboard;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

@RestController
@RequestMapping("/api")
public class DashboardController {

    private final SerialService serialService;
    private final List alerts = new CopyOnWriteArrayList();
    private volatile boolean cameraRunning = true;

    private final Map settings = new HashMap();
    private final Map profile = new HashMap();

    public DashboardController(SerialService serialService) throws Exception {
        this.serialService = serialService;
        Files.createDirectories(Paths.get("alerts_photos"));
        settings.put("cameraIp", "10.139.184.168");
        settings.put("wifiSsid", "V-Planet");
        settings.put("wifiPassword", "20112007");
        settings.put("linePos", 50);
        settings.put("orientation", "vertical");
        settings.put("sensitivity", 35);

        profile.put("name", "Viswesh");
        profile.put("place", "Border Sector Outpost");
        profile.put("borderNumber", "BG-01");
        profile.put("role", "Perimeter Monitoring Operator");
    }

    @GetMapping(value = "/sensors", produces = "application/json")
    public String getSensors() {
        return serialService.getLatestSensorJson();
    }

    @PostMapping("/camera/state")
    public Map setCameraState(@RequestBody Map body) {
        cameraRunning = Boolean.TRUE.equals(body.get("running"));
        return Map.of("running", cameraRunning);
    }

    @GetMapping("/camera/state")
    public Map getCameraState() {
        return Map.of(
            "running", cameraRunning,
            "cameraIp", settings.get("cameraIp"),
            "wifiSsid", settings.get("wifiSsid")
        );
    }

    @GetMapping("/camera/discover")
    public Map discoverCamera() {
        String found = findEsp32Cam();
        if (found != null) {
            settings.put("cameraIp", found);
            return Map.of("found", true, "cameraIp", found);
        }
        return Map.of("found", false, "cameraIp", settings.get("cameraIp"));
    }

    private String findEsp32Cam() {
        String saved = String.valueOf(settings.get("cameraIp")).trim();
        if (isStreamAlive(saved)) return saved;

        try {
            Enumeration nets = NetworkInterface.getNetworkInterfaces();
            while (nets.hasMoreElements()) {
                NetworkInterface netint = (NetworkInterface) nets.nextElement();
                if (!netint.isUp() || netint.isLoopback()) continue;
                Enumeration addrs = netint.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = (InetAddress) addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        String host = addr.getHostAddress();
                        String prefix = host.substring(0, host.lastIndexOf('.') + 1);
                        ExecutorService pool = Executors.newFixedThreadPool(32);
                        List futures = new ArrayList();
                        for (int i = 1; i <= 254; i++) {
                            final String candidate = prefix + i;
                            futures.add(pool.submit(() -> isStreamAlive(candidate) ? candidate : null));
                        }
                        pool.shutdown();
                        for (Object f : futures) {
                            try {
                                String res = (String) ((Future) f).get(400, TimeUnit.MILLISECONDS);
                                if (res != null) {
                                    pool.shutdownNow();
                                    return res;
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean isStreamAlive(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        int[] ports = ip.contains(":") ? new int[]{0} : new int[]{81, 80};
        for (int p : ports) {
            String target = (p == 0) ? ip : ip + ":" + p;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + target + "/stream").openConnection();
                c.setConnectTimeout(250);
                c.setReadTimeout(250);
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    @PostMapping("/camera/wifi")
    public Map connectCameraWifi(@RequestBody Map payload) {
        String ssid = String.valueOf(payload.getOrDefault("wifiSsid", "")).trim();
        String pass = String.valueOf(payload.getOrDefault("wifiPassword", "")).trim();
        String ip = String.valueOf(payload.getOrDefault("cameraIp", settings.get("cameraIp"))).trim();

        if (!ssid.isEmpty()) settings.put("wifiSsid", ssid);
        if (!pass.isEmpty()) settings.put("wifiPassword", pass);
        if (!ip.isEmpty()) settings.put("cameraIp", ip);

        List steps = new ArrayList();
        if (!ssid.isEmpty()) {
            try {
                List cmd = new ArrayList(List.of("nmcli", "dev", "wifi", "connect", ssid));
                if (!pass.isEmpty()) {
                    cmd.add("password");
                    cmd.add(pass);
                }
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                p.waitFor();
                steps.add("Connected to " + ssid);
            } catch (Exception e) {
                steps.add("Wi-Fi profile saved");
            }
        }

        String discovered = findEsp32Cam();
        if (discovered != null) {
            settings.put("cameraIp", discovered);
            steps.add("ESP32-CAM found at " + discovered);
        } else {
            steps.add("Scanning for ESP32-CAM on " + ssid);
        }

        cameraRunning = true;
        return Map.of(
            "ok", true,
            "cameraIp", settings.get("cameraIp"),
            "wifiSsid", settings.get("wifiSsid"),
            "message", String.join(" | ", steps)
        );
    }

    @GetMapping("/stream")
    public void proxyStream(HttpServletResponse response) {
        if (!cameraRunning) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        String ip = String.valueOf(settings.get("cameraIp")).trim();
        if (!isStreamAlive(ip)) {
            String found = findEsp32Cam();
            if (found != null) {
                ip = found;
                settings.put("cameraIp", found);
            }
        }
        response.setContentType("multipart/x-mixed-replace; boundary=123456789000000000000987654321");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        int[] ports = ip.contains(":") ? new int[]{0} : new int[]{81, 80};
        for (int port : ports) {
            HttpURLConnection conn = null;
            try {
                String target = (port == 0) ? ip : ip + ":" + port;
                URL url = new URL("http://" + target + "/stream");
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(3000);
                String upstreamType = conn.getContentType();
                if (upstreamType != null && !upstreamType.isBlank()) {
                    response.setContentType(upstreamType);
                }
                try (var in = conn.getInputStream();
                     var out = response.getOutputStream()) {
                    byte[] buf = new byte[4096];
                    int len;
                    while (cameraRunning && (len = in.read(buf)) != -1) {
                        out.write(buf, 0, len);
                        out.flush();
                    }
                    return;
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        response.setStatus(HttpServletResponse.SC_GATEWAY_TIMEOUT);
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
        Map record = Map.of(
            "time", timestamp,
            "reason", String.valueOf(payload.getOrDefault("reason", "Border Line Crossed")),
            "photoUrl", "/alert-images/" + fileName
        );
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
