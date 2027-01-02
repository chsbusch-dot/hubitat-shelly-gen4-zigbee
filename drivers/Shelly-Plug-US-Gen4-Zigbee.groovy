/*
 * Shelly Plug US Gen4 (Zigbee)
 *
 * Hubitat Elevation driver for the Shelly Plug US Gen4 (S4PL-00116US) running its Zigbee firmware:
 * switch, power, energy, voltage, current and AC frequency, with a cheap health check.
 *
 * Units come from the plug. The Electrical Measurement cluster (0x0B04) publishes a multiplier and a
 * divisor for voltage (0x0600/0x0601), current (0x0602/0x0603), power (0x0604/0x0605) and frequency
 * (0x0400/0x0401); the Metering cluster (0x0702) publishes them for energy (0x0301/0x0302). Configure
 * reads them and every reading is scaled with them, the way Zigbee2MQTT's electricityMeter() does. The
 * units vary by firmware: on 020000FF power arrives in W and current in mA, while a driver that divides
 * both by 100 shows a 1 kW load as 10 W. When the plug does not answer for a pair, the driver uses the
 * units measured on firmware 020000FF (FALLBACK below) and logs a warning.
 *
 * The plug bundles several attributes into one report (current and power together, for example), so
 * every attribute of a report is handled, not only the first.
 *
 * Configure never switches the relay: what is plugged in must not start by itself. The hub's Generic Zigbee
 * Outlet tests the relay with an off/on cycle while configuring.
 *
 * Shelly's RPC channel over Zigbee (cluster 0xFC01) is used only to write optional settings (power, current
 * and voltage limits, auto-off timer, power-on state, LED, RPC over Bluetooth, Wi-Fi on and off); readings never depend on it,
 * because Hubitat cuts its replies short.
 * Shelly's Wi-Fi setup cluster (0xFC02) gives the plug a network, which its firmware updates need.
 *
 * The attribute map and the parse structure follow the "Shelly 1PM Gen 4 Zigbee Driver" by joaomf and
 * kkossev (Apache-2.0, https://github.com/joaomf/hubitat). See NOTICE.
 *
 * Copyright 2026 Chris Busch
 * Licensed under the Apache License, Version 2.0 (http://www.apache.org/licenses/LICENSE-2.0)
 *
 * Earlier releases: CHANGELOG.md.
 *
 * 1.7.1  2027-01-01  After an update from 1.5.x or older no entered setting is sent before you change it or run
 *                    sendSettings, whatever runs first. After an update from 1.6.0 or 1.7.0 a change that was still
 *                    waiting goes out, unless it loosens a protection: a higher limit, measured against the lowest
 *                    limit that may be in force, a power-on state other than off, a longer or switched-off auto-off.
 *                    Such a change is withdrawn and named in the log. Its value stays in the preferences, and
 *                    sendSettings sends every entered value, a withdrawn one included. A cutoff needs a reading of
 *                    its own quantity from after the last on command, confirmed or not, and from after the update or
 *                    a silence of the plug. An unclear answer stays unconfirmed: a refused repeat, a reply without
 *                    restart information, a late refusal. A success known only from the length of the reply waits two
 *                    polls for the rest of it. Trips are judged by the lower limit meanwhile. Settings saved while
 *                    the plug is silent wait for it. Frames from another endpoint, empty ones and invalid readings no
 *                    longer count. Wi-Fi results report a connection and its address, never which network it is or
 *                    whether the password was right. setBluetooth switches RPC over Bluetooth, as firmware 2.0.0 and
 *                    later has it
 */

import groovy.json.JsonOutput
import groovy.transform.Field
import hubitat.zigbee.zcl.DataType

static String driverVersion() { "1.7.1" }

metadata {
    definition(
        name:      "Shelly Plug US Gen4 (Zigbee)",
        namespace: "chsbusch-dot",
        author:    "Chris Busch",
        importUrl: "https://raw.githubusercontent.com/chsbusch-dot/hubitat-shelly-gen4-zigbee/main/drivers/Shelly-Plug-US-Gen4-Zigbee.groovy",
        singleThreaded: true
    ) {
        capability "Actuator"
        capability "Switch"
        capability "Outlet"
        capability "PowerMeter"
        capability "EnergyMeter"
        capability "VoltageMeasurement"
        capability "CurrentMeter"
        capability "Refresh"
        capability "Configuration"
        capability "HealthCheck"

        attribute "acFrequency",  "number"
        attribute "healthStatus", "enum", ["online", "offline", "unknown"]
        attribute "powerOnState", "enum", ["off", "on", "toggle", "previous"]
        attribute "lightLevel",   "enum", ["dark", "twilight", "bright"]
        attribute "lastSettingsWrite", "string"
        attribute "bluetooth",    "enum", ["on", "off"]
        attribute "powerFactor",  "number"
        attribute "tripCount",    "number"
        attribute "lastTrip",     "string"
        attribute "wifiStatus",   "string"
        attribute "wifiIp",       "string"
        attribute "wifiNetwork",  "string"

        command "identify", [[name: "seconds", type: "NUMBER", description: "How long the LED blinks (1 to 600, default 10)"]]
        command "setBluetooth", [[name: "state", type: "ENUM", constraints: ["on", "off"],
                                  description: "Shelly's RPC access over Bluetooth, which the Shelly app uses for Wi-Fi setup. It does not switch the Bluetooth radio off"]]
        command "setWifi", [[name: "network*", type: "STRING", description: "Wi-Fi network name (SSID)"],
                            [name: "password", type: "STRING", description: "Wi-Fi password, empty for an open network. Sent to the plug only; the driver does not log or store it"]]
        command "wifiOnOff", [[name: "state", type: "ENUM", constraints: ["on", "off"],
                               description: "Wi-Fi on the plug; on uses the network the plug has saved"]]
        command "sendSettings"

        // As the hub recorded them: joined on firmware 02000021 (no out clusters listed), and the
        // simple descriptor of firmware 2.0.1 (1490-1852-020001FF), which adds Shelly's cluster FC21.
        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,0003,0004,0005,0006,0B04,0702",
                    manufacturer: "Shelly", model: "Plug US", deviceJoinName: "Shelly Plug US Gen4"
        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,0003,0004,0005,0006,0B04,0702,FC21",
                    outClusters: "0019", manufacturer: "Shelly", model: "Plug US", deviceJoinName: "Shelly Plug US Gen4"
    }

    preferences {
        input name: "reportMaxSeconds", type: "number", title: "Longest time between reports (seconds)",
              description: "The plug reports at least this often even when nothing changes. It also sets the health check: no message for three of these periods marks the plug offline.",
              range: "60..3600", defaultValue: 600
        input name: "powerChangeWatts", type: "decimal", title: "Report power when it changes by (W)",
              range: "1..500", defaultValue: 5
        input name: "powerAdjustPct", type: "decimal", title: "Power adjustment (%)",
              description: "Leave at 0 unless the readings are off. 2 reads 2% higher.", defaultValue: 0
        input name: "voltageAdjustPct", type: "decimal", title: "Voltage adjustment (%)", defaultValue: 0
        input name: "currentAdjustPct", type: "decimal", title: "Current adjustment (%)", defaultValue: 0
        input name: "frequencyOffsetHz", type: "decimal", title: "AC frequency offset (Hz)", defaultValue: 0
        input name: "powerOnState", type: "enum", title: "After a power cut, the plug turns",
              options: ["keep": "Keep the plug's own setting", "off": "Off", "on": "On (the load comes back on by itself)", "previous": "Back to how it was"],
              defaultValue: "keep"
        input name: "powerLimitWatts", type: "number", title: "Switch off above (W)", range: "100..1800",
              description: "The plug switches itself OFF when the load draws more than this. Leave empty to keep the plug's own setting; 1800 W (resistive load) is the plug's rated maximum."
        input name: "autoOffSeconds", type: "number", title: "Switch off by itself after (s)", range: "0..86400",
              description: "The plug switches itself OFF this many seconds after each switch-on, from the hub or the button. 0 turns the timer off; leave empty to keep the plug's own setting."
        input name: "currentLimitAmps", type: "number", title: "Switch off above (A)", range: "1..15",
              description: "The plug switches itself OFF when the load draws more than this. Leave empty to keep the plug's own setting; 15 A is its maximum."
        input name: "voltageLimitVolts", type: "number", title: "Switch off above (V)", range: "100..300",
              description: "The plug switches itself OFF when the mains voltage is above this. Leave empty to keep the plug's own setting."
        input name: "ledMode", type: "enum", title: "LED ring",
              options: ["keep": "Keep the plug's own setting", "power": "Colour follows the power draw", "switch": "One colour when on, another when off", "off": "Off"],
              defaultValue: "keep"
        input name: "ledOnColor", type: "enum", title: "LED colour when on (one colour mode)",
              options: ["keep": "Keep", "red": "Red", "green": "Green", "blue": "Blue", "yellow": "Yellow", "orange": "Orange", "purple": "Purple", "cyan": "Cyan", "white": "White"],
              defaultValue: "keep"
        input name: "ledOffColor", type: "enum", title: "LED colour when off (one colour mode)",
              options: ["keep": "Keep", "red": "Red", "green": "Green", "blue": "Blue", "yellow": "Yellow", "orange": "Orange", "purple": "Purple", "cyan": "Cyan", "white": "White"],
              defaultValue: "keep"
        input name: "ledBrightness", type: "number", title: "LED brightness (%)", range: "1..100",
              description: "Leave empty to keep the plug's own setting."
        input name: "ledNightMode", type: "enum", title: "LED at night",
              options: ["keep": "Keep the plug's own setting", "on": "Dim or switch off the LED between the hours below", "off": "No night mode"],
              defaultValue: "keep"
        input name: "ledNightFrom", type: "text", title: "Night starts (HH:MM)", defaultValue: "22:00"
        input name: "ledNightTo", type: "text", title: "Night ends (HH:MM)", defaultValue: "06:00"
        input name: "ledNightBrightness", type: "number", title: "LED brightness at night (%)", range: "0..100",
              description: "0 switches the LED off at night.", defaultValue: 10
        input name: "txtEnable", type: "bool", title: "Enable descriptionText logging", defaultValue: true
        input name: "logEnable", type: "bool", title: "Enable debug logging",
              description: "Turns itself off after 30 minutes.", defaultValue: false
    }
}

// One row per measured quantity: where the raw value lives, the plug's own multiplier and divisor
// attributes in the same cluster, how a reading is shown, the default reporting threshold (in the
// shown unit) and the raw ZCL type.
// fallbackDiv is the FALLBACK unit (x1/fallbackDiv), used only for a quantity whose multiplier and divisor
// the plug did not report. Measured on plug firmware 020000FF (2026-10-11): voltage 11960 = 119.6 V, current
// in mA, power in W (117 V x 8.989 A = 1052 W against a raw 1028), frequency 6005 = 60.05 Hz, energy in mWh.
@Field static final Map QUANTITIES = [
    voltage  : [cluster: 0x0B04, attr: 0x0505, multAttr: 0x0600, divAttr: 0x0601, event: "voltage",     unit: "V",   decimals: 1, change: 1.0,  type: "uint16", fallbackDiv: 100],
    current  : [cluster: 0x0B04, attr: 0x0508, multAttr: 0x0602, divAttr: 0x0603, event: "amperage",    unit: "A",   decimals: 3, change: 0.05, type: "uint16", fallbackDiv: 1000],
    power    : [cluster: 0x0B04, attr: 0x050B, multAttr: 0x0604, divAttr: 0x0605, event: "power",       unit: "W",   decimals: 1, change: 5,    type: "int16",  fallbackDiv: 1],
    frequency: [cluster: 0x0B04, attr: 0x0300, multAttr: 0x0400, divAttr: 0x0401, event: "acFrequency", unit: "Hz",  decimals: 2, change: 0.1,  type: "uint16", fallbackDiv: 100],
    energy   : [cluster: 0x0702, attr: 0x0000, multAttr: 0x0301, divAttr: 0x0302, event: "energy",      unit: "kWh", decimals: 3, change: 0.01, type: "uint48", fallbackDiv: 1000000],
]

@Field static final Integer REPORT_MIN_SECONDS = 10
@Field static final Integer MFG_SHELLY = 0x1490
@Field static final List OPTIONAL_CLUSTERS = ["FC21"]
@Field static final Map POWER_ON_STATES = ["00": "off", "01": "on", "02": "toggle", "FF": "previous"]
@Field static final Map ZCL_STATUS = ["00": "success", "86": "unsupported attribute", "C3": "unsupported cluster",
                                      "84": "unsupported manufacturer-specific command", "8C": "unreportable attribute",
                                      "8D": "invalid data type", "87": "invalid value", "88": "read-only attribute",
                                      "81": "unsupported command", "82": "unsupported general command"]
@Field static final Map LIGHT_LEVELS = [0: "dark", 1: "twilight", 2: "bright"]
// Attributes only some firmware answers: "cluster/attr" -> the state flag that remembers the answer.
@Field static final Map OPTIONAL_ATTRIBUTES = ["0006/4003": "startUpOnOff", "0B04/0510": "powerFactorSupported", "FC21/0000": "lightLevelSupported"]
// An off the hub did not send, this soon after an on or at this share of the power limit, is a trip.
@Field static final Long TRIP_WINDOW_MS = 10000L
@Field static final BigDecimal TRIP_LOAD_SHARE = 0.9
@Field static final BigDecimal TRIP_VOLTS_SHARE = 0.98                            // a mains reading this close to the voltage limit is an overvoltage trip
// A reading this far below the load before it is a drop. A drop within the grace time of an off is the plug
// cutting its load (a protection trip reports 0 W, once or more, right before off), so the load before it counts.
@Field static final BigDecimal TRIP_PEAK_DECAY = 0.5
@Field static final Long TRIP_DROP_GRACE_MS = 15000L
@Field static final Integer WATTS_HISTORY = 6                                   // recent power readings kept for that
@Field static final Integer DEFAULT_REPORT_MAX = 600   // seconds between periodic reports unless the preference says otherwise
// The readings a protection limit is judged against, in the plug's own units: the state keys of the latest value,
// its time and, where a trip load is judged, the recent values, newest first.
@Field static final Map READING_KEYS = [
    power  : [value: "lastWatts", ms: "lastWattsMs", history: "watts"],
    current: [value: "lastAmps",  ms: "lastAmpsMs",  history: "amps"],
    voltage: [value: "lastVolts", ms: "lastVoltsMs"],
]
@Field static final Integer PLUG_MAX_WATTS = 1800
@Field static final Integer PLUG_MAX_AMPS = 15
@Field static final Integer VOLTAGE_LIMIT_MIN = 100                              // the plug's voltage limit range
@Field static final Integer VOLTAGE_LIMIT_MAX = 300
@Field static final BigDecimal VOLTAGE_LIMIT_MARGIN = 1.05                       // a limit under the mains plus 5 % would trip on a normal swing
@Field static final Integer AUTO_OFF_MAX_SECONDS = 86400
@Field static final Long AUTO_OFF_GRACE_MS = 3000L                              // an off this close to the timer is the timer
@Field static final Long RX_STAMP_EVERY_MS = 60000L
@Field static final Long COMMAND_ECHO_MS = 10000L
// An off report up to this long after the driver's off() is taken as its late answer, not as a trip.
@Field static final Long LATE_ECHO_MS = 60000L
@Field static final Integer PING_GRACE_SECONDS = 60
@Field static final Integer PING_TRIES = 3                                      // one lost frame must not mark a plug offline
@Field static final Long REPORTING_AGAIN_MS = 21600000L                         // 6 h per attribute: an idle plug may skip its periodic reports
@Field static final List<String> REPORT_CLUSTERS = ["0006", "0B04", "0702", "FC21"]
@Field static final Long CONFIG_READ_EVERY_MS = 86400000L
// Characters of the text id of a config read's second and third try (0: the plain number). The plug echoes it, which
// moves the reply 0, 17 and 34 bytes: one of the three puts the 30 bytes of the value whole into the 46 that
// Hubitat hands over of every 50.
@Field static final List<Integer> CONFIG_ID_LENGTHS = [0, 16, 33]

// Shelly's RPC channel over Zigbee: cluster FC01 on endpoint 0xEF, profile 0xC001. A request is written
// as its length (TxCtl, 0x0001) and its JSON text (TxData, 0x0000); the reply length is RxCtl (0x0002)
// and the reply text RxData (0x0000). Hubitat cuts the reply text short (kkossev, 2025), but its opening
// still names the request id and whether "result" or "error" follows, which is all a settings write needs.
@Field static final Integer RPC_POLLS = 6
@Field static final Integer RPC_CHUNK_BYTES = 40
@Field static final Integer RPC_ATTEMPTS = 2
// An acknowledgement names no write: after one that never came, its channel stays quiet before a new request, and
// each write leaves a pause after the last acknowledgement, so that a repeated one finds nothing to earn.
@Field static final Long RPC_QUIET_MS = 10000L
@Field static final Integer RPC_GAP_SECONDS = 1
@Field static final Long SETTINGS_LOST_MS = 300000L                              // a settings job this overdue was lost
@Field static final Integer POWER_LIMIT_MIN = 100
@Field static final Integer RPC_TIMEOUT_SECONDS = 25
// A firmware change shows twice, seconds apart: the plug's build string, then the hub's firmwareMT catching up.
@Field static final Long FIRMWARE_SETTLE_MS = 300000L
// LED ring colours for the one-colour mode, as PLUGS_UI wants them: red, green and blue in percent.
@Field static final Map LED_RGB = [red: [100, 0, 0], green: [0, 100, 0], blue: [0, 0, 100], yellow: [100, 100, 0], orange: [100, 50, 0],
                                   purple: [60, 0, 100], cyan: [0, 100, 100], white: [100, 100, 100]]

// Shelly's Wi-Fi setup over Zigbee: cluster FC02 on endpoint 0xEF, profile 0xC001 (Shelly's Zigbee docs,
// Zigbee2MQTT's shellyWiFiSetup). Writes stage the station settings, Action 1 applies them and Action 0
// reloads the plug's current configuration into the attributes; Status and IP are character strings. The password
// (0x0006) is write-only: nothing can read back whether one is saved or right. Firmware updates come over Wi-Fi
// only: Zigbee2MQTT offers no Zigbee OTA for this plug.
@Field static final Integer WIFI_TIMEOUT_SECONDS = 30
@Field static final Integer WIFI_READS = 4
// A setup or on/off still unverified after this long is given up: a later answer says nothing about it.
@Field static final Long WIFI_VERIFY_MS = 120000L
// A write response on FC02 names no attribute, so a setup starts only once the channel has been quiet this long.
@Field static final Long WIFI_QUIET_MS = 10000L
// The pause between an acknowledged write and the next: an acknowledgement that arrives twice finds nothing to earn.
@Field static final Integer WIFI_GAP_SECONDS = 2
@Field static final Long WIFI_FRAMES_KEEP_MS = 300000L
// The frames of a setWifi carry the password, so they wait here, in memory, while the plug acknowledges
// them one by one: never in state, which the device page shows and the hub stores. Keyed by the device's id; an
// entry holds the network id it was staged for, when, and the frames still to send.
@Field static final java.util.concurrent.ConcurrentHashMap<String, Map> WIFI_FRAMES = new java.util.concurrent.ConcurrentHashMap<String, Map>()
@Field static final Map RPC_INITIAL_STATE = ["off": "off", "on": "on", "previous": "restore_last"]   // "keep" is absent: never sent
@Field static final List<String> SWITCH_CONFIG_KEYS = ["initial_state", "power_limit", "auto_off", "current_limit", "voltage_limit"]   // one write each, in this order
// Where 1.4.4 to 1.7.0 kept a second copy of what the plug confirmed; migrateState moves it into plugSettings.
@Field static final Map CONFIRMED_COPIES = [power_limit: "cutoffWatts", auto_off: "autoOffSeconds", current_limit: "cutoffAmps", voltage_limit: "cutoffVolts"]
@Field static final List<String> LIMIT_KEYS = ["power_limit", "current_limit", "voltage_limit"]   // protections, each checked before it is sent
@Field static final Map START_UP_ON_OFF = ["off": 0x00, "on": 0x01, "previous": 0xFF]

// What the "Shelly 1PM Gen 4 Zigbee Driver" leaves on a device that is moved to this driver.
@Field static final List LEGACY_SETTINGS = ["powerCalibration", "voltageCalibration", "currentCalibration", "acFrequencyCalibration", "reportingInterval"]
@Field static final List LEGACY_ATTRIBUTES = ["producedEnergy", "rpcStatus", "rpcResponse", "inputMode"]
// state.schema: 2 = only a changed preference authorizes a write (state.prefSeen, state.wanted); 3 = report times
// per attribute, OBSOLETE_STATE removed; 4 = pending changes that loosen a protection withdrawn, because the first Save
// after an update to 1.6.0 or 1.7.0 could authorize an old, never confirmed preference. Any of STATE_TRACES without a schema means an earlier version of this driver
// has run on the device.
@Field static final int STATE_SCHEMA = 4
@Field static final List OBSOLETE_STATE = ["lastReportMs", "reportingAgainMs", "prevWatts"]
@Field static final List STATE_TRACES = ["firmware", "scale", "plugSettings", "settingsSkip", "cutoffWatts", "lastRxMs", "lastReportMs",
                                         "lastWattsMs", "lastWatts", "rpcId", "onAtMs", "tripCount"]
@Field static final List LEGACY_STATE = ["rpcJsonRequest", "rpcMachinePhase", "rpcMachineTries", "rpcRxAccum", "rpcRxBytesRead", "rpcRxTargetLen", "rpcRxText", "scaleFirmware"]

// --------------------------------------------------------------------------- lifecycle

void installed() {
    log.info "${device.displayName}: installed (driver ${driverVersion()})"
    migrateState(true)                                                      // a new device has no stored preferences
    state.remove("lastRxMs")                                                // nothing heard yet: settings wait for an answer
    sendEvent(name: "healthStatus", value: "unknown")
    scheduleHousekeeping()
}

void updated() {
    log.info "${device.displayName}: preferences saved (driver ${driverVersion()})"
    migrateState(true)
    migrateFromOtherDrivers()
    dropStalePending()                                          // before the changes below authorize them again
    authorizeChangedPreferences()      // what failed or was held back stays so until its own preference changes
    scheduleHousekeeping()
    runIn(2, "applyReporting")
    scheduleSettings(30)                                        // after the reporting setup's radio traffic
}

/** Reads the plug's units, then sets up reporting from them. Never switches the relay. */
List<String> configure() {
    log.info "${device.displayName}: configuring (driver ${driverVersion()}); the relay is not switched"
    migrateState()
    migrateFromOtherDrivers()
    state.remove("fallbackWarned")
    state.awaitingAnswer = true                       // until the plug answers anything (noteAnswer)
    // What the plug confirmed stays: Configure never authorizes or repeats a settings write.
    ["startUpOnOff", "startUpWritable", "powerFactorSupported", "lightLevelSupported", "wifiSupported"].each { state.remove(it) }
    try {
        device.deleteCurrentState("bluetooth")        // what the driver last sent, not what a reset plug has
    } catch (Exception ignored) {
        // nothing stored under that name
    }
    scheduleHousekeeping()
    return setupReads()
}

private List<String> setupReads() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0000, 0x4000)      // software build, to notice a firmware change
    cmds += scaleReads()
    cmds += optionalReads()
    // The scale answers arrive within seconds; reporting thresholds are raw units, so wait for them.
    runIn(8, "applyReporting")
    dropStalePending()                                // an old, unverified Wi-Fi change does not hold the read back
    if (state.wifiTarget == null) runIn(3, "wifiRead")
    return cmds
}

/** A device that goes away takes a staged Wi-Fi password with it. */
void uninstalled() {
    WIFI_FRAMES.remove(device.id as String)
}

/** The plug answers after all: what Configure asked for was lost, so ask again. */
void resumeSetup() {
    logInfo "the plug answers now, so its setup continues; the relay is not switched"
    sendZigbee(setupReads())
}

List<String> refresh() {
    migrateState()
    logDebug "refresh()"
    dropStalePending()
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0006, 0x0000)
    cmds += zigbee.readAttribute(0x0B04, [0x0505, 0x0508, 0x050B, 0x0300])
    cmds += zigbee.readAttribute(0x0702, 0x0000)
    if (state.powerFactorSupported == true) cmds += zigbee.readAttribute(0x0B04, 0x0510)
    if (state.lightLevelSupported == true) cmds += zigbee.readAttribute(0xFC21, 0x0000, [mfgCode: MFG_SHELLY])
    if (state.wifiSupported != false && state.wifiTarget == null) runIn(1, "wifiRead")   // not over a setup being verified
    cmds += zigbee.readAttribute(0x0000, 0x4000)
    if (!scaleComplete()) cmds += scaleReads()
    return cmds
}

List<String> on() {
    migrateState()
    logDebug "on()"
    expectSwitch("on")
    state.onRequestMs = now()                                                   // readingBlocker: older readings no longer count
    markTimerStart()                                                            // the plug restarts its auto-off timer on every on
    return zigbee.on()
}

List<String> off() {
    migrateState()
    logDebug "off()"
    expectSwitch("off")
    return zigbee.off()
}

// A command that reverses one still unanswered keeps the older one, so that its echo is not read as a button press.
private void expectSwitch(String value) {
    Map pending = state.pendingSwitch as Map
    if (pending == null || now() - (pending.at as Long) > COMMAND_ECHO_MS) {
        state.remove("pendingBefore")
    } else if (pending.value != value) {
        List before = ((state.pendingBefore ?: []) as List) + [pending]
        state.pendingBefore = before.size() > 5 ? new ArrayList(before.subList(before.size() - 5, before.size())) : before
    }
    state.pendingSwitch = [value: value, at: now()]
}

/** Blinks the plug's LED (Identify cluster 0x0003) so it can be found; the relay is not touched. */
List<String> identify(seconds = null) {
    int s = toDecimal(seconds).intValue()
    if (s <= 0) s = 10
    s = Math.min(600, s)
    logInfo "identify: blinking for ${s} s"
    List<String> cmds = []
    cmds += zigbee.command(0x0003, 0x00, String.format("%02X%02X", s & 0xFF, (s >> 8) & 0xFF))
    cmds += zigbee.readAttribute(0x0003, 0x0000)        // IdentifyTime: non-zero while it blinks
    return cmds
}

/** HealthCheck: ask for the switch state; any answer marks the plug online. */
List<String> ping() {
    logDebug "ping()"
    return zigbee.readAttribute(0x0006, 0x0000)
}

void logsOff() {
    log.info "${device.displayName}: debug logging turned off"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

/**
 * Every 15 minutes: after three silent reporting periods, ping. Only PING_TRIES pings in a row that go
 * unanswered mark the plug offline (healthConfirm). An idle plug skips its periodic reports yet answers at once: one plug
 * went "offline" 8 times in three days that way under 1.0.0, back online within seconds each time.
 */
void healthCheck() {
    migrateState()
    dropStalePending()
    Long last = state.lastRxMs as Long
    long timeoutMs = healthTimeoutSeconds() * 1000L
    if (last != null && now() - last <= timeoutMs) {
        plugAnswers()
        return
    }
    startPings()
}

private void startPings() {
    Long asked = state.healthPingMs as Long
    // A round in flight keeps its clock; one that is long over lost its job (hub restart) and starts again.
    if (asked != null && now() - asked <= (PING_TRIES + 1) * PING_GRACE_SECONDS * 1000L) return
    state.healthPingMs = now()
    state.healthPings = 1
    sendZigbee(ping())
    runIn(PING_GRACE_SECONDS, "healthConfirm")
}

/** PING_GRACE_SECONDS after a health ping: ask again, and after PING_TRIES offline unless something arrived since the first. */
void healthConfirm() {
    Long asked = state.healthPingMs as Long
    Long last = state.lastRxMs as Long
    boolean answered = asked != null && last != null && last >= asked
    int pings = (state.healthPings ?: PING_TRIES) as int
    boolean offline = device.currentValue("healthStatus") == "offline"
    if (asked != null && !answered && !offline && pings < PING_TRIES) {
        state.healthPings = pings + 1
        sendZigbee(ping())
        runIn(PING_GRACE_SECONDS, "healthConfirm")
        return
    }
    state.remove("healthPingMs")
    state.remove("healthPings")
    if (answered) plugAnswers()
    if (asked == null || answered || offline) return
    String since = last == null ? "since the driver started" : "for ${Math.round((now() - last) / 60000.0)} minutes"
    sendEvent(name: "healthStatus", value: "offline", descriptionText: "${device.displayName} is offline (no message ${since}, no answer to a ping)")
    logWarn "offline, no message ${since} and no answer to a ping"
}

/** From the health check, when the plug is heard: put right what it has lost. Never switches the relay. */
private void plugAnswers() {
    dropStalePending()
    noteLostSettingsJob()
    if (state.rpcPending != null || state.startUpPending != null || state.wifiPending != null) return
    restoreReporting()
    checkPowerOnState()
}

/** A saved change whose job never ran is not sent from here: hours later the user no longer expects it. */
private void noteLostSettingsJob() {
    Long due = state.settingsDueMs as Long
    if (due == null || now() - due <= SETTINGS_LOST_MS) return
    state.remove("settingsDueMs")
    List lost = pendingPlugSettings().keySet() as List
    if (!lost) return
    stopWanting(lost)
    logWarn "a saved change was not sent (the hub lost the job): run sendSettings"
}

/**
 * The plug answers but an attribute it was set up to report has been quiet for as long as the health check allows:
 * set up what is quiet again, all of it when all is. Both test plugs stopped reporting in late 2026 while they still
 * answered every ping. Each attribute at most once in REPORTING_AGAIN_MS.
 */
private void restoreReporting() {
    Long since = state.reportingSinceMs as Long
    if (since == null) {                                                        // an earlier version set it up: count from here
        state.reportingSinceMs = now()
        return
    }
    long limit = healthTimeoutSeconds() * 1000L
    Map seen = (state.reportMs ?: [:]) as Map
    Map repaired = (state.repairMs ?: [:]) as Map
    Map plan = reportingPlan()
    Map quiet = [:]                                                             // "cluster/attr" -> ms since its last report
    plan.keySet().each { key ->
        long silent = now() - Math.max(since as long, (seen[key] ?: 0L) as long)
        if (silent > limit && (repaired[key] == null || now() - (repaired[key] as long) >= REPORTING_AGAIN_MS)) quiet[key] = silent
    }
    if (!quiet) return
    quiet.keySet().each { repaired[it] = now() }
    state.repairMs = repaired
    long minutes = Math.round((quiet.values().min() as long) / 60000.0)
    if (quiet.size() == plan.size() || state.reportingChange == null || !scaleComplete()) {
        logInfo "no report for ${minutes} minutes although the plug answers; setting up reporting again"
        applyReporting()
        return
    }
    logInfo "no report of ${quiet.keySet().join(', ')} for ${minutes} minutes although the plug answers; setting up reporting again for those"
    List<String> cmds = []
    quiet.keySet().each { cmds += plan[it].send.call() }
    quiet.keySet().each { cmds += plan[it].read.call() }
    sendZigbee(cmds)
}

/** What the plug is set up to report: "cluster/attr" -> how to set it up (send), how to read it, what to call it. */
private Map reportingPlan() {
    Integer maxSec = reportMaxSecondsSetting()
    Map plan = [:]
    plan["0006/0000"] = reportedAttribute(0x0006, 0x0000, DataType.BOOLEAN, 0, maxSec, 1)
    QUANTITIES.each { String q, Map d ->
        BigDecimal change = q == "power" ? powerChangeSetting() : (d.change as BigDecimal)
        Integer raw = rawChange(change, scaleOf(q), d.type as String)
        plan[String.format("%04X/%04X", d.cluster as Integer, d.attr as Integer)] =
            reportedAttribute(d.cluster as Integer, d.attr as Integer, dataTypeOf(d.type as String), REPORT_MIN_SECONDS, maxSec, raw) +
            [quantity: q, raw: raw, shown: "${d.event} ${change} ${d.unit}".toString()]
    }
    if (state.powerFactorSupported == true) {                                   // raw change 5 = 0.05
        plan["0B04/0510"] = reportedAttribute(0x0B04, 0x0510, DataType.INT8, REPORT_MIN_SECONDS, maxSec, 5) + [shown: "powerFactor 0.05"]
    }
    if (state.lightLevelSupported == true) {
        // Zigbee2MQTT's interval for this Shelly cluster: at most once a minute, at least every 15 minutes.
        plan["FC21/0000"] = reportedAttribute(0xFC21, 0x0000, DataType.UINT8, 60, 900, 1, [mfgCode: MFG_SHELLY]) + [shown: "lightLevel"]
    }
    return plan
}

/** One attribute of the plan. Closures, so that nothing is built before it is sent. */
private Map reportedAttribute(int cluster, int attr, int type, int min, int max, int change, Map options = [:]) {
    return [send: { zigbee.configureReporting(cluster, attr, type, min, max, change, options) },
            read: { zigbee.readAttribute(cluster, attr, options) }]
}

/**
 * Once a day: does the plug still have the power-on state this driver set? The Shelly app or the plug's web
 * page can change it unnoticed. Reads 0006/0x4003 where the plug offers it, else asks over RPC, where an
 * unreadable reply is dropped without a warning.
 */
private void checkPowerOnState() {
    if (((state.plugSettings ?: [:]) as Map).initial_state == null) return
    Long read = state.configReadMs as Long
    if (read != null && now() - read < CONFIG_READ_EVERY_MS) return
    state.configReadMs = now()
    if (state.startUpOnOff == true && state.startUpWritable != false) sendZigbee(zigbee.readAttribute(0x0006, 0x4003))
    else sendRpc("Switch.GetConfig", [id: 0], "config", null)
}

private String verifiedAgo() {
    Long at = state.powerOnStateVerifiedMs as Long
    return at == null ? "never verified" : "last verified ${Math.round((now() - at) / 3600000.0)} h ago"
}

/** The power-on state the plug says it runs. Warns once; nothing is sent until its preference changes or sendSettings runs. */
private void comparePowerOnState(String actual) {
    boolean queued = pendingPlugSettings().initial_state != null
    state.powerOnStateVerifiedMs = now()
    state.unsure = ((state.unsure ?: [:]) as Map).findAll { it.key != "initial_state" }
    Map done = (state.plugSettings ?: [:]) as Map
    String set = done.initial_state as String
    if (set == null || set == actual) return
    state.plugSettings = done.findAll { it.key != "initial_state" }
    if (queued) return                                          // about to be sent
    stopWanting(["initial_state"])
    logWarn "the plug's power-on state is ${actual}, not ${set} as this driver set it: it was changed outside Hubitat. Run sendSettings to put it back"
}

/**
 * Sets up attribute reporting with thresholds converted to the plug's raw units. Runs after Configure
 * (once the units are in), after Save Preferences, and again if the plug reports units that change a
 * threshold already sent.
 */
void applyReporting() {
    if (!scaleComplete() && !scaleAskedRecently()) {
        // Save Preferences before any Configure: ask for the units, then come back.
        sendZigbee(scaleReads())
        runIn(8, "applyReporting")
        return
    }
    if (state.awaitingAnswer == true || state.lastRxMs == null || device.currentValue("healthStatus") == "offline") {
        notAnswering()
        return
    }
    Integer maxSec = reportMaxSecondsSetting()
    QUANTITIES.keySet().each { String q -> if (scaleOf(q).source != "plug") warnFallback(q) }
    Map plan = reportingPlan()
    List<String> cmds = []
    Map applied = [:]
    plan.values().each { Map p ->
        cmds += p.send.call()
        if (p.quantity) applied[p.quantity] = p.raw
    }
    state.reportingChange = applied
    state.reportingSinceMs = now()
    logInfo "reporting every ${REPORT_MIN_SECONDS} to ${maxSec} s, on a change of ${plan.values().findAll { it.shown }.collect { it.shown }.join(', ')}"
    cmds += refresh()
    sendZigbee(cmds)
}

/**
 * The plug has answered nothing since the driver asked, so this is about the pairing and not about the units. Says so
 * once and starts the health pings now, which mark the plug offline in about 3 minutes instead of up to 50. The
 * setup would be lost on a silent plug: noteAnswer resumes it when the plug is heard. One warning per outage.
 */
private void notAnswering() {
    if (state.setupMissed == true) {
        if (device.currentValue("healthStatus") != "offline") startPings()      // no new clock while a round runs
        return
    }
    state.setupMissed = true
    logWarn "the plug does not answer, so it has most likely dropped off the Zigbee network. Pair it again close to the hub: start Zigbee pairing in Hubitat, then press the plug's button three times (the driver's README has the steps). Its setup continues by itself once it answers"
    startPings()
}

// --------------------------------------------------------------------------- plug settings

/**
 * Sends the power-on state and power limit preferences when they differ from what the plug last
 * accepted, one setting at a time. Empty or "keep" preferences are never sent, so a plug nobody
 * configured is left as it is. The power-on state goes through the standard attribute 0006/0x4003
 * when the plug answered it on Configure, and through RPC if the plug refuses that write; the power
 * limit always goes through Shelly's RPC (Switch.SetConfig). A setting that is refused or unconfirmed
 * is not retried until its preference changes or sendSettings runs.
 */
void applyPlugSettings() {
    state.remove("settingsDueMs")
    migrateState()
    dropStalePending()
    if (state.rpcPending != null || state.startUpPending != null) {
        scheduleSettings(30)                           // one write at a time
        return
    }
    Map todo = pendingPlugSettings()
    if (!todo) return
    if (!plugResponds()) {                             // no write, a protective one least of all, to a silent plug
        if (state.settingsHeld != true) {
            logWarn "settings are not sent while the plug does not answer; they go out once it does"
            state.remove("readingMax")                     // what it reported before the silence proves nothing afterwards
        }
        state.settingsHeld = true
        if (device.currentValue("healthStatus") != "offline") startPings()
        return
    }
    for (String key in LIMIT_KEYS) {
        if (todo[key] == null) continue
        String blocker = limitBlocker(key, todo[key])
        if (blocker) {
            settingsOutcome(key, todo[key], "not sent", blocker)
            return
        }
    }
    if (todo.initial_state != null && state.startUpOnOff == true && state.startUpWritable != false) {
        logInfo "setting the power-on state to ${todo.initial_state} (0006/4003)"
        state.startUpPending = [value: todo.initial_state, at: now()]
        List<String> cmds = []
        cmds += zigbee.writeAttribute(0x0006, 0x4003, DataType.ENUM8, START_UP_ON_OFF[todo.initial_state] as Integer)
        cmds += zigbee.readAttribute(0x0006, 0x4003)   // the read-back confirms it (handlePowerOnState)
        sendZigbee(cmds)
        runIn(RPC_TIMEOUT_SECONDS, "startUpTimeout")
        return
    }
    String key = SWITCH_CONFIG_KEYS.find { todo[it] != null }
    if (key) {
        sendRpc("Switch.SetConfig", [id: 0, config: switchConfig(key, todo[key])], key, todo[key])
        return
    }
    sendRpc("PLUGS_UI.SetConfig", [config: [leds: todo.led]], "led", todo.led)
}

/** For the user, after a factory reset or a write that failed: sends every plug setting the preferences hold, with the same load checks. The relay is not touched. */
void sendSettings() {
    migrateState()
    dropStalePending()
    Map all = preferenceValues(true)
    if (!all) {
        logInfo "sendSettings: no plug setting is entered in the preferences, so nothing is sent"
        return
    }
    state.wanted = all
    state.prefSeen = all
    all.keySet().each { noteUnsure(it as String) }          // sent even where the plug confirmed the same value
    logInfo "sending the entered plug settings: ${all.collect { k, v -> settingLabel(k as String, v) }.join(', ')}; the relay is not switched"
    applyPlugSettings()
}

/** applyPlugSettings in a while, noting when it is due so that a job the hub lost is noticed (plugAnswers). */
private void scheduleSettings(int seconds) {
    if (pendingPlugSettings()) state.settingsDueMs = now() + seconds * 1000L
    else state.remove("settingsDueMs")
    runIn(seconds, "applyPlugSettings")
}

/** Heard from within the health timeout, and not since declared offline or asked in vain. */
private boolean plugResponds() {
    if (state.awaitingAnswer == true || device.currentValue("healthStatus") == "offline") return false
    Long last = state.lastRxMs as Long
    return last != null && now() - last <= healthTimeoutSeconds() * 1000L   // never heard: it has to answer first
}

/** The Switch.SetConfig fields for one plug setting; the auto-off timer is two of them. */
private Map switchConfig(String key, value) {
    if (key == "initial_state") return [initial_state: RPC_INITIAL_STATE[value]]
    if (key == "auto_off") return (value as int) > 0 ? [auto_off: true, auto_off_delay: value] : [auto_off: false]
    return [(key): value]
}

/**
 * "on" or "off" (any case); anything else is refused and nothing is sent. Allows or refuses Shelly's RPC over
 * Bluetooth (BLE.SetConfig, rpc.enable), which the Shelly app can use to reach the plug. It says nothing about the
 * Bluetooth radio itself: firmware 2.0.0 took the switch for that away. The request travels over Zigbee, opens no
 * pairing window and does not touch the relay.
 */
void setBluetooth(String onOff) {
    String v = radioValue("setBluetooth", "bluetooth", "RPC over Bluetooth", onOff)
    if (v == null) return
    logInfo "turning RPC over Bluetooth ${v}"
    Map config = [rpc: [enable: v == "on"]]
    if (firmwareBefore2()) config = [enable: v == "on"] + config                // there RPC also needs Bluetooth itself on
    sendRpc("BLE.SetConfig", [config: config], "bluetooth", v)
}

/** True only when the plug's own build string is a version below 2.0.0; a hex or missing build counts as current. */
private boolean firmwareBefore2() {
    def m = (device.getDataValue("softwareBuild") ?: "") =~ /^(\d{1,3})\.\d+\.\d+/
    return m.find() && (m.group(1) as int) < 2
}

/**
 * "on" or "off" (any case); anything else is refused and nothing is sent. Switches the plug's Wi-Fi station through
 * Shelly's RPC (WiFi.SetConfig). "on" uses the network the plug has saved: no password is sent, and a plug without a
 * saved network needs setWifi. "off" lets a plug given Wi-Fi for a firmware update drop it again. The relay is not
 * touched.
 */
void wifiOnOff(String onOff) {
    String value = radioValue("wifiOnOff", "wifi", "Wi-Fi", onOff)
    if (value == null) return
    if (state.wifiPending != null) {                                           // staged for a quiet channel, or being sent
        settingsOutcome("wifi", value, "not sent", "a Wi-Fi setup is still being sent; try again in a minute", false)
        return
    }
    supersedeVerification()
    logInfo "turning Wi-Fi ${value}"
    sendRpc("WiFi.SetConfig", [config: [sta: [enable: value == "on"]]], "wifi", value)
}

/**
 * How setBluetooth and wifiOnOff begin: "on" or "off", or null after saying why nothing is sent (another argument,
 * or another write is still out).
 */
private String radioValue(String command, String key, String label, String onOff) {
    migrateState()
    String value = onOff?.toString()?.trim()?.toLowerCase()
    if (value != "on" && value != "off") {
        logWarn "${command} ${onOff}: use on or off; nothing is sent"
        sendEvent(name: "lastSettingsWrite", value: "${label}: not sent (use on or off)")
        return null
    }
    dropStalePending()
    if (state.rpcPending != null || state.startUpPending != null) {
        String busy = (state.rpcPending as Map)?.key == "config" ? "a check of the plug's settings" : "another write"
        settingsOutcome(key, value, "not sent", "${busy} is in progress; try again in a minute", false)
        return null
    }
    return value
}

/**
 * Why a protection limit must not go out right now, or null (always for a setting that is no limit). The one check
 * before the first write of a request, before each later chunk and before a retry.
 */
private String limitBlocker(String key, value) {
    if (key == "power_limit") return loadBlocker("power", value as Integer, PLUG_MAX_WATTS, state.lastWatts, state.lastWattsMs as Long, "power draw")
    if (key == "current_limit") return loadBlocker("current", value as Integer, PLUG_MAX_AMPS, state.lastAmps, state.lastAmpsMs as Long, "current")
    if (key == "voltage_limit") return voltageLimitBlocker(value as Integer)
    return null
}

/** A power or current limit: the plug draws near or above it, or its draw is unknown or old. */
private String loadBlocker(String q, Integer limit, int max, last, Long lastMs, String what) {
    if (limit >= max) return null                                              // the maximum cannot undercut a load
    String unusable = readingBlocker(q, lastMs, what)
    if (unusable) return unusable
    BigDecimal drawing = toDecimal(last)                                       // the plug's own reading, not the adjusted display
    if (drawing.abs() >= limit * TRIP_LOAD_SHARE) return "the plug is drawing ${drawing} ${QUANTITIES[q].unit} and would switch itself off"
    return null
}

/**
 * The value the plug confirmed for a setting it keeps running (a cutoff, the auto-off delay), or null; a preference
 * it refused or has not received yet does not count.
 */
private def confirmedSetting(String key) { return ((state.plugSettings ?: [:]) as Map)[key] }

/** The lowest power cutoff the plug can be running: confirmed (or its maximum), or a lower one it may have. */
private BigDecimal acceptedPowerLimit() { return lowestLimit("power_limit", PLUG_MAX_WATTS) }

/** The same for the current limit. */
private BigDecimal acceptedCurrentLimit() { return lowestLimit("current_limit", PLUG_MAX_AMPS) }

/** The same for the voltage limit, or null: without one there is no overvoltage trip to judge. */
private BigDecimal acceptedVoltageLimit() { return lowestLimit("voltage_limit", null) }

private BigDecimal confirmedLimit(String key, BigDecimal otherwise) {
    def accepted = confirmedSetting(key)
    return accepted != null ? toDecimal(accepted) : otherwise
}

/** A limit that was sent without a clear answer may be the one in force: trips are judged against it when it is lower. */
private BigDecimal lowestLimit(String key, BigDecimal otherwise) {
    List plausible = [confirmedLimit(key, otherwise), ((state.unsure ?: [:]) as Map)[key]]
    Map pending = state.rpcPending as Map
    if (pending?.key == key && pending.delivered) plausible << pending.value    // sent whole, not answered yet: the plug may run it
    return plausible.findAll { it != null }.collect { toDecimal(it) }.min() as BigDecimal
}

private String limitNote(String key, BigDecimal limit, BigDecimal otherwise) {
    BigDecimal confirmed = confirmedLimit(key, otherwise)
    return confirmed == null || limit < confirmed ? ", not confirmed" : ""
}

/**
 * The plug may hold another value than the last one it confirmed. state.unsure names such settings; for a limit it
 * keeps the lowest value the plug may have taken without saying so (null: none was sent without an answer).
 */
private void noteUnsure(String key, value = null) {
    Map unsure = (state.unsure ?: [:]) as Map
    def old = unsure[key]
    def lowest = key in LIMIT_KEYS ? value : null
    if (old != null && (lowest == null || toDecimal(old) < toDecimal(lowest))) lowest = old
    state.unsure = unsure + [(key): lowest]
}

/**
 * The one gate for every reading a lower cutoff is judged by, or why it will not do: it must exist, be recent, be in
 * the units the plug reported, and belong to the current switch cycle. A commanded on that the plug has not reported
 * yet blocks: the reading in hand is from before the load came on.
 */
private String readingBlocker(String q, Long lastMs, String what) {
    if (lastMs == null) return "the plug has not reported its ${what} yet; refresh, then run sendSettings"
    if (((state.readingMax ?: [:]) as Map)[q] == null) return "the last ${QUANTITIES[q].event} reading predates the driver update or a silence of the plug; refresh, then run sendSettings"
    long age = now() - lastMs
    if (age > readingFreshMs(q)) return "the plug's last ${QUANTITIES[q].event} reading is ${Math.round(age / 60000.0)} min old; refresh, then run sendSettings"
    if (scaleOf(q).source != "plug") return "the plug has not reported its ${QUANTITIES[q].event} unit yet; refresh, then run sendSettings"
    boolean on = device.currentValue("switch") == "on"
    Map commanded = state.pendingSwitch as Map
    boolean toldOn = commanded?.value == "on"
    if (toldOn && !on) return "the plug was told to switch on and has not reported it yet; refresh, then run sendSettings"
    // Kept apart from pendingSwitch, which the plug's echo ends: an "on" the hub already showed changes nothing here,
    // but the reading from before the command may be 0 W while the load is coming up.
    Long requestedAt = (state.onRequestMs ?: (toldOn ? commanded.at : null)) as Long    // 1.7.0 kept only the latter
    if (requestedAt != null && lastMs < requestedAt) return "no ${QUANTITIES[q].event} reading since the plug was told to switch on; refresh, then run sendSettings"
    Long onAt = state.onAtMs as Long
    if (on && onAt != null && lastMs < onAt) return "no ${QUANTITIES[q].event} reading since the plug was switched on; refresh, then run sendSettings"
    return null
}

/** Why a voltage limit must not go out right now, or null: the mains is within 5 % of it or above, or its reading is unknown or old. */
private String voltageLimitBlocker(Integer limit) {
    String unusable = readingBlocker("voltage", state.lastVoltsMs as Long, "voltage")
    if (unusable) return unusable
    BigDecimal volts = toDecimal(state.lastVolts)                              // the plug's own volts, not the adjusted display
    if (volts * VOLTAGE_LIMIT_MARGIN >= limit) return "the mains is at ${volts} V and the plug would switch itself off at ${limit} V"
    return null
}

/** Why a settings write must not go on (its next chunk, its retry), or null: the preference moved on, or the load forbids the cutoff now. */
private String retryBlocker(Map pending) {
    String key = pending.key as String
    if (key == "bluetooth" || key == "wifi" || key == "config") return null
    if (pendingPlugSettings()[key] != pending.value) return "the preference changed in the meantime"
    return limitBlocker(key, pending.value)
}

/** What may be sent now: authorized (state.wanted), still shown by its preference, and not confirmed by the plug. */
private Map pendingPlugSettings() {
    Map wanted = (state.wanted ?: [:]) as Map
    Map done = (state.plugSettings ?: [:]) as Map
    Map current = preferenceValues(false)                        // never a value the preference no longer shows
    Map unsure = (state.unsure ?: [:]) as Map
    return wanted.findAll { k, v -> current[k] == v && (done[k] != v || unsure.containsKey(k)) }
}

/** Takes settings off state.wanted: not sent again until their preference changes or sendSettings runs. */
private void stopWanting(Collection keys) {
    state.wanted = ((state.wanted ?: [:]) as Map).findAll { k, v -> !keys.contains(k) }
}

/** What the preferences ask of the plug; an empty one is left out, and so is a malformed or out-of-range one. */
private Map preferenceValues(boolean warn) {
    Map values = [:]
    String onState = settings?.powerOnState as String
    if (onState && RPC_INITIAL_STATE[onState]) values.initial_state = onState
    numberPreference(values, "power_limit", "powerLimitWatts", POWER_LIMIT_MIN, PLUG_MAX_WATTS, warn)
    numberPreference(values, "auto_off", "autoOffSeconds", 0, AUTO_OFF_MAX_SECONDS, warn)        // 0 = timer off
    numberPreference(values, "current_limit", "currentLimitAmps", 1, PLUG_MAX_AMPS, warn)
    numberPreference(values, "voltage_limit", "voltageLimitVolts", VOLTAGE_LIMIT_MIN, VOLTAGE_LIMIT_MAX, warn)
    Map leds = ledSettings()
    if (leds) values.led = leds
    return values
}

private void numberPreference(Map values, String key, String name, int min, int max, boolean warn) {
    String text = settings?.get(name)?.toString()?.trim()
    if (!text) return
    BigDecimal number = text.isBigDecimal() ? new BigDecimal(text) : null
    if (number == null || number < min || number > max) {
        if (warn) logWarn "${name} = ${text} is not a number from ${min} to ${max}: ignored, the plug keeps its setting"
        return
    }
    if (number != new BigDecimal(number.intValue())) {                 // the plug is sent whole numbers; cutting one changes it
        if (warn) logWarn "${name} = ${text}: enter a whole number. It is not sent, and the plug keeps its setting"
        return
    }
    values[key] = number.intValue()
}

/** Authorizes a write for each preference that differs from the last one seen; called by updated() only. */
private void authorizeChangedPreferences() {
    Map seen = (state.prefSeen ?: [:]) as Map
    Map current = preferenceValues(true)
    Map wanted = ((state.wanted ?: [:]) as Map).findAll { k, v -> current.containsKey(k) }
    wanted.putAll(current.findAll { k, v -> seen[k] != v })
    state.wanted = wanted
    state.prefSeen = current
}

/**
 * Once per device, from whichever entry point runs first: what an earlier version stored becomes the baseline and
 * nothing is sent for it, also when that entry point is a Save: a preference stored long ago cannot be told from one
 * entered just now (1.7.0 sent an old 1800 W over a confirmed 500 W on a Save that only switched logging on). What
 * differs from the plug's confirmed value is named once and needs another change, or sendSettings.
 */
private void migrateState(boolean saving = false) {
    if (state.schema == STATE_SCHEMA) return
    boolean baselined = state.schema != null                          // schema 2 already has its preference baseline
    boolean ranBefore = STATE_TRACES.any { state.get(it) != null }
    state.schema = STATE_SCHEMA
    OBSOLETE_STATE.each { state.remove(it) }
    mergeConfirmedCopies()
    mergeTriedLimits()
    if (!baselined && !ranBefore) {
        // A new device, or a swap from another driver, which can leave stored preferences: outside a save they count
        // as seen, so only a later change is sent. On a first Save whatever was entered is a change.
        if (!saving) state.prefSeen = preferenceValues(false)
        return
    }
    if (baselined) withdrawLoosened()
    else baselinePreferences()
    stopWanting((state.settingsSkip ?: []) as List)        // 1.7.0 and older listed what had failed apart from wanted
    state.remove("settingsSkip")
}

// The first preference baseline of a device an earlier version has run on: only what the plug confirmed counts.
private void baselinePreferences() {
    markDeliveredParts()
    Map current = preferenceValues(false)
    Map differing = current.findAll { k, v -> confirmedSetting(k as String) != v }
    state.wanted = current.findAll { k, v -> !differing.containsKey(k) }
    state.prefSeen = current
    if (differing) logWarn "upgrade: preferences the plug has not confirmed are kept as they are and not sent: ${differing.collect { k, v -> settingLabel(k as String, v) }.join(', ')}. Change one and save again, or run sendSettings to send them all"
}

// 1.6.0 and 1.7.0 listed the unsure settings, and kept the lowest limits tried in state.tried.
private void mergeTriedLimits() {
    Map unsure = [:]
    ((state.unsure ?: []) as List).each { unsure[it] = null }
    unsure.putAll((state.tried ?: [:]) as Map)
    state.remove("tried")
    state.remove("unsure")
    if (unsure) state.unsure = unsure
}

// Every accepted write reached the copy, and a Configure before 1.6.0 cleared only plugSettings: the copy is the newer.
private void mergeConfirmedCopies() {
    Map confirmed = new LinkedHashMap((state.plugSettings ?: [:]) as Map)
    CONFIRMED_COPIES.each { String key, String copy ->
        if (state[copy] != null) confirmed[key] = state[copy]
        state.remove(copy)
    }
    if (confirmed) state.plugSettings = confirmed
}

// 1.6.0 and 1.7.0 could take an old preference for a new change (an 1800 W preference over a confirmed 500 W limit). The
// saved state does not tell such a mistake from a real edit, so a waiting change that loosens a protection has to be
// repeated. Changes that tighten one, the LED, and settings without a confirmed value stay authorized.
private void withdrawLoosened() {
    Map withdrawn = ((state.wanted ?: [:]) as Map).findAll { k, v ->
        String key = k as String
        // a limit that was sent and never answered may be the one in force: an increase is measured against the lowest
        loosens(key, LIMIT_KEYS.contains(key) ? lowestLimit(key, null) : confirmedSetting(key), v)
    }
    if (!withdrawn) return
    stopWanting(withdrawn.keySet())
    logWarn "upgrade: a waiting change that loosens a protection was withdrawn and is not sent: ${withdrawn.collect { k, v -> settingLabel(k as String, v) }.join(', ')}. Change it and save again, or run sendSettings to send all preferences"
}

private static boolean loosens(String key, Object from, Object to) {
    if (from == null || from == to) return false
    if (key == "initial_state") return to != "off"
    if (key == "led") return false
    BigDecimal before = from as BigDecimal
    BigDecimal after = to as BigDecimal
    if (key == "auto_off") return before > 0 && (after == 0 || after > before)
    return after > before
}

// Before 1.6.0 a pending request did not record what had left the hub; its count of sent parts tells.
private void markDeliveredParts() {
    Map pending = state.rpcPending as Map
    int sent = (pending?.sent ?: 0) as int
    if (sent == 0) return
    if (sent >= (pending.chunks as List).size()) pending.delivered = true
    else pending.partial = true
    state.rpcPending = pending
}

/** The PLUGS_UI "leds" settings the preferences ask for; empty when every LED preference says keep. */
private Map ledSettings() {
    Map leds = [:]
    String mode = settings?.ledMode as String
    if (mode && mode != "keep") leds.mode = mode
    Map sw = [:]
    ["on", "off"].each { String s ->
        String c = settings?.get("led${s.capitalize()}Color".toString()) as String
        if (c && LED_RGB[c]) sw[s] = [rgb: LED_RGB[c]]
    }
    int bright = Math.min(100, toDecimal(settings?.ledBrightness).intValue())
    if (bright > 0) ["on", "off"].each { String s -> sw[s] = ((sw[s] ?: [:]) as Map) + [brightness: bright] }
    Map colors = [:]
    if (sw) colors["switch:0"] = sw
    if (bright > 0) colors.power = [brightness: bright]
    if (colors) leds.colors = colors
    String night = settings?.ledNightMode as String
    if (night == "off") {
        leds.night_mode = [enable: false]
    } else if (night == "on") {
        int nightBright = Math.max(0, Math.min(100, toDecimal(settings?.ledNightBrightness).intValue()))
        leds.night_mode = [enable: true, brightness: nightBright, active_between: [timeOf(settings?.ledNightFrom, "22:00"), timeOf(settings?.ledNightTo, "06:00")]]
    }
    return leds
}

/** "HH:MM", or the fallback when the setting is not a time of day. */
private static String timeOf(def v, String fallback) {
    String s = v?.toString()?.trim()
    return (s && s ==~ /([01]\d|2[0-3]):[0-5]\d/) ? s : fallback
}

/**
 * A write whose timeout job never fired (the hub restarted, the driver was updated mid-write) must not
 * block later writes forever: a pending write older than its timeouts allow is forgotten.
 */
private void dropStalePending() {
    [rpcPending: RPC_TIMEOUT_SECONDS * 3, startUpPending: RPC_TIMEOUT_SECONDS * 2, wifiPending: WIFI_TIMEOUT_SECONDS * 2].each { String key, int seconds ->
        Map pending = state.get(key) as Map
        if (pending == null) return
        Long at = pending.at as Long
        if (at != null && now() - at <= seconds * 1000L) return
        if (pending.key != "config") logWarn "forgetting a ${key == 'wifiPending' ? 'Wi-Fi' : 'settings'} write that never finished"
        state.remove(key)
        if (key == "wifiPending") {
            WIFI_FRAMES.remove(device.id as String)
            return
        }
        String setting = key == "startUpPending" ? "initial_state" : pending.key as String
        if (key == "startUpPending" || pending.delivered) noteUnsure(setting, pending.value)
        // Like a failed write: not sent again by a later, unrelated save.
        if (((state.wanted ?: [:]) as Map)[setting] == pending.value) stopWanting([setting])
    }
    Map target = state.wifiTarget as Map
    if (target != null && (target.at == null || now() - (target.at as Long) > WIFI_VERIFY_MS)) {
        endVerification()
        state.remove("wifiReadsLeft")
        wifiResult("Wi-Fi ${target.network ?: target.value}: not verified (the check never finished)", false)
    }
    WIFI_FRAMES.keySet().toList().each { String id ->                 // passwords do not outlive their setup
        Map staged = WIFI_FRAMES.get(id)
        if (staged != null && now() - (staged.at as long) > WIFI_FRAMES_KEEP_MS) WIFI_FRAMES.remove(id)
    }
}

void startUpTimeout() {
    Map pending = state.startUpPending as Map
    if (pending == null) return
    state.remove("startUpPending")
    settingsOutcome("initial_state", pending.value, "unconfirmed", "no answer from 0006/4003 in ${RPC_TIMEOUT_SECONDS} s")
}

/** The standard power-on write was refused: forget 0006/4003 for writing and try RPC next. */
private void startUpRefused(String detail) {
    Map pending = state.startUpPending as Map
    if (pending == null) return
    state.remove("startUpPending")
    unschedule("startUpTimeout")
    state.startUpWritable = false                  // it still reads fine; handlePowerOnState must not undo this
    settingsOutcome("initial_state", pending.value, "refused", "${detail}; trying RPC", false)
}

/** Records one outcome and, after a preference write, moves on to the next pending setting. */
private void settingsOutcome(String key, value, String result, String detail, boolean skipOnFail = true) {
    String what = settingLabel(key, value)
    String text = "${what}: ${result}${detail ? ' (' + detail + ')' : ''}"
    // Where the plug may hold another value than the last one it confirmed, that one is sent again if asked for.
    if (result == "accepted") state.unsure = ((state.unsure ?: [:]) as Map).findAll { it.key != key }
    else if (result == "unconfirmed" || result == "restart required") noteUnsure(key, value)
    if (result == "accepted") {
        state.plugSettings = ((state.plugSettings ?: [:]) as Map) + [(key): value]
        if (key == "bluetooth") sendEvent(name: "bluetooth", value: value)
        if (key == "initial_state") sendEvent(name: "powerOnState", value: value)
        logInfo text
    } else {
        logWarn text
        // Given up until the preference changes or sendSettings runs, but only while it still asks for the value
        // that failed: one saved while the old write was still out must not inherit its failure.
        if (skipOnFail && ((state.wanted ?: [:]) as Map)[key] == value) stopWanting([key])
    }
    if (key == "wifi" && result == "accepted") text += ", checking the connection"
    if (key == "wifi" && result != "not sent") {                                // wifiStatus, wifiIp and wifiNetwork follow: what the plug runs now, whatever it answered
        endVerification()
        startWifiReads(result == "accepted" ? [value: value, at: now()] : null)
    }
    sendEvent(name: "lastSettingsWrite", value: text)
    if (key != "bluetooth" && key != "wifi") scheduleSettings(2)     // a radio command never starts a settings write
}

/** How a plug setting is named in log lines and lastSettingsWrite. */
private static String settingLabel(String key, value) {
    switch (key) {
        case "initial_state": return "power-on state ${value}"
        case "bluetooth":     return "RPC over Bluetooth ${value}"
        case "wifi":          return "Wi-Fi ${value}"
        case "led":           return "LED settings"
        case "auto_off":      return toDecimal(value) > 0 ? "auto-off after ${value} s" : "auto-off off"
        case "current_limit": return "current limit ${value} A"
        case "voltage_limit": return "voltage limit ${value} V"
        default:              return "power limit ${value} W"
    }
}

/**
 * One RPC request: its length to TxCtl, then its JSON text to TxData in chunks of RPC_CHUNK_BYTES
 * (one Zigbee frame holds about 80 bytes; Zigbee2MQTT writes 40 at a time), then polls for the reply.
 * rpcStart sends TxCtl and rpcNext each chunk, once the plug has acknowledged the write before.
 */
private void sendRpc(String method, Map params, String key, value, Map previous = null) {
    // Ids 1 to 9: with a one-digit id the 46 bytes Hubitat hands over of the reply's opening still reach the key after
    // src on this plug (src is 27 characters), so the opening alone tells result from error (judgeRpcReply).
    // A second try (previous) keeps the id, and what of the first one the plug can have.
    int id = previous != null ? previous.id as int : (((state.rpcId ?: 0) as int) % 9) + 1
    int attempt = previous != null ? ((previous.attempt ?: 1) as int) + 1 : 1
    boolean delivered = previous?.delivered == true
    boolean partial = previous?.partial == true || ((previous?.out ?: 0) as int) > 0
    state.rpcId = id
    int length = key == "config" ? CONFIG_ID_LENGTHS[attempt - 1] : 0
    def wireId = length ? id.toString().padRight(length, "-") : id
    byte[] bytes = JsonOutput.toJson([id: wireId, method: method, params: params]).getBytes("UTF-8")
    List<String> chunks = []
    for (int off = 0; off < bytes.length; off += RPC_CHUNK_BYTES) {
        int n = Math.min(RPC_CHUNK_BYTES, bytes.length - off)
        chunks << "0000" + "42" + String.format("%02X", n) + hexOf(bytes, off, n)                    // TxData chunk
    }
    state.rpcPending = [id: id, polls: 0, key: key, value: value, method: method, params: params, attempt: attempt,
                        chunks: chunks, bytes: bytes.length, sent: 0, started: false, awaiting: false, at: now(), out: 0,
                        delivered: delivered, earlier: delivered, partial: partial, wireId: wireId.toString()]
    logDebug "RPC ${method} ${params}"
    long wait = ((state.rpcBusyMs ?: 0) as long) + RPC_QUIET_MS - now()
    if (wait <= 0) {
        rpcStart()
        return
    }
    int seconds = (int) ((wait + 999L) / 1000L)
    runIn(seconds, "rpcStart")
    runIn(seconds + RPC_TIMEOUT_SECONDS, "rpcTimeout")
}

/** Sends the request's length to TxCtl, unless what held when it was built no longer does. */
void rpcStart() {
    migrateState()
    Map pending = state.rpcPending as Map
    if (pending == null || pending.started || !mayGoOn(pending)) return
    pending.started = true
    rpcWrite(pending, "0100" + "23" + le32(pending.bytes as int))                                   // TxCtl: length
}

/** What held when the request was built may not hold now: the load can rise and a preference can change. */
private boolean mayGoOn(Map pending) {
    String blocker = retryBlocker(pending)
    if (blocker) rpcStopped(pending, blocker)
    return blocker == null
}

/** One write of the request (the length or a chunk); its acknowledgement is waited for. */
private void rpcWrite(Map pending, String body) {
    pending.awaiting = true
    pending.at = now()
    state.rpcPending = pending
    runIn(RPC_TIMEOUT_SECONDS, "rpcTimeout")
    sendZigbee([rpcFrame("02", body)])
}

/**
 * The plug acknowledged one write of the request: send the next chunk, or after the last one read the
 * reply. One chunk at a time, because the plug joins chunks in the order they arrive and the mesh can
 * reorder frames sent close together: on 2026-10-15 a test plug answered chunks sent 150 ms apart with error
 * -103, the request's id and method intact and its config scrambled. A lost acknowledgement stalls the
 * request until rpcTimeout asks again.
 */
private void rpcWriteAcked() {
    Map pending = state.rpcPending as Map
    if (pending?.chunks == null) return
    if (pending.awaiting != true) {
        logDebug "RPC: an acknowledgement that no write is waiting for, ignored"
        return
    }
    int sent = (pending.sent ?: 0) as int
    pending.awaiting = false
    pending.sent = sent + 1
    pending.at = now()                                                          // progress: the write is alive
    state.rpcPending = pending
    if (sent < (pending.chunks as List).size()) runIn(RPC_GAP_SECONDS, "rpcNext")
    else runIn(2, "rpcPoll")
    runIn(RPC_TIMEOUT_SECONDS, "rpcTimeout")                                    // each acknowledgement restarts the clock
}

/** A frame of the request was turned down. Only the write that is waiting for its answer can be meant. */
private void rpcFrameRefused(String detail) {
    if ((state.rpcPending as Map)?.awaiting != true) {
        logDebug "RPC: a refusal that no write is waiting for, ignored: ${detail}"
        return
    }
    rpcRefused(detail)
}

/**
 * The plug said no. That settles only the try it answers: when an earlier try was sent whole and its answer was lost,
 * the plug may run the value since then.
 */
private void rpcRefused(String detail) {
    Map pending = state.rpcPending as Map
    // 1.7.0 did not record whether the first try went out whole: its repeat is treated as if it had
    boolean lostFirst = pending?.earlier || (pending != null && pending.earlier == null && pending.delivered && ((pending.attempt ?: 1) as int) > 1)
    if (lostFirst) rpcResult("unconfirmed", "the repeat was refused, ${detail}, but the plug may have applied the first try, whose answer is missing")
    else rpcResult("refused", detail)
}

/** Sends the next chunk. */
void rpcNext() {
    migrateState()
    Map pending = state.rpcPending as Map
    if (pending == null || pending.awaiting || !pending.started) return
    List<String> chunks = pending.chunks as List<String>
    int i = ((pending.sent ?: 0) as int) - 1
    if (i < 0 || i >= chunks.size()) return
    // Chunks go out one acknowledgement at a time, so each is checked again. A request stopped here leaves the plug
    // with part of it; the next TxCtl starts a new one.
    if (!mayGoOn(pending)) return
    pending.out = i + 1
    if (pending.out == chunks.size()) pending.delivered = true                  // the plug may run it from here on
    rpcWrite(pending, chunks[i])
}

/** Reads the reply length and the next reply chunk, a few times until the answer can be judged. */
void rpcPoll() {
    Map pending = state.rpcPending as Map
    if (pending == null) return
    int polls = ((pending.polls ?: 0) as int) + 1
    pending.polls = polls
    state.rpcPending = pending
    if (pending.acceptedPoll != null && polls > (pending.acceptedPoll as int) + 1) {
        judgeRpcReply()                                                         // the rest of the reply had its chance
        return
    }
    sendZigbee([rpcFrame("00", "0200"), "delay 300", rpcFrame("00", "0000")])
    if (polls < RPC_POLLS) runIn(3, "rpcPoll")
}

/**
 * No readable answer: these requests are idempotent (the same setting written twice), so ask once more,
 * under the same request id so that a late answer to the first try still counts, before calling it
 * unconfirmed. On 2026-10-15 one of five live writes needed exactly that.
 */
void rpcTimeout() {
    migrateState()
    Map pending = state.rpcPending as Map
    if (pending == null) return
    long left = (pending.at as Long) + RPC_TIMEOUT_SECONDS * 1000L - now()
    if (left > 1000L) {                                                        // a callback that was queued before the last progress
        runIn((int) ((left + 999L) / 1000L), "rpcTimeout")
        return
    }
    if (pending.awaiting) state.rpcBusyMs = now()                              // its acknowledgement can still arrive
    if (pending.acceptedPoll != null) {
        pending.acceptedPoll = -1
        state.rpcPending = pending
        judgeRpcReply()
        if (state.rpcPending == null) return
        pending = state.rpcPending as Map
    }
    int attempt = (pending.attempt ?: 1) as int
    int attempts = pending.key == "config" ? CONFIG_ID_LENGTHS.size() : RPC_ATTEMPTS
    if (attempt < attempts) {
        if (!mayGoOn(pending)) return
        logDebug "RPC ${pending.method}: no readable answer, asking once more"
        unschedule("rpcPoll")
        unschedule("rpcNext")
        sendRpc(pending.method as String, pending.params as Map, pending.key as String, pending.value, pending)
        return
    }
    String again = pending.key == "bluetooth" ? "run setBluetooth again" : (pending.key == "wifi" ? "run wifiOnOff again" : "run sendSettings to send it again")
    if (pending.delivered) rpcResult("unconfirmed", "no readable answer in ${attempts} tries; ${again}")
    else rpcStopped(pending, "the plug did not acknowledge the whole request in ${attempts} tries; ${again}")
}

/** A request that goes no further: what of it the plug can have decides what it is called. */
private void rpcStopped(Map pending, String reason) {
    if (pending.delivered) rpcResult("unconfirmed", "all of it was sent, the answer is missing, and it is not sent again: ${reason}")
    else if (pending.partial || ((pending.out ?: 0) as int) > 0) rpcResult("partially sent", reason)
    else rpcResult("not sent", reason)
}

private void rpcResult(String result, String detail) {
    Map pending = state.rpcPending as Map
    if (pending == null) return
    state.remove("rpcPending")
    unschedule("rpcStart")
    unschedule("rpcNext")
    unschedule("rpcPoll")
    unschedule("rpcTimeout")
    if (pending.key == "config") {                                              // a read: nothing was written, nothing to report
        if (result == "read") logDebug "reading the plug's settings: ${detail}"
        else logInfo "the plug's power-on state could not be read back and stays unverified (${verifiedAgo()})"
        return
    }
    settingsOutcome(pending.key as String, pending.value, result, detail)
}

private String rpcFrame(String command, String body) {
    return shellyFrame("0xFC01", command, body)
}

/** A manufacturer-specific ZCL frame to one of Shelly's clusters on endpoint 0xEF (profile 0xC001). */
private String shellyFrame(String cluster, String command, String body) {
    int seq = (((state.zclSeq ?: 0) as int) + 1) & 0xFF   // ZCL transaction number, not the RPC id
    state.zclSeq = seq
    String mfg = String.format("%02X%02X", MFG_SHELLY & 0xFF, (MFG_SHELLY >> 8) & 0xFF)
    return "he raw 0x${device.deviceNetworkId} 1 0xEF ${cluster} {04${mfg}${String.format('%02X', seq)}${command}${body}} {0xC001}".toString()
}

/** Shelly's clusters live on endpoint EF, all others on endpoint 01. An endpoint Hubitat leaves out is accepted. */
private boolean fromThisPlug(String cluster, Map descMap) {
    if (cluster in ["FC01", "FC02"]) return fromPlugServer(descMap)
    String endpoint = (descMap.sourceEndpoint ?: descMap.endpoint) as String
    if (endpoint == null || endpoint == "01") return true
    logDebug "ignored: ${cluster} from endpoint ${endpoint}, not the plug's 01"
    return false
}

/** Whether a frame says anything: at least one attribute record, or the content of an answer. A bare cluster command counts. */
private static boolean hasPayload(Map descMap) {
    String command = (descMap.command as String)?.toUpperCase()
    if (descMap.attrId != null) {
        if (command == "01" && descMap.status != null && descMap.status != "00") return true          // "unsupported" is an answer too
        return ([descMap] + ((descMap.additionalAttrs ?: []) as List)).any { Map a -> a.attrId != null && a.value }
    }
    List<String> data = (descMap.data ?: []) as List<String>
    if (descMap.isClusterSpecific == true) return true
    if (command == "01" || command == "0A") return !decodeAttributeRecords(data, command == "01").isEmpty()
    return !data.isEmpty()
}

/**
 * Only the plug's own answers on Shelly's clusters: its endpoint, profile and manufacturer, server to client. A field
 * Hubitat leaves out is accepted.
 */
private boolean fromPlugServer(Map descMap) {
    Map seen = [endpoint: descMap.sourceEndpoint ?: descMap.endpoint, profileId: descMap.profileId,
                manufacturerId: descMap.manufacturerId == "0000" && descMap.command == "0B" ? null : descMap.manufacturerId, direction: descMap.direction]
    Map expected = [endpoint: "EF", profileId: "C001", manufacturerId: "1490", direction: "01"]
    if (expected.any { k, v -> seen[k] != null && !(seen[k] as String).equalsIgnoreCase(v as String) }) {
        logDebug "Shelly cluster: a frame that is not an answer of the plug's, ignored: ${descMap}"
        return false
    }
    return true
}

/** FC01 frames: write and default responses to the request, read responses with the reply. */
private void parseRpc(Map descMap) {
    // Hubitat hands over no ZCL sequence number, so an acknowledgement cannot be matched to the write it answers.
    String command = (descMap.command as String)?.toUpperCase()
    List<String> d = (descMap.data ?: []) as List<String>
    if (command == "04") {
        if (d.size() == 1 && d[0] == "00") rpcWriteAcked()
        else if (d && d[0] != "00") rpcFrameRefused("the plug rejected the request frame: ${zclStatus(d[0])}")
        else logDebug "RPC: a write response that says nothing, ignored: ${d}"
        return
    }
    if (command == "0B") {
        if (d.size() >= 2 && d[1] != "00") {
            if (d[0] == "02") rpcFrameRefused("the plug answered ${zclStatus(d[1])}")       // to a write of ours
            else logDebug "RPC: command ${d[0]} answered ${zclStatus(d[1])}"              // a read; the next poll asks again
        }
        return
    }
    if (command != "01" && command != "0A") return
    decodeAttributeRecords(d, command == "01").each { Map r ->
        if (r.status != "00") {
            logDebug "RPC ${r.attrId}: ${zclStatus(r.status as String)}"
        } else if (r.attrId == "0002" && r.value) {
            long len = Long.parseLong(r.value as String, 16)
            logDebug "RPC reply length ${len}"
            Map pending = state.rpcPending as Map
            if (pending != null && len > 0 && ((pending.polls ?: 0) as int) > 0) {   // before the first poll it is an earlier reply's
                pending.replyLength = len
                state.rpcPending = pending
                judgeRpcReply()                                               // the text may have come first
            }
        } else if (r.attrId == "0000") {
            handleRpcChunk(hexToText(r.value as String))
        }
    }
}

/**
 * Collects reply chunks. They can arrive out of order (2026-10-15: the 30-byte tail of an 80-byte reply
 * reached the driver before its 50-byte opening), so the opening is kept apart from the rest.
 */
private void handleRpcChunk(String text) {
    Map pending = state.rpcPending as Map
    if (pending == null || !text) return
    if (((pending.polls ?: 0) as int) == 0) {
        logDebug "RPC chunk before this request's first poll (a late or repeated answer to an earlier one), ignored: ${text}"
        return
    }
    if (pending.key == "config") {
        readConfigChunk(text)
        return
    }
    if (text.startsWith('{"id":')) {
        pending.head = text
    } else {
        String tail = ((pending.tail ?: "") as String) + text
        pending.tail = tail.length() > 300 ? tail.substring(0, 300) : tail
    }
    state.rpcPending = pending
    if (!pending.head) logDebug "RPC reply tail before its opening: ${text}"
    judgeRpcReply()
}

/**
 * One chunk of the plug's switch settings. The value counts only if it stands in a chunk whole, never pieced together,
 * and only once the opening of the reply shows this try's own id; the two can arrive in either order.
 */
private void readConfigChunk(String text) {
    Map pending = state.rpcPending as Map
    def id = text =~ /^\{"id":("[^"]*"|\d+)[,}]/
    if (id.find()) {
        if (id.group(1).replace('"', '') != (pending.wireId as String)) {
            logDebug "RPC reply ${id.group(1)} is not ours (${pending.wireId})"
            pending.remove("value")                                             // whatever came before it was its own
            pending.ours = false
            state.rpcPending = pending
            return
        }
        pending.ours = true
    }
    def found = text =~ /"initial_state"\s*:\s*"(off|on|restore_last|match_input)"/
    if (found.find()) pending.value = found.group(1) == "restore_last" ? "previous" : found.group(1)
    state.rpcPending = pending
    if (!pending.ours || !pending.value) return
    String actual = pending.value as String
    rpcResult("read", "power-on state ${actual}")
    if (actual != "match_input") sendEvent(name: "powerOnState", value: actual)
    comparePowerOnState(actual)
}

/**
 * Judges what has arrived of the reply. The opening decides: the request id, then "error" or "result".
 * Hubitat hands over 46 of its 50 bytes, so with a one-digit request id it still ends on the r of result
 * or the e of error, right after src (a test plug's -103 arrived as ...","e), while with a two-digit id it ends
 * on the quote before them (2026-10-15, id 14) and says nothing. Then the plug's reply length tells with
 * the tail: a SetConfig success has exactly one length for this id and plug, anything else is an error.
 * A tail never decides on its own, and never against the opening: a read answered late carries the
 * previous reply's tail into this request (fourth review).
 */
private void judgeRpcReply() {
    Map pending = state.rpcPending as Map
    String head = pending?.head as String
    if (!head) return
    def id = head =~ /^\{"id":(\d+)[,}]/
    if (!id.find()) return
    if ((id.group(1) as Integer) != (pending.id as Integer)) {
        logDebug "RPC reply ${id.group(1)} is not ours (${pending.id})"
        pending.remove("head")
        pending.remove("tail")
        pending.remove("replyLength")                                           // its length is as stale as its text
        pending.remove("acceptedPoll")
        state.rpcPending = pending
        return
    }
    String tail = (pending.tail ?: "") as String
    boolean refused = head.contains('"error"') || (head =~ /"src":"[^"]*","e/).find()
    boolean accepted = head.contains('"result"') || (head =~ /"src":"[^"]*","r/).find()
    if (!refused && !accepted && !(head =~ /"src":"[^"]*","/).find()) {
        // Cut inside src (a longer device name than this plug's): no length can be worked out, so the text as a whole tells.
        refused = (head + tail).contains('"error"')
        accepted = (head + tail).contains('"result"')
    } else if (!refused && !accepted && pending.replyLength != null) {
        // Is the reported length exactly that of a success with the restart_required value the tail shows? An error
        // reply is longer, and a stale tail of an earlier reply must not confirm the request after it (2026-10-15
        // reviews: with a tolerance of one byte, the previous request's success passed for this one's). A tail
        // carries nothing else that ties it to a request, so this is the last resort for an opening cut before the
        // key; this plug's ids and src keep it from ever being needed.
        boolean successLength = lengthIs(head, tail.contains('"restart_required":true') ? "true" : "false", pending)
        if (tail.contains('restart_required') && successLength) accepted = true
        else if (tail.contains('"code":') && !successLength) refused = true
    }
    if (refused) {
        def code = (head + tail) =~ /"code":(-?\d+)/
        rpcRefused(code.find() ? "error ${code.group(1)}" : "error, its code cut off")
    } else if (accepted) {
        // The opening can arrive before the part that says whether a restart is needed: one more poll fetches it.
        // Only the plug's own word tells, in the text or by the exact length of one of the two answers.
        String text = head + tail
        boolean atOnce = text.contains('"restart_required":false') || lengthIs(head, "false", pending)
        boolean later = text.contains('"restart_required":true') || lengthIs(head, "true", pending)
        int polls = (pending.polls ?: 0) as int
        boolean said = text.contains('"restart_required":')                        // told by the length alone, the rest of the reply gets its chance too
        if ((atOnce == later || !said) && (pending.acceptedPoll == null || (pending.acceptedPoll as int) >= 0 && polls <= (pending.acceptedPoll as int) + 1)) {
            if (pending.acceptedPoll == null) {
                pending.acceptedPoll = polls
                state.rpcPending = pending
            }
            return
        }
        if (atOnce == later) rpcResult("unconfirmed", "the plug took it but ${atOnce ? 'gave conflicting answers on' : 'did not say'} whether it needs a restart, so it may not be in effect")
        else if (later) rpcResult("restart required", "the plug stored it and applies it after a restart; the driver never restarts it, unplug it when convenient")
        else rpcResult("accepted", null)
    } else {
        logDebug "RPC reply not judged yet: ${head}${tail}"
    }
}

/** Whether the reply length the plug reported is exactly that of a SetConfig success for this request id and plug. */
private static boolean lengthIs(String head, String restartRequired, Map pending) {
    Long len = pending.replyLength as Long
    def id = head =~ /^\{"id":(\d+)/
    def src = head =~ /"src":"([^"]*)"/
    if (len == null || !id.find() || !src.find()) return false
    int expected = '{"id":'.length() + id.group(1).length() + ',"src":"'.length() + src.group(1).length() + '","result":{"restart_required":'.length() + restartRequired.length() + '}}'.length()
    return len == expected
}

private static String le32(int n) {
    return String.format("%02X%02X%02X%02X", n & 0xFF, (n >> 8) & 0xFF, (n >> 16) & 0xFF, (n >> 24) & 0xFF)
}

private static String hexOf(byte[] bytes, int off, int n) {
    StringBuilder sb = new StringBuilder()
    for (int k = off; k < off + n; k++) sb.append(String.format("%02X", bytes[k] & 0xFF))
    return sb.toString()
}

/** Raw bytes as UTF-8 text; a cut-short reply ends in garbage, which must not hide its start. */
private static String hexToText(String hex) {
    String h = hex ?: ""
    byte[] b = new byte[h.length().intdiv(2)]
    for (int k = 0; k + 1 < h.length(); k += 2) b[k.intdiv(2)] = (byte) Integer.parseInt(h.substring(k, k + 2), 16)
    return new String(b, "UTF-8")
}

// --------------------------------------------------------------------------- Wi-Fi (cluster FC02)

/**
 * Gives the plug a Wi-Fi network through Shelly's Wi-Fi setup cluster, so it can fetch firmware updates
 * (from the Shelly app or the plug's own web page, once it has an address). The password goes to the
 * plug and nowhere else: no log line, event or state holds it. An empty password is an open network.
 * Each write waits for the plug to acknowledge the one before; Action 1 goes last. The relay is not touched.
 */
void setWifi(String network, String password = null) {
    migrateState()
    byte[] name = (network ?: "").getBytes("UTF-8")
    byte[] pass = (password ?: "").getBytes("UTF-8")
    dropStalePending()
    String blocker = setWifiBlocker(name, pass)
    if (blocker) {
        wifiOutcome(network, "not sent", blocker)
        return
    }
    // Action 0 reloads the plug's configuration into the attributes, right before they are edited. Then enable and SSID,
    // as Zigbee2MQTT writes them. Not DHCP: a test plug answered READ_ONLY (0x88) for 0x0003 on 2026-10-15, and the
    // plug uses DHCP unless given a static address.
    List<String> frames = [wifiWrite(attrLe(0x0002) + "20" + "00")]
    frames << wifiWrite(boolRecord(0x0004, true) + textRecord(0x0005, name))
    frames << wifiWrite(textRecord(0x0006, pass))                     // the password; an empty one clears what the plug holds
    frames << wifiWrite(attrLe(0x0002) + "20" + "01")                 // Action 1: apply
    supersedeVerification()
    WIFI_FRAMES.put(device.id as String, [dni: device.deviceNetworkId as String, at: now(), frames: new ArrayList<String>(frames)])
    // A write response names no attribute, so wait until no Wi-Fi write of ours (an
    // earlier setup) can still be answered, and count only acknowledgements earned after the first frame.
    Long busy = state.wifiBusyMs as Long
    long waitMs = busy == null ? 0L : Math.max(0L, busy + WIFI_QUIET_MS - now())
    int waitSeconds = waitMs == 0L ? 0 : ((int) ((waitMs + 999L) / 1000L)) + 1
    state.wifiPending = [network: network, at: now(), sent: 0]
    logInfo "sending Wi-Fi network ${network} to the plug${waitSeconds ? ' in ' + waitSeconds + ' s' : ''}"
    runIn(WIFI_TIMEOUT_SECONDS + waitSeconds, "wifiTimeout")
    if (waitSeconds) runIn(waitSeconds, "wifiStart") else wifiStart()
}

/** Why setWifi must send nothing, or null. */
private String setWifiBlocker(byte[] name, byte[] pass) {
    if (state.wifiPending != null) return "another Wi-Fi write is in progress; try again in a minute"
    if ((state.rpcPending as Map)?.key == "wifi") {                             // sent, or still being retried
        return "wifiOnOff is still in progress; try again in a minute"
    }
    if (name.length < 1 || name.length > 32) return "the network name must be 1 to 32 bytes"
    if (pass.length != 0 && (pass.length < 8 || pass.length > 63)) {
        return "a password has 8 to 63 characters; leave it empty for an open network"
    }
    return null
}

/** Sends the first frame of a staged setup. */
void wifiStart() {
    Map pending = state.wifiPending as Map
    if (pending == null || ((pending.sent ?: 0) as int) > 0) return
    wifiSendNext(pending)                              // nothing staged after a hub restart: wifiTimeout reports it
}

/** Sends the next staged frame; false when none is staged for the network id the device has now. */
private boolean wifiSendNext(Map pending) {
    String key = device.id as String
    Map staged = WIFI_FRAMES.get(key)
    List<String> rest = staged?.frames as List<String>
    if (!rest || staged.dni != (device.deviceNetworkId as String)) return false
    WIFI_FRAMES.put(key, [dni: staged.dni, at: now(), frames: new ArrayList<String>(rest.subList(1, rest.size()))])
    pending.sent = ((pending.sent ?: 0) as int) + 1
    pending.awaiting = true
    pending.at = now()                                                    // progress: dropStalePending counts from the latest frame
    state.wifiPending = pending
    state.wifiBusyMs = now()
    sendZigbee([rest[0]])
    runIn(WIFI_TIMEOUT_SECONDS, "wifiTimeout")                        // each frame gets its own time to be acknowledged
    return true
}

/**
 * The plug acknowledged one Wi-Fi write. An acknowledgement is empty, so it counts for the one frame that waits for
 * one and nothing else: the next frame goes after a pause, and after Action 1 the result is read back.
 */
private void wifiWriteAcked() {
    Map pending = state.wifiPending as Map
    if (pending == null) return
    if (pending.awaiting != true) {
        logDebug "a Wi-Fi write was acknowledged while none of this setup waits for it (an earlier write, or twice), ignored"
        return
    }
    Map staged = WIFI_FRAMES.get(device.id as String)
    if (staged == null) return                                        // the hub restarted mid-way; wifiTimeout reports it
    if (staged.dni != (device.deviceNetworkId as String)) {
        wifiFinish("unconfirmed", "the plug's network id changed; run setWifi again")
        return
    }
    pending.awaiting = false
    state.wifiPending = pending
    if (staged.frames) {
        runIn(WIFI_GAP_SECONDS, "wifiNext")
        return
    }
    wifiFinish("accepted", "checking the connection: wifiStatus and wifiIp show when it has joined")
    startWifiReads([network: pending.network, at: now()])
}

/** WIFI_GAP_SECONDS after an acknowledgement: the next frame of the setup. */
void wifiNext() {
    Map pending = state.wifiPending as Map
    if (pending == null || pending.awaiting == true) return
    if (!wifiSendNext(pending)) wifiFinish("unconfirmed", "the rest of the setup could not be sent; run setWifi again")
}

void wifiTimeout() {
    Map pending = state.wifiPending as Map
    if (pending == null) return
    long left = (pending.at as long) + WIFI_TIMEOUT_SECONDS * 1000L - now()
    if (left > 1000L) {                                                       // a callback queued before the last frame
        runIn((int) ((left + 999L) / 1000L), "wifiTimeout")
        return
    }
    wifiFinish("unconfirmed", "not every write was acknowledged in ${WIFI_TIMEOUT_SECONDS} s; run setWifi again")
}

/** After a Wi-Fi change: reads the state back, and judges it against target unless that is null. */
private void startWifiReads(Map target) {
    if (target != null) state.wifiTarget = target
    state.wifiReadsLeft = WIFI_READS
    runIn(10, "wifiRead")
}

/** Reads Status and IP, a few times after a Wi-Fi change, until it shows or the reads are used up. */
void wifiRead() {
    Map target = state.wifiTarget as Map
    int left = ((state.wifiReadsLeft ?: 0) as int) - 1
    if (left > 0) {
        state.wifiReadsLeft = left
        runIn(15, "wifiRead")
    } else {
        state.remove("wifiReadsLeft")
        if (target != null) runIn(15, "wifiVerifyEnd")
    }
    // Only what this poll answers counts.
    if (target != null) state.wifiTarget = target.findAll { it.key in ["network", "value", "at", "left"] }
    sendZigbee(wifiReads())
}

/**
 * Reads only, never a write: Status and IP, and the SSID while a setWifi is being verified (in its own frame, so
 * that a long name cannot cut off the others).
 */
private List<String> wifiReads() {
    List<String> cmds = [shellyFrame("0xFC02", "00", attrLe(0x0000) + attrLe(0x0001))]
    if ((state.wifiTarget as Map)?.network != null) cmds += ["delay 500", shellyFrame("0xFC02", "00", attrLe(0x0005))]
    return cmds
}

/**
 * Ends the check early when the last poll settles it. Only connectivity is ever claimed. 0x0005 is the network the
 * plug is set to, not the one it is on (Shelly lets it fall back to a second one), the password cannot be read, and
 * an address proves nothing: DHCP may hand out the same one again. WiFi.GetStatus over cluster FC01 would name the
 * network, but the hub loses 4 of every 50 bytes of a reply, so a name can come back cut, and a plug in testing
 * stopped answering FC01 while its Wi-Fi was on.
 */
private void checkWifiTarget() {
    Map target = state.wifiTarget as Map
    if (target == null) return
    boolean connected = target.status == "got ip" && target.ip != null
    String seen
    if (target.network != null) {
        // Until the plug was seen off the network, this may still be the connection from before the change.
        if (!connected || target.left != true || target.ssid != target.network) return
        seen = "connected, address ${target.ip} (network and password not verified)"
    } else if (target.value == "on") {
        if (!connected) return
        seen = "connected, address ${target.ip} (network not verified)"
    } else {
        if (target.status != "disconnected") return
        seen = "accepted, the station reports disconnected"
    }
    endVerification()
    state.remove("wifiReadsLeft")
    unschedule("wifiRead")
    wifiResult("Wi-Fi ${target.network ?: target.value}: ${seen}", true)
}

/** The reads are used up: say what the last one showed. */
void wifiVerifyEnd() {
    Map target = state.wifiTarget as Map
    if (target == null) return
    endVerification()
    String name = "Wi-Fi ${target.network ?: target.value}"
    boolean connected = target.status == "got ip" && target.ip != null
    if (connected && target.network != null && target.ssid == target.network) {
        // The plug may have reconnected between two reads, with the address it had: that is not a failure.
        wifiResult("${name}: connected, address ${target.ip} (no reconnect was seen; network and password not verified)", true)
        return
    }
    String seen = target.status == null ? "no answer from the plug" : "the plug answered status ${target.status}, address ${target.ip ?: 'none'}"
    if (connected && target.network != null) {
        seen += target.ssid == null ? ", and not which network it is set to" : ", and is set to network ${target.ssid}"
    }
    if (target.value == "on") seen += "; on uses the network and password saved on the plug, and if it has none, run setWifi"
    wifiResult("${name}: not verified (${seen})", false)
}

/** How a Wi-Fi change ended: one log line and lastSettingsWrite. */
private void wifiResult(String text, boolean good) {
    if (good) logInfo text else logWarn text
    sendEvent(name: "lastSettingsWrite", value: text)
}

/** A new Wi-Fi command goes out while the one before is still being checked: say how that one ended. */
private void supersedeVerification() {
    Map target = state.wifiTarget as Map
    endVerification()
    if (target != null) wifiResult("Wi-Fi ${target.network ?: target.value}: not verified (replaced by a newer Wi-Fi command)", false)
}

private void endVerification() {
    state.remove("wifiTarget")
    unschedule("wifiVerifyEnd")
}

private void wifiFinish(String result, String detail) {
    Map pending = (state.wifiPending ?: [:]) as Map
    state.remove("wifiPending")
    state.wifiBusyMs = now()
    unschedule("wifiTimeout")
    unschedule("wifiStart")
    unschedule("wifiNext")
    WIFI_FRAMES.remove(device.id as String)
    wifiOutcome(pending.network as String, result, detail)
}

private void wifiOutcome(String network, String result, String detail) {
    wifiResult("Wi-Fi${network ? ' ' + network : ''}: ${result}${detail ? ' (' + detail + ')' : ''}", result == "accepted")
}

/** FC02 frames: write responses to a setWifi, read responses with Status, IP and SSID. */
private void parseWifi(Map descMap) {
    String command = (descMap.command as String)?.toUpperCase()
    List<String> d = (descMap.data ?: []) as List<String>
    if (command == "04") {
        if (d == ["00"]) wifiWriteAcked()                              // success is this one byte, for all attributes together
        else if (!d || d[0] == "00") logDebug "FC02: malformed write response ${d}, ignored"
        else if (wifiAwaitsAnswer()) wifiFinish("refused", "attribute ${d.size() >= 3 ? d[2] + d[1] : '?'}: ${zclStatus(d[0])}")
        else logDebug "FC02: a refusal none of this setup waits for (${zclStatus(d[0])}), ignored"
        return
    }
    if (command == "0B") {
        if (d.size() >= 2 && d[1] != "00") {
            if (d[1] == "C3") state.wifiSupported = false
            if (d[0] == "02" && wifiAwaitsAnswer()) wifiFinish("refused", "the plug answered ${zclStatus(d[1])}")
            else logDebug "FC02: command ${d[0]} answered ${zclStatus(d[1])}"
        }
        return
    }
    if (command != "01" && command != "0A") return
    decodeAttributeRecords(d, command == "01").each { Map r ->
        if (r.status != "00") {
            if (r.status == "86" || r.status == "C3") state.wifiSupported = false
            logDebug "FC02/${r.attrId}: ${zclStatus(r.status as String)}"
            return
        }
        if (r.value == null) return                                   // a type this driver does not decode
        state.wifiSupported = true
        String text = hexToText(r.value as String)
        Map target = state.wifiTarget as Map
        if (r.partial) {
            logDebug "FC02/${r.attrId}: cut short, ignored"           // half a status, an address or a name says nothing
        } else if (r.attrId == "0000") {
            if (!text) return                                         // an empty status is no status
            publishWifi("wifiStatus", "Wi-Fi status", text)
            if (target != null) {
                Map next = target + [status: text]
                if (text != "got ip") next.remove("ip")                       // an address read before this no longer counts
                if (text in ["disconnected", "connecting"]) next.left = true
                state.wifiTarget = next
            }
        } else if (r.attrId == "0001") {
            boolean known = text && text != "0.0.0.0"                     // a test plug reported 0.0.0.0 while connecting
            String v = known ? text : "none"
            publishWifi("wifiIp", "Wi-Fi address", v)
            if (target != null) {
                Map next = target.findAll { it.key != "ip" }
                if (known && text ==~ /\d+(\.\d+){3}/ && target.status in [null, "got ip"]) next.ip = v
                state.wifiTarget = next
            }
        } else if (r.attrId == "0005") {
            String v = text ?: "none"
            publishWifi("wifiNetwork", "Wi-Fi network", v)
            if (target != null) state.wifiTarget = target + [ssid: v]
        }
    }
    checkWifiTarget()
}

private void publishWifi(String attribute, String label, String value) {
    if (device.currentValue(attribute) != value) logInfo "${label}: ${value}"
    sendEvent(name: attribute, value: value)
}

/** A setup has a frame out that is not answered yet: only then is a Wi-Fi write response, good or bad, about it. */
private boolean wifiAwaitsAnswer() { return (state.wifiPending as Map)?.awaiting == true }

private String wifiWrite(String records) {
    return shellyFrame("0xFC02", "02", records)
}

private static String attrLe(int id) {
    return String.format("%02X%02X", id & 0xFF, (id >> 8) & 0xFF)
}

private static String boolRecord(int id, boolean v) {
    return attrLe(id) + "10" + (v ? "01" : "00")
}

private static String textRecord(int id, byte[] b) {
    return attrLe(id) + "42" + String.format("%02X", b.length) + hexOf(b, 0, b.length)
}

// --------------------------------------------------------------------------- parse

def parse(String description) {
    migrateState()
    Map descMap = zigbee.parseDescriptionAsMap(description)
    logDebug "parse: ${description} -> ${descMap}"
    if (!descMap) return null
    if (descMap.profileId == "0000") {                  // network housekeeping: the radio answers it, not the application
        logDebug "ZDO ${descMap.clusterId} ${descMap.data}"
        return null
    }
    if ((descMap.cluster ?: descMap.clusterId) == null || (descMap.command == null && (descMap.attrId == null || descMap.value == null))) {
        logDebug "ignored: neither an attribute nor a command"
        return null
    }
    String cluster = ((descMap.cluster ?: descMap.clusterId) as String).toUpperCase()
    if (!fromThisPlug(cluster, descMap)) return null
    if (!hasPayload(descMap)) {
        logDebug "ignored: a frame without content"
        return null
    }
    noteAnswer()
    if (cluster == "FC01") {
        parseRpc(descMap)
        return null
    }
    if (cluster == "FC02") {
        parseWifi(descMap)
        return null
    }
    if (descMap.attrId != null) {
        // A report or read response; the plug bundles attributes, so take every one of them.
        boolean report = (descMap.command as String)?.toUpperCase() == "0A"
        takeAttribute(cluster, descMap, report)
        descMap.additionalAttrs?.each { Map a -> takeAttribute(cluster, a, report) }
    } else if (descMap.command != null) {
        parseCatchall(cluster, descMap)
    }
    return null
}

/** One attribute of a report or a read response; a report whose value was usable proves that its reporting works. */
private void takeAttribute(String cluster, Map a, boolean report) {
    boolean usable = handleAttribute(cluster, a.attrId as String, a.encoding as String, a.value as String)
    if (usable && report && cluster in REPORT_CLUSTERS) noteReport(cluster, a.attrId as String)
}

/** Takes one attribute value. False when it was not usable: unknown to this driver, malformed or an "invalid" marker. */
private boolean handleAttribute(String cluster, String attrId, String encoding, String value) {
    String attr = attrId?.toUpperCase()
    if (attr == null || !value) return false
    switch ("${cluster}/${attr}".toString()) {
        case "0006/0000": return handleSwitch(value)
        case "0000/4000": return handleSoftwareBuild(value, encoding)
        case "0B04/0510": return handlePowerFactor(value, encoding)
        case "0006/4003": return handlePowerOnState(value)
        case "0003/0000":
            logInfo "identify: ${decodeRaw(value, encoding, 'uint16') ?: 0} s left"
            return true
        case "0702/0300":
            if (value.toUpperCase() != "00") logWarn "the plug counts energy in unit ${value}, not kWh; energy readings may be off"
            return true
    }
    if (cluster == "FC21") return handleLightLevel(attr, value, encoding)
    Map hit = lookupAttribute(cluster, attr)
    if (hit == null) {
        logDebug "ignored ${cluster}/${attr} = ${value}"
        return false
    }
    if (hit.role == "value") return handleMeasurement(hit.q as String, value, encoding)
    handleScale(hit.q as String, hit.role as String, value)
    return true
}

private boolean handleSwitch(String hex) {
    String value = ["00": "off", "01": "on"][hex?.toUpperCase()]
    if (value == null) {
        logDebug "switch: ${hex} is not an on/off value, ignored"
        return false
    }
    String type = "physical"
    boolean late = false                                     // the answer to a command of ours, past the echo window
    List before = ((state.pendingBefore ?: []) as List).findAll { now() - (it.at as Long) <= COMMAND_ECHO_MS }
    int answered = before.findIndexOf { it.value == value }
    Map pending = state.pendingSwitch as Map
    if (answered >= 0) {                                     // the echo of a command since reversed
        type = "digital"
        before = before.drop(answered + 1)
    } else if (pending != null) {
        long age = now() - (pending.at as Long)
        if (pending.value == value && age <= LATE_ECHO_MS) {
            late = age > COMMAND_ECHO_MS
            if (!late) type = "digital"
            state.remove("pendingSwitch")
            before = []
        } else if (age > COMMAND_ECHO_MS) {
            state.remove("pendingSwitch")
        }
    }
    if (before) state.pendingBefore = before
    else state.remove("pendingBefore")
    boolean changed = device.currentValue("switch") != value
    String text = "${device.displayName} was turned ${value} [${type}]"
    if (changed) logInfo text
    if (changed && value == "on") {
        state.onAtMs = now()
        state.onType = late ? "digital" : type
        state.peakWatts = 0
        markTimerStart()
    }
    if (changed && value == "off" && type == "physical") {
        if (late) logInfo "this off arrived late: taken as the late answer to the off command, not counted as a trip"
        else checkTrip()
    }
    if (changed && value == "off") state.offAtMs = now()     // readings from before this say nothing about the next cycle
    sendEvent(name: "switch", value: value, type: type, descriptionText: text)
    return true
}

/**
 * An off the driver did not send, seconds after an on or under a load near the limit, is taken for the plug's own
 * protection; nothing in the report says why it went off, and a press on the button looks the same. A test plug did
 * this after every on for hours on 2026-10-13 with a ~2 kW load on its 1800 W rating; a rule watching tripCount can
 * stop re-sending on. A quick off counts only after an on the hub sent, or once some power was seen: three button
 * presses on 2026-10-15 (on, off, on within 1.4 s, nothing plugged in) are not a trip. When the auto-off timer was
 * due as well, only the load, current or voltage counts, and the text says that it may have been the timer.
 */
private void checkTrip() {
    boolean timer = timerDue()
    Long onAt = state.onAtMs as Long
    BigDecimal peak = toDecimal(state.peakWatts)
    BigDecimal limit = acceptedPowerLimit()
    boolean quick = !timer && onAt != null && now() - onAt <= TRIP_WINDOW_MS && (state.onType == "digital" || peak > 0)
    BigDecimal load = recentLoad("power")
    boolean heavy = load >= limit * TRIP_LOAD_SHARE
    String text = null
    if (quick || heavy) {
        BigDecimal shown = quick ? peak : load
        String when = quick ? "${Math.round((now() - onAt) / 1000.0)} s after it was switched on" : "under load"
        text = "switched itself off ${when}, at up to ${shown.setScale(0, BigDecimal.ROUND_HALF_UP)} W (limit ${limit} W${limitNote("power_limit", limit, PLUG_MAX_WATTS)}): likely its overcurrent or overpower protection"
    } else {
        text = ampsTrip() ?: voltsTrip()
    }
    if (text == null) {
        if (timer) logInfo "switched itself off by its auto-off timer (${toDecimal(state.timerSeconds).intValue()} s after it was switched on)"
        return
    }
    if (timer) text += "; the auto-off timer was also due, so it may have been that"
    int count = toDecimal(device.currentValue("tripCount")).intValue() + 1
    logWarn "${text}"
    sendEvent(name: "tripCount", value: count, descriptionText: "${device.displayName} ${text}")
    sendEvent(name: "lastTrip", value: text, isStateChange: true)
}

/**
 * The plug restarts its auto-off timer on every switch-on, a repeated on included, so the timer is judged from the
 * latest on the driver knows of (its own command, or a changed on report) and the delay in force at that moment:
 * a delay accepted later did not start then.
 */
private void markTimerStart() {
    state.timerFromMs = now()
    state.timerSeconds = toDecimal(confirmedSetting("auto_off")).intValue()
}

/**
 * Whether the plug's auto-off timer was due at this off: the delay recorded at the latest switch-on has run out,
 * within the grace before it and the trip window after it. Outside that window the timer had fired already or was
 * not running, or something else cut the load early.
 */
private boolean timerDue() {
    Long from = state.timerFromMs as Long
    int delay = toDecimal(state.timerSeconds).intValue()
    if (from == null || delay <= 0) return false
    long ran = now() - from
    return ran >= delay * 1000L - AUTO_OFF_GRACE_MS && ran <= delay * 1000L + TRIP_WINDOW_MS
}

/** A trip against the current limit the plug confirmed (or its 15 A), judged on the recent current like the load in watts; null if none. */
private String ampsTrip() {
    BigDecimal amps = recentLoad("current")
    BigDecimal limit = acceptedCurrentLimit()
    if (amps < limit * TRIP_LOAD_SHARE) return null
    return "switched itself off under load, at up to ${amps.setScale(1, BigDecimal.ROUND_HALF_UP)} A (limit ${limit} A${limitNote("current_limit", limit, PLUG_MAX_AMPS)}): likely its overcurrent protection"
}

/** A trip against the voltage limit the plug confirmed, from a mains reading of the current reporting period; null if none, or no limit. */
private String voltsTrip() {
    BigDecimal limit = acceptedVoltageLimit()
    Long lastMs = state.lastVoltsMs as Long
    if (limit == null || lastMs == null || now() - lastMs > readingFreshMs("voltage")) return null
    BigDecimal volts = toDecimal(state.lastVolts)
    if (volts < limit * TRIP_VOLTS_SHARE) return null
    return "switched itself off at ${volts.setScale(1, BigDecimal.ROUND_HALF_UP)} V on the mains (limit ${limit} V${limitNote("voltage_limit", limit, null)}): likely its overvoltage protection"
}

/**
 * The load (watts for "power", amps for "current") the plug carried into the off, from its readings of that quantity
 * since it was switched on (newest first; an earlier cycle's load is not this one's). A protection trip reports the cut, 0 W once or more, moments
 * before the off: within the grace time a reading that drops to under half the load before it is that cut, so the
 * load before it stands. An older reading stands as it is: a load that fell to 50 W minutes ago is judged at
 * 50 W, whatever it drew before. The plug reports power on a change, so a steady load reports once per cycle,
 * and that one report can be parsed before the on report it came with, or the on report can be lost and the on
 * stamped later: the newest reading of the current reporting period taken before the on starts the cycle off,
 * as long as the on itself is that recent (the review of 1.4.5). A reading older than a reporting period is no
 * evidence on its own; it is when a newer one within the grace time shows that it held until then.
 */
private BigDecimal recentLoad(String q) {
    Map keys = READING_KEYS[q] as Map
    List readings = (state[keys.history as String] ?: []) as List
    def lastValue = state[keys.value as String]
    // 1.4.3 kept one power reading, 1.5.0 one current reading
    if (!readings && lastValue != null) readings = [[lastValue, state[keys.ms as String] ?: 0L]]
    Long onAt = state.onAtMs as Long
    long graceFrom = now() - TRIP_DROP_GRACE_MS
    long fresh = now() - readingFreshMs(q)
    BigDecimal load = null
    boolean changedJustNow = readings && ((readings[0] as List)[1] as Long) >= graceFrom
    if (onAt != null && onAt >= fresh) {
        long since = Math.max(fresh, (state.offAtMs ?: 0L) as long)
        List before = readings.find { (it[1] as Long) < onAt && (it[1] as Long) >= since } as List
        if (before != null) load = toDecimal(before[0])
    }
    for (int k = readings.size() - 1; k >= 0; k--) {                           // oldest first
        List r = readings[k] as List
        BigDecimal w = toDecimal(r[0])
        if (onAt != null && (r[1] as Long) < onAt) continue
        if (!changedJustNow && (r[1] as Long) < fresh) continue
        if (load == null || (r[1] as Long) < graceFrom || w >= load * TRIP_PEAK_DECAY) load = w
    }
    return load ?: 0
}

private boolean handleMeasurement(String q, String hex, String encoding) {
    Map d = QUANTITIES[q] as Map
    Long raw = decodeRaw(hex, encoding, d.type as String)
    if (raw == null) {
        logDebug "${d.event}: no valid reading (${hex})"
        return false
    }
    Map sc = scaleOf(q)
    BigDecimal exact = new BigDecimal(raw).multiply(new BigDecimal(sc.mult as Long))
                                          .divide(new BigDecimal(sc.div as Long), 6, BigDecimal.ROUND_HALF_UP)
    BigDecimal plain = exact.setScale(d.decimals as Integer, BigDecimal.ROUND_HALF_UP)
    BigDecimal value = adjust(q, exact).setScale(d.decimals as Integer, BigDecimal.ROUND_HALF_UP)
    String text = "${device.displayName} ${d.event} is ${value} ${d.unit}"
    if (device.currentValue(d.event as String)?.toString() != value.toString()) logInfo text
    Map keys = READING_KEYS[q] as Map
    if (keys) {
        // The plug's own value, before any adjustment: its protection, the trips and the limit guards go by these.
        state.readingMax = ((state.readingMax ?: [:]) as Map) + [(q): reportMaxSecondsSetting()]
        state[keys.value as String] = plain
        state[keys.ms as String] = now()
        if (keys.history) {
            String history = keys.history as String
            state[history] = [[plain, now()]] + ((state[history] ?: []) as List).take(WATTS_HISTORY - 1)
        }
    }
    if (q == "power" && device.currentValue("switch") == "on" && plain > toDecimal(state.peakWatts)) state.peakWatts = plain
    sendEvent(name: d.event, value: value, unit: d.unit, descriptionText: text)
    return true
}

private void handleScale(String q, String role, String hex) {
    Long v = decodeRaw(hex, null, "uint24")
    String what = "${QUANTITIES[q].event} ${role == 'mult' ? 'multiplier' : 'divisor'}"
    if (v == null || v <= 0) {
        logWarn "the plug reported ${what} as ${hex}; ignoring it"
        return
    }
    Map before = scaleOf(q)
    Map scale = (state.scale ?: [:]) as Map
    scale[q] = ((scale[q] ?: [:]) as Map) + [(role): v]
    state.scale = scale
    logDebug "${what} = ${v}"
    Map sc = scaleOf(q)
    if (sc != before) dropReadings(q)                                // computed with other units
    if (sc.source != "plug" || sc == before) return
    logInfo "${QUANTITIES[q].event} units from the plug: x${sc.mult}/${sc.div}"
    Map applied = state.reportingChange as Map
    if (applied?.get(q) != null) {
        Map d = QUANTITIES[q] as Map
        BigDecimal change = q == "power" ? powerChangeSetting() : (d.change as BigDecimal)
        if (rawChange(change, sc, d.type as String) != (applied[q] as Integer)) runIn(3, "applyReporting")
    }
}

/** Forgets the stored readings of one quantity and their history. */
private void dropReadings(String q) {
    (READING_KEYS[q] as Map)?.values()?.each { state.remove(it as String) }
    state.readingMax = ((state.readingMax ?: [:]) as Map).findAll { it.key != q }
}

private boolean handleSoftwareBuild(String value, String encoding) {
    String build = decodeCharString(value, encoding)
    if (!build) return false
    if (device.getDataValue("softwareBuild") != build) device.updateDataValue("softwareBuild", build)
    // The hub keeps firmwareMT (manufacturer-image-version) from the plug's OTA queries; together with
    // the software build it names the firmware. one plug kept softwareBuild 02000021 from pairing while
    // firmwareMT had moved on to 020001FF (2026-10-12).
    String firmware = [build, device.getDataValue("firmwareMT")].findAll { it }.join(" ")
    String previous = state.firmware as String
    state.firmware = firmware
    if (previous != null && previous != firmware) {
        List was = previous.tokenize(" ")
        List parts = []
        if (was[0] != build) parts << "build"
        if (was[1] != device.getDataValue("firmwareMT")) parts << "ota"
        Long lastChange = state.firmwareChangedMs as Long
        List counted = (state.firmwareParts ?: []) as List
        // One update shows twice: the plug's build string, then the hub's OTA version. A label that has moved
        // already and moves again is a second update.
        if (lastChange != null && now() - lastChange < FIRMWARE_SETTLE_MS && !parts.any { counted.contains(it) }) {
            state.firmwareParts = counted + parts
            logDebug "firmware label ${previous} -> ${firmware}; the units were re-read ${Math.round((now() - lastChange) / 1000.0)} s ago"
            return true
        }
        state.firmwareChangedMs = now()
        state.firmwareParts = parts
        logWarn "firmware changed from ${previous} to ${firmware}; reading the plug's units again"
        state.remove("scale")
        state.remove("fallbackWarned")
        READING_KEYS.keySet().each { dropReadings(it as String) }
        ["startUpOnOff", "startUpWritable", "powerFactorSupported", "lightLevelSupported", "wifiSupported"].each { state.remove(it) }
        sendZigbee(scaleReads() + optionalReads())                   // new firmware may offer what the old one refused
        runIn(3, "wifiRead")
        runIn(8, "applyReporting")
    }
    return true
}

/** Catchall frames: configure-reporting answers, default responses, and attribute frames Hubitat did not decode. */
private void parseCatchall(String cluster, Map descMap) {
    List<String> data = (descMap.data ?: []) as List<String>
    String command = (descMap.command as String)?.toUpperCase()
    switch (command) {
        case "07":   // Configure Reporting Response
            if (data == ["00"]) {
                logDebug "reporting accepted for cluster ${cluster}"
                return
            }
            for (int i = 0; i + 3 < data.size(); i += 4) {
                if (data[i] == "00") continue
                logWarn "the plug refused reporting for ${cluster}/${data[i + 3]}${data[i + 2]} (${zclStatus(data[i])})"
            }
            return
        case "04":   // Write Attributes Response: only the power-on state is ever written here
            if (cluster == "0006" && data != ["00"]) {
                for (int i = 0; i + 2 < data.size(); i += 3) {
                    if (data[i] != "00" && (data[i + 2] + data[i + 1]).toUpperCase() == "4003") startUpRefused("0006/4003 write: ${zclStatus(data[i])}")
                }
            }
            return
        case "0B":   // Default Response
            if (data.size() >= 2 && data[1] != "00") {
                if (cluster == "0006" && data[0] == "02" && state.startUpPending != null) {   // a refusal of the power-on write
                    startUpRefused("0006/4003 write: ${zclStatus(data[1])}")
                    return
                }
                String text = "the plug answered command ${data[0]} on cluster ${cluster} with ${zclStatus(data[1])}"
                if (cluster == "FC21") state.lightLevelSupported = false
                if (cluster in OPTIONAL_CLUSTERS) logInfo text else logWarn "${text}"
            }
            return
        case "01":   // Read Attributes Response
        case "0A":   // Report Attributes
            decodeAttributeRecords(data, command == "01").each { Map r ->
                if (r.status != "00") {
                    String flag = OPTIONAL_ATTRIBUTES["${cluster}/${r.attrId}".toString()]
                    if (cluster in OPTIONAL_CLUSTERS || flag) {
                        if (flag) state[flag] = false
                        logInfo "the plug does not offer ${cluster}/${r.attrId} (${zclStatus(r.status as String)})"
                    } else {
                        logDebug "${cluster}/${r.attrId}: ${zclStatus(r.status as String)}"
                    }
                } else if (r.value == null) {
                    logDebug "${cluster}/${r.attrId} has type 0x${r.encoding}, which this driver does not decode; the rest of the frame is skipped"
                } else {
                    takeAttribute(cluster, r, command == "0A")
                }
            }
            return
        default:
            logDebug "ignored catchall ${cluster} command ${command} ${data}"
    }
}

// --------------------------------------------------------------------------- helpers

/**
 * A valid application message from the plug. Only this stamps lastRxMs and marks the plug online: a ZDO or
 * malformed frame says nothing about an application that may no longer answer.
 */
private void noteAnswer() {
    Long last = state.lastRxMs as Long
    Long asked = state.healthPingMs as Long
    // Past the throttle when someone waits for this answer.
    boolean awaited = state.awaitingAnswer == true || (asked != null && (last == null || last < asked))
    state.remove("awaitingAnswer")
    if (awaited || last == null || now() - last >= RX_STAMP_EVERY_MS) state.lastRxMs = now()
    if (device.currentValue("healthStatus") == "offline") state.remove("readingMax")   // readings from before the outage prove nothing now
    if (device.currentValue("healthStatus") != "online") {
        sendEvent(name: "healthStatus", value: "online", descriptionText: "${device.displayName} is online")
    }
    if (state.setupMissed == true) {
        state.remove("setupMissed")
        runIn(3, "resumeSetup")
    }
    if (state.settingsHeld == true) {
        // A held protection limit needs a reading taken now: after a long silence the last ones are too old.
        sendZigbee(zigbee.readAttribute(0x0B04, [0x0505, 0x0508, 0x050B]))
        state.remove("settingsHeld")
        scheduleSettings(30)
    }
}

/** The plug reported on its own, unlike an answer to a read: the reporting of these attributes works. */
private void noteReport(String cluster, String attrId) {
    Map seen = (state.reportMs ?: [:]) as Map
    String key = "${cluster}/${attrId.toUpperCase()}".toString()
    Long last = seen[key] as Long
    if (last != null && now() - last < RX_STAMP_EVERY_MS) return
    seen[key] = now()
    state.reportMs = seen
}

private void scheduleHousekeeping() {
    unschedule("healthCheck")
    runEvery15Minutes("healthCheck")
    sendEvent(name: "checkInterval", value: healthTimeoutSeconds(), unit: "s")
    if (logEnable) runIn(1800, "logsOff")
}

/** Removes what the 1PM Gen 4 driver left behind; its calibration percentages would now be wrong. */
private void migrateFromOtherDrivers() {
    LEGACY_SETTINGS.each { String name ->
        def v = settings?.get(name)
        if (v == null) return
        if (name != "reportingInterval" && toDecimal(v) != 0) {
            logWarn "removed ${name} = ${v} left by the previous driver. This driver reads the plug's own units, so that correction would now be wrong. Use the adjustment settings if one is still needed."
        }
        device.removeSetting(name)
    }
    LEGACY_ATTRIBUTES.each { String name ->
        try {
            device.deleteCurrentState(name)
        } catch (Exception ignored) {
            // nothing stored under that name
        }
    }
    LEGACY_STATE.each { String key -> state.remove(key) }
}

/** Features not every firmware has: the standard power-on state and Shelly's light-level cluster. */
private List<String> optionalReads() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0006, 0x4003)                                          // StartUpOnOff
    cmds += zigbee.readAttribute(0x0B04, 0x0510)                                          // PowerFactor
    cmds += zigbee.readAttribute(0xFC21, [0x0000, 0x0001, 0x0002], [mfgCode: MFG_SHELLY])  // listed since fw 2.0.1
    return cmds                                                                           // Wi-Fi: wifiRead, scheduled by the caller
}

private boolean handlePowerOnState(String hex) {
    String v = POWER_ON_STATES[hex?.toUpperCase()]
    if (v == null) {
        logDebug "power-on state ${hex}"
        return false
    }
    state.startUpOnOff = true
    if (device.currentValue("powerOnState") != v) logInfo "power-on state is ${v}"
    sendEvent(name: "powerOnState", value: v)
    Map pending = state.startUpPending as Map
    if (pending == null) {
        if (state.startUpWritable != false) comparePowerOnState(v)
        return true
    }
    if (pending.value == v) {
        state.remove("startUpPending")
        unschedule("startUpTimeout")
        settingsOutcome("initial_state", v, "accepted", null)
    } else {
        startUpRefused("0006/4003 still reads ${v}")
    }
    return true
}

/** An optional attribute answered. If that is new and the reporting setup has already run, it runs again. */
private void markSupported(String flag) {
    if (state[flag] != true && state.reportingChange != null) runIn(3, "applyReporting")
    state[flag] = true
}

/** 0B04/0x0510 PowerFactor: int8, -100 to 100, shown as -1.00 to 1.00. */
private boolean handlePowerFactor(String hex, String encoding) {
    Long raw = decodeRaw(hex, encoding ?: "28", "int8")
    if (raw == null || raw < -100 || raw > 100) return false
    markSupported("powerFactorSupported")
    BigDecimal pf = new BigDecimal(raw).divide(new BigDecimal(100), 2, BigDecimal.ROUND_HALF_UP)
    if (device.currentValue("powerFactor")?.toString() != pf.toString()) logInfo "power factor is ${pf}"
    sendEvent(name: "powerFactor", value: pf)
    return true
}

private boolean handleLightLevel(String attr, String hex, String encoding) {
    Long raw = decodeRaw(hex, encoding, "uint24")
    if (raw == null) return false
    if (attr == "0000") {
        markSupported("lightLevelSupported")
        String v = LIGHT_LEVELS[raw as Integer]
        if (v == null) return true
        if (device.currentValue("lightLevel") != v) logInfo "light level is ${v}"
        sendEvent(name: "lightLevel", value: v)
    } else {
        logInfo "light level ${attr == '0001' ? 'dark' : 'bright'} threshold: ${raw} lx"
    }
    return true
}

private List<String> scaleReads() {
    state.scaleAskedMs = now()
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0B04, [0x0600, 0x0601, 0x0602, 0x0603, 0x0604, 0x0605])
    cmds += zigbee.readAttribute(0x0B04, [0x0400, 0x0401])
    cmds += zigbee.readAttribute(0x0702, [0x0300, 0x0301, 0x0302])
    return cmds
}

/** Units were asked for within the last 5 minutes, so a missing answer means the plug has none. */
private boolean scaleAskedRecently() {
    Long asked = state.scaleAskedMs as Long
    return asked != null && now() - asked < 300000L
}

private boolean scaleComplete() {
    return QUANTITIES.keySet().every { String q -> scaleOf(q).source == "plug" }
}

/** The multiplier and divisor in use for a quantity: the plug's, or the 020000FF fallback. */
private Map scaleOf(String q) {
    Map s = ((state.scale ?: [:]) as Map)[q] as Map
    Long m = s?.mult as Long
    Long d = s?.div as Long
    if (m != null && d != null && m > 0 && d > 0) return [mult: m, div: d, source: "plug"]
    return [mult: 1L, div: (QUANTITIES[q] as Map).fallbackDiv as Long, source: "default"]
}

private void warnFallback(String q) {
    List warned = (state.fallbackWarned ?: []) as List
    if (warned.contains(q)) return
    Map d = QUANTITIES[q] as Map
    logWarn "the plug has not reported its ${d.event} units (${String.format('%04X', d.cluster)}/${String.format('%04X', d.multAttr)}, ${String.format('%04X', d.divAttr)}); using x1/${d.fallbackDiv}, measured on firmware 020000FF. If ${d.event} looks 10 or 100 times off, run Configure again or set an adjustment."
    state.fallbackWarned = warned + [q]
}

/** The user's display adjustment: a percentage, or an offset for the frequency. Energy has none. */
private BigDecimal adjust(String q, BigDecimal value) {
    if (q == "frequency") return value + toDecimal(settings?.frequencyOffsetHz)
    BigDecimal pct = toDecimal([power: settings?.powerAdjustPct, voltage: settings?.voltageAdjustPct, current: settings?.currentAdjustPct][q])
    return pct == 0 ? value : value * (1 + pct / 100)
}

private static BigDecimal toDecimal(def v) {
    if (v == null) return 0
    try {
        return new BigDecimal(v.toString().trim())
    } catch (NumberFormatException ignored) {
        return 0
    }
}

private Integer reportMaxSecondsSetting() {
    BigDecimal v = toDecimal(settings?.reportMaxSeconds) ?: DEFAULT_REPORT_MAX
    return Math.max(60, Math.min(3600, v.intValue()))
}

private BigDecimal powerChangeSetting() {
    BigDecimal v = toDecimal(settings?.powerChangeWatts)
    return v > 0 ? v : 5
}

private Integer healthTimeoutSeconds() {
    return reportMaxSecondsSetting() * 3 + 60
}

/**
 * The plug reports each quantity at least once per longest interval; a reading older than that says nothing about now.
 * The interval in force when the reading came in caps it, so that a longer interval cannot make an old reading count again.
 */
private long readingFreshMs(String q) {
    int captured = (((state.readingMax ?: [:]) as Map)[q] ?: DEFAULT_REPORT_MAX) as int
    return Math.min(captured, reportMaxSecondsSetting()) * 1000L + 60000L
}

/** A reporting threshold in the plug's raw units: at least 1, at most what the attribute type holds. */
private static Integer rawChange(BigDecimal change, Map sc, String type) {
    BigDecimal raw = change * (sc.div as Long) / (sc.mult as Long)
    long r = Math.max(1L, raw.setScale(0, BigDecimal.ROUND_HALF_UP).longValue())
    long cap = type == "int16" ? 0x7FFFL : (type == "uint16" ? 0xFFFFL : 0x7FFFFFFFL)
    return Math.min(r, cap) as Integer
}

private static Integer dataTypeOf(String type) {
    switch (type) {
        case "int16":  return DataType.INT16
        case "uint48": return DataType.UINT48
        default:       return DataType.UINT16
    }
}

/** [q: quantity, role: value|mult|div] for a cluster/attribute pair, or null. */
private static Map lookupAttribute(String cluster, String attr) {
    for (e in QUANTITIES) {
        Map d = e.value as Map
        if (String.format("%04X", d.cluster) != cluster) continue
        if (String.format("%04X", d.attr) == attr) return [q: e.key, role: "value"]
        if (String.format("%04X", d.multAttr) == attr) return [q: e.key, role: "mult"]
        if (String.format("%04X", d.divAttr) == attr) return [q: e.key, role: "div"]
    }
    return null
}

/**
 * A raw attribute value from its big-endian hex string. Signed when the ZCL encoding says so (0x28 to
 * 0x2F), or, without an encoding, when the quantity's type is signed. Null for the ZCL "invalid" value
 * (all ones unsigned, the minimum signed) and for anything that is not hex.
 */
private static Long decodeRaw(String hex, String encoding, String type) {
    if (hex == null) return null
    String h = hex.trim().toUpperCase()
    if (!(h ==~ /[0-9A-F]{1,15}/)) return null
    Integer enc = null
    try {
        enc = encoding ? Integer.parseInt(encoding, 16) : null
    } catch (NumberFormatException ignored) {
        enc = null
    }
    boolean signed = enc != null ? (enc >= 0x28 && enc <= 0x2F) : type.startsWith("int")
    int bits = h.length() * 4
    if (enc != null && enc >= 0x20 && enc <= 0x2F) bits = Math.max(bits, zclTypeSize(enc) * 8)    // uint and int types
    long v = Long.parseLong(h, 16)
    if (signed) {
        long sign = 1L << (bits - 1)
        if (v == sign) return null
        if ((v & sign) != 0) v -= (1L << bits)
    } else if (v == (1L << bits) - 1) {
        return null
    }
    return v
}

/** A ZCL character string: Hubitat usually hands it over decoded, sometimes as hex of the characters. */
private static String decodeCharString(String value, String encoding) {
    if (value == null) return null
    String v = value.trim()
    if (encoding?.toUpperCase() == "42" && v.length() >= 2 && v.length() % 2 == 0 && v ==~ /[0-9A-Fa-f]+/) {
        StringBuilder sb = new StringBuilder()
        for (int i = 0; i < v.length(); i += 2) {
            int c = Integer.parseInt(v.substring(i, i + 2), 16)
            if (c < 0x20 || c > 0x7E) return v
            sb.append((char) c)
        }
        return sb.toString()
    }
    return v
}

/** Attribute records from a catchall payload (read response: id, status, type, value; report: id, type, value). */
private static List<Map> decodeAttributeRecords(List<String> d, boolean withStatus) {
    List<Map> out = []
    int i = 0
    while (i + 1 < d.size()) {
        String attrId = (d[i + 1] + d[i]).toUpperCase()
        i += 2
        String status = "00"
        if (withStatus) {
            if (i >= d.size()) break
            status = d[i++].toUpperCase()
            if (status != "00") {
                out << [attrId: attrId, status: status]
                continue
            }
        }
        if (i >= d.size()) break
        String encoding = d[i++].toUpperCase()
        int size = zclTypeSize(Integer.parseInt(encoding, 16))
        // Octet and character strings start with their length: 1 byte, or 2 bytes little-endian for the long forms.
        int lengthBytes = encoding in ["41", "42"] ? 1 : (encoding in ["43", "44"] ? 2 : 0)
        if (lengthBytes > 0 && i + lengthBytes <= d.size()) {
            int len = Integer.parseInt(d.subList(i, i + lengthBytes).reverse().join(""), 16)
            i += lengthBytes
            int end = Math.min(d.size(), i + len)     // Hubitat may hand over fewer bytes than declared
            out << [attrId: attrId, status: status, encoding: encoding, value: d.subList(i, end).join(""), partial: end < i + len]
            i = end
            continue
        }
        if (size == 0) {
            out << [attrId: attrId, status: status, encoding: encoding, value: null]   // a type this driver does not size
            break
        }
        if (i + size > d.size()) break
        // Little-endian on the air; Hubitat's decoded values are big-endian hex.
        out << [attrId: attrId, status: status, encoding: encoding, value: d.subList(i, i + size).reverse().join("").toUpperCase()]
        i += size
    }
    return out
}

private static int zclTypeSize(int type) {
    if (type == 0x10 || type == 0x30) return 1                       // bool, enum8
    if (type == 0x31 || type == 0x38) return 2                       // enum16, semi-precision float
    if (type == 0x39) return 4                                       // single-precision float
    if (type == 0x3A) return 8                                       // double-precision float
    if (type >= 0x08 && type <= 0x0F) return type - 0x07             // data8 to data64
    if (type >= 0x18 && type <= 0x1F) return type - 0x17             // bitmap8 to bitmap64
    if (type >= 0x20 && type <= 0x27) return type - 0x1F             // uint8 to uint64
    if (type >= 0x28 && type <= 0x2F) return type - 0x27             // int8 to int64
    return 0
}

private static String zclStatus(String hex) {
    return ZCL_STATUS[hex?.toUpperCase()] ?: "status 0x${hex}"
}

private void sendZigbee(List<String> cmds) {
    if (cmds) sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

private void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}

private void logWarn(String msg) {
    log.warn "${device.displayName}: ${msg}"
}

private void logInfo(String msg) {
    if (txtEnable != false) log.info msg.startsWith(device.displayName as String) ? msg : "${device.displayName}: ${msg}"
}
