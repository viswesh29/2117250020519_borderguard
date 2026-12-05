# BorderGuard AI — Autonomous Perimeter Surveillance & Telemetry System

**BorderGuard AI** is a real-time perimeter defense and intrusion monitoring platform built with **Spring Boot (Java 17)**, **ESP32-CAM**, and **ESP32-WROOM** sensor nodes.

## Key Capabilities
- **Low-Latency Optical Feed:** Live MJPEG streaming from ESP32-CAM with tactical grid overlay, night-vision contrast filter, and automatic stream recovery.
- **Multi-Sensor Fusion Telemetry:** Real-time USB serial ingestion (`115200 baud`) tracking PIR motion, fence vibration/tamper detection, ultrasonic object distance, and ambient temperature/humidity.
- **Instant Hardware Countermeasures:** One-click perimeter alarm dispatch from the command console directly to the ESP32 hardware buzzer.
- **Cross-Platform Command Console:** Responsive web interface engineered for both local Linux desktop stations and mobile field devices.
