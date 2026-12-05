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
                    if (serialPort == null || !serialPort.isOpen()) {
                        SerialPort[] ports = SerialPort.getCommPorts();
                        for (SerialPort p : ports) {
                            String name = p.getSystemPortName();
                            if (name.contains("USB0") || name.contains("USB0") || name.contains("ACM")) {
                                p.setBaudRate(115200);
                                p.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 500, 0);
                                if (p.openPort()) {
                                    serialPort = p;
                                    break;
                                }
                            }
                        }
                    }
                    if (serialPort != null && serialPort.isOpen()) {
                        InputStream in = serialPort.getInputStream();
                        while (running && serialPort.isOpen()) {
                            int b = in.read();
                            if (b == -1) continue;
                            char c = (char) b;
                            if (c == '\n') {
                                String line = lineBuf.toString().trim();
                                lineBuf.setLength(0);
                                if (line.startsWith("{") && line.endsWith("}")) {
                                    latestSensorJson = line;
                                }
                            } else if (c != '\r') {
                                lineBuf.append(c);
                            }
                        }
                    }
                } catch (Throwable e) {
                    if (serialPort != null) {
                        try { serialPort.closePort(); } catch (Exception ignored) {}
                        serialPort = null;
                    }
                }
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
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
                byte[] msg = "ALARM_ON\nBUZZER_ON\nALARM\n1\n{\"buzzer\":1}\n".getBytes(StandardCharsets.UTF_8);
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
