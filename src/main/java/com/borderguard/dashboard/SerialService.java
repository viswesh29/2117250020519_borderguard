package com.borderguard.dashboard;

import com.fazecast.jSerialComm.SerialPort;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SerialService {

    private volatile SerialPort wroomPort;
    private volatile String latestSensorJson = "{\"temperature\":0.0,\"humidity\":0.0,\"distance\":0.0,\"pir\":0,\"serialConnected\":false}";
    private volatile String detectedCameraIp = null;
    private volatile boolean running = true;
    private final Set<String> activePorts = ConcurrentHashMap.newKeySet();
    private final Map<String, List<String>> portLogs = new ConcurrentHashMap<>();
    private static final Pattern IP_PATTERN = Pattern.compile("(\\d+\\.\\d+\\.\\d+\\.\\d+)");

    @PostConstruct
    public void startSerialManager() {
        Thread supervisor = new Thread(() -> {
            while (running) {
                try {
                    for (SerialPort p : SerialPort.getCommPorts()) {
                        String sysName = p.getSystemPortName();
                        if ((sysName.contains("USB") || sysName.contains("ACM")) && activePorts.add(sysName)) {
                            startPortWorker(p, sysName);
                        }
                    }
                } catch (Throwable ignored) {}
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            }
        }, "Serial-Port-Supervisor");
        supervisor.setDaemon(true);
        supervisor.start();
    }

    private void startPortWorker(SerialPort port, String sysName) {
        portLogs.putIfAbsent(sysName, new CopyOnWriteArrayList<>());
        Thread worker = new Thread(() -> {
            StringBuilder lineBuf = new StringBuilder();
            try {
                port.setBaudRate(115200);
                port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 500, 0);
                if (!port.openPort()) return;

                InputStream in = port.getInputStream();
                while (running && port.isOpen()) {
                    int b = in.read();
                    if (b == -1) continue;
                    char c = (char) b;
                    if (c == '\n') {
                        String line = lineBuf.toString().trim();
                        lineBuf.setLength(0);
                        if (line.isEmpty()) continue;

                        List<String> logs = portLogs.get(sysName);
                        logs.add(line);
                        if (logs.size() > 15) logs.remove(0);

                        if (line.startsWith("{") && line.endsWith("}")) {
                            wroomPort = port;
                            if (!line.contains("serialConnected")) {
                                line = line.substring(0, line.length() - 1) + ",\"serialConnected\":true}";
                            }
                            latestSensorJson = line;
                        } else if (line.contains(".") && (line.toLowerCase().contains("http") || line.toLowerCase().contains("ip") || line.toLowerCase().contains("cam"))) {
                            Matcher m = IP_PATTERN.matcher(line);
                            if (m.find()) {
                                String ip = m.group(1);
                                if (!ip.startsWith("255.") && !ip.equals("0.0.0.0")) {
                                    detectedCameraIp = ip;
                                }
                            }
                        }
                    } else if (c != '\r') {
                        lineBuf.append(c);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                try { port.closePort(); } catch (Exception ignored) {}
                if (wroomPort == port) wroomPort = null;
                activePorts.remove(sysName);
            }
        }, "USB-Reader-" + sysName);
        worker.setDaemon(true);
        worker.start();
    }

    public String getLatestSensorJson() {
        return latestSensorJson;
    }

    public String getDetectedCameraIp() {
        return detectedCameraIp;
    }

    public Map<String, List<String>> getPortLogs() {
        return portLogs;
    }

    public void triggerHardwareAlarm() {
        try {
            SerialPort p = wroomPort;
            if (p != null && p.isOpen()) {
                byte[] msg = "ALARM_ON\nBUZZER_ON\nALARM\n1\n".getBytes(StandardCharsets.UTF_8);
                p.writeBytes(msg, msg.length);
                p.flushIOBuffers();
            }
        } catch (Exception ignored) {}
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (wroomPort != null && wroomPort.isOpen()) {
            wroomPort.closePort();
        }
    }
}
