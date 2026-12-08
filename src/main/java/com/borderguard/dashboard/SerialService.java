package com.borderguard.dashboard;

import com.fazecast.jSerialComm.SerialPort;
import com.fazecast.jSerialComm.SerialPortTimeoutException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Service
public class SerialService {

    // Permanent USB identifier of ESP32-WROOM (CP2102)
    private static final String WROOM_DEVICE =
        "/dev/serial/by-id/usb-Silicon_Labs_CP2102_USB_to_UART_Bridge_Controller_0001-if00-port0";

    private static final int BAUD_RATE = 115200;
    private static final long DISCONNECT_TIMEOUT = 10000;

    private volatile SerialPort wroomPort;

    private volatile boolean running = true;
    private volatile boolean connected = false;

    private volatile String latestSensorJson =
        "{\"temperature\":0.0,\"humidity\":0.0," +
        "\"distance\":0.0,\"pir\":0,\"vibration\":0," +
        "\"serialConnected\":false}";

    private final Object writeLock = new Object();

    // Automatically switch the buzzer off after an alert.
    private final ScheduledExecutorService alarmScheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "borderguard-alarm-timeout");
            thread.setDaemon(true);
            return thread;
        });

    private ScheduledFuture<?> alarmOffTask;

    @PostConstruct
    public void startSerialReader() {

        Thread reader = new Thread(() -> {

            while (running) {

                SerialPort port = null;

                try {

                    // Connect ONLY to the verified WROOM device.
                    port = SerialPort.getCommPort(WROOM_DEVICE);

                    port.setBaudRate(BAUD_RATE);
                    port.setNumDataBits(8);
                    port.setNumStopBits(SerialPort.ONE_STOP_BIT);
                    port.setParity(SerialPort.NO_PARITY);

                    port.setComPortTimeouts(
                        SerialPort.TIMEOUT_READ_SEMI_BLOCKING,
                        500,
                        0
                    );

                    if (!port.openPort()) {
                        throw new IllegalStateException(
                            "Cannot open WROOM USB port"
                        );
                    }

                    wroomPort = port;

                    System.out.println(
                        "[BORDERGUARD] WROOM connected: " + WROOM_DEVICE
                    );

                    InputStream input = port.getInputStream();

                    StringBuilder buffer = new StringBuilder();

                    long lastValidData = System.currentTimeMillis();

                    while (running && port.isOpen()) {

                        int data;

try {
    data = input.read();
} catch (SerialPortTimeoutException timeout) {

    if (System.currentTimeMillis() - lastValidData
            > DISCONNECT_TIMEOUT) {
        System.err.println(
            "[BORDERGUARD] No valid WROOM data for 30 seconds."
        );
        break;
    }

    continue;
}

                        if (data == -1) {

                            if (System.currentTimeMillis()
                                - lastValidData > DISCONNECT_TIMEOUT) {
                                break;
                            }

                            continue;
                        }

                        char ch = (char) data;

                        if (ch == '\n') {

                            String line = buffer.toString().trim();
                            buffer.setLength(0);

                            if (isValidSensorJson(line)) {

                                lastValidData =
                                    System.currentTimeMillis();

                                connected = true;

                                latestSensorJson =
                                    markConnected(line);

                                System.out.println(
                                    "[BORDERGUARD SENSOR] "
                                    + latestSensorJson
                                );
                            }

                        } else if (ch != '\r') {

                            if (buffer.length() < 4096) {
                                buffer.append(ch);
                            } else {
                                buffer.setLength(0);
                            }
                        }

                        if (System.currentTimeMillis()
                            - lastValidData > DISCONNECT_TIMEOUT) {
                            break;
                        }
                    }

                } catch (Exception e) {

                    if (running) {
                        System.err.println(
                            "[BORDERGUARD SERIAL] " + e.getMessage()
                        );
                    }

                } finally {

                    connected = false;

                    latestSensorJson =
                        markDisconnected(latestSensorJson);

                    if (port != null) {
                        try {
                            if (port.isOpen()) {
                                port.closePort();
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    wroomPort = null;
                }

                if (running) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

        }, "BorderGuard-WROOM-Reader");

        reader.setDaemon(true);
        reader.start();
    }

    private boolean isValidSensorJson(String json) {

        if (json == null || json.isEmpty()) {
            return false;
        }

        return json.startsWith("{")
            && json.endsWith("}")
            && (json.contains("\"temperature\"")
                || json.contains("\"pir\""));
    }

    private String markConnected(String json) {

        String updated = json.replaceAll(
            "\"serialConnected\"\\s*:\\s*(true|false)",
            "\"serialConnected\":true"
        );

        if (!updated.contains("\"serialConnected\"")) {

            updated = updated.substring(
                0, updated.length() - 1
            ) + ",\"serialConnected\":true}";
        }

        return updated;
    }

    private String markDisconnected(String json) {

        if (json == null || json.isEmpty()) {
            return "{\"temperature\":0.0,\"humidity\":0.0," +
                "\"distance\":0.0,\"pir\":0,\"vibration\":0," +
                "\"serialConnected\":false}";
        }

        if (json.contains("\"serialConnected\"")) {

            return json.replaceAll(
                "\"serialConnected\"\\s*:\\s*(true|false)",
                "\"serialConnected\":false"
            );
        }

        return json.substring(0, json.length() - 1)
            + ",\"serialConnected\":false}";
    }

    public String getLatestSensorJson() {
        return latestSensorJson;
    }

    public boolean isConnected() {
        return connected;
    }

    // Camera discovery is handled separately.
    public String getDetectedCameraIp() {
        return null;
    }

    public Map<String, List<String>> getPortLogs() {
        return Collections.emptyMap();
    }

    public void triggerHardwareAlarm() {
        synchronized (writeLock) {
            try {
                SerialPort port = wroomPort;

                System.out.println(
                    "[BORDERGUARD ALARM] Trigger requested. port="
                    + (port != null)
                    + ", open=" + (port != null && port.isOpen())
                    + ", connected=" + connected
                );

                if (port != null && port.isOpen() && connected) {
                    byte[] command =
                        "ALARM_ON\\nBUZZER_ON\\nALARM\\n1\\n"
                            .getBytes(StandardCharsets.UTF_8);

                    int written = port.writeBytes(command, command.length);

                    System.out.println(
                        "[BORDERGUARD ALARM] Sent " + written
                        + " of " + command.length + " bytes."
                    );

                    if (alarmOffTask != null) {
                        alarmOffTask.cancel(false);
                    }

                    alarmOffTask = alarmScheduler.schedule(
                        this::stopHardwareAlarm,
                        2,
                        TimeUnit.SECONDS
                    );
                } else {
                    System.err.println(
                        "[BORDERGUARD ALARM] NOT SENT: serial port unavailable."
                    );
                }
            } catch (Exception e) {
                System.err.println(
                    "[BORDERGUARD ALARM] " + e.getMessage()
                );
            }
        }
    }

    public void stopHardwareAlarm() {
        synchronized (writeLock) {
            if (alarmOffTask != null) {
                alarmOffTask.cancel(false);
                alarmOffTask = null;
            }

            try {
                SerialPort port = wroomPort;

                if (port != null && port.isOpen() && connected) {
                    byte[] command =
                        "ALARM_OFF\\nBUZZER_OFF\\n"
                            .getBytes(StandardCharsets.UTF_8);

                    int written = port.writeBytes(command, command.length);

                    System.out.println(
                        "[BORDERGUARD ALARM] Stop command: "
                        + written + " of " + command.length + " bytes."
                    );
                } else {
                    System.err.println(
                        "[BORDERGUARD ALARM] Stop command not sent: port unavailable."
                    );
                }
            } catch (Exception e) {
                System.err.println(
                    "[BORDERGUARD ALARM STOP] " + e.getMessage()
                );
            }
        }
    }

    @PreDestroy
    public void stop() {

        stopHardwareAlarm();
        running = false;
        alarmScheduler.shutdownNow();

        SerialPort port = wroomPort;

        if (port != null && port.isOpen()) {
            port.closePort();
        }
    }
}
