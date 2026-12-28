#include <bluefruit.h>

const int MOTOR_PIN = D0;
const int VIB_POWER = 255;
const int NOTIFY_TIME = 400;
const int CALL_TIME   = 1000;

#ifndef VBAT_ENABLE
#define VBAT_ENABLE 14
#endif
#ifndef PIN_VBAT
#define PIN_VBAT 32
#endif

#define SERVICE_UUID        "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHAR_WRITE_UUID     "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define CHAR_NOTIFY_UUID    "beb5483e-36e1-4688-b7f5-ea07361b26a9"

BLEService        notifyService(SERVICE_UUID);
BLECharacteristic writeChar(CHAR_WRITE_UUID);
BLECharacteristic notifyChar(CHAR_NOTIFY_UUID);
BLEBas            blebas; // 0x180F Battery Service

constexpr int MAX_PATTERN_STEPS = 16;
struct PatternQueue {
    uint16_t steps[MAX_PATTERN_STEPS];
    uint8_t  count = 0;
    uint8_t  index = 0;
    bool     active = false;
    bool     motorOn = false;
    uint32_t stepEndMs = 0;
};

volatile int triggerMode = 0;
PatternQueue patternQueue;
bool pendingPattern = false;
char pendingPatternBuf[96];

uint32_t lastBatteryCheckMs = 0;
constexpr uint32_t BATTERY_INTERVAL_MS = 60000;
uint8_t lastBatteryPercent = 100;

void vibrate(int power, int durationMs) {
    analogWrite(MOTOR_PIN, power);
    delay(durationMs);
    analogWrite(MOTOR_PIN, 0);
}

void enqueueFixedPattern(const uint16_t* steps, uint8_t count) {
    patternQueue.count = (count > MAX_PATTERN_STEPS) ? MAX_PATTERN_STEPS : count;
    for (uint8_t i = 0; i < patternQueue.count; i++) {
        patternQueue.steps[i] = steps[i];
    }
    patternQueue.index = 0;
    patternQueue.active = (patternQueue.count > 0);
    patternQueue.motorOn = false;
    patternQueue.stepEndMs = 0;
}

void parseAndQueuePattern(const char* str) {
    const char* p = str;
    if (p[0] == 'P' || p[0] == 'p') {
        p++;
        if (*p == ':') p++;
    }

    uint16_t parsed[MAX_PATTERN_STEPS];
    uint8_t count = 0;

    char buf[96];
    strncpy(buf, p, sizeof(buf) - 1);
    buf[sizeof(buf) - 1] = '\0';

    char* token = strtok(buf, ",");
    while (token != nullptr && count < MAX_PATTERN_STEPS) {
        while (*token == ' ' || *token == '\t') token++;
        long val = strtol(token, nullptr, 10);
        if (val < 0) val = 0;
        // Cap step duration to avoid stuck vibration, overheating, and battery drain
        if (val > 5000) val = 5000;
        parsed[count++] = (uint16_t)val;
        token = strtok(nullptr, ",");
    }

    if (count > 0) {
        enqueueFixedPattern(parsed, count);
    }
}

void updatePatternQueue() {
    if (!patternQueue.active) return;

    uint32_t now = millis();
    if (patternQueue.stepEndMs == 0) {
        uint16_t dur = patternQueue.steps[patternQueue.index];
        patternQueue.motorOn = (patternQueue.index % 2 == 0);
        analogWrite(MOTOR_PIN, patternQueue.motorOn ? VIB_POWER : 0);
        patternQueue.stepEndMs = now + dur;
        return;
    }

    if ((int32_t)(now - patternQueue.stepEndMs) >= 0) {
        patternQueue.index++;
        if (patternQueue.index >= patternQueue.count) {
            analogWrite(MOTOR_PIN, 0);
            patternQueue.active = false;
            patternQueue.stepEndMs = 0;
            return;
        }
        uint16_t dur = patternQueue.steps[patternQueue.index];
        patternQueue.motorOn = (patternQueue.index % 2 == 0);
        analogWrite(MOTOR_PIN, patternQueue.motorOn ? VIB_POWER : 0);
        patternQueue.stepEndMs = now + dur;
    }
}

uint8_t readBatteryPercent() {
    // nRF52 ADC: 12-bit resolution, 2.4V internal reference
    digitalWrite(VBAT_ENABLE, LOW);
    delayMicroseconds(200);

    analogReference(AR_INTERNAL_2_4);
    analogReadResolution(12);

    uint32_t sum = 0;
    for (int i = 0; i < 8; i++) {
        sum += analogRead(PIN_VBAT);
    }
    float raw = sum / 8.0f;

    // 3:1 voltage divider on XIAO nRF52840
    float pinVoltage = (raw / 4096.0f) * 2.4f;
    float vbatt = pinVoltage * 3.0f;

    // LiPo 3.3V-4.2V to 0-100%
    float pct = (vbatt - 3.3f) / (4.2f - 3.3f) * 100.0f;
    if (pct < 0.0f) pct = 0.0f;
    if (pct > 100.0f) pct = 100.0f;
    return (uint8_t)(pct + 0.5f);
}

void pushBatteryLevel(bool forceNotify) {
    uint8_t pct = readBatteryPercent();
    blebas.write(pct);

    if (forceNotify || pct != lastBatteryPercent) {
        lastBatteryPercent = pct;
        uint16_t connHandle = Bluefruit.connHandle();
        if (connHandle != BLE_CONN_HANDLE_INVALID) {
            blebas.notify(connHandle, pct);
        }
    }
}

void write_callback(uint16_t conn_hdl, BLECharacteristic* chr, uint8_t* data, uint16_t len) {
    if (len == 0) return;

    size_t copyLen = (len < sizeof(pendingPatternBuf) - 1) ? len : (sizeof(pendingPatternBuf) - 1);
    memcpy(pendingPatternBuf, data, copyLen);
    pendingPatternBuf[copyLen] = '\0';

    if (copyLen == 1 && pendingPatternBuf[0] == '1') {
        triggerMode = 1;
    } else if (copyLen == 1 && pendingPatternBuf[0] == '2') {
        triggerMode = 2;
    } else if (pendingPatternBuf[0] == 'P' || pendingPatternBuf[0] == 'p') {
        pendingPattern = true;
    }
}

void connect_callback(uint16_t conn_handle) {
    pushBatteryLevel(true);
}

void disconnect_callback(uint16_t conn_handle, uint8_t reason) {
    analogWrite(MOTOR_PIN, 0);
    patternQueue.active = false;
    Bluefruit.Advertising.start(0);
}

void setup() {
    pinMode(MOTOR_PIN, OUTPUT);
    analogWrite(MOTOR_PIN, 0);

    pinMode(VBAT_ENABLE, OUTPUT);
    digitalWrite(VBAT_ENABLE, LOW);

    vibrate(VIB_POWER, 200); // boot feedback

    Bluefruit.begin();
    Bluefruit.setTxPower(4);
    Bluefruit.setName("NotifyPill");
    Bluefruit.Periph.setConnectCallback(connect_callback);
    Bluefruit.Periph.setDisconnectCallback(disconnect_callback);

    notifyService.begin();

    writeChar.setProperties(CHR_PROPS_WRITE | CHR_PROPS_WRITE_WO_RESP);
    writeChar.setPermission(SECMODE_OPEN, SECMODE_OPEN);
    writeChar.setMaxLen(64);
    writeChar.setWriteCallback(write_callback);
    writeChar.begin();

    notifyChar.setProperties(CHR_PROPS_NOTIFY | CHR_PROPS_READ);
    notifyChar.setPermission(SECMODE_OPEN, SECMODE_OPEN);
    notifyChar.setMaxLen(20);
    notifyChar.begin();

    // Battery Service (0x180F)
    blebas.begin();
    lastBatteryPercent = readBatteryPercent();
    blebas.write(lastBatteryPercent);

    Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
    Bluefruit.Advertising.addTxPower();
    Bluefruit.Advertising.addName();
    Bluefruit.Advertising.addService(blebas);
    Bluefruit.ScanResponse.addService(notifyService);

    Bluefruit.Advertising.restartOnDisconnect(true);
    Bluefruit.Advertising.setInterval(160, 244);
    Bluefruit.Advertising.start(0);
}

void loop() {
    if (triggerMode == 1) {
        triggerMode = 0;
        const uint16_t notifyPat[] = {
                (uint16_t)NOTIFY_TIME, 150, (uint16_t)NOTIFY_TIME
        };
        enqueueFixedPattern(notifyPat, 3);
    } else if (triggerMode == 2) {
        triggerMode = 0;
        const uint16_t callPat[] = { (uint16_t)CALL_TIME };
        enqueueFixedPattern(callPat, 1);
    }

    if (pendingPattern) {
        pendingPattern = false;
        parseAndQueuePattern(pendingPatternBuf);
    }

    updatePatternQueue();

    uint32_t now = millis();
    if (now - lastBatteryCheckMs >= BATTERY_INTERVAL_MS) {
        lastBatteryCheckMs = now;
        pushBatteryLevel(false);
    }

    delay(10);
}