package com.borderguard.dashboard;

import com.fazecast.jSerialComm.SerialPort;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@Service
public class SerialService {

    private volatile SerialPort serialPort;
    private volatile String latestSensorJson = "{\"temperature\":0.0,\"humidity\":0.0,\"distance\":0.0,\"pir\":0,\"serialConnected\":false}";
    private volatile boolean running = true;

    @PostConstruct
    public void startSerialReader() {
        Thread t = new Thread(() -> {
            StringBuilder lineBuf = new StringBuilder();
            while (running) {
                try {
                    SerialPort[] ports = SerialPort.getCommPorts();
                    for (SerialPort p : ports) {
                        if (!running) break;
                        String name = p.getSystemPortName();
                        if (!name.contains("USB") && !name.contains("ACM")) continue;
                        p.setBaudRate(115200);
                        p.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 500, 0);
                        if (!p.openPort()) continue;

                        lineBuf.setLength(0);
                        long probeDeadline = System.currentTimeMillis() + 5000;
                        long lastValidJson = 0;
                        InputStream in = p.getInputStream();

                        while (running && p.isOpen()) {
                            int b = in.read();
                            if (b == -1) {
                                if (lastValidJson == 0 && System.currentTimeMillis() > probeDeadline) break;
                                if (lastValidJson > 0 && System.currentTimeMillis() - lastValidJson > 6000) break;
                                continue;
                            }
                            char c = (char) b;
                            if (c == '\n') {
                                String line = lineBuf.toString().trim();
                                lineBuf.setLength(0);
                                if (line.startsWith("{") && line.endsWith("}")) {
                                    serialPort = p;
                                    lastValidJson = System.currentTimeMillis();
                                    if (!line.contains("serialConnected")) {
                                        line = line.substring(0, line.length() - 1) + ",\"serialConnected\":true}";
                                    }
                                    latestSensorJson = line;
                                }
                            } else if (c != '\r') {
                                lineBuf.append(c);
                            }
                            if (lastValidJson == 0 && System.currentTimeMillis() > probeDeadline) break;
                        }
                        try { p.closePort(); } catch (Exception ignored) {}
                        if (serialPort == p) serialPort = null;
                    }
                } catch (Throwable e) {
                    if (serialPort != null) {
                        try { serialPort.closePort(); } catch (Exception ignored) {}
                        serialPort = null;
                    }
                }
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            }
        }, "ESP32-WROOM-Serial");
        t.setDaemon(true);
        t.start();
    }

    public String getLatestSensorJson() {
        return latestSensorJson;
    }

    public void triggerHardwareAlarm() {
        try {
            if (serialPort != null && serialPort.isOpen()) {
                byte[] msg = "ALARM_ON\nBUZZER_ON\nALARM\n1\n".getBytes(StandardCharsets.UTF_8);
                serialPort.writeBytes(msg, msg.length);
                serialPort.flushIOBuffers();
            }
        } catch (Exception ignored) {}
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (serialPort != null && serialPort.isOpen()) {
            serialPort.closePort();
        }
    }
}
