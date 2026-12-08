#include <DHT.h>

// ==========================================
// BORDERGUARD AI - ESP32-WROOM
// Corrected Sensor + LED + Buzzer Firmware
// ==========================================

#define PIR_PIN       27
#define VIB_PIN       26

#define TRIG_PIN      19
#define ECHO_PIN      18

#define DHT_PIN        4
#define DHT_TYPE      DHT11

#define BUZZER_PIN    25

#define LED_RED_1     32
#define LED_RED_2     33

DHT dht(DHT_PIN, DHT_TYPE);

unsigned long lastSendTime = 0;
unsigned long alarmUntil = 0;

bool alarmActive = false;

// ==========================================
// LED AND BUZZER CONTROL
// ==========================================

void setAlarm(bool state) {

    alarmActive = state;

    digitalWrite(BUZZER_PIN, state ? HIGH : LOW);
    digitalWrite(LED_RED_1, state ? HIGH : LOW);
    digitalWrite(LED_RED_2, state ? HIGH : LOW);
}

// ==========================================
// JAVA COMMAND HANDLER
// ==========================================

void handleSerialCommands() {

    while (Serial.available()) {

        String cmd = Serial.readStringUntil('\n');
        cmd.trim();

        if (cmd == "ALARM_ON" ||
            cmd == "BUZZER_ON" ||
            cmd == "ALARM" ||
            cmd == "1") {

            alarmUntil = millis() + 2000;
            setAlarm(true);
        }

        else if (cmd == "ALARM_OFF" ||
                 cmd == "BUZZER_OFF") {

            alarmUntil = 0;
            setAlarm(false);
        }
    }
}

// ==========================================
// ULTRASONIC SENSOR
// ==========================================

float readDistance() {

    digitalWrite(TRIG_PIN, LOW);
    delayMicroseconds(2);

    digitalWrite(TRIG_PIN, HIGH);
    delayMicroseconds(10);

    digitalWrite(TRIG_PIN, LOW);

    long duration = pulseIn(ECHO_PIN, HIGH, 30000);

    if (duration == 0) {
        return 0.0;
    }

    return duration * 0.0343 / 2.0;
}

// ==========================================
// SETUP
// ==========================================

void setup() {

    Serial.begin(115200);
    Serial.setTimeout(20);

    pinMode(PIR_PIN, INPUT);
    pinMode(VIB_PIN, INPUT);

    pinMode(TRIG_PIN, OUTPUT);
    pinMode(ECHO_PIN, INPUT);

    pinMode(BUZZER_PIN, OUTPUT);

    pinMode(LED_RED_1, OUTPUT);
    pinMode(LED_RED_2, OUTPUT);

    setAlarm(false);

    dht.begin();

    // LED startup test
    digitalWrite(LED_RED_1, HIGH);
    digitalWrite(LED_RED_2, HIGH);
    delay(300);

    digitalWrite(LED_RED_1, LOW);
    digitalWrite(LED_RED_2, LOW);
    delay(300);

    digitalWrite(LED_RED_1, HIGH);
    digitalWrite(LED_RED_2, HIGH);
    delay(300);

    digitalWrite(LED_RED_1, LOW);
    digitalWrite(LED_RED_2, LOW);

    Serial.println("BORDERGUARD AI WROOM READY");
}

// ==========================================
// MAIN LOOP
// ==========================================

void loop() {

    // 1. Receive commands from Java
    handleSerialCommands();

    // 2. Automatically stop alarm after timeout
    if (alarmActive &&
        alarmUntil != 0 &&
        millis() >= alarmUntil) {

        setAlarm(false);
        alarmUntil = 0;
    }

    // 3. Send sensor readings every second
    if (millis() - lastSendTime >= 1000) {

        lastSendTime = millis();

        int pir = digitalRead(PIR_PIN);
        int vibration = digitalRead(VIB_PIN);

        float distance = readDistance();

        float temperature = dht.readTemperature();
        float humidity = dht.readHumidity();

        if (isnan(temperature)) temperature = 0.0;
        if (isnan(humidity)) humidity = 0.0;

        // Java-compatible JSON field names
        Serial.printf(
            "{\"temperature\":%.1f,"
            "\"humidity\":%.1f,"
            "\"distance\":%.1f,"
            "\"pir\":%d,"
            "\"vibration\":%d}\n",

            temperature,
            humidity,
            distance,
            pir,
            vibration
        );
    }
}