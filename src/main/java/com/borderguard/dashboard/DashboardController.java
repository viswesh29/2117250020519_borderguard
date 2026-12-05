package com.borderguard.dashboard;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/api")
public class DashboardController {

    private final SerialService serialService;
    private final List> alerts = new CopyOnWriteArrayList<>();
    private volatile boolean cameraRunning = true;

    private final Map<String, Object> settings = new HashMap<>(Map.of(
        "cameraIp", "10.139.184.168",
        "wifiSsid", "Planet",
        "wifiPassword", "20112007",
        "linePos", 50,
        "orientation", "vertical",
        "sensitivity", 35
    ));

    private final Map<String, String> profile = new HashMap<>(Map.of(
        "name", "Viswesh",
        "place", "Border Sector Outpost",
        "borderNumber", "BG-01",
        "role", "Perimeter Monitoring Operator"
    ));

    public DashboardController(SerialService serialService) throws Exception {
        this.serialService = serialService;
        Files.createDirectories(Paths.get("alerts_photos"));
    }

    @GetMapping(value = "/sensors", produces = "application/json")
    public String getSensors() {
        return serialService.getLatestSensorJson();
    }

    @PostMapping("/camera/state")
    public Map<String, Object> setCameraState(@RequestBody Map<String, Boolean> body) {
        cameraRunning = Boolean.TRUE.equals(body.get("running"));
        return Map.of("running", cameraRunning);
    }

    @GetMapping("/camera/state")
    public Map<String, Object> getCameraState() {
        return Map.of(
            "running", cameraRunning,
            "cameraIp", settings.get("cameraIp"),
            "wifiSsid", settings.get("wifiSsid")
        );
    }

    @PostMapping("/camera/wifi")
    public Map<String, Object> connectCameraWifi(@RequestBody Map<String, String> payload) {
        String ssid = payload.getOrDefault("wifiSsid", "").trim();
        String pass = payload.getOrDefault("wifiPassword", "").trim();
        String ip = payload.getOrDefault("cameraIp", String.valueOf(settings.get("cameraIp"))).trim();

        if (!ssid.isEmpty()) settings.put("wifiSsid", ssid);
        if (!pass.isEmpty()) settings.put("wifiPassword", pass);
        if (!ip.isEmpty()) settings.put("cameraIp", ip);

        List<String> steps = new ArrayList<>();

        // 1. Push new Wi-Fi credentials to ESP32-CAM if reachable on current IP
        if (!ssid.isEmpty() && !ip.isEmpty()) {
            try {
                String query = "ssid=" + URLEncoder.encode(ssid, StandardCharsets.UTF_8)
                             + "&pass=" + URLEncoder.encode(pass, StandardCharsets.UTF_8);
                URL url = new URL("http://" + ip + "/wifi?" + query);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                int code = conn.getResponseCode();
                conn.disconnect();
                steps.add("Sent Wi-Fi config to ESP32-CAM (" + code + ")");
            } catch (Exception e) {
                steps.add("ESP32-CAM offline at old IP (will connect once powered on)");
            }
        }

        // 2. Connect Ubuntu laptop to the target Wi-Fi network via nmcli
        if (!ssid.isEmpty()) {
            try {
                List<String> cmd = new ArrayList<>(List.of("nmcli", "dev", "wifi", "connect", ssid));
                if (!pass.isEmpty()) {
                    cmd.add("password");
                    cmd.add(pass);
                }
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                p.waitFor();
                steps.add("Host Wi-Fi switched to: " + ssid);
            } catch (Exception e) {
                steps.add("Host Wi-Fi switch skipped: " + e.getMessage());
            }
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
        response.setContentType("multipart/x-mixed-replace; boundary=123456789000000000000987654321");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + "/stream");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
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
            }
        } catch (Exception e) {
            response.setStatus(HttpServletResponse.SC_GATEWAY_TIMEOUT);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @GetMapping("/alerts")
    public List> getAlerts() {
        return alerts;
    }

    @PostMapping("/alerts")
    public Map<String, String> createAlert(@RequestBody Map<String, String> payload) throws Exception {
        String base64Image = payload.get("image").split(",")[1];
        byte[] imageBytes = Base64.getDecoder().decode(base64Image);
        String fileName = "alert_" + System.currentTimeMillis() + ".png";
        Files.write(Paths.get("alerts_photos", fileName), imageBytes);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        Map<String, String> record = Map.of(
            "time", timestamp,
            "reason", payload.getOrDefault("reason", "Border Line Crossed"),
            "photoUrl", "/alert-images/" + fileName
        );
        alerts.add(0, record);
        serialService.triggerHardwareAlarm();
        return record;
    }

    @GetMapping("/settings")
    public Map<String, Object> getSettings() {
        return settings;
    }

    @PostMapping("/settings")
    public Map<String, Object> updateSettings(@RequestBody Map<String, Object> newSettings) {
        settings.putAll(newSettings);
        return settings;
    }

    @GetMapping("/profile")
    public Map<String, String> getProfile() {
        return profile;
    }

    @PostMapping("/profile")
    public Map<String, String> updateProfile(@RequestBody Map<String, String> newProfile) {
        profile.putAll(newProfile);
        return profile;
    }
}
