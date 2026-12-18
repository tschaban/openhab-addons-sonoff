# Sonoff Binding - Smart'nyDom Enhanced Edition

[![GitHub Release](https://img.shields.io/github/v/release/tschaban/openhab-addons-sonoff)](https://github.com/tschaban/openhab-addons-sonoff/releases)
[![GitHub Issues](https://img.shields.io/github/issues/tschaban/openhab-addons-sonoff)](https://github.com/tschaban/openhab-addons-sonoff/issues)
[![GitHub Milestones](https://img.shields.io/github/milestones/closed/tschaban/openhab-addons-sonoff)](https://github.com/tschaban/openhab-addons-sonoff/milestones?state=closed)
[![CI/CD Pipeline](https://github.com/tschaban/openhab-addons-sonoff/actions/workflows/ci.yml/badge.svg)](https://github.com/tschaban/openhab-addons-sonoff/actions/workflows/ci.yml)

**Enhanced and maintained by [Smart'nyDom](https://github.com/tschaban)** | Based on the original work by [delid4ve](https://github.com/delid4ve/openhab-3.x-sonoff)

This is an enhanced branch of the Sonoff binding for OpenHAB, featuring extended device support, improved functionality, with testing framework.

## 📋 Quick Links

- **📦 [Latest Release](https://github.com/tschaban/openhab-addons-sonoff/releases)** - Download the newest version
- **🐛 [Report Issues](https://github.com/tschaban/openhab-addons-sonoff/issues)** - Bug reports and feature requests
- **📈 [Changelog](https://github.com/tschaban/openhab-addons-sonoff/milestones?state=closed)** - All enhancements and fixes

---

## 📖 About This Binding

The Sonoff binding allows control and monitoring of eWeLink-based devices using both cloud and local LAN connections. This enhanced version extends the original functionality with additional device support and improved reliability.

### 🌐 Connection Modes

- **Cloud Mode** - Connect through eWeLink cloud services
- **Local Mode** - Direct LAN communication (where supported)
- **Mixed Mode** - Automatic fallback between local and cloud

### 🔌 Complete Device Support Matrix

#### Legend

**Connection Types:**

- 🌐 **Cloud**: Cloud-only connection via eWeLink servers
- 🔄 **Mixed**: Both local LAN and cloud connections supported

**Testing Status:**

- ⚠️ **Testing needed**:Limited testing (I don't have that device to test it) feedback welcome

#### Device supported

| UUID | Models | Connection | Features | Status |
|------|--------|------------|----------|--------|
| **1** | Sonoff S20, [S26](https://s.smartnydom.pl/r/sonoff-s26), [BasicR1](https://s.smartnydom.pl/r/sonoff-basic-r4), [BasicR2](https://s.smartnydom.pl/r/sonoff-basic-r4), Mini, Mini PCIe Card | 🔄 Mixed | Single relay switch | |
| **2** | Sonoff DUALR2 | 🔄 Mixed | Dual relay switch | |
| **3** | Unknown Models | 🔄 Mixed | Socket (3 channels) | |
| **4** | [Sonoff 4CHPro R3](https://s.smartnydom.pl/r/sonoff-4chr3?ref=openhab) | 🔄 Mixed | Socket (4 channels) | |
| **5** | [Sonoff POW](https://s.smartnydom.pl/r/sonoff-pow-r2-yt?ref=openhab) | 🔄 Mixed | Power monitoring switch | |
| **6** | Sonoff [T11C](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab), [TX1C](https://s.smartnydom.pl/r/sonoff-tx-sd?ref=openhab), [G1](<https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab> | 🔄 Mixed | Single touch switch | |
| **7** | Sonoff [T12C](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab), [TX2C](https://s.smartnydom.pl/r/sonoff-tx-sd?ref=openhab) | 🔄 Mixed | Dual touch switch | |
| **8** | Sonoff [T13C](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab), [TX3C](https://s.smartnydom.pl/r/sonoff-tx-sd?ref=openhab) | 🔄 Mixed | Triple touch switch | |
| **9** | Unknown Models | 🔄 Mixed | Switch (4 channels) | |
| **14** | [Sonoff BasicR1](https://s.smartnydom.pl/r/sonoff-basic-r4?ref=openhab) | 🔄 Mixed | Single relay switch | |
| **15** | [Sonoff TH10, TH16, TH16R2](https://s.smartnydom.pl/r/sonoff-th-origin-sd?ref=openhab) | 🔄 Mixed | Temperature/humidity monitoring | |
| **24** | GSM Socket | 🌐 Cloud | Single channel GSM socket | |
| **27** | GSM Socket | 🌐 Cloud | Single channel GSM socket | |
| **28** | RF-BRIDGE (RF3) | 🔄 Mixed | 433MHz RF bridge | |
| **29** | GSM Socket | 🌐 Cloud | Dual channel GSM socket | |
| **30** | GSM Socket | 🌐 Cloud | Triple channel GSM socket | |
| **31** | GSM Socket | 🌐 Cloud | Quad channel GSM socket | |
| **32** | [Sonoff POWR2, POWR316, POWR320D](https://s.smartnydom.pl/r/sonoff-pow-r2-yt?ref=openhab) | 🔄 Mixed | Advanced power monitoring | |
| **59** | LED Controller | 🔄 Mixed | LED strip controller | |
| **66** | [Sonoff ZigBee Bridge](https://s.smartnydom.pl/r/sonoff-zigbee-sensors?ref=openhab) | 🌐 Cloud | Zigbee bridge | |
| **77** | Sonoff WiFi MICRO (USB) | 🔄 Mixed | Compact WiFi switch | |
| **78** | Unknown | 🔄 Mixed | | |
| **81** | GSM Socket | 🌐 Cloud | Single channel GSM socket | |
| **82** | GSM Socket | 🌐 Cloud | Dual channel GSM socket | |
| **83** | GSM Socket | 🌐 Cloud | Triple channel GSM socket | |
| **84** | GSM Socket | 🌐 Cloud | Quad channel GSM socket | |
| **102** | OPL-DMA, DW2 | 🔄 Mixed | Magnetic door/window sensor | |
| **104** | B05 Bulb | 🔄 Mixed | Smart bulb | |
| **107** | GSM Socket | 🌐 Cloud | Single channel GSM socket | |
| **126** | [Sonoff DUAL R3](https://s.smartnydom.pl/r/sonoff-dual-r3?ref=openhab) | 🔄 Mixed | Dual relay + power monitoring | |
| **138** | Sonoff [MINI-D](https://s.smartnydom.pl/r/sonoff-mini-d-itead?ref=openhab), [MINI-R4]( https://s.smartnydom.pl/r/sonoff-mini-extreme-r4?ref=openhab), [MINI-R4M](https://s.smartnydom.pl/r/sonoff-minir4-matter?ref=openhab) | 🔄 Mixed | Single relay | |
| **140** | CK-BL602-4SW-HS (Bouffalo Lab BL602) | 🔄 Mixed | 3-way wall switch | |
| **160** | [Sonoff M5-1C](https://s.smartnydom.pl/r/sonoff-switchman-m5?ref=openhab) | 🔄 Mixed | Single channel switch | ⚠️ Testing needed |
| **161** | [Sonoff M5-2C](https://s.smartnydom.pl/r/sonoff-switchman-m5?ref=openhab) | 🔄 Mixed | Dual channel switch | ⚠️ Testing needed |
| **162** | [Sonoff M5-3C](https://s.smartnydom.pl/r/sonoff-switchman-m5?ref=openhab) | 🔄 Mixed | Triple channel switch | ⚠️ Testing needed |
| **168** | [Sonoff ZigBee ZBBridge-P](https://s.smartnydom.pl/r/sonoff-zb-bridge-pro?ref=openhab) | 🌐 Cloud | Zigbee bridge Pro | |
| **173** | [Sonoff L3-5M-P](https://s.smartnydom.pl/r/sonoff-l3rgbic?ref=openhab) | 🔄 Mixed | RGBIC Light Strip with Music Sync | ⚠️ Testing needed |
| **181** | [Sonoff THR320D, THR316D](https://s.smartnydom.pl/r/sonoff-th-elite-smart-temperature-and-humidity-monitoring-switch-yt?ref=openhab) | 🔄 Mixed | Single relay with Temperature/humidity sensor | |
| **190** | [Sonoff S60TPF, S60TPG](https://s.smartnydom.pl/r/sonoff-s60tpf?ref=openhab) | 🔄 Mixed | Smart plug | |
| **195** | [Sonoff NSPanel Pro](https://sonoff.tech/pl-pl/products/sonoff-nspanel-pro-smart-home-control-panel-86-type) | 🔄 Mixed | Smart Home Control Panel with built-in ZigBee coordinator (86-type and 120-type). Temperature sensor, firmware/version channels. | ⚠️ Testing needed |
| **209** | [Sonoff T5-1C-86](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab) | 🔄 Mixed | Single touch switch | ⚠️ Testing needed |
| **210** | [Sonoff T5-2C-86](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab) | 🔄 Mixed | Dual touch switch | ⚠️ Testing needed |
| **211** | [Sonoff T5-3C-86](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab) | 🔄 Mixed | Triple touch switch | ⚠️ Testing needed |
| **212** | [Sonoff T5-4C-86](https://s.smartnydom.pl/r/sonoff-wall-switches?ref=openhab) | 🔄 Mixed | Quad touch switch | ⚠️ Testing needed |
| **226** | CK-BL602-W102SW18-01 | 🔄 Mixed | Advanced power monitoring | ⚠️ Testing needed  |
| **237** | Sonoff SG200 | 🔄 Mixed | Smart gateway | Prototype device |
| **258** | [Sonoff MINI-RBS](https://s.smartnydom.pl/r/sonoff-mini-rbs-itead?ref=openhab) | 🔄 Mixed | Smart roller shutter motor | |
| **243** | [Sonoff ZBridge-U](https://s.smartnydom.pl/r/sonoff-zbbridge-u?ref=openhab) | 🌐 Cloud | Zigbee bridge USB | |
| **256** | [Sonoff SlimCAM2](https://s.smartnydom.pl/r/sonoff-cam-pan-tilt-2-itead-eu?ref=openhab) | 🌐 Cloud | Security camera | |
| **260** | [Sonoff CAM-B1P](https://s.smartnydom.pl/r/sonoff-b1p-itead?ref=openhab) | 🌐 Cloud | Security camera | |
| **264** | Sonoff Virtual Switch | 🌐 Cloud | Model: NON-OTA-GL(264) | |
| **265** | Sonoff Virtual 3xButtons | 🌐 Cloud | Model: NON-OTA-GL(265) | |
| **266** | [Sonoff SAWF-08P](https://s.smartnydom.pl/r/sonoff-sawf-08p?ref=openhab) / [SAWF-07P](https://s.smartnydom.pl/r/sonoff-sawf-07p?ref=openhab) | 🔄 Mixed | Air Quality Monitor: SAWF-08P (CO2) or SAWF-07P (PM2.5/PM10), temperature, humidity sensor with Matter support over WiFi. Auto-detects model. | ⚠️ Testing needed |
| **268** | [Sonoff BASIC-1GS](https://s.smartnydom.pl/r/sonoff-basic-1gs-itead-en?ref=openhab) | 🔄 Mixed | BASIC 5Gen single switch with Matter support | |
| **275** | [Sonoff MINI-2GS](https://s.smartnydom.pl/r/sonoff-mini-2gs?ref=openhab) | 🔄 Mixed | Dual channel switch with Matter support | |
| **276** | [Sonoff ORB WS01TPF-E](https://s.smartnydom.pl/r/sonoff-orb-ws01-itead?ref=openhab) | 🔄 Mixed | WiFi socket with Matter support and enhanced energy monitoring (power, voltage, current, daily/weekly/monthly/yearly kWh, cost tracking). **Note:** Electrical data monitoring requires local and cloud connection (doesn't work in LAN or Cloud only mode yet) | |
| **278** | [Sonoff NSPanel86PB-Relay](https://s.smartnydom.pl/r/sonoff-nspanel-pro86-gen2-itead) | 🔄 Mixed | NSPanel Pro Gen2 with dual relay and built-in ZigBee coordinator (86-type). Dual relay switches, outdoor weather temperature, CPU temperature, storage info, outdoor air quality (PM2.5/PM10/CO/NO2/O3/SO2/AQI). Also acts as ZigBee bridge. | |
| **1770** | [Sonoff ZigBee SNZB-02](https://s.smartnydom.pl/r/sonoff-zigbee-sensors?ref=openhab) | 🌐 Cloud | Temperature monitoring, 1st version| |
| **2026** | [Sonoff ZigBee Motion Sensor](https://s.smartnydom.pl/r/sonoff-zigbee-sensors?ref=openhab) | 🌐 Cloud | Motion detection, 1st version | |
| **7000** | Sonoff [SNZB-01P](https://s.smartnydom.pl/r/sonoff-snzb-01p?ref=openhab) | 🌐 Cloud | Wireless ZigBee switch (single/double/long press) | |
| **7002** | Sonoff [SNZB-03P](https://s.smartnydom.pl/r/sonoff-snzb-03p?ref=openhab) | 🌐 Cloud | Motion sensor | |
| **7003** | Sonoff [SNZB-04P](https://s.smartnydom.pl/r/sonoff-snzb-04p-itead?ref=openhab) [SNZB-04PR2](https://s.smartnydom.pl/r/sonoff-snzb-04pr2-itead?ref=openhab) | 🌐 Cloud | Door/window sensor | ⚠️ Testing needed |
| **7010** | Sonoff [ZBMINIR2](https://s.smartnydom.pl/r/sonoff-zbminir2-itead?ref=openhab) | 🌐 Cloud | Zigbee single relay switch | |
| **7014** | Sonoff ZigBee [SNZB-02P](https://s.smartnydom.pl/r/sonoff-snzb-02p?ref=openhab), [SNZB-02D](https://s.smartnydom.pl/r/sonoff-snzb-02d-sd?ref=openhab) | 🌐 Cloud | Temperature/humidity sensor | |
| **7029** | Sonoff [MINI-ZB2GS-L](https://s.smartnydom.pl/r/sonoff-zb2gs-l?ref=openhab) | 🌐 Cloud | Zigbee dual channel switch with NO neutral wire (MINI Duo L 2-Gang) | |
| **7038** | Sonoff [SNZB-02DR2](https://s.smartnydom.pl/r/sonoff-snzb-02dr2?ref=openhab) | 🌐 Cloud | Zigbee temperature and humidity sensor with 3.6" LCD display and statistics | |
| **7040** | Sonoff [MINI-ZB2GS](https://s.smartnydom.pl/r/sonoff-zb2gs?ref=openhab) | 🌐 Cloud | Zigbee dual channel switch (MINI Duo 2-Gang) | ⚠️ Testing needed |
| **ZCONTACT** | Generic Contact Sensor | 🌐 Cloud | Contact detection | |
| **ZWATER** | Water Leak Sensor | 🌐 Cloud | Water leak detection | |
| **ZSWITCH1** | Single Channel Switch | 🌐 Cloud | Single relay | |
| **ZSWITCH2** | Dual Channel Switch | 🌐 Cloud | Dual relay | |
| **ZSWITCH3** | Triple Channel Switch | 🌐 Cloud | Triple relay | |
| **ZSWITCH4** | Quad Channel Switch | 🌐 Cloud | Quad relay | |
| **ZLIGHT** | Dimmable Light | 🌐 Cloud | Dimmable white light | |
| **RF1** | Single Button Remote | 🔄 Mixed | 1 button control | |
| **RF2** | Dual Button Remote | 🔄 Mixed | 2 button control | |
| **RF3** | Triple Button Remote | 🔄 Mixed | 3 button control | |
| **RF4** | Quad Button Remote | 🔄 Mixed | 4 button control | |
| **RF6** | RF Sensor | 🔄 Mixed | Motion/contact detection | |

## 🛠️ Setup

### Initial Configuration

1. **Add Account Thing**
   - Email: Your eWeLink email address
   - Password: Your eWeLink password
   - Access Mode: Choose your preferred mode (`local`, `cloud`, or `mixed`)

1. **Run Discovery**
   - The account should come online automatically
   - Run discovery to create device cache
   - Cache is required even when using text files

1. **Add Devices**
   - Use automatic discovery (recommended)
   - Or manually add via text files after cache creation

> **⚠️ Known Issue:** If using text files and devices don't come online after config changes, remove and re-add the file. In rare cases, you may need to remove and re-add the binding.

### CAM-C44HE live preview

Enable ONVIF/RTSP on the camera and enter its ONVIF username and password on the camera Thing. For live preview, install FFmpeg in the same environment as openHAB. Set the camera's advanced **FFmpeg Install Location** (`ffmpegLocation`) to the full executable path. The default is `/usr/bin/ffmpeg`. Leave the setting empty to disable previews.

The **Fixed Lens Live Preview** (`fixedStream`) and **PTZ Lens Live Preview** (`ptzStream`) channels provide relative openHAB URLs for MJPEG. Link each channel to a String Item, then use its state as the image URL in a Main UI image widget. The URLs work with openHAB's REST authentication rules. Each lens supports one open preview at a time. The binding starts and stops FFmpeg when the preview opens and closes.

## 🔍 Discovery

- **Initial Discovery:** Run after account setup to create device cache
- **Automatic Discovery:** All devices support automatic discovery
- **Sub-devices:** For RF Bridge or Zigbee bridge sensors, add the main device first, then run discovery again
- **Multiple homes:** The binding requests the account's eWeLink homes and combines their device lists. If the home list is unavailable or empty, it falls back to the active home. If a home or page cannot be retrieved, discovery may be incomplete; available results are retained and a warning is logged. Check the log and retry discovery when the cloud connection is working.

## 🌍 Local vs Cloud Operation

### Local Mode Benefits

- **Faster response** - Direct LAN communication
- **Privacy** - No external internet dependency
- **Firewall friendly** - Block external access while maintaining functionality

### Device Compatibility

- **Local Supported:** Most switches, POW devices, RF Bridge
- **Cloud Only:** Zigbee Bridge, GSM sockets, some sensors
- **Mixed Mode:** Automatically uses local when available, falls back to cloud

### Cloud Relay Command Verification

For the Thing types listed below, the binding queries the cloud after an accepted cloud ON/OFF command and updates the commanded relay channel from the reported state. For a multi-channel switch, only the commanded outlet is updated. A cloud receipt confirms acceptance of the request; it does not by itself confirm that the relay changed. LAN commands and other Thing types are not covered by this read-back. Type 278 has been tested with a physical device; the other types require physical validation of verification across devices and firmware.

- `commandStatus`: types 1, 5, 6, 14, 15, 27, 32, 81, 107, 138, 160, 181, 190, 209, 276, and 7010.
- `commandStatus0`: types 77, 78, 264, and 268.
- `commandStatus0` and `commandStatus1`: types 2, 7, 29, 82, 126, 161, 210, 275, 278, 7029, and 7040.
- `commandStatus0` through `commandStatus2`: types 3, 8, 30, 83, 162, and 211.
- `commandStatus0` through `commandStatus3`: types 4, 9, 31, 84, and 212.

The Thing setting **Retry Unconfirmed Relay Commands** (`retryUnconfirmedRelayCommands`) for types 1, 4, and 6 is disabled by default. When enabled, the binding can retry an unconfirmed command up to three attempts. Enable it only when repeating an ON/OFF command is safe for the device and its configuration, including inching and interlock settings. The other types listed above do not retry these commands. A failed, missing, or timed-out query is logged and cannot confirm the command; a cloud-reported state also does not independently prove physical actuation. Commands that time out may still execute later.

Link a String Item to the relevant status channel above to use the latest command status in rules or notifications. Numbered channels correspond to zero-based switch outlet numbers. Failed commands and query problems are logged at WARN; successful verification is logged at DEBUG.

- `PENDING`: The command is being processed or checked.
- `VERIFIED`: A cloud query reported the requested relay state.
- `FAILED`: The command was rejected or the device reported a different state after the available attempts.
- `UNVERIFIED`: The binding could not establish the result, for example because a receipt or query timed out, or the query lacked usable state.
- `NOT_VERIFIED`: The command completed without a cloud read-back, such as a successful LAN command.

These statuses describe the latest command, not continuous monitoring of the relay. They do not prove physical actuation, and a delayed command or a later external change can alter the state after verification.

openHAB autoupdate can optimistically change an Item before the read-back arrives. Consider disabling autoupdate for Items where the displayed state must come from the device, and account for an unavailable or delayed cloud response in automation rules. Verification and retry do not provide a guarantee of delivery.

### POW/POWR2 Special Configuration

**Local Mode Energy Data:**

- Enable Local Polling: On/Off
- Polling Interval: Seconds between polls (not required in LAN Development mode)

**Cloud Mode Consumption Data:**

- Enable Consumption Polling: On/Off
- Polling Interval: Recommended 24 hours (86400 seconds) for consumption data

> **💡 Performance Tip:** Consumption data polling is resource-intensive. Use longer intervals (24+ hours) for consumption statistics.

## 🐛 Bug Reports & Support

### For Smart'nyDom Enhanced Features

- **Issues:** [GitHub Issues](https://github.com/tschaban/openhab-addons-sonoff/issues)
- **Enhancements:** [Milestones](https://github.com/tschaban/openhab-addons-sonoff/milestones?state=closed)

### For Original Binding Issues

- **Original Repository:** [delid4ve/openhab-sonoff](https://github.com/delid4ve/openhab-sonoff/issues)

### When Reporting Issues

Please include:

- **Version** you're using
- **Debug log** information
- **Device file** from `userdata/sonoff/deviceid.txt`
- **Device model** and behavior description

## 🙏 Acknowledgments

### Original Development

This binding is based on the excellent work by **[delid4ve](https://github.com/delid4ve/openhab-3.x-sonoff)** and the OpenHAB community. The original binding provided the foundation for all eWeLink device integration.

### Community Contributors

Special thanks to the community members who made this possible:

- **[skydiver](https://github.com/skydiver)** - Core contributions
- **[bwp91](https://github.com/bwp91)** - Protocol insights
- **[AlexxIT](https://github.com/AlexxIT)** - Device support
- **[RealZimboGuy](https://github.com/RealZimboGuy)** - Testing and feedback

### Smart'nyDom Enhancements

Enhanced and maintained by **[Smart'nyDom](https://github.com/tschaban)** with focus on:

- Extended device support for newer SONOFF models
- Improved testing framework and code quality
- Enhanced development workflow and automation
- Comprehensive documentation and examples

---

**📄 License:** This project maintains the same license as the original OpenHAB binding.

**🔗 Links:** [Original Repository](https://github.com/delid4ve/openhab-3.x-sonoff) | [Enhanced Repository](https://github.com/tschaban/openhab-addons-sonoff)
