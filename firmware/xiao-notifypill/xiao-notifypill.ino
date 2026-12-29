#include <Arduino.h>
#include <bluefruit.h>
#include <stdlib.h>
#include <string.h>

// Pins
#ifndef PIN_VBAT
#define PIN_VBAT 32
#endif
#ifndef VBAT_ENABLE
#define VBAT_ENABLE 14
#endif

constexpr uint8_t PIN_MOTOR = D0;
constexpr uint8_t MOTOR_PWM_DUTY = 255; // Adjust as needed (0..255)

// Timing constants (ms)
constexpr uint32_t NOTIFY_TIME_MS = 200;
constexpr uint32_t CALL_TIME_MS = 1000;
constexpr uint32_t MAX_STEP_MS = 5000;
constexpr size_t MAX_PATTERN_STEPS = 16;
constexpr size_t PATTERN_BUF_MAX = 64;
constexpr uint32_t BATTERY_POLL_MS = 60000;

// Binary packet tags
constexpr uint8_t TAG_CUSTOM_PATTERN = 0x10;

// BLE UUIDs
constexpr const char* DEVICE_NAME = "NotifyPill";
constexpr const char* SVC_UUID = "4fafc201-1fb5-459e-8fcc-c5c9c331914b";
constexpr const char* CHR_WRITE_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a8";
constexpr const char* CHR_NOTIFY_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a9";

BLEService pillService(SVC_UUID);
BLECharacteristic writeChar(CHR_WRITE_UUID);
BLECharacteristic notifyChar(CHR_NOTIFY_UUID);
BLEBas batteryService;

struct PendingPattern {
    uint8_t buf[PATTERN_BUF_MAX];
    size_t len;
};

struct PatternQueue {
    uint32_t durationsMs[MAX_PATTERN_STEPS];
    uint8_t duty = MOTOR_PWM_DUTY;
    size_t count = 0;
};

// Handoff buffer from write_callback to loop()
volatile bool g_hasPendingPattern = false;
PendingPattern g_pendingPattern{};
PendingPattern g_activeIncoming{};

// Playback state
PatternQueue g_playback{};
size_t g_stepIndex = 0;
bool g_motorOn = false;
bool g_playing = false;
uint32_t g_stepDeadlineMs = 0;
uint32_t g_lastBatteryPollMs = 0;

static void formatHex(const uint8_t* data, size_t len, char* out, size_t outSize) {
    if (outSize == 0) return;
    static const char kHexDigits[] = "0123456789ABCDEF";
    size_t pos = 0;
    for (size_t i = 0; i < len && (pos + 2) < outSize; ++i) {
        out[pos++] = kHexDigits[(data[i] >> 4) & 0x0F];
        out[pos++] = kHexDigits[data[i] & 0x0F];
    }
    out[pos] = '\0';
}

void setMotorState(bool on, uint8_t duty = MOTOR_PWM_DUTY) {
    g_motorOn = on;
    if (on) {
        analogWrite(PIN_MOTOR, duty);
    } else {
        analogWrite(PIN_MOTOR, 0);
        digitalWrite(PIN_MOTOR, LOW);
    }
}

void stopPlayback() {
    g_playing = false;
    g_stepIndex = 0;
    g_playback.count = 0;
    g_playback.duty = MOTOR_PWM_DUTY;
    setMotorState(false, MOTOR_PWM_DUTY);
}

void startPattern(const PatternQueue& pattern) {
    if (pattern.count == 0) {
        stopPlayback();
        return;
    }
    g_playback = pattern;
    g_stepIndex = 0;
    g_playing = true;
    g_motorOn = true;
    g_stepDeadlineMs = millis() + g_playback.durationsMs[0];
    setMotorState(true, g_playback.duty);
}

bool parseBinaryPattern(const uint8_t* data, size_t len, PatternQueue& out) {
    out.count = 0;
    out.duty = MOTOR_PWM_DUTY;
    if (data == nullptr || len < 3 || data[0] != TAG_CUSTOM_PATTERN) return false;

    out.duty = data[1];
    const size_t stepCount = len - 2;
    for (size_t i = 0; i < stepCount && out.count < MAX_PATTERN_STEPS; ++i) {
        uint32_t ms = static_cast<uint32_t>(data[2 + i]) * 10U;
        if (ms > MAX_STEP_MS) {
            ms = MAX_STEP_MS;
        }
        out.durationsMs[out.count++] = ms;
    }
    return out.count > 0;
}

bool parseCustomPattern(const char* input, PatternQueue& out) {
    out.count = 0;
    out.duty = MOTOR_PWM_DUTY;
    if (input == nullptr) return false;

    const char* p = input;
    while (*p == ' ' || *p == '\t') {
        ++p;
    }

    // Optional "P:" or "p:" prefix
    if ((p[0] == 'P' || p[0] == 'p') && p[1] == ':') {
        p += 2;
        while (*p == ' ' || *p == '\t') {
            ++p;
        }
    }

    // First number is duty (0..255)
    char* endPtr = nullptr;
    unsigned long dutyVal = strtoul(p, &endPtr, 10);
    if (endPtr == p) {
        return false;
    }
    if (dutyVal > 255) {
        dutyVal = 255;
    }
    out.duty = static_cast<uint8_t>(dutyVal);

    p = (*endPtr == ',') ? (endPtr + 1) : endPtr;

    // Remaining numbers are durationsMs (even: ON, odd: OFF)
    while (*p != '\0' && out.count < MAX_PATTERN_STEPS) {
        if (*p == ',' || *p == ' ' || *p == '\t') {
            ++p;
            continue;
        }
        endPtr = nullptr;
        unsigned long val = strtoul(p, &endPtr, 10);
        if (endPtr == p) {
            const char* nextComma = strchr(p, ',');
            if (nextComma == nullptr) break;
            p = nextComma + 1;
            continue;
        }
        if (val > MAX_STEP_MS) {
            val = MAX_STEP_MS;
        }
        out.durationsMs[out.count++] = static_cast<uint32_t>(val);
        p = (*endPtr == ',') ? (endPtr + 1) : endPtr;
    }

    return out.count > 0;
}

void dispatchTextCommand(const char* cmd) {
    if (cmd == nullptr || cmd[0] == '\0') return;

    const char* trimmed = cmd;
    while (*trimmed == ' ' || *trimmed == '\t') {
        ++trimmed;
    }

    if (strcmp(trimmed, "1") == 0) {
        PatternQueue q{};
        q.duty = MOTOR_PWM_DUTY;
        q.durationsMs[0] = NOTIFY_TIME_MS;
        q.durationsMs[1] = 150;
        q.durationsMs[2] = NOTIFY_TIME_MS;
        q.count = 3;
        Serial.printf("[CMD] preset=1 duty=%u count=%u\n",
                      static_cast<unsigned>(q.duty),
                      static_cast<unsigned>(q.count));
        startPattern(q);
        return;
    }

    if (strcmp(trimmed, "2") == 0) {
        PatternQueue q{};
        q.duty = MOTOR_PWM_DUTY;
        q.durationsMs[0] = CALL_TIME_MS;
        q.count = 1;
        Serial.printf("[CMD] preset=2 duty=%u count=%u\n",
                      static_cast<unsigned>(q.duty),
                      static_cast<unsigned>(q.count));
        startPattern(q);
        return;
    }

    // Custom pattern: "P:duty,on,off,..." or "duty,on,off,..."
    if (strchr(trimmed, ',') != nullptr ||
        ((trimmed[0] == 'P' || trimmed[0] == 'p') && trimmed[1] == ':')) {
        PatternQueue q{};
        if (parseCustomPattern(trimmed, q)) {
            Serial.printf("[CMD] text duty=%u count=%u\n",
                          static_cast<unsigned>(q.duty),
                          static_cast<unsigned>(q.count));
            startPattern(q);
        }
    }
}

void dispatchCommand(const PendingPattern& pkt) {
    if (pkt.len == 0) return;

    if (pkt.buf[0] == TAG_CUSTOM_PATTERN) {
        PatternQueue q{};
        if (parseBinaryPattern(pkt.buf, pkt.len, q)) {
            Serial.printf("[BIN] duty=%u count=%u\n",
                          static_cast<unsigned>(q.duty),
                          static_cast<unsigned>(q.count));
            startPattern(q);
        }
        return;
    }

    char textBuf[PATTERN_BUF_MAX];
    const size_t n = (pkt.len >= PATTERN_BUF_MAX) ? (PATTERN_BUF_MAX - 1) : pkt.len;
    memcpy(textBuf, pkt.buf, n);
    textBuf[n] = '\0';
    dispatchTextCommand(textBuf);
}

void updatePlayback() {
    if (!g_playing) return;

    const uint32_t now = millis();
    if (static_cast<int32_t>(now - g_stepDeadlineMs) < 0) {
        return;
    }

    ++g_stepIndex;
    if (g_stepIndex >= g_playback.count) {
        stopPlayback();
        return;
    }

    // Even steps: ON / Odd steps: OFF
    const bool nextOn = (g_stepIndex % 2 == 0);
    setMotorState(nextOn, g_playback.duty);
    g_stepDeadlineMs = now + g_playback.durationsMs[g_stepIndex];
}

uint8_t readBatteryPercent() {
    digitalWrite(VBAT_ENABLE, LOW);
    delayMicroseconds(200);

    analogReference(AR_INTERNAL_2_4);
    analogReadResolution(12);

    uint32_t sum = 0;
    for (int i = 0; i < 8; i++) {
        sum += analogRead(PIN_VBAT);
    }
    float raw = sum / 8.0f;

    digitalWrite(VBAT_ENABLE, HIGH); // Disable divider after sampling

    // XIAO nRF52840 divider ratio (~3.0x; tune 2.95-3.05 against multimeter)
    float pinVoltage = (raw / 4096.0f) * 2.4f;
    float vbatt = pinVoltage * 3.0f;

    float pct = (vbatt - 3.3f) / (4.2f - 3.3f) * 100.0f;
    if (pct < 0.0f) pct = 0.0f;
    if (pct > 100.0f) pct = 100.0f;
    return static_cast<uint8_t>(pct + 0.5f);
}

void onWriteCallback(uint16_t conn_hdl, BLECharacteristic* chr, uint8_t* data, uint16_t len) {
    (void)conn_hdl;
    (void)chr;
    if (data == nullptr || len == 0) return;

    const size_t copyLen = (len > PATTERN_BUF_MAX) ? PATTERN_BUF_MAX : len;

    char hexBuf[(PATTERN_BUF_MAX * 2) + 1];
    formatHex(data, copyLen, hexBuf, sizeof(hexBuf));
    Serial.printf("[RX] len=%u hex=%s\n", static_cast<unsigned>(len), hexBuf);

    PendingPattern incoming{};
    memcpy(incoming.buf, data, copyLen);
    incoming.len = copyLen;

    noInterrupts();
    g_pendingPattern = incoming;
    g_hasPendingPattern = true;
    interrupts();
}

void onConnectCallback(uint16_t conn_hdl) {
    (void)conn_hdl;
    const uint8_t pct = readBatteryPercent();
    batteryService.notify(pct);
    g_lastBatteryPollMs = millis();
}

void onDisconnectCallback(uint16_t conn_hdl, uint8_t reason) {
    (void)conn_hdl;
    (void)reason;
    stopPlayback();
}

void startAdvertising() {
    Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
    Bluefruit.Advertising.addTxPower();
    Bluefruit.Advertising.addService(pillService);
    Bluefruit.Advertising.addName();
    Bluefruit.Advertising.restartOnDisconnect(true);
    Bluefruit.Advertising.setInterval(32, 244);
    Bluefruit.Advertising.setFastTimeout(30);
    Bluefruit.Advertising.start(0);
}

void setup() {
    pinMode(PIN_MOTOR, OUTPUT);
    stopPlayback();

    pinMode(VBAT_ENABLE, OUTPUT);
    digitalWrite(VBAT_ENABLE, HIGH);

    Serial.begin(115200);
    uint32_t serialWaitStart = millis();
    while (!Serial && (millis() - serialWaitStart < 1500)) {
        delay(10);
    }

    Bluefruit.begin();
    Bluefruit.setTxPower(4);
    Bluefruit.setName(DEVICE_NAME);
    Bluefruit.Periph.setConnectCallback(onConnectCallback);
    Bluefruit.Periph.setDisconnectCallback(onDisconnectCallback);

    batteryService.begin();
    batteryService.write(readBatteryPercent());

    pillService.begin();

    writeChar.setProperties(CHR_PROPS_WRITE | CHR_PROPS_WRITE_WO_RESP);
    writeChar.setPermission(SECMODE_OPEN, SECMODE_OPEN);
    writeChar.setMaxLen(PATTERN_BUF_MAX);
    writeChar.setWriteCallback(onWriteCallback);
    writeChar.begin();

    notifyChar.setProperties(CHR_PROPS_NOTIFY | CHR_PROPS_READ);
    notifyChar.setPermission(SECMODE_OPEN, SECMODE_OPEN);
    notifyChar.setMaxLen(20);
    notifyChar.begin();

    startAdvertising();

    // 200 ms startup pulse for hardware verification
    setMotorState(true, MOTOR_PWM_DUTY);
    delay(200);
    setMotorState(false, MOTOR_PWM_DUTY);
}

void loop() {
    bool hasNew = false;

    noInterrupts();
    if (g_hasPendingPattern) {
        g_activeIncoming = g_pendingPattern;
        g_hasPendingPattern = false;
        hasNew = true;
    }
    interrupts();

    if (hasNew) {
        dispatchCommand(g_activeIncoming);
    }

    updatePlayback();

    const uint32_t now = millis();
    if (Bluefruit.connected() && (now - g_lastBatteryPollMs >= BATTERY_POLL_MS)) {
        g_lastBatteryPollMs = now;
        batteryService.notify(readBatteryPercent());
    }
}