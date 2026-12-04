package com.borderguard.dashboard;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/api")
public class DashboardController {

    private final SerialService serialService;
    private final List<Map<String, String>> alerts = new CopyOnWriteArrayList<>();

    private final Map<String, Object> settings = new HashMap<>(Map.of(
        "cameraIp", "10.139.184.168",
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

    @GetMapping("/stream")
    public void proxyStream(HttpServletResponse response) {
        String ip = String.valueOf(settings.get("cameraIp")).trim();
        response.setContentType("application/octet-stream");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + "/stream");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            try (var in = conn.getInputStream();
                 var out = response.getOutputStream()) {
                byte[] buf = new byte[4096];
                int len;
                while ((len = in.read(buf)) != -1) {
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
    public List<Map<String, String>> getAlerts() {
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
