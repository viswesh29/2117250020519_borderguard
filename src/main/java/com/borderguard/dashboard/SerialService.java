package com.borderguard.dashboard;

import com.fazecast.jSerialComm.SerialPort;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

@Service
public class SerialService {
    private static final String[] CANDIDATE_PORTS = {"/dev/ttyUSB0", "/dev/ttyUSB1"};
    private volatile SerialPort activePort;
    private volatile String latestSensorJson =
        "{\"pir\":0,\"vibration\":0,\"distance\":0.0,\"temperature\":0.0,\"humidity\":0.0,\"connected\":false}";

    @PostConstruct
    public void startSerialListener() {
        new Thread(() -> {
            int index = 0;
            while (true) {
                String portName = CANDIDATE_PORTS[index % CANDIDATE_PORTS.length];
                index++;
                SerialPort port = null;
                try {
                    port = SerialPort.getCommPort(portName);
                    port.setBaudRate(115200);
                    port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 2500, 1000);

                    if (port.openPort()) {
                        System.out.println("Checking Serial Port: " + portName);
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(port.getInputStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                line = line.trim();
                                if (line.isEmpty()) continue;
                                System.out.println("[" + portName + "] " + line);

                                if (line.startsWith("{") && line.endsWith("}")) {
                                    activePort = port;
                                    String cleanJson = line
                                        .replaceAll(":\\s*nan", ":0.0")
                                        .replaceAll(":\\s*inf", ":0.0")
                                        .replaceAll(":\\s*-inf", ":0.0");

                                    latestSensorJson = cleanJson.substring(0, cleanJson.length() - 1)
                                        + ",\"connected\":true}";
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                } finally {
                    if (port != null && port.isOpen()) port.closePort();
                    activePort = null;
                    latestSensorJson = "{\"pir\":0,\"vibration\":0,\"distance\":0.0,\"temperature\":0.0,\"humidity\":0.0,\"connected\":false}";
                }
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            }
        }, "ESP32-Serial-Thread").start();
    }

    public String getLatestSensorJson() {
        return latestSensorJson;
    }

    public void triggerHardwareAlarm() {
        SerialPort port = activePort;
        if (port != null && port.isOpen()) {
            try {
                OutputStream out = port.getOutputStream();
                out.write("ALARM\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception ignored) {}
        }
    }
}
