# NotifyPill

BLE vibration notification companion for Android (MacroDroid) and Seeed XIAO nRF52840.

## Overview

NotifyPill receives notification triggers from MacroDroid via `MacroCommandReceiver` and sends vibration commands over BLE using `BleManager` to a Seeed XIAO nRF52840 peripheral.

## Firmware & Wiring

- Firmware directory: [firmware/xiao-notifypill](firmware/xiao-notifypill)
- Firmware README: [firmware/xiao-notifypill/README.md](firmware/xiao-notifypill/README.md)

## Project Structure

- `app/src/main/java/dev/utubo/notifypill/MainActivity.kt`: UI and BLE connection controls
- `app/src/main/java/dev/utubo/notifypill/BleManager.kt`: BLE scan, connection, and command transmission
- `app/src/main/java/dev/utubo/notifypill/MacroCommandReceiver.kt`: Broadcast/intent receiver for MacroDroid integration
- `firmware/`: Seeed XIAO nRF52840 vibration peripheral firmware

## Usage

1. Build and install the Android app (`minSdk = 31`).
2. Flash and power on the XIAO nRF52840 peripheral in `firmware/`, then connect from the app.
3. Trigger commands from MacroDroid (fixed notify/call patterns or `P:` custom vibration patterns).

## License

MIT License — see [LICENSE](LICENSE).