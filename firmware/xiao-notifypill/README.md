# NotifyPill Firmware (Seeed Studio XIAO)

Firmware for the BLE vibration pill companion used by the NotifyPill Android app.

## Board & Environment

- **MCU / Board**: Seeed Studio XIAO nRF52840 (Bluefruit BLE stack)
- **IDE**: Arduino IDE (place this sketch in `firmware/xiao-notifypill/xiao-notifypill.ino`)
- **Additional Boards Manager URLs**:
    - Adafruit nRF52 (`<bluefruit.h>`): `https://www.adafruit.com/package_adafruit_index.json`
    - Seeed Studio (reference): `https://files.seeedstudio.com/arduino/package_seeed_index.json`
- **Library**: Adafruit Bluefruit (`<bluefruit.h>`)
- **Pins**:
    - Motor PWM output: `D0`
    - Battery sense: `PIN_VBAT` (fallback `32`), enable pin `VBAT_ENABLE` (fallback `14`, active `LOW`)

## Parts / Bill of Materials

- **MCU**: Seeed Studio XIAO nRF52840 (recommended)
- **MOSFET**: 2SK4017 (low-side N-ch, gate driven from `D0` via series resistor `R_gate`)
- **Resistors**: `R_gate` (record actual value); recommended 10kΩ gate-to-GND pull-down if fitted
- **Vibration motor**: LA3R5-480DE (cylindrical high-vibration motor)
- **Battery**: 3.7V LiPo (connected to `BAT+` / `BAT-`)
- **Enclosure**: Takachi Electronics (タカチ電機工業) PS-50B portable plastic case

## BLE Specification

- **Device Name**: `NotifyPill`
- **Service UUID**: `4fafc201-1fb5-459e-8fcc-c5c9c331914b`
    - **Write Characteristic**: `beb5483e-36e1-4688-b7f5-ea07361b26a8` (Write / Write Without Response, max 64 bytes)
    - **Notify / Read Characteristic**: `beb5483e-36e1-4688-b7f5-ea07361b26a9` (Notify / Read, max 20 bytes)
- **Battery Service**: Standard `0x180F` (`BLEBas`), polled every 60 s and notified on connect or change

## Wiring

```text
[Battery -] ───────────▶ [XIAO BAT-] (used as common GND; XIAO GND pin left unconnected)
[Battery + (3.7V)] ────▶ [XIAO BAT+]
[XIAO 3V3 (3.3V)] ─────▶ [Vibration Motor + (red)]
                         [Vibration Motor - (yellow)]
                                           │
                                        [Drain]
[XIAO D0 (PWM)] ──▶ [R_gate] ──▶ [Gate] 2SK4017 [Source] ◀── [GND]
```

- Note (Recommended vs. Actual): The diagram above shows 3V3 as the recommended motor supply. For higher vibration strength, actual hardware may be wired to BAT+ instead (do not tie 3V3 and BAT+ together).
- Gate / Protection: Series resistor (R_gate) is placed between D0 and 2SK4017 Gate. Record any 10kΩ gate-to-GND pull-down or flyback diode if fitted.
- Recommended additions (document actual hardware): 10kΩ gate-to-GND pull-down resistor, flyback diode across motor terminals

## Command Payloads (Write Characteristic)

- `1`: Notification pattern (`NOTIFY_TIME_MS`, `NOTIFY_GAP_MS` ms, `NOTIFY_TIME_MS` ms)
- `2`: Call pattern (`CALL_TIME_MS` ms)
- `B`: Trigger on-demand battery ADC read and notify `0x2A19`
- `P:<duty>,<on_ms>,<off_ms>,...` (string): Custom ON/OFF duration queue (`duty` in `0..255`, up to 16 steps; each step clamped to `0..5000` ms; client-side `BleManager` converts to `0x10` when applicable)
- `0x10 <duty> <units_10ms>...` (binary): Compact custom pattern (`duty` in `0..255`, each step in `10` ms units clamped to `0..5000` ms, up to 16 steps on firmware / 18 steps within a 20-byte ATT MTU)


## Notes & Flashing

- Connect via USB, select the XIAO nRF52840 target and serial port, then upload.
- Verify with a 200 ms startup pulse on `D0` and advertising under `NotifyPill`.
