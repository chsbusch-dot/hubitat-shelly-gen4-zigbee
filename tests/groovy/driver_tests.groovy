/*
 * Execution tests for the Shelly Plug US Gen4 (Zigbee) driver.
 *
 * The driver's own methods run against a stubbed Hubitat runtime (HubitatDriverStub), fed with the
 * descMaps that zigbee.parseDescriptionAsMap hands a driver on the hub. They observe behaviour: the
 * events sent, the Zigbee commands returned or sent, what is scheduled and what is logged.
 *
 * Nothing here touches a hub or a plug.
 *
 * Run:  tests/groovy/run.sh      (compiles the stubs, then executes this file)
 */

import org.codehaus.groovy.control.CompilerConfiguration

// --------------------------------------------------------------------------- harness

// CheckHarness reports a false expect() and an exception apart: only the first says what the driver did.
def harness = new CheckHarness()
def check = harness.&check
def expect = harness.&expect

def driverFile = new File("drivers/Shelly-Plug-US-Gen4-Zigbee.groovy")
def compilerConfig = new CompilerConfiguration()
compilerConfig.scriptBaseClass = HubitatDriverStub.name
def shell = new GroovyShell(HubitatDriverStub.classLoader, new Binding(), compilerConfig)
def driverClass = shell.parse(driverFile).getClass()

/** A write response on FC01, status SUCCESS: both plugs sent one for every TxCtl and TxData write on 2026-10-15. */
def rpcWriteAck = [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
                   options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
                   command: "04", direction: "01", data: ["00"]]

// The hub stores state as JSON after a command or lifecycle call too, not only after a message or a job.
def persistAfterCalls = { d ->
    int depth = 0
    ["installed", "updated", "configure", "refresh", "on", "off", "identify", "setBluetooth", "setWifi", "wifiOnOff",
     "sendSettings"].each { String name ->
        d.metaClass.respondsTo(d, name)*.parameterTypes*.collect { it.theClass }.unique().each { List types ->
            def real = d.metaClass.pickMethod(name, types as Class[])
            def call = { Object[] args ->
                depth++
                try { real.invoke(d, args) } finally { if (--depth == 0) d.persistState() }
            }
            if (types.size() == 0) d.metaClass."${name}" = { -> call([] as Object[]) }
            else if (types == [String]) d.metaClass."${name}" = { String a -> call([a] as Object[]) }
            else if (types.size() == 1) d.metaClass."${name}" = { a -> call([a] as Object[]) }
            else d.metaClass."${name}" = { String a, String b -> call([a, b] as Object[]) }
        }
    }
}

/**
 * A fresh driver per test, preferences at their declared defaults unless `prefs` says otherwise. Its plug
 * acknowledges each FC01 write at once; a test that needs them late or missing sets onHubCommand to null.
 */
def newDriver = { Map prefs = [:] ->
    def d = driverClass.getDeclaredConstructor().newInstance()
    d.run()
    d.metadataRecord.inputs.each { if (it.defaultValue != null) d.settings[it.name as String] = it.defaultValue }
    d.settings.putAll(prefs)
    // A device that has been installed: Hubitat calls installed() for a new one. The tests of an update or a driver
    // swap remove this again.
    d.state.schema = driverClass.STATE_SCHEMA
    // ... and a plug that has answered before: settings are held for one that never has
    d.state.lastRxMs = d.now()
    d.device.onRemoveSetting = { String n -> d.settings.remove(n) }
    driverClass.WIFI_FRAMES.clear()                                   // in memory, shared by every instance
    d.onHubCommand = { List<String> cmds ->
        cmds.findAll { (it =~ /0xFC01 \{049014[0-9A-F]{2}02/).find() }.each {
            String key = "ack-${d.zigbee.descriptions.size()}"
            d.zigbee.descriptions[key] = rpcWriteAck
            d.parse(key)
            // The pause before the next chunk passes at once here; a test of the pause acknowledges by hand.
            if (d.dueAt.remove("rpcNext") != null) d.rpcNext()
        }
    }
    persistAfterCalls(d)
    return d
}

int seq = 0
/** Hand the driver one message, as the hub would: parse(description) with its parsed map. */
def deliver = { drv, Map descMap ->
    String key = "description-${++seq}"
    drv.zigbee.descriptions[key] = descMap
    drv.parse(key)
    drv.persistState()
}

/** A decoded attribute frame (report "0A" or read response "01"), shaped like the hub's descMap. */
def frame = { String cluster, String attrId, String encoding, String value, List extra = null, String command = "0A" ->
    Map m = [raw: "test", dni: "1A2B", endpoint: "01", cluster: cluster, size: "0C", attrId: attrId, encoding: encoding,
             command: command, value: value, clusterInt: Integer.parseInt(cluster, 16), attrInt: Integer.parseInt(attrId, 16)]
    if (extra) m.additionalAttrs = extra
    return m
}
def more = { String attrId, String encoding, String value ->
    [value: value, encoding: encoding, attrId: attrId, consumedBytes: 5, attrInt: Integer.parseInt(attrId, 16)]
}
def catchall = { String cluster, String command, List data, String profile = "0104" ->
    [raw: "catchall", profileId: profile, clusterId: cluster, clusterInt: Integer.parseInt(cluster, 16), sourceEndpoint: "01",
     destinationEndpoint: "01", options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false,
     isManufacturerSpecific: false, manufacturerId: "0000", command: command, direction: "01", data: data]
}
def hex = { long v, int digits -> String.format("%0${digits}X", v) }
/** A power report, so the driver knows the plug's draw (a cutoff below the maximum waits for one). */

// Written out here rather than read from the driver, so a wrong attribute id in the driver fails a test.
def SCALE = [
    voltage  : [cluster: "0B04", mult: "0600", div: "0601", enc: "21", digits: 4],
    current  : [cluster: "0B04", mult: "0602", div: "0603", enc: "21", digits: 4],
    power    : [cluster: "0B04", mult: "0604", div: "0605", enc: "21", digits: 4],
    frequency: [cluster: "0B04", mult: "0400", div: "0401", enc: "21", digits: 4],
    energy   : [cluster: "0702", mult: "0301", div: "0302", enc: "22", digits: 6],
]
/** The plug answering configure's scale reads: mult and div of a quantity in one read response. */
def giveUnits = { drv, Map units ->
    units.each { String q, List md ->
        Map s = SCALE[q]
        deliver(drv, frame(s.cluster, s.mult, s.enc, hex(md[0] as long, s.digits),
                           [more(s.div, s.enc, hex(md[1] as long, s.digits))], "01"))
    }
}
// A power reading from a plug that has reported its power unit (W), as every real plug does: only such a reading
// can let a lower cutoff go out.
def knownPower = { drv, int w ->
    if (drv.state.scale?.power == null) giveUnits(drv, [power: [1, 1]])
    deliver(drv, frame("0B04", "050B", "29", hex(w, 4)))
}
// Units the 020000FF plug is expected to publish: V/100, mA, W, Hz/100, mWh.
def UNITS_020000FF = [voltage: [1, 100], current: [1, 1000], power: [1, 1], frequency: [1, 100], energy: [1, 1000000]]

// --------------------------------------------------------------------------- metadata

check("metadata: the capabilities, attributes and fingerprint the plug needs") {
    def d = newDriver()
    def md = d.metadataRecord
    ["Switch", "Outlet", "PowerMeter", "EnergyMeter", "VoltageMeasurement", "CurrentMeter", "Refresh", "Configuration", "HealthCheck"].each {
        expect(md.capabilities.contains(it), "capability ${it} declared: ${md.capabilities}")
    }
    expect(md.attributes.acFrequency?.getAt(0) == "number", "acFrequency is a number attribute: ${md.attributes}")
    expect(md.attributes.healthStatus?.getAt(1) == ["online", "offline", "unknown"], "healthStatus enum: ${md.attributes}")
    expect(md.fingerprints.size() == 2 && md.fingerprints.every { it.model == "Plug US" && it.manufacturer == "Shelly" && it.endpointId == "01" },
           "fingerprints for manufacturer Shelly, model Plug US: ${md.fingerprints}")
    // Plug B's data on the hub (2026-10-12): inClusters 0000,0003,0004,0005,0006,0B04,0702 with no out clusters
    // from its join on 02000021; after firmware 2.0.1 its simple descriptor read ...,0702,FC21 with out cluster 0019.
    expect(md.fingerprints.any { it.inClusters == "0000,0003,0004,0005,0006,0B04,0702" && it.outClusters == null }, "join-time clusters: ${md.fingerprints}")
    expect(md.fingerprints.any { it.inClusters == "0000,0003,0004,0005,0006,0B04,0702,FC21" && it.outClusters == "0019" }, "2.0.1 clusters: ${md.fingerprints}")
    expect(md.definition.namespace == "chsbusch-dot" && md.definition.importUrl.endsWith("/drivers/Shelly-Plug-US-Gen4-Zigbee.groovy"), "definition: ${md.definition}")
}

check("metadata: adjustments default to 0 and none reuses a 1PM driver setting name") {
    def md = newDriver().metadataRecord
    ["powerAdjustPct", "voltageAdjustPct", "currentAdjustPct", "frequencyOffsetHz"].each {
        expect(md.inputNamed(it)?.defaultValue == 0, "${it} defaults to 0: ${md.inputNamed(it)}")
    }
    ["powerCalibration", "voltageCalibration", "currentCalibration", "acFrequencyCalibration", "reportingInterval"].each {
        expect(md.inputNamed(it) == null, "${it} is not declared: a value left by the 1PM driver must not carry over")
    }
    expect(md.inputNamed("logEnable")?.defaultValue == false && md.inputNamed("txtEnable")?.defaultValue == true, "logging defaults")
}

// --------------------------------------------------------------------------- scaling

check("scaling: readings use the multiplier and divisor the plug reports (020000FF: W and mA)") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0505", "21", hex(11700, 4)))
    deliver(d, frame("0B04", "0508", "21", hex(8989, 4)))
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    deliver(d, frame("0B04", "0300", "21", hex(6005, 4)))
    expect(d.lastValue("voltage").toString() == "117.0", "117.0 V: ${d.lastValue('voltage')}")
    expect(d.lastValue("amperage").toString() == "8.989", "8.989 A, not 89.89 (the /100 driver): ${d.lastValue('amperage')}")
    expect(d.lastValue("power").toString() == "1028.0", "1028.0 W, not 10.28 W: ${d.lastValue('power')}")
    expect(d.lastValue("acFrequency").toString() == "60.05", "60.05 Hz: ${d.lastValue('acFrequency')}")
    expect(d.eventsNamed("power").last().unit == "W" && d.eventsNamed("amperage").last().unit == "A", "units on the events")
    expect(d.logsMatching("has not reported").isEmpty(), "no fallback warning when the plug reported its units: ${d.logLines}")
}

check("scaling: a firmware that reports power in centiwatts (divisor 100) is scaled by its own divisor") {
    def d = newDriver()
    giveUnits(d, [power: [1, 100]])
    deliver(d, frame("0B04", "050B", "29", hex(2426, 4)))
    expect(d.lastValue("power").toString() == "24.3", "24.26 W shown as 24.3: ${d.lastValue('power')}")
}

check("scaling: a multiplier other than 1 is applied") {
    def d = newDriver()
    giveUnits(d, [voltage: [2, 10]])
    deliver(d, frame("0B04", "0505", "21", hex(600, 4)))
    expect(d.lastValue("voltage").toString() == "120.0", "600 x 2 / 10 = 120.0 V: ${d.lastValue('voltage')}")
}

check("scaling: energy uses the metering cluster's multiplier and divisor (uint48 counter)") {
    def d = newDriver()
    giveUnits(d, [energy: [1, 1000]])
    deliver(d, frame("0702", "0000", "25", hex(5049, 12)))
    expect(d.lastValue("energy").toString() == "5.049", "5049 Wh = 5.049 kWh: ${d.lastValue('energy')}")
    expect(d.eventsNamed("energy").last().unit == "kWh", "kWh unit")
}

check("scaling: without the plug's units the 020000FF defaults apply") {
    def d = newDriver()
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    deliver(d, frame("0B04", "050B", "29", hex(1100, 4)))
    deliver(d, frame("0B04", "0508", "21", hex(8989, 4)))
    deliver(d, frame("0702", "0000", "25", hex(5049000, 12)))
    expect(d.lastValue("power").toString() == "1100.0", "power in W by default: ${d.lastValue('power')}")
    expect(d.lastValue("amperage").toString() == "8.989", "current in mA by default: ${d.lastValue('amperage')}")
    expect(d.lastValue("energy").toString() == "5.049", "energy in mWh by default: ${d.lastValue('energy')}")
    expect(d.logsMatching("has not reported").isEmpty(), "a reading alone does not warn: the units may still be on their way: ${d.logLines}")
}

check("scaling: a plug that never answers for its units gets one warning per quantity, after Configure waited") {
    def d = newDriver()
    d.configure()
    giveUnits(d, [voltage: [1, 100], current: [1, 1000], frequency: [1, 100], energy: [1, 1000000]])   // no power pair
    d.advance(8000)
    List w = d.logsMatching("has not reported its power units")
    expect(w.size() == 1 && w[0].startsWith("WARN") && w[0].contains("0B04/0604, 0605"), "one warning naming the attributes: ${w}")
    expect(d.logsMatching("has not reported").size() == 1, "only power: ${d.logLines.findAll { it.contains('has not') }}")
    expect(d.zigbee.reportingFor(0x0B04, 0x050B)?.change == 5, "and the default units still give thresholds: ${d.zigbee.reporting}")
    d.updated()
    d.advance(2000)
    expect(d.logsMatching("has not reported").size() == 1, "not repeated on Save Preferences: ${d.logLines.findAll { it.contains('has not') }}")
}

check("reporting: Save Preferences before any Configure asks for the units first, without warnings") {
    def d = newDriver()
    d.updated()
    d.advance(2000)
    expect(d.zigbee.reporting.isEmpty(), "no reporting set up on unknown units: ${d.zigbee.reporting}")
    expect(d.sentCommands().any { it.contains("0x0B04 0x0600") } && d.dueAt.applyReporting == d.clockMs + 8000, "units asked, setup rescheduled: ${d.hubCommands} ${d.dueAt}")
    giveUnits(d, UNITS_020000FF + [power: [1, 100]])
    d.advance(8000)
    expect(d.zigbee.reportingFor(0x0B04, 0x050B)?.change == 500, "set up with the plug's units: ${d.zigbee.reporting}")
    expect(d.logsMatching("has not reported").isEmpty(), "no false warning: ${d.logLines}")
}

check("scaling: units arriving after a fallback reading are taken and logged once") {
    def d = newDriver()
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    giveUnits(d, [power: [1, 10]])
    giveUnits(d, [power: [1, 10]])
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    expect(d.lastValue("power").toString() == "102.8", "now scaled by the plug's /10: ${d.lastValue('power')}")
    expect(d.logsMatching("power units from the plug: x1/10").size() == 1, "logged once: ${d.logLines}")
}

check("scaling: a zero or invalid divisor from the plug is ignored, the default stays") {
    def d = newDriver()
    giveUnits(d, [power: [1, 0]])
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    expect(d.lastValue("power").toString() == "1028.0", "default /1 kept: ${d.lastValue('power')}")
    expect(d.logsMatching("reported power divisor as 0000").size() == 1, "the bad value is logged: ${d.logLines}")
}

// --------------------------------------------------------------------------- recorded frames
// Two test plugs recorded the frames in this file: plug A (firmware 2.0.0, running a heater) and plug B (firmware 2.0.1).
// The descMaps below are copied from the hub's debug log of plug B (firmware 2.0.1, firmwareMT
// 1490-1852-020001FF) on 2026-10-12, as zigbee.parseDescriptionAsMap returned them to this driver.

def REC_SCALE_0B04 = [raw: "3C4D010B0448000621010001060021640002060021010003060021E803040600210100050600210100", dni: "3C4D", endpoint: "01",
    cluster: "0B04", size: "48", attrId: "0600", encoding: "21", command: "01", value: "0001", clusterInt: 2820, attrInt: 1536,
    additionalAttrs: [[value: "0064", encoding: "21", attrId: "0601", consumedBytes: 5, attrInt: 1537],
                      [value: "0001", encoding: "21", attrId: "0602", consumedBytes: 5, attrInt: 1538],
                      [value: "03E8", encoding: "21", attrId: "0603", consumedBytes: 5, attrInt: 1539],
                      [value: "0001", encoding: "21", attrId: "0604", consumedBytes: 5, attrInt: 1540],
                      [value: "0001", encoding: "21", attrId: "0605", consumedBytes: 5, attrInt: 1541]]]
def REC_SCALE_FREQ = [raw: "3C4D010B04180004210100010400216400", dni: "3C4D", endpoint: "01", cluster: "0B04", size: "18", attrId: "0400",
    encoding: "21", command: "01", value: "0001", clusterInt: 2820, attrInt: 1024,
    additionalAttrs: [[value: "0064", encoding: "21", attrId: "0401", consumedBytes: 5, attrInt: 1025]]]
def REC_SCALE_0702 = [raw: "3C4D0107022600033000010300220100000203002240420F", dni: "3C4D", endpoint: "01", cluster: "0702", size: "26",
    attrId: "0300", encoding: "30", command: "01", value: "00", clusterInt: 1794, attrInt: 768,
    additionalAttrs: [[value: "000001", encoding: "22", attrId: "0301", consumedBytes: 6, attrInt: 769],
                      [value: "0F4240", encoding: "22", attrId: "0302", consumedBytes: 6, attrInt: 770]]]
def REC_REFRESH_0B04 = [raw: "3C4D010B0430050521EF2E0805002100000B0500290000000300216F17", dni: "3C4D", endpoint: "01", cluster: "0B04",
    size: "30", attrId: "0505", encoding: "21", command: "01", value: "2EEF", clusterInt: 2820, attrInt: 1285,
    additionalAttrs: [[value: "0000", encoding: "21", attrId: "0508", consumedBytes: 5, attrInt: 1288],
                      [value: "0000", encoding: "29", attrId: "050B", consumedBytes: 5, attrInt: 1291],
                      [value: "176F", encoding: "21", attrId: "0300", consumedBytes: 5, attrInt: 768]]]
def REC_ENERGY = [raw: "3C4D010702120000259859E0000000", dni: "3C4D", endpoint: "01", cluster: "0702", size: "12", attrId: "0000",
    encoding: "25", command: "0A", value: "000000E05998", clusterInt: 1794, attrInt: 0]
def REC_BUILD = [raw: "3C4D0100001400404205322E302E31", dni: "3C4D", endpoint: "01", cluster: "0000", size: "14", attrId: "4000",
    encoding: "42", command: "01", value: "2.0.1", clusterInt: 0, attrInt: 16384]
def REC_CR_OK = [raw: "catchall: 0104 0B04 01 01 0040 00 3C4D 00 00 0000 07 01 00", profileId: "0104", clusterId: "0B04", clusterInt: 2820,
    sourceEndpoint: "01", destinationEndpoint: "01", options: "0040", messageType: "00", dni: "3C4D", isClusterSpecific: false,
    isManufacturerSpecific: false, manufacturerId: "0000", command: "07", direction: "01", data: ["00"]]

check("recorded: plug B's configure answers give its units, and its readings scale with them") {
    def d = newDriver()
    d.configure()
    [REC_SCALE_0B04, REC_SCALE_FREQ, REC_SCALE_0702, REC_CR_OK, REC_BUILD].each { deliver(d, it) }
    expect(d.state.scale == [voltage: [mult: 1L, div: 100L], current: [mult: 1L, div: 1000L], power: [mult: 1L, div: 1L],
                             frequency: [mult: 1L, div: 100L], energy: [mult: 1L, div: 1000000L]], "all five pairs: ${d.state.scale}")
    deliver(d, REC_REFRESH_0B04)
    deliver(d, REC_ENERGY)
    expect(d.lastValue("voltage").toString() == "120.2", "0x2EEF = 12015 = 120.2 V: ${d.lastValue('voltage')}")
    expect(d.lastValue("acFrequency").toString() == "59.99", "0x176F = 5999: ${d.lastValue('acFrequency')}")
    expect(d.lastValue("power").toString() == "0.0" && d.lastValue("amperage").toString() == "0.000", "off, no load: ${d.events}")
    expect(d.lastValue("energy").toString() == "14.703", "0xE05998 = 14703000 mWh: ${d.lastValue('energy')}")
    expect(d.device.data.softwareBuild == "2.0.1", "${d.device.data}")
    d.advance(8000)
    expect(d.logsMatching("has not reported").isEmpty() && d.logLines.findAll { it.startsWith("WARN") }.isEmpty(), "no warnings: ${d.logLines.findAll { it.startsWith('WARN') }}")
    expect(d.zigbee.reportingFor(0x0B04, 0x0505).change == 100 && d.zigbee.reportingFor(0x0702, 0x0000).change == 10000, "${d.zigbee.reporting}")
}

check("recorded: plug A's bundled current+power report while its heater ran (the frozen-power frame)") {
    // 2026-10-12 08:20:52 from plug A (firmware 2.0.0, 020000FF) on this driver: raw 1A2B010B04140805213E190B0529A602
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, [raw: "1A2B010B04140805213E190B0529A602", dni: "1A2B", endpoint: "01", cluster: "0B04", size: "14", attrId: "0508",
                encoding: "21", command: "0A", value: "193E", clusterInt: 2820, attrInt: 1288,
                additionalAttrs: [[value: "02A6", encoding: "29", attrId: "050B", consumedBytes: 5, attrInt: 1291]]])
    expect(d.lastValue("amperage").toString() == "6.462" && d.lastValue("power").toString() == "678.0", "both from one frame: ${d.events}")
    // and a three-value frame with voltage: 08:20:11, 118.85 V x 9.987 A = 1187 VA against 1193 W
    deliver(d, [raw: "1A2B010B041E0505216D2E08052103270B0529A904", dni: "1A2B", endpoint: "01", cluster: "0B04", size: "1E", attrId: "0505",
                encoding: "21", command: "0A", value: "2E6D", clusterInt: 2820, attrInt: 1285,
                additionalAttrs: [[value: "2703", encoding: "21", attrId: "0508", consumedBytes: 5, attrInt: 1288],
                                  [value: "04A9", encoding: "29", attrId: "050B", consumedBytes: 5, attrInt: 1291]]])
    BigDecimal va = (d.lastValue("voltage") as BigDecimal) * (d.lastValue("amperage") as BigDecimal)
    expect(d.lastValue("power").toString() == "1193.0" && Math.abs((d.lastValue("power") as BigDecimal) / va - 1) < 0.02,
           "power within 2% of V x I (${va}): ${d.events.takeRight(3)}")
}

// --------------------------------------------------------------------------- bundled reports

check("bundled report: current with power in additionalAttrs yields both (the frozen-power bug)") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0508", "21", hex(8989, 4), [more("050B", "29", hex(1028, 4))]))
    expect(d.lastValue("amperage").toString() == "8.989", "current from attrId: ${d.lastValue('amperage')}")
    expect(d.lastValue("power").toString() == "1028.0", "power from additionalAttrs, not frozen: ${d.events}")
}

check("bundled report: three attributes in one frame, including voltage") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0505", "21", hex(11960, 4), [more("0508", "21", hex(450, 4)), more("050B", "29", hex(52, 4))]))
    expect(d.lastValue("voltage").toString() == "119.6" && d.lastValue("amperage").toString() == "0.450" && d.lastValue("power").toString() == "52.0",
           "all three: ${d.events}")
}

check("bundled report: metering frames are walked the same way") {
    def d = newDriver()
    giveUnits(d, [energy: [1, 1000]])
    deliver(d, frame("0702", "0400", "2A", hex(1028, 6), [more("0000", "25", hex(5100, 12))]))
    expect(d.lastValue("energy").toString() == "5.100", "energy from additionalAttrs behind an ignored attribute: ${d.events}")
}

// --------------------------------------------------------------------------- value decoding

check("decoding: power is signed (int16) and the ZCL invalid values send nothing") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "050B", "29", "FC18"))
    expect(d.lastValue("power").toString() == "-1000.0", "0xFC18 = -1000 W: ${d.lastValue('power')}")
    int before = d.events.size()
    deliver(d, frame("0B04", "050B", "29", "8000"))
    deliver(d, frame("0B04", "0505", "21", "FFFF"))
    deliver(d, frame("0702", "0000", "25", "FFFFFFFFFFFF"))
    deliver(d, frame("0B04", "0508", "21", "not hex"))
    expect(d.events.size() == before, "no event for 0x8000, 0xFFFF, all-ones energy or garbage: ${d.events.drop(before)}")
}

check("decoding: an additional attribute without an encoding uses the quantity's own type") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0508", "21", hex(100, 4), [[attrId: "050B", value: "FF9C"]]))
    expect(d.lastValue("power").toString() == "-100.0", "int16 from the quantity table: ${d.lastValue('power')}")
}

// --------------------------------------------------------------------------- configure

check("configure: reads units and software build; never switches the relay") {
    def d = newDriver()
    List<String> cmds = d.configure()
    expect(d.zigbee.switchCommands.isEmpty(), "no on/off/toggle: ${d.zigbee.switchCommands}")
    expect(!cmds.any { it.contains("0x0006 0x0") && it.startsWith("he cmd") }, "no on/off cluster command in what configure returns: ${cmds}")
    List reads = d.zigbee.reads
    expect(reads.any { it.cluster == 0x0B04 && it.attrs.containsAll([0x0600, 0x0601, 0x0602, 0x0603, 0x0604, 0x0605]) }, "0B04 multipliers/divisors read: ${reads}")
    expect(reads.any { it.cluster == 0x0B04 && it.attrs.containsAll([0x0400, 0x0401]) }, "frequency scale read: ${reads}")
    expect(reads.any { it.cluster == 0x0702 && it.attrs.containsAll([0x0300, 0x0301, 0x0302]) }, "0702 unit, multiplier, divisor read: ${reads}")
    expect(reads.any { it.cluster == 0x0000 && it.attrs == [0x4000] }, "software build read: ${reads}")
    expect(!cmds.any { it.startsWith("he raw") && !it.startsWith("he raw 0x1A2B 1 0xEF 0xFC02 ") }, "no raw frames but the Wi-Fi status read: ${cmds}")
    expect(d.zigbee.reporting.isEmpty(), "reporting waits for the units: ${d.zigbee.reporting}")
    expect(d.dueAt.applyReporting == d.clockMs + 8000, "applyReporting in 8 s: ${d.dueAt}")
    expect(d.periodic.healthCheck == 15, "health check every 15 minutes: ${d.periodic}")
}

check("configure then units: thresholds are converted to the plug's raw units") {
    def d = newDriver()
    d.configure()
    giveUnits(d, UNITS_020000FF)
    d.advance(8000)
    def z = d.zigbee
    expect(z.reportingFor(0x0B04, 0x050B)?.change == 5, "power 5 W = 5 raw: ${z.reporting}")
    expect(z.reportingFor(0x0B04, 0x0508)?.change == 50, "current 0.05 A = 50 mA: ${z.reporting}")
    expect(z.reportingFor(0x0B04, 0x0505)?.change == 100, "voltage 1 V = 100 raw: ${z.reporting}")
    expect(z.reportingFor(0x0B04, 0x0300)?.change == 10, "frequency 0.1 Hz = 10 raw: ${z.reporting}")
    expect(z.reportingFor(0x0702, 0x0000)?.change == 10000, "energy 0.01 kWh = 10000 mWh: ${z.reporting}")
    expect(z.reportingFor(0x0B04, 0x050B).min == 10 && z.reportingFor(0x0B04, 0x050B).max == 600, "10 to 600 s: ${z.reportingFor(0x0B04, 0x050B)}")
    expect(z.reportingFor(0x0B04, 0x050B).type == 0x29 && z.reportingFor(0x0702, 0x0000).type == 0x25, "int16 power, uint48 energy")
    Map sw = z.reportingFor(0x0006, 0x0000)
    expect(sw != null && sw.min == 0 && sw.max == 600 && sw.type == 0x10, "switch reported at once and every 600 s: ${sw}")
    List<String> sent = d.sentCommands()
    expect(sent.any { it.startsWith("he cr") } && sent.any { it.startsWith("he rattr 0x1A2B 0x01 0x0006") }, "sent in one batch with a refresh: ${d.hubCommands}")
    expect(d.zigbee.switchCommands.isEmpty(), "still no relay command")
}

check("reporting: a power divisor of 100 turns the 5 W threshold into 500 raw") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF + [power: [1, 100]])
    d.applyReporting()
    expect(d.zigbee.reportingFor(0x0B04, 0x050B).change == 500, "${d.zigbee.reporting}")
}

check("reporting: the power threshold and longest interval follow the preferences") {
    def d = newDriver(powerChangeWatts: 20, reportMaxSeconds: 1200)
    giveUnits(d, UNITS_020000FF)
    d.applyReporting()
    Map p = d.zigbee.reportingFor(0x0B04, 0x050B)
    expect(p.change == 20 && p.max == 1200, "20 W, 1200 s: ${p}")
    expect(d.zigbee.reportingFor(0x0006, 0x0000).max == 1200, "the switch heartbeat too")
}

check("reporting: an out-of-range interval is clamped, a threshold never drops below 1 raw unit") {
    def d = newDriver(reportMaxSeconds: 5, powerChangeWatts: 0.1)
    giveUnits(d, UNITS_020000FF)
    d.applyReporting()
    Map p = d.zigbee.reportingFor(0x0B04, 0x050B)
    expect(p.max == 60 && p.change == 1, "max 60 s, change 1: ${p}")
}

check("reporting: units that change a threshold already sent schedule a new setup; the same units do not") {
    def d = newDriver()
    d.configure()
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(8000)                                         // the plug answers, but not about its units: all fallbacks
    giveUnits(d, [power: [1, 1]])                           // same as the fallback: nothing to redo
    expect(d.dueAt.applyReporting == null, "no re-apply for unchanged thresholds: ${d.dueAt}")
    giveUnits(d, [current: [1, 100]])                       // 0.05 A is now 5 raw, not 50
    expect(d.dueAt.applyReporting == d.clockMs + 3000, "re-apply scheduled: ${d.dueAt}")
    d.advance(3000)
    expect(d.zigbee.reportingFor(0x0B04, 0x0508).change == 5, "${d.zigbee.reportingFor(0x0B04, 0x0508)}")
}

check("updated: saving preferences re-applies reporting and keeps the health check scheduled") {
    def d = newDriver()
    d.updated()
    expect(d.dueAt.applyReporting == d.clockMs + 2000 && d.periodic.healthCheck == 15, "${d.dueAt} ${d.periodic}")
    Map ci = d.eventsNamed("checkInterval").last()
    expect(ci.value == 1860, "checkInterval = 3 x 600 s + 60: ${ci}")
}

// --------------------------------------------------------------------------- adjustments

check("adjustments: default 0 changes nothing; set, they apply") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "050B", "29", hex(1000, 4)))
    expect(d.lastValue("power").toString() == "1000.0", "unadjusted: ${d.lastValue('power')}")
    d.settings.powerAdjustPct = 2
    d.settings.voltageAdjustPct = "-1"
    d.settings.frequencyOffsetHz = 0.05
    deliver(d, frame("0B04", "050B", "29", hex(1000, 4)))
    deliver(d, frame("0B04", "0505", "21", hex(12000, 4)))
    deliver(d, frame("0B04", "0300", "21", hex(5995, 4)))
    expect(d.lastValue("power").toString() == "1020.0", "+2%: ${d.lastValue('power')}")
    expect(d.lastValue("voltage").toString() == "118.8", "-1% (a string setting): ${d.lastValue('voltage')}")
    expect(d.lastValue("acFrequency").toString() == "60.00", "+0.05 Hz: ${d.lastValue('acFrequency')}")
}

// --------------------------------------------------------------------------- migration

check("migration: the 1PM driver's calibration workaround is removed, with a warning for each non-zero one") {
    def d = newDriver(powerCalibration: 9900, currentCalibration: -90, voltageCalibration: 0, acFrequencyCalibration: 0, reportingInterval: 120)
    d.state.putAll(rpcJsonRequest: "{}", rpcMachinePhase: "done", zclSeq: 71, rpcRxText: "")
    d.device.current.putAll(rpcStatus: "rxctl:80", producedEnergy: 0)
    d.configure()
    expect(d.device.removedSettings.toSet() == ["powerCalibration", "currentCalibration", "voltageCalibration", "acFrequencyCalibration", "reportingInterval"].toSet(),
           "all five removed: ${d.device.removedSettings}")
    expect(!d.settings.containsKey("powerCalibration") && !d.settings.containsKey("currentCalibration"), "gone from settings: ${d.settings}")
    List w = d.logsMatching("left by the previous driver")
    expect(w.size() == 2 && w.any { it.contains("powerCalibration = 9900") } && w.any { it.contains("currentCalibration = -90") }, "warned for the two non-zero: ${w}")
    expect(!d.state.keySet().any { it.startsWith("rpc") } && d.state.zclSeq == 71, "RPC state cleared; the frame sequence number in use is kept: ${d.state}")
    expect(d.device.deletedStates.containsAll(["rpcStatus", "rpcResponse", "producedEnergy", "inputMode"]), "stale attributes deleted: ${d.device.deletedStates}")
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    expect(d.lastValue("power").toString() == "1028.0", "no x100 from a leftover 9900%: ${d.lastValue('power')}")
}

check("migration: a device with nothing to migrate is left alone and logs nothing about it") {
    def d = newDriver()
    d.updated()
    expect(d.device.removedSettings.isEmpty() && d.logsMatching("previous driver").isEmpty(), "${d.device.removedSettings} ${d.logLines}")
}

// --------------------------------------------------------------------------- switch

check("switch: a report that follows on() is digital; one nobody asked for is physical") {
    def d = newDriver()
    List<String> cmd = d.on()
    expect(cmd[0] == "he cmd 0x1A2B 0x01 0x0006 0x01 {}", "on() returns the on command: ${cmd}")
    d.advance(1500)
    deliver(d, frame("0006", "0000", "10", "01"))
    Map e = d.eventsNamed("switch").last()
    expect(e.value == "on" && e.type == "digital", "digital on: ${e}")
    d.advance(60_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    e = d.eventsNamed("switch").last()
    expect(e.value == "off" && e.type == "physical", "physical off (button on the plug): ${e}")
    expect(d.logsMatching("was turned off [physical]").size() == 1, "logged: ${d.logLines}")
}

check("switch: a late echo (over 10 s after the command) counts as physical") {
    def d = newDriver()
    d.off()
    d.advance(11_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.eventsNamed("switch").last().type == "physical", "${d.eventsNamed('switch')}")
}

check("switch: an unchanged heartbeat report is not logged again") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0006", "0000", "10", "01", null, "01"))
    expect(d.logsMatching("was turned on").size() == 1, "${d.logLines}")
}

// --------------------------------------------------------------------------- health

check("health: an idle plug that answers the ping is not marked offline (plug B under 1.0.0)") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    expect(d.lastValue("healthStatus") == "online", "online after a message: ${d.events}")
    d.advance(1_800_000)
    d.healthCheck()
    expect(d.hubCommands.isEmpty() && d.dueAt.healthConfirm == null, "30 min: no ping yet: ${d.hubCommands}")
    d.advance(120_000)
    d.healthCheck()
    expect(d.sentCommands().any { it.startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000") }, "32 min: pinged: ${d.hubCommands}")
    expect(d.lastValue("healthStatus") == "online" && d.dueAt.healthConfirm == d.clockMs + 60_000, "not offline yet, confirm in 60 s: ${d.events} ${d.dueAt}")
    d.advance(3_000)
    deliver(d, frame("0006", "0000", "10", "01", null, "01"))             // the ping's answer
    d.advance(60_000)
    expect(d.eventsNamed("healthStatus").every { it.value == "online" } && d.logsMatching("offline").isEmpty(), "never offline: ${d.events}")
    expect(d.state.healthPingMs == null && d.state.healthPings == null, "the ping is settled: ${d.state}")
}

check("health: a plug that stays silent through the ping goes offline once, and back online on a message") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_920_000)
    d.healthCheck()
    d.advance(120_000)
    expect(d.lastValue("healthStatus") == "online", "two pings unanswered: not offline yet: ${d.events}")
    d.advance(60_000)
    expect(d.lastValue("healthStatus") == "offline", "35 min, three pings unanswered: offline: ${d.events}")
    expect(d.logsMatching("offline, no message for 35 minutes and no answer to a ping").size() == 1, "${d.logLines}")
    d.advance(900_000)
    d.healthCheck()
    expect(d.sentCommands().count { it.startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000") } == 4, "pinged again while offline: ${d.hubCommands}")
    d.advance(180_000)
    expect(d.sentCommands().count { it.startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000") } == 4, "one ping per check while offline: ${d.hubCommands}")
    expect(d.eventsNamed("healthStatus").count { it.value == "offline" } == 1 && d.logsMatching("offline").size() == 1, "offline sent once: ${d.events}")
    deliver(d, frame("0B04", "0505", "21", hex(11960, 4)))
    expect(d.lastValue("healthStatus") == "online", "back online: ${d.events}")
}

check("health: a plug never heard from goes offline after an unanswered ping") {
    def d = newDriver()
    d.state.remove("lastRxMs")
    d.healthCheck()
    d.advance(180_000)
    expect(d.lastValue("healthStatus") == "offline" && d.logsMatching("no message since the driver started and no answer to a ping").size() == 1, "${d.events} ${d.logLines}")
}

check("health: the receive stamp is written at most once a minute") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    Long first = d.state.lastRxMs
    d.advance(30_000)
    deliver(d, frame("0B04", "0505", "21", hex(11960, 4)))
    expect(d.state.lastRxMs == first, "not rewritten after 30 s")
    d.advance(31_000)
    deliver(d, frame("0B04", "0505", "21", hex(11961, 4)))
    expect(d.state.lastRxMs == d.clockMs, "rewritten after 61 s")
}

check("health: ping() reads the switch state") {
    def d = newDriver()
    expect(d.ping()[0].startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000"), "${d.ping()}")
}

// --------------------------------------------------------------------------- catchall frames

check("catchall: a read response with unsupported scale attributes keeps the defaults") {
    def d = newDriver()
    // 0604 unsupported, 0605 unsupported (attr LE, status 86)
    deliver(d, catchall("0B04", "01", ["04", "06", "86", "05", "06", "86"]))
    expect(d.state.scale == null, "nothing stored: ${d.state.scale}")
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    expect(d.lastValue("power").toString() == "1028.0", "fallback used: ${d.lastValue('power')}")
}

check("catchall: a read response mixing success and failure is decoded little-endian") {
    def d = newDriver()
    // 0604 = 1 (uint16 01 00), 0605 = 1000 (uint16 E8 03), 0400 unsupported
    deliver(d, catchall("0B04", "01", ["04", "06", "00", "21", "01", "00", "05", "06", "00", "21", "E8", "03", "00", "04", "86"]))
    expect(d.state.scale?.power == [mult: 1L, div: 1000L], "power units stored: ${d.state.scale}")
    deliver(d, catchall("0B04", "0A", ["0B", "05", "29", "10", "27"]))
    expect(d.lastValue("power").toString() == "10.0", "a catchall report: 10000 / 1000 W: ${d.lastValue('power')}")
}

check("catchall: a refused reporting configuration is logged with its attribute") {
    def d = newDriver()
    deliver(d, catchall("0B04", "07", ["00"]))
    expect(d.logsMatching("refused").isEmpty(), "success is quiet")
    deliver(d, catchall("0B04", "07", ["86", "00", "00", "03"]))
    List w = d.logsMatching("refused reporting for 0B04/0300 (unsupported attribute)")
    expect(w.size() == 1 && w[0].startsWith("WARN"), "${d.logLines}")
}

check("catchall: a default response with an error status is logged") {
    def d = newDriver()
    deliver(d, catchall("0006", "0B", ["01", "00"]))
    expect(d.logsMatching("answered command").isEmpty(), "success is quiet")
    deliver(d, catchall("0006", "0B", ["01", "81"]))
    expect(d.logsMatching("answered command 01 on cluster 0006 with unsupported command").size() == 1, "${d.logLines}")
}

check("zdo: bind responses and other ZDO frames are ignored quietly") {
    def d = newDriver()
    // recorded on the hub from plug B, 2026-10-12: catchall: 0000 8021 00 00 0040 00 3C4D 00 00 0000 00 00 C500
    deliver(d, catchall("8021", "00", ["C5", "00"], "0000"))
    expect(d.events.findAll { it.name != "healthStatus" }.isEmpty() && d.logLines.findAll { it.startsWith("WARN") }.isEmpty(), "${d.events} ${d.logLines}")
}

// --------------------------------------------------------------------------- firmware

check("firmware: a new software build or OTA version clears the units and reads them again") {
    def d = newDriver()
    d.device.data.firmwareMT = "1490-1852-020000FF"
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0000", "4000", "42", "2.0.1", null, "01"))
    expect(d.state.scale != null && d.dueAt.applyReporting == null, "first build seen: nothing to redo: ${d.dueAt}")
    expect(d.device.data.softwareBuild == "2.0.1", "softwareBuild follows what the plug reports: ${d.device.data}")
    deliver(d, frame("0000", "4000", "42", "2.0.1", null, "01"))
    expect(d.hubCommands.isEmpty(), "same firmware: nothing sent")
    d.device.data.firmwareMT = "1490-1852-020001FF"      // the hub saw a newer OTA version
    deliver(d, frame("0000", "4000", "42", "2.0.1", null, "01"))
    expect(d.state.scale == null, "units cleared: ${d.state.scale}")
    expect(d.sentCommands().any { it.contains("0x0B04 0x0600") }, "scale reads sent: ${d.hubCommands}")
    expect(d.dueAt.applyReporting == d.clockMs + 8000, "reporting redone: ${d.dueAt}")
    expect(d.logsMatching("firmware changed from 2.0.1 1490-1852-020000FF to 2.0.1 1490-1852-020001FF").size() == 1, "${d.logLines}")
    giveUnits(d, UNITS_020000FF)
    d.advance(30_000)
    deliver(d, frame("0000", "4000", "42", "2.0.2", null, "01"))           // 30 s after the last change
    expect(d.state.scale != null && d.logsMatching("firmware changed").size() == 1, "seconds after a change the label moves on without a second re-read: ${d.logLines}")
    d.advance(400_000)
    deliver(d, frame("0000", "4000", "42", "2.0.3", null, "01"))
    expect(d.state.scale == null && d.logsMatching("firmware changed").size() == 2, "a new build alone counts too, once things settled: ${d.logLines}")
}

check("firmware: a build handed over as hex of its characters is decoded") {
    def d = newDriver()
    deliver(d, frame("0000", "4000", "42", "3032303030304646", null, "01"))
    expect(d.device.data.softwareBuild == "020000FF", "${d.device.data}")
}

// --------------------------------------------------------------------------- extras (WOR-759)

/** A catchall read response on FC01 carrying the reply text, as Hubitat hands it over: cut short. */
def rpcReply = { String text, int declaredLen ->
    List data = ["00", "00", "00", "42", String.format("%02X", declaredLen)] + text.getBytes("UTF-8").collect { String.format("%02X", it & 0xFF) }
    [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
     options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
     command: "01", direction: "01", data: data]
}
def hexOfText = { String s -> s.getBytes("UTF-8").collect { String.format("%02X", it & 0xFF) }.join("") }

check("identify: blinks for the given seconds, little-endian, reads IdentifyTime back, never touches the relay") {
    def d = newDriver()
    List<String> cmds = d.identify(10)
    expect(d.zigbee.clusterCommands == [[cluster: 0x0003, command: 0x00, payload: "0A00"]], "Identify 10 s = 0A00: ${d.zigbee.clusterCommands}")
    expect(d.zigbee.reads.any { it.cluster == 0x0003 && it.attrs == [0x0000] } && d.zigbee.switchCommands.isEmpty(), "${d.zigbee.reads}")
    d.identify(300)
    expect(d.zigbee.clusterCommands.last().payload == "2C01", "300 s = 0x012C: ${d.zigbee.clusterCommands.last()}")
    d.identify(null); d.identify(0); d.identify(5000)
    expect(d.zigbee.clusterCommands.takeRight(3)*.payload == ["0A00", "0A00", "5802"], "default 10 s, max 600 s: ${d.zigbee.clusterCommands.takeRight(3)}")
}

check("configure: also reads the power-on state and Shelly's light-level cluster (manufacturer 0x1490)") {
    def d = newDriver()
    d.configure()
    expect(d.zigbee.reads.any { it.cluster == 0x0006 && it.attrs == [0x4003] }, "0006/4003: ${d.zigbee.reads}")
    Map fc21 = d.zigbee.reads.find { it.cluster == 0xFC21 }
    expect(fc21 != null && fc21.attrs == [0x0000, 0x0001, 0x0002] && fc21.params.mfgCode == 0x1490, "FC21 with mfgCode: ${fc21}")
}

check("light level: FC21 attribute 0 maps to dark, twilight or bright; an unsupported cluster is not a warning") {
    def d = newDriver()
    deliver(d, frame("FC21", "0000", "20", "01", [more("0001", "22", "000064")], "01"))
    expect(d.lastValue("lightLevel") == "twilight", "${d.events}")
    expect(d.logsMatching("light level dark threshold: 100 lx").size() == 1, "${d.logLines}")
    deliver(d, catchall("FC21", "0B", ["00", "C3"]))
    expect(d.logLines.findAll { it.startsWith("WARN") }.isEmpty() && d.logsMatching("unsupported cluster").size() == 1, "${d.logLines}")
}

check("power-on state: a read answer is shown and remembered as supported; unsupported is remembered too") {
    def d = newDriver()
    deliver(d, frame("0006", "4003", "30", "FF", null, "01"))
    expect(d.lastValue("powerOnState") == "previous" && d.state.startUpOnOff == true, "${d.events} ${d.state}")
    def e = newDriver()
    deliver(e, catchall("0006", "01", ["03", "40", "86"]))
    expect(e.state.startUpOnOff == false && e.logsMatching("does not offer 0006/4003 (unsupported attribute)").size() == 1, "${e.state} ${e.logLines}")
}

/** Every RPC request sent so far, its TxData chunks joined back into the JSON text. */
def rpcRequests = { drv ->
    List<String> out = []
    StringBuilder cur = null
    drv.sentCommands().findAll { it.contains("0xFC01") }.each { String c ->
        def m = c =~ /\{049014[0-9A-F]{2}(02|00)([0-9A-F]*)\}/
        if (!m.find()) return
        String cmd = m.group(1)
        String body = m.group(2)
        if (cmd == "02" && body.startsWith("010023")) {
            if (cur != null) out << cur.toString()
            cur = new StringBuilder()
        } else if (cmd == "02" && body.startsWith("000042") && cur != null) {
            cur.append(new String(body.substring(8).decodeHex(), "UTF-8"))
        }
    }
    if (cur != null) out << cur.toString()
    out
}
/** One complete reply chunk. */
/** The reply length (RxCtl) as the plug answers it, little-endian uint32. */
def rpcLength = { drv, int n -> deliver(drv, [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
    options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
    command: "01", direction: "01", data: ["02", "00", "00", "23", String.format("%02X", n & 0xFF), String.format("%02X", (n >> 8) & 0xFF), "00", "00"]]) }
/**
 * A reply chunk as a poll brings it. A success cut after its opening comes with the reply length the same poll
 * reads. The rest of the reply never arrives here, so the driver settles it two polls later: the helper waits that
 * long. A test of a missing or late length, or of a tail that does arrive, uses rpcReply.
 */
def chunk = { drv, String text ->
    def cut = text =~ /^\{"id":(\d+),"src":"([^"]*)","r$/
    boolean lengthToo = cut.find() && drv.state.rpcPending?.replyLength == null
    if (lengthToo) rpcLength(drv, '{"id":'.length() + cut.group(1).length() + ',"src":"'.length() + cut.group(2).length() + '","result":{"restart_required":false}}'.length())
    deliver(drv, rpcReply(text, text.getBytes("UTF-8").length))
    if (lengthToo && drv.state.rpcPending?.acceptedPoll != null) drv.advance(6_000)
}

check("recorded: plug B (fw 2.0.1) answers the extras probe: light level yes, power-on state and power factor no") {
    // 2026-10-15 09:34 from plug B on this driver, as parseDescriptionAsMap returned them
    def d = newDriver()
    d.configure()
    deliver(d, catchall("0003", "0B", ["00", "00"]))                                         // Identify accepted
    deliver(d, [raw: "3C4D0100030C0000210900", dni: "3C4D", endpoint: "01", cluster: "0003", size: "0C", attrId: "0000",
                encoding: "21", command: "01", value: "0009", clusterInt: 3, attrInt: 0])
    expect(d.logsMatching("identify: 9 s left").size() == 1, "${d.logLines}")
    deliver(d, catchall("0006", "01", ["03", "40", "86"]))
    deliver(d, catchall("0B04", "01", ["10", "05", "86"]))
    deliver(d, [raw: "3C4D01FC212600002000010000220A000002000022320000", dni: "3C4D", endpoint: "01", cluster: "FC21", size: "26",
                attrId: "0000", encoding: "20", command: "01", value: "00", clusterInt: 64545, attrInt: 0,
                additionalAttrs: [[value: "00000A", encoding: "22", attrId: "0001", consumedBytes: 6, attrInt: 1],
                                  [value: "000032", encoding: "22", attrId: "0002", consumedBytes: 6, attrInt: 2]]])
    expect(d.lastValue("lightLevel") == "dark" && d.logsMatching("dark threshold: 10 lx").size() == 1 && d.logsMatching("bright threshold: 50 lx").size() == 1, "${d.events} ${d.logLines}")
    expect(d.state.startUpOnOff == false && d.state.powerFactorSupported == false && d.state.lightLevelSupported == true, "${d.state}")
    expect(d.logLines.findAll { it.startsWith("WARN") }.isEmpty(), "no warnings: ${d.logLines.findAll { it.startsWith('WARN') }}")
    giveUnits(d, UNITS_020000FF)
    d.advance(8_000)
    Map ll = d.zigbee.reportingFor(0xFC21, 0x0000)
    expect(ll != null && ll.min == 60 && ll.max == 900 && ll.params.mfgCode == 0x1490 && ll.type == 0x20, "light level reported with Shelly's mfgCode: ${ll}")
    expect(d.zigbee.reportingFor(0x0B04, 0x0510) == null, "no power factor reporting: ${d.zigbee.reporting}")
    expect(d.zigbee.reads.any { it.cluster == 0xFC21 && it.attrs == [0x0000] && it.params.mfgCode == 0x1490 }, "refresh reads it: ${d.zigbee.reads}")
}

check("light level: a plug without FC21 gets no light-level reporting") {
    def d = newDriver()
    d.configure()
    deliver(d, catchall("FC21", "0B", ["00", "C3"]))
    giveUnits(d, UNITS_020000FF)
    d.advance(8_000)
    expect(d.state.lightLevelSupported == false && d.zigbee.reportingFor(0xFC21, 0x0000) == null, "${d.state} ${d.zigbee.reporting}")
}

check("plug settings: nothing is ever sent while the preferences are empty or on keep") {
    [[powerLimitWatts: null], [powerLimitWatts: null, powerOnState: "keep"]].each { Map prefs ->
        def d = newDriver(prefs)
        d.updated()
        d.advance(60_000)
        expect(!d.sentCommands().any { it.contains("0xFC01") } && d.zigbee.writes.isEmpty() && d.state.rpcPending == null, "${prefs}: ${d.hubCommands}")
    }
}

check("plug settings: the power-on state uses the standard attribute when the plug has it, confirmed by the read-back") {
    def d = newDriver(powerOnState: "off")
    deliver(d, frame("0006", "4003", "30", "01", null, "01"))           // Configure found it supported, currently on
    d.updated()
    d.advance(30_000)
    expect(d.zigbee.writes == [[cluster: 0x0006, attr: 0x4003, type: 0x30, value: 0x00]], "write 4003 = 0: ${d.zigbee.writes}")
    expect(!d.sentCommands().any { it.contains("0xFC01") }, "no RPC needed: ${d.hubCommands}")
    deliver(d, frame("0006", "4003", "30", "00", null, "01"))           // the read-back
    expect(d.lastValue("lastSettingsWrite") == "power-on state off: accepted" && d.state.plugSettings == [initial_state: "off"], "${d.events} ${d.state}")
    d.updated(); d.advance(30_000)
    expect(d.zigbee.writes.size() == 1, "not sent again once accepted: ${d.zigbee.writes}")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

check("plug settings: a refused 0006/4003 write (write response or read-back) falls back to RPC") {
    def d = newDriver(powerOnState: "previous")
    deliver(d, frame("0006", "4003", "30", "00", null, "01"))
    d.updated(); d.advance(30_000)
    deliver(d, catchall("0006", "04", ["88", "03", "40"]))             // READ_ONLY
    expect(d.lastValue("lastSettingsWrite") == "power-on state previous: refused (0006/4003 write: read-only attribute; trying RPC)", "${d.events}")
    expect(d.state.startUpWritable == false, "4003 no longer used for writing: ${d.state}")
    deliver(d, frame("0006", "4003", "30", "00", null, "01"))           // the queued read-back answers after the refusal
    expect(d.state.startUpOnOff == true && d.state.startUpWritable == false, "readable, still not writable: ${d.state}")
    d.advance(2_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"initial_state":"restore_last"}}}'], "RPC instead: ${rpcRequests(d)}")
    def e = newDriver(powerOnState: "on")
    deliver(e, frame("0006", "4003", "30", "00", null, "01"))
    e.updated(); e.advance(30_000)
    deliver(e, frame("0006", "4003", "30", "00", null, "01"))           // read-back still off
    expect(e.lastValue("lastSettingsWrite") == "power-on state on: refused (0006/4003 still reads off; trying RPC)" && e.state.startUpWritable == false, "${e.events}")
}

check("plug settings: the power limit goes out as RPC Switch.SetConfig in 40-byte TxData chunks") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.state.wifiSupported = false                                       // no FC02 frames: the ZCL sequence numbers below start at 1
    d.updated()
    d.advance(30_000)
    String json = '{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":1500}}}'
    List<String> rpc = d.sentCommands().findAll { it.contains("0xFC01") }
    expect(json.length() == 84 && rpc[0] == "he raw 0x1A2B 1 0xEF 0xFC01 {049014010201002354000000} {0xC001}", "TxCtl: 84 (0x54) as uint32 LE: ${rpc[0]}")
    expect(rpc[1] == "he raw 0x1A2B 1 0xEF 0xFC01 {0490140202000042" + "28" + hexOfText(json.substring(0, 40)) + "} {0xC001}", "chunk 1, 40 bytes: ${rpc[1]}")
    expect(rpc[2].contains("0490140302000042" + "28" + hexOfText(json.substring(40, 80))) && rpc[3].contains("0490140402000042" + "04" + hexOfText(json.substring(80))), "chunks 2 and 3: ${rpc}")
    expect(rpcRequests(d) == [json], "the chunks join into the request: ${rpcRequests(d)}")
    d.advance(2_000)
    expect(d.hubCommands.last() == ["he raw 0x1A2B 1 0xEF 0xFC01 {0490140500" + "0200} {0xC001}", "delay 300", "he raw 0x1A2B 1 0xEF 0xFC01 {0490140600" + "0000} {0xC001}"],
           "2 s later: read RxCtl (0002) then RxData (0000): ${d.hubCommands.last()}")
    expect(d.zigbee.switchCommands.isEmpty() && !d.sentCommands().any { it.contains("0x0006 0x0") && it.startsWith("he cmd") }, "the relay is not touched")
}

check("plug settings: a reply that opens with \"result\" is accepted and not sent again") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.updated(); d.advance(32_000)
    // what a plug returned on 2026-10-11: the opening only, then garbage (rxctl 80)
    rpcLength(d, 80)
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","r' + "ýý", 80))
    expect(d.state.rpcPending != null, "a success told by the length alone waits for the rest of the reply")
    d.advance(6_000)                                    // two polls later nothing has contradicted it
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: accepted", "${d.events}")
    expect(d.state.plugSettings == [power_limit: 1500] && d.state.rpcPending == null && d.dueAt.rpcTimeout == null, "${d.state} ${d.dueAt}")
    int sent = d.sentCommands().count { it.contains("0xFC01") }
    d.updated(); d.advance(60_000)
    expect(d.sentCommands().count { it.contains("0xFC01") } == sent, "unchanged settings are not re-sent")
}

check("plug settings: a reply judged across chunks and key orders") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.updated(); d.advance(32_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc0')
    expect(d.state.rpcPending != null, "not judged on half an opening")
    chunk(d, '00001","dst":"hub","result":{"restart_')
    chunk(d, 'required":false}}')
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: accepted", "a dst key before result: ${d.events}")
}

check("recorded: plug B accepted power_limit 1800, its reply tail arriving before its cut-short opening") {
    // 2026-10-15 09:36 from plug B (fw 2.0.1): RxCtl 80; RxData 30 bytes of tail, then 46 of the 50-byte opening.
    // The plug's own id in src is replaced by a made-up one of the same length.
    def d = newDriver(powerLimitWatts: 1800)
    d.updated(); d.advance(32_000)
    deliver(d, [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
                options: "0040", messageType: "00", dni: "3C4D", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
                command: "01", direction: "01", data: ["02", "00", "00", "23", "50", "00", "00", "00"]])
    deliver(d, rpcReply('t":{"restart_required":false}}', 30))
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "a tail alone is not judged: ${d.events}")
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","r', 50))
    expect(d.lastValue("lastSettingsWrite") == "power limit 1800 W: accepted", "${d.events}")
}

check("plug settings: one setting at a time; error, foreign id, default response and silence each end as they should") {
    def d = newDriver(powerLimitWatts: 1500, powerOnState: "previous")
    knownPower(d, 0)
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"initial_state":"restore_last"}}}'], "only the first setting: ${rpcRequests(d)}")
    chunk(d, '{"id":7,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.state.rpcPending != null, "a reply to id 7 is not ours: ${d.state}")
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","error":{"code":-103,"mes')
    expect(d.lastValue("lastSettingsWrite") == "power-on state previous: refused (error -103)", "${d.events}")
    expect(d.logsMatching("WARN Test Plug: power-on state previous: refused").size() == 1 && d.state.plugSettings == null, "${d.logLines}")
    d.onHubCommand = null                                                   // from here on the plug acknowledges by hand
    d.advance(2_000)
    d.state.rpcPending.chunks.size().times { deliver(d, rpcWriteAck); d.advance(1_000) }                 // all but the last frame
    expect(rpcRequests(d)[1] == '{"id":2,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":1500}}}', "then the next setting: ${rpcRequests(d)}")
    deliver(d, [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
                options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
                command: "0B", direction: "01", data: ["02", "84"]])
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: refused (the plug answered unsupported manufacturer-specific command)", "${d.events}")
    d.advance(60_000)
    expect(rpcRequests(d).size() == 2, "refused settings wait for the next Save: ${rpcRequests(d)}")
    def late = newDriver()
    late.setBluetooth("on"); late.advance(2_000)                            // every frame was acknowledged
    deliver(late, catchall("FC01", "0B", ["02", "84"], "C001") + [sourceEndpoint: "EF"])
    expect(late.state.rpcPending != null && late.lastValue("lastSettingsWrite") == null, "no frame is waiting for it: ${late.events}")
    def e = newDriver(powerLimitWatts: 1200)
    knownPower(e, 0)
    e.updated(); e.advance(30_000 + 25_000)
    expect(e.lastValue("lastSettingsWrite") == null && rpcRequests(e).size() == 2, "silence: asked once more first: ${rpcRequests(e)}")
    e.advance(25_000)
    expect(e.lastValue("lastSettingsWrite") == "power limit 1200 W: unconfirmed (no readable answer in 2 tries; run sendSettings to send it again)" && e.state.plugSettings == null, "${e.events}")
    expect(e.sentCommands().count { it.contains("000200} {0xC001}") } >= 2, "it polled for the reply: ${e.hubCommands}")
}

check("plug settings: a second apply while a write is in flight waits for it") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.updated(); d.advance(30_000)
    d.settings.powerLimitWatts = 1400
    d.applyPlugSettings()
    expect(rpcRequests(d).size() == 1 && d.dueAt.applyPlugSettings == d.clockMs + 30_000, "still one request, retried in 30 s: ${rpcRequests(d)} ${d.dueAt}")
}

check("plug settings: a limit outside 100..1800 W or malformed is ignored with a warning, and never set below what the plug is drawing") {
    [50, 5000, 0, "1,500", "lots"].each { def bad ->
        def d = newDriver(powerLimitWatts: bad)
        knownPower(d, 0)
        d.updated(); d.advance(30_000)
        expect(rpcRequests(d).isEmpty(), "${bad}: ${rpcRequests(d)}")
        expect(d.logsMatching("WARN Test Plug: powerLimitWatts = ${bad} is not a number from 100 to 1800").size() == 1, "${bad}: ${d.logLines}")
    }
    def h = newDriver(powerLimitWatts: 1200)
    giveUnits(h, UNITS_020000FF)
    deliver(h, frame("0006", "0000", "10", "01"))
    deliver(h, frame("0B04", "050B", "29", hex(1150, 4)))
    h.updated(); h.advance(30_000)
    expect(rpcRequests(h).isEmpty(), "not sent under a 1150 W load: ${rpcRequests(h)}")
    expect(h.lastValue("lastSettingsWrite") == "power limit 1200 W: not sent (the plug is drawing 1150.0 W and would switch itself off)", "${h.events}")
}

check("bluetooth: on enables RPC over Bluetooth through BLE.SetConfig, confirmed by the reply; the relay is not touched") {
    def d = newDriver(powerLimitWatts: null)
    d.setBluetooth("on")
    expect(rpcRequests(d) == ['{"id":1,"method":"BLE.SetConfig","params":{"config":{"rpc":{"enable":true}}}}'], "${rpcRequests(d)}")
    d.advance(2_000)                                                        // the first poll
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("bluetooth") == "on" && d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: accepted", "${d.events}")
    expect(d.zigbee.switchCommands.isEmpty() && !d.sentCommands().any { it.contains("0x0006 0x0") && it.startsWith("he cmd") }, "the relay is not touched")
    d.advance(5_000)
    expect(rpcRequests(d).size() == 1, "no settings follow when none are set: ${rpcRequests(d)}")
}

check("bluetooth: off clears rpc.enable; a refusal is reported; a write in flight blocks it") {
    def d = newDriver()
    d.setBluetooth("off")
    expect(rpcRequests(d) == ['{"id":1,"method":"BLE.SetConfig","params":{"config":{"rpc":{"enable":false}}}}'], "${rpcRequests(d)}")
    d.setBluetooth("on")
    expect(rpcRequests(d).size() == 1 && d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: not sent (another write is in progress; try again in a minute)", "${d.events}")
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","error":{"code":-103,"mes')
    expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth off: refused (error -103)" && d.lastValue("bluetooth") == null, "${d.events}")
    d.setBluetooth("on")
    d.advance(50_000)
    expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: unconfirmed (no readable answer in 2 tries; run setBluetooth again)", "${d.lastValue('lastSettingsWrite')}")
    expect(!d.state.wanted, "Bluetooth is a command, not a preference: nothing wanted: ${d.state.wanted}")
}

check("plug settings: a silent first try is asked once more under the same id, so either answer counts") {
    // 2026-10-15: Bluetooth on to plug A got no readable answer, the same request a minute later was accepted in 3 s.
    def d = newDriver()
    d.setBluetooth("on")
    d.advance(25_000)
    List<String> req = rpcRequests(d)
    expect(req.size() == 2 && req[1] == req[0] && req[0].startsWith('{"id":1,'), "the same request, the same id: ${req}")
    d.advance(2_000)
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.state.rpcPending != null, "an answer to another id is not ours")
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: accepted" && d.lastValue("bluetooth") == "on", "${d.events}")
}

check("plug settings: each TxData chunk waits for the plug to acknowledge the write before it") {
    // 2026-10-15 10:25: chunks sent 150 ms apart reached plug B scrambled; it answered error -103 for "config".
    def d = newDriver()
    d.onHubCommand = null
    d.device.updateDataValue("softwareBuild", "1.7.1")                                       // before 2.0.0 the request is long enough for three chunks
    d.setBluetooth("on")
    String json = '{"id":1,"method":"BLE.SetConfig","params":{"config":{"enable":true,"rpc":{"enable":true}}}}'
    Closure fc01 = { d.sentCommands().findAll { it.contains("0xFC01") } }
    expect(fc01().size() == 1 && fc01()[0].contains("02010023" + String.format("%02X", json.length()) + "000000"), "TxCtl alone: ${fc01()}")
    d.advance(5_000)
    expect(fc01().size() == 1, "nothing more without an acknowledgement, no polling yet: ${fc01()}")
    [1, 2, 3].each { int n ->
        deliver(d, rpcWriteAck)
        expect(fc01().size() == n, "not at once: ${fc01()}")
        d.advance(1_000)
        expect(fc01().size() == n + 1 && fc01()[n].contains("02000042"), "chunk ${n} after acknowledgement ${n}: ${fc01()}")
    }
    expect(rpcRequests(d) == [json], "${rpcRequests(d)}")
    d.advance(5_000)
    expect(fc01().size() == 3 + 1, "no poll before the last chunk is acknowledged: ${fc01()}")
    deliver(d, rpcWriteAck)
    d.advance(2_000)
    expect(fc01().size() == 4 + 2 && fc01()[4].endsWith("000200} {0xC001}"), "then it reads RxCtl: ${fc01()}")
    Long due = d.dueAt.rpcTimeout
    deliver(d, rpcWriteAck)
    expect(fc01().size() == 6 && d.dueAt.rpcTimeout == due, "a duplicate acknowledgement sends nothing, moves nothing: ${fc01()} ${d.dueAt}")
}

check("plug settings: a stalled request (an acknowledgement lost) is asked again after 25 s") {
    def d = newDriver()
    d.onHubCommand = null
    d.setBluetooth("on")
    deliver(d, rpcWriteAck)
    d.advance(26_000)                                                                        // the first chunk after 1 s, then 25 s of silence
    expect(rpcRequests(d).size() == 1, "the lost acknowledgement may still arrive: quiet first")
    d.advance(10_000)
    expect(rpcRequests(d).size() == 2 && rpcRequests(d)[1] == "", "a fresh TxCtl, same id: ${d.sentCommands()}")
    expect(d.state.rpcPending.id == 1 && d.state.rpcPending.attempt == 2 && d.state.rpcPending.sent == 0, "${d.state.rpcPending}")
}

check("recorded: plug B's error -103, its opening cut short at \"e, is refused, not left unjudged") {
    // 2026-10-15 10:25 from plug B (fw 2.0.1): RxCtl 112; RxData the opening cut to 50 bytes ending in ","e,
    // then ":{"code":-103,"message":"Missing or bad argum. The plug's own id in src is replaced by a made-up one.
    def d = newDriver()
    d.setBluetooth("on")
    d.advance(2_000)
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","e', 50))
    expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: refused (error, its code cut off)", "the opening alone is enough: ${d.events}")
    def e = newDriver()
    e.setBluetooth("on")
    e.advance(2_000)
    deliver(e, rpcReply('":{"code":-103,"message":"Missing or bad argum', 50))
    deliver(e, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","e', 50))
    expect(e.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: refused (error -103)", "with the code ahead of it: ${e.events}")
    def f = newDriver()
    f.setBluetooth("on")
    f.advance(25_000 + 2_000)                                               // the first try went out whole and unanswered; the repeat polled
    deliver(f, rpcReply('":{"code":-103,"message":"Missing or bad argum', 50))
    deliver(f, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","e', 50))
    expect(f.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: unconfirmed (the repeat was refused, error -103, but the plug may have applied the first try, whose answer is missing)", "${f.events}")
}

// --------------------------------------------------------------------------- Wi-Fi (WOR-781)

/** A catchall on FC02, Shelly's Wi-Fi setup cluster, as the plugs send them from endpoint 0xEF. */
def wifiFrame = { String command, List data ->
    [raw: "catchall", profileId: "C001", clusterId: "FC02", clusterInt: 0xFC02, sourceEndpoint: "EF", destinationEndpoint: "01",
     options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true, manufacturerId: "1490",
     command: command, direction: "01", data: data]
}
def wifiAck = { String status = "00" -> wifiFrame("04", [status]) }
def textBytes = { String s -> s.getBytes("UTF-8").collect { String.format("%02X", it & 0xFF) } }
def wifiStatusReply = { String status, String ip, String network = null ->
    wifiFrame("01", ["00", "00", "00", "42", String.format("%02X", status.length())] + textBytes(status) +
                    ["01", "00", "00", "42", String.format("%02X", ip.length())] + textBytes(ip) +
                    (network == null ? [] : ["05", "00", "00", "42", String.format("%02X", network.length())] + textBytes(network)))
}
/** Every FC02 frame sent so far, as [ZCL command, body]. */
def wifiSent = { drv ->
    drv.sentCommands().findAll { it.contains(" 0xFC02 ") }.collect { String c ->
        def m = c =~ /\{049014[0-9A-F]{2}([0-9A-F]{2})([0-9A-F]*)\}/
        m.find() ? [m.group(1), m.group(2)] : null
    }
}

/** The plug acknowledges n Wi-Fi writes, one by one; the next frame goes 2 s after each. */
def acked = { drv, int n -> n.times { deliver(drv, wifiAck()); drv.advance(2_000) } }
/** An earlier setup's write went out this instant (and was refused): the next setup waits for a quiet channel. */
def justWrote = { drv ->
    drv.setWifi("Old Net", "longenough1")
    deliver(drv, wifiFrame("04", ["87", "06", "00"]))
}

check("wifi: setWifi sends Action 0, enable and the network, the password, then Action 1, each after an acknowledgement") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    expect(wifiSent(d) == [["02", "0200" + "20" + "00"]], "Action 0 alone, resetting the staged values before they are edited: ${wifiSent(d)}")
    expect(d.sentCommands().every { !it.contains(" 0xFC02 ") || it.startsWith("he raw 0x1A2B 1 0xEF 0xFC02 {049014") && it.endsWith("} {0xC001}") }, "endpoint EF, Shelly's profile and manufacturer code")
    d.advance(5_000)
    expect(wifiSent(d).size() == 1, "nothing more without an acknowledgement")
    acked(d, 1)
    expect(wifiSent(d)[1] == ["02", "0400" + "10" + "01" + "0500" + "42" + "08" + hexOfText("Home Net")], "enable and the network, no DHCP: ${wifiSent(d)}")
    acked(d, 1)
    expect(wifiSent(d)[2] == ["02", "0600" + "42" + "10" + hexOfText("correct horse 42")], "then the password: ${wifiSent(d)}")
    acked(d, 1)
    expect(wifiSent(d)[3] == ["02", "0200" + "20" + "01"], "then Action 1: ${wifiSent(d)}")
    deliver(d, wifiAck())
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: accepted (checking the connection: wifiStatus and wifiIp show when it has joined)", "${d.events}")
    expect(d.state.wifiPending == null && d.dueAt.wifiTimeout == null && driverClass.WIFI_FRAMES.isEmpty(), "${d.state} ${d.dueAt}")
    expect(d.zigbee.switchCommands.isEmpty() && !d.sentCommands().any { it.contains("0x0006 0x0") && it.startsWith("he cmd") }, "the relay is not touched")
}

check("wifi: the password reaches the plug and nothing else: no log line, event or state holds it") {
    def d = newDriver(logEnable: true)
    String pw = "Zq7!secret pw"
    String hexPw = hexOfText(pw)
    List<String> states = []
    d.setWifi("Home Net", pw)
    states << groovy.json.JsonOutput.toJson(d.state)                    // while the password frame waits
    4.times { acked(d, 1); states << groovy.json.JsonOutput.toJson(d.state) }
    d.advance(60_000)
    expect(d.sentCommands().any { it.contains(hexPw) }, "positive control: the password did go to the plug")
    String seen = d.logLines.join("\n") + "\n" + states.join("\n") + "\n" + groovy.json.JsonOutput.toJson(d.state) + "\n" + d.events.collect { "${it.value} ${it.descriptionText}" }.join("\n")
    expect(!seen.contains(pw) && !seen.toUpperCase().contains(hexPw), "the password shows up outside the frame sent to the plug")
}

check("wifi: an open network sends no password; a bad name or password is not sent; a second setWifi waits") {
    def d = newDriver()
    d.setWifi("Cafe", "")
    acked(d, 2)
    expect(wifiSent(d)[2] == ["02", "0600" + "42" + "00"], "an empty password, so the plug forgets the old one: ${wifiSent(d)}")
    d.setWifi("Other", "longenough1")
    expect(wifiSent(d).size() == 3 && d.lastValue("lastSettingsWrite") == "Wi-Fi Other: not sent (another Wi-Fi write is in progress; try again in a minute)", "${d.events}")
    acked(d, 1)
    expect(wifiSent(d)[3] == ["02", "0200" + "20" + "01"], "then Action 1: ${wifiSent(d)}")
    deliver(d, wifiAck())
    expect(d.lastValue("lastSettingsWrite")?.startsWith("Wi-Fi Cafe: accepted"), "the first one still completes: ${d.events}")
    def e = newDriver()
    e.setWifi("", "longenough1")
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi: not sent (the network name must be 1 to 32 bytes)", "${e.events}")
    e.setWifi("x" * 33, "longenough1")
    e.setWifi("Home", "short")
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi Home: not sent (a password has 8 to 63 characters; leave it empty for an open network)", "${e.events}")
    e.setWifi("Home", "p" * 64)
    expect(wifiSent(e).isEmpty() && e.state.wifiPending == null && e.eventsNamed("lastSettingsWrite").size() == 4, "nothing sent: ${wifiSent(e)}")
}

check("recorded: plug A refused a DHCP write as read-only; a refusal names the attribute and ends the attempt") {
    // 2026-10-15 11:24 from plug A on 1.3.0, whose first write still carried DHCP (0x0003)
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    deliver(d, wifiFrame("04", ["88", "03", "00"]))
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: refused (attribute 0003: read-only attribute)", "${d.events}")
    expect(d.state.wifiPending == null && driverClass.WIFI_FRAMES.isEmpty() && wifiSent(d).size() == 1, "nothing more sent: ${wifiSent(d)}")
}

check("wifi: a refused write or no acknowledgement ends the attempt and drops its frames") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    deliver(d, wifiFrame("04", ["87", "06", "00"]))                    // INVALID_VALUE for attribute 0006
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: refused (attribute 0006: invalid value)", "${d.events}")
    expect(d.state.wifiPending == null && driverClass.WIFI_FRAMES.isEmpty() && wifiSent(d).size() == 1, "${d.state}")
    def e = newDriver()
    e.setWifi("Home Net", "correct horse 42")
    deliver(e, wifiAck())
    e.advance(33_000)
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: unconfirmed (not every write was acknowledged in 30 s; run setWifi again)", "${e.events}")
    expect(e.state.wifiPending == null && driverClass.WIFI_FRAMES.isEmpty(), "${e.state}")
    deliver(e, wifiAck())
    expect(wifiSent(e).size() == 2, "a late acknowledgement sends nothing: ${wifiSent(e)}")
}

check("wifi: Status and IP are read back after Action 1 until the plug has an address, at most 4 times") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    acked(d, 4)
    d.advance(10_000)
    List s = wifiSent(d)
    expect(s.size() == 6 && s[4] == ["00", "0000" + "0100"] && s[5] == ["00", "0500"], "a read of Status and IP, the SSID in its own frame, no write: ${s}")
    deliver(d, wifiStatusReply("connecting", ""))
    expect(d.lastValue("wifiStatus") == "connecting" && d.lastValue("wifiIp") == "none" && d.dueAt.wifiRead != null, "${d.events} ${d.dueAt}")
    d.advance(15_000)
    expect(wifiSent(d).size() == 8, "read again 15 s later: ${wifiSent(d)}")
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))    // RFC 5737 documentation address
    expect(d.lastValue("wifiStatus") == "got ip" && d.lastValue("wifiIp") == "192.0.2.44", "${d.events}")
    expect(d.dueAt.wifiRead == null && d.state.wifiReadsLeft == null, "no more reads once it has an address: ${d.dueAt}")
    def e = newDriver()
    e.setWifi("Home Net", "")
    acked(e, 4)
    e.advance(120_000)
    expect(wifiSent(e).count { it[0] == "00" } == 8 && e.dueAt.wifiRead == null, "gives up after 4 reads: ${wifiSent(e)}")
}

check("recorded: plug A (fw 2.0.0) answers Status connecting, IP 0.0.0.0: no address yet, so the reads go on") {
    // 2026-10-15 11:22 from plug A on 1.3.0, as the driver decoded it; its SSID attribute was not read yet.
    def d = newDriver()
    d.setWifi("Home Net", "")
    acked(d, 4)                                                          // Action 0, network, the empty password, Action 1
    d.advance(10_000)
    deliver(d, wifiStatusReply("connecting", "0.0.0.0", ""))
    expect(d.lastValue("wifiStatus") == "connecting" && d.lastValue("wifiIp") == "none" && d.lastValue("wifiNetwork") == "none", "${d.events}")
    expect(d.dueAt.wifiRead != null, "still reading: ${d.dueAt}")
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))       // RFC 5737 documentation address
    expect(d.lastValue("wifiIp") == "192.0.2.44" && d.lastValue("wifiNetwork") == "Home Net" && d.dueAt.wifiRead == null, "${d.events} ${d.dueAt}")
}

check("wifi: Configure and Refresh only read Status and IP: no Action write, no quiet window; unsupported is remembered") {
    def d = newDriver()
    List<String> c = d.configure()
    expect(!c.any { it.contains(" 0xFC02 ") } && d.dueAt.wifiRead == d.clockMs + 3_000, "nothing of FC02 queued on the hub: ${c} ${d.dueAt}")
    d.advance(3_000)
    expect(wifiSent(d) == [["00", "0000" + "0100"]], "a read, which leaves what another app staged alone: ${wifiSent(d)}")
    expect(d.state.wifiBusyMs == null, "a read opens no quiet window: ${d.state.wifiBusyMs}")
    d.setWifi("Home Net", "correct horse 42")
    expect(d.dueAt.wifiStart == null && wifiSent(d).last() == ["02", "0200" + "20" + "00"], "Action 0 only now, before editing: ${wifiSent(d)}")
    def e = newDriver()
    expect(!e.refresh().any { it.contains(" 0xFC02 ") } && e.dueAt.wifiRead == e.clockMs + 1_000, "${e.dueAt}")
    e.setWifi("Home Net", "correct horse 42")
    e.advance(1_000)
    expect(wifiSent(e).count { it[0] == "02" } == 1, "the only write is the setup's own Action 0: ${wifiSent(e)}")
    def f = newDriver()
    deliver(f, wifiFrame("01", ["00", "00", "86", "01", "00", "86"]))
    f.refresh()
    expect(f.state.wifiSupported == false && f.dueAt.wifiRead == null, "not read again: ${f.state} ${f.dueAt}")
    f.configure()
    expect(f.state.wifiSupported == null && f.dueAt.wifiRead != null, "Configure asks again: ${f.dueAt}")
}

check("recorded: plug B's 81-byte success to request id 14, its opening cut on the quote before result, is accepted (ids now stay below 10: a src one character longer stands in for the digit)") {
    // 2026-10-15 14:02 from plug B (fw 2.0.1): RxCtl 81; RxData 46 of the first 50 bytes, ending in ,"; then the
    // 31-byte tail lt":{"restart_required":false}}. One more digit in the id than on 2026-10-15 09:36 moves the cut
    // one character earlier, from the r of result onto the quote. The plug's own id in src is replaced by a made-up one.
    def d = newDriver(powerLimitWatts: 1800)
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d)[0].startsWith('{"id":1,'), "${rpcRequests(d)}")
    rpcLength(d, 81)                                                        // as the plug reported it before the chunks
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "the opening alone names no outcome: ${d.events}")
    deliver(d, rpcReply('lt":{"restart_required":false}}', 31))
    expect(d.lastValue("lastSettingsWrite") == "power limit 1800 W: accepted", "${d.events}")
    def e = newDriver(powerLimitWatts: 1800)                                // an error cut the same way
    e.updated(); e.advance(32_000)
    deliver(e, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))
    deliver(e, rpcReply('r":{"code":-103,"message":"Missing or bad argum', 50))
    expect(e.state.rpcPending != null && e.lastValue("lastSettingsWrite") == null, "a tail decides nothing without the reply length: ${e.events}")
    rpcLength(e, 112)                                                       // not the one length a success for id 14 has
    expect(e.lastValue("lastSettingsWrite") == "power limit 1800 W: refused (error -103)", "${e.events}")
}

check("trip: three button presses (on, off 0.8 s later, on) at 0 W are not a trip; a physical on under load still is") {
    // 2026-10-15 11:04 from plug B: on [physical], off [physical] 0.85 s later, on [physical] 0.56 s later, nothing plugged in.
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(850)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == null && d.logsMatching("switched itself off").isEmpty(), "a person at the button: ${d.events}")
    d.advance(560)
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1500, 4)))
    d.advance(3_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "a physical on that drew 1500 W and dropped out 3 s later is a trip: ${d.events}")
}

check("plug settings: a pending write older than its timeouts is forgotten; a fresh one still blocks") {
    def d = newDriver()
    d.state.rpcPending = [id: 3, key: "power_limit", value: 1500, polls: 0, at: d.clockMs - 80_000]   // its timeout job is gone
    d.setBluetooth("on")
    expect(rpcRequests(d) == ['{"id":1,"method":"BLE.SetConfig","params":{"config":{"rpc":{"enable":true}}}}'], "sent after forgetting the stale write: ${rpcRequests(d)}")
    expect(d.logsMatching("WARN Test Plug: forgetting a settings write that never finished").size() == 1, "${d.logLines}")
    def e = newDriver()
    e.state.rpcPending = [id: 3, key: "power_limit", value: 1500, polls: 0, at: e.clockMs - 10_000]
    e.setBluetooth("on")
    expect(rpcRequests(e).isEmpty() && e.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: not sent (another write is in progress; try again in a minute)", "${e.events}")
    def w = newDriver()
    w.state.wifiPending = [network: "Old", at: w.clockMs - 90_000]
    w.setWifi("Home Net", "correct horse 42")
    expect(w.state.wifiPending?.network == "Home Net" && w.logsMatching("forgetting a Wi-Fi write that never finished").size() == 1, "${w.state} ${w.logLines}")
}

check("plug settings: a chunk before the first poll is ignored; a retry keeps its request id so a late answer counts") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.updated(); d.advance(30_000)                                           // sent and acknowledged, not yet polled
    chunk(d, 'lt":{"restart_required":false}}')
    expect(d.state.rpcPending != null && d.state.rpcPending.tail == null && d.lastValue("lastSettingsWrite") == null, "a repeated tail of an earlier answer is dropped: ${d.state.rpcPending}")
    d.advance(2_000)                                                         // the first poll
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: accepted", "${d.events}")
    def e = newDriver()
    e.setBluetooth("on")
    e.advance(25_000)                                                        // no answer: asked once more
    List<String> req = rpcRequests(e)
    expect(req.size() == 2 && req[1] == req[0], "the same request, the same id: ${req}")
    e.advance(2_000)
    chunk(e, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(e.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: accepted" && e.lastValue("bluetooth") == "on", "${e.events}")
}

check("configure: forgets the Bluetooth attribute, which only mirrors what the driver last sent") {
    def d = newDriver()
    d.setBluetooth("on"); d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("bluetooth") == "on", "${d.events}")
    d.configure()
    expect(d.device.deletedStates.contains("bluetooth"), "${d.device.deletedStates}")
}

check("decoding: a float, a long string or a bitmap does not hide the attributes after it; an unknown type is logged") {
    def d = newDriver(logEnable: true)
    giveUnits(d, UNITS_020000FF)
    deliver(d, catchall("0B04", "01", ["00", "0F", "00", "39", "00", "00", "80", "3F", "05", "05", "00", "21", "B8", "2E"]))   // a float, then voltage 11960
    expect(d.lastValue("voltage").toString() == "119.6", "the voltage after a float is read: ${d.events}")
    deliver(d, catchall("0B04", "01", ["01", "0F", "00", "44", "02", "00", "41", "42", "05", "05", "00", "21", "4C", "2F"]))   // a long string "AB", then 12108
    expect(d.lastValue("voltage").toString() == "121.1", "the voltage after a long string is read: ${d.events}")
    deliver(d, catchall("0B04", "01", ["03", "0F", "00", "1B", "01", "02", "03", "04", "05", "05", "00", "21", "4C", "2F"]))   // a 32-bit bitmap
    expect(d.eventsNamed("voltage").size() == 3, "the voltage after a bitmap32 is read: ${d.events}")
    deliver(d, catchall("0B04", "01", ["02", "0F", "00", "E2", "01", "02", "03", "04"]))
    expect(d.logsMatching("0B04/0F02 has type 0xE2, which this driver does not decode").size() == 1, "${d.logLines}")
}

check("led: the LED preferences go out as one PLUGS_UI.SetConfig after the other settings, and not again once accepted") {
    def d = newDriver(powerLimitWatts: 1500, ledMode: "switch", ledOnColor: "green", ledOffColor: "red", ledBrightness: 50,
                      ledNightMode: "on", ledNightFrom: "22:00", ledNightTo: "06:00", ledNightBrightness: 10)
    knownPower(d, 0)
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":1500}}}'], "the power limit first: ${rpcRequests(d)}")
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    d.advance(2_000)
    String led = groovy.json.JsonOutput.toJson([id: 2, method: "PLUGS_UI.SetConfig", params: [config: [leds: [mode: "switch",
        colors: ["switch:0": [on: [rgb: [0, 100, 0], brightness: 50], off: [rgb: [100, 0, 0], brightness: 50]], power: [brightness: 50]],
        night_mode: [enable: true, brightness: 10, active_between: ["22:00", "06:00"]]]]]])
    expect(rpcRequests(d)[1] == led, "then the LED settings: ${rpcRequests(d)[1]}")
    d.advance(2_000)
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "LED settings: accepted" && d.state.plugSettings.led.mode == "switch", "${d.events} ${d.state.plugSettings}")
    d.updated(); d.advance(60_000)
    expect(rpcRequests(d).size() == 2, "nothing is sent again: ${rpcRequests(d)}")
    d.settings.ledOffColor = "blue"
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d).size() == 3 && rpcRequests(d)[2].contains('"off":{"rgb":[0,0,100],"brightness":50}'), "a changed colour goes out: ${rpcRequests(d)[2]}")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

check("led: every LED preference at keep sends nothing; a bad night time falls back; night mode off sends enable false") {
    def d = newDriver(powerLimitWatts: null)
    d.updated(); d.advance(40_000)
    expect(!d.sentCommands().any { it.contains("0xFC01") }, "${d.hubCommands}")
    def e = newDriver(powerLimitWatts: null, ledNightMode: "on", ledNightFrom: "25:99", ledNightTo: "7:00", ledNightBrightness: 0)
    e.updated(); e.advance(32_000)
    expect(rpcRequests(e) == ['{"id":1,"method":"PLUGS_UI.SetConfig","params":{"config":{"leds":{"night_mode":{"enable":true,"brightness":0,"active_between":["22:00","06:00"]}}}}}'], "${rpcRequests(e)}")
    def f = newDriver(powerLimitWatts: null, ledNightMode: "off", ledMode: "off")
    f.updated(); f.advance(32_000)
    expect(rpcRequests(f) == ['{"id":1,"method":"PLUGS_UI.SetConfig","params":{"config":{"leds":{"mode":"off","night_mode":{"enable":false}}}}}'], "${rpcRequests(f)}")
}

check("plug settings: a cutoff is not retried once the load rose or the preference moved on, and waits for a power reading") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 100)
    d.updated(); d.advance(30_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":500}}}'], "${rpcRequests(d)}")
    deliver(d, frame("0006", "0000", "10", "01")); knownPower(d, 1500)                       // no answer, and the load rose
    d.advance(25_000)
    expect(rpcRequests(d).size() == 1 && d.lastValue("lastSettingsWrite") == "power limit 500 W: unconfirmed (all of it was sent, the answer is missing, and it is not sent again: the plug is drawing 1500.0 W and would switch itself off)", "${d.events}")
    def e = newDriver(powerLimitWatts: 500)
    knownPower(e, 100)
    e.updated(); e.advance(30_000)
    e.settings.remove("powerLimitWatts")                                                     // cleared and saved meanwhile
    e.advance(25_000)
    expect(rpcRequests(e).size() == 1 && e.lastValue("lastSettingsWrite") == "power limit 500 W: unconfirmed (all of it was sent, the answer is missing, and it is not sent again: the preference changed in the meantime)", "${e.events}")
    def f = newDriver(powerLimitWatts: 500)                                                  // never reported its draw
    f.updated(); f.advance(30_000)
    expect(rpcRequests(f).isEmpty() && f.lastValue("lastSettingsWrite") == "power limit 500 W: not sent (the plug has not reported its power draw yet; refresh, then run sendSettings)", "${f.events}")
    def g = newDriver(powerLimitWatts: 1800)                                                 // the maximum cannot undercut a load
    g.updated(); g.advance(30_000)
    expect(rpcRequests(g).size() == 1, "${rpcRequests(g)}")
}

check("wifi: a setup waits 10 s after the last Wi-Fi write and ignores an acknowledgement it did not earn") {
    def d = newDriver()
    justWrote(d)
    d.setWifi("Home Net", "correct horse 42")
    expect(!wifiSent(d).any { it[0] == "02" && it[1].startsWith("0400") }, "nothing sent yet: ${wifiSent(d)}")
    expect(d.dueAt.wifiStart == d.clockMs + 11_000 && d.dueAt.wifiTimeout == d.clockMs + 41_000, "${d.dueAt}")
    deliver(d, wifiAck())                                                                    // a late answer to the earlier write
    expect(d.state.wifiPending.sent == 0 && !wifiSent(d).any { it[1].startsWith("0400") }, "a stray acknowledgement sends nothing: ${wifiSent(d)}")
    d.advance(11_000)
    expect(wifiSent(d).size() == 2 && d.state.wifiPending.sent == 1, "then the setup starts, with its own Action 0: ${wifiSent(d)}")
    d.advance(2_000)
    acked(d, 4)
    expect(d.lastValue("lastSettingsWrite")?.startsWith("Wi-Fi Home Net: accepted"), "${d.events}")
}

check("configure: a feature the plug reports after the reporting setup ran gets its reporting as well") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.configure()
    deliver(d, frame("0006", "0000", "10", "00"))                                           // the plug is there
    d.advance(8_000)
    expect(!d.logLines.last().contains("lightLevel"), "not yet known: ${d.logLines.last()}")
    deliver(d, frame("FC21", "0000", "20", "01", null, "01"))                                // answered 12 s in
    expect(d.dueAt.applyReporting == d.clockMs + 3_000, "${d.dueAt}")
    d.advance(3_000)
    expect(d.logLines.findAll { it.contains("reporting every") }.last().contains("lightLevel"), "${d.logLines}")
    deliver(d, frame("0B04", "0510", "28", "5F", null, "01"))
    expect(d.dueAt.applyReporting == d.clockMs + 3_000, "power factor too: ${d.dueAt}")
}

check("trip: a load that dropped to idle minutes ago is not a trip when a person switches the plug off") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1700, 4)))
    d.advance(120_000)
    deliver(d, frame("0B04", "050B", "29", hex(50, 4)))
    d.advance(300_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == null, "${d.events}")
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1700, 4)))
    d.advance(300_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "still under load: ${d.events}")
}

check("firmware: a firmware change probes the optional features again") {
    def d = newDriver()
    d.device.data.firmwareMT = "1490-1852-020000FF"
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0000", "4000", "42", "2.0.1", null, "01"))
    d.state.lightLevelSupported = false; d.state.powerFactorSupported = false; d.state.wifiSupported = false; d.state.startUpWritable = false
    d.hubCommands.clear()
    deliver(d, frame("0000", "4000", "42", "2.2.0", null, "01"))
    expect(d.state.lightLevelSupported == null && d.state.powerFactorSupported == null && d.state.wifiSupported == null && d.state.startUpWritable == null, "${d.state}")
    d.advance(3_000)                                                                         // the Wi-Fi read is the driver's own send
    expect(d.sentCommands().any { it.contains("0xFC21") } && d.sentCommands().any { it.contains("0x0B04 0x0510") } && d.sentCommands().any { it.contains(" 0xFC02 ") }, "probed again: ${d.hubCommands}")
}

check("wifi: a network name with non-ASCII characters reads back as typed") {
    def d = newDriver()
    deliver(d, wifiFrame("01", ["00", "00", "00", "42", "06", "67", "6F", "74", "20", "69", "70",
                                "05", "00", "00", "42", "05", "43", "61", "66", "C3", "A9"]))              // "got ip", "Café"
    expect(d.lastValue("wifiNetwork") == "Café", "${d.lastValue('wifiNetwork')}")
}

check("trip: a 0 W report right before the off does not hide a protection trip; a drop minutes earlier still clears it") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(2000, 4)))
    d.advance(60_000)                                                                        // past the quick window
    deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                                       // the plug cut the load
    d.advance(1_500)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("at up to 2000 W"), "${d.events}")
    def e = newDriver()
    giveUnits(e, UNITS_020000FF)
    e.on(); e.advance(500); deliver(e, frame("0006", "0000", "10", "01"))
    deliver(e, frame("0B04", "050B", "29", hex(2000, 4)))
    e.advance(60_000)
    deliver(e, frame("0B04", "050B", "29", hex(0, 4)))
    e.advance(120_000)                                                                       // idle for two minutes, then a person
    deliver(e, frame("0006", "0000", "10", "00"))
    expect(e.lastValue("tripCount") == null, "${e.events}")
}

check("wifi: a stale error during the quiet wait does not cancel a setup that has not started") {
    def d = newDriver()
    justWrote(d)
    int before = d.eventsNamed("lastSettingsWrite").size()
    d.setWifi("Home Net", "correct horse 42")
    deliver(d, wifiFrame("04", ["88", "03", "00"]))                                           // a late refusal of the earlier write
    deliver(d, wifiFrame("0B", ["02", "84"]))                                                 // and a late default response
    expect(d.state.wifiPending?.network == "Home Net" && d.eventsNamed("lastSettingsWrite").size() == before, "still staged: ${d.events}")
    d.advance(11_000)
    deliver(d, wifiFrame("04", ["88", "03", "00"]))                                           // now it is about this setup
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: refused (attribute 0003: read-only attribute)", "${d.events}")
}

check("trip: the load is judged on recent readings: 1700 W, then idle, then 900 W is no trip; 600 W at a confirmed 500 W cutoff is") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1700, 4)))
    d.advance(60_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))
    d.advance(60_000); deliver(d, frame("0B04", "050B", "29", hex(900, 4)))
    d.advance(60_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == null, "900 W is no trip at 1800 W, whatever it drew before: ${d.events}")
    def e = newDriver(powerLimitWatts: 500)
    giveUnits(e, UNITS_020000FF)
    e.state.plugSettings = [power_limit: 500]
    e.on(); e.advance(500); deliver(e, frame("0006", "0000", "10", "01"))
    deliver(e, frame("0B04", "050B", "29", hex(1700, 4)))
    e.advance(60_000); deliver(e, frame("0B04", "050B", "29", hex(0, 4)))
    e.advance(60_000); deliver(e, frame("0B04", "050B", "29", hex(600, 4)))
    e.advance(60_000); deliver(e, frame("0006", "0000", "10", "00"))
    expect(e.lastValue("tripCount") == 1 && e.lastValue("lastTrip")?.contains("at up to 600 W"), "${e.events}")
}

check("plug settings: a stale tail of an earlier reply cannot confirm the next request; a success has one exact length") {
    def d = newDriver(powerLimitWatts: 1500, powerOnState: "previous")
    knownPower(d, 0)
    d.updated(); d.advance(32_000)                                                           // id 1: the power-on state
    rpcLength(d, 81)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc0000011","')                               // cut on the quote before result (a src one character longer)
    expect(d.state.rpcPending != null, "an opening cut there names no outcome")
    chunk(d, 'lt":{"restart_required":false}}')
    expect(d.lastValue("lastSettingsWrite") == "power-on state previous: accepted", "81 bytes is exactly a success for id 1 and that src: ${d.events}")
    d.advance(2_000)                                                                         // id 2: the cutoff, sent and acknowledged
    d.advance(2_000)                                                                         // its first poll
    rpcLength(d, 112)                                                                        // the plug's answer is an error
    chunk(d, 'lt":{"restart_required":false}}')                                              // a repeat of reply 1's tail, late
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc0000011","')
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == "power-on state previous: accepted", "112 bytes is no success: ${d.events}")
    chunk(d, 'r":{"code":-103,"message":"Missing or bad argum')
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: refused (error -103)", "${d.events}")
}

check("plug settings: a cutoff needs a power reading since the last switch-on, in the plug's own watts") {
    def d = newDriver(powerLimitWatts: 500)
    giveUnits(d, UNITS_020000FF)
    knownPower(d, 0)                                                                         // read while off
    d.advance(5_000)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    d.updated(); d.advance(30_000)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite") == "power limit 500 W: not sent (no power reading since the plug was told to switch on; refresh, then run sendSettings)", "${d.events}")
    knownPower(d, 100)
    d.sendSettings()
    expect(rpcRequests(d).size() == 1, "sent once the draw is known: ${rpcRequests(d)}")
    def b = newDriver(powerLimitWatts: 500)                                                  // switched on at the plug itself
    giveUnits(b, UNITS_020000FF)
    deliver(b, frame("0006", "0000", "10", "00"))
    knownPower(b, 0)
    b.advance(5_000); deliver(b, frame("0006", "0000", "10", "01"))
    b.updated(); b.advance(30_000)
    expect(rpcRequests(b).isEmpty() && b.lastValue("lastSettingsWrite") == "power limit 500 W: not sent (no power reading since the plug was switched on; refresh, then run sendSettings)", "${b.events}")
    def e = newDriver(powerLimitWatts: 800, powerAdjustPct: -20)
    giveUnits(e, UNITS_020000FF)
    deliver(e, frame("0006", "0000", "10", "01"))
    deliver(e, frame("0B04", "050B", "29", hex(880, 4)))
    expect(e.lastValue("power").toString() == "704.0", "shown with the adjustment: ${e.lastValue('power')}")
    e.updated(); e.advance(30_000)
    expect(rpcRequests(e).isEmpty() && e.lastValue("lastSettingsWrite") == "power limit 800 W: not sent (the plug is drawing 880.0 W and would switch itself off)", "judged on the plug's watts: ${e.events}")
}

check("plug settings: a default response to a read is not a refusal; one to a write is") {
    def d = newDriver()
    knownPower(d, 0)
    d.onHubCommand = null                                                                    // the write stays unacknowledged
    d.setBluetooth("on"); d.advance(2_000)
    deliver(d, catchall("FC01", "0B", ["00", "86"], "C001") + [sourceEndpoint: "EF"])                                 // a poll's read answered unsupported attribute
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "still waiting: ${d.events}")
    deliver(d, catchall("FC01", "0B", ["02", "84"], "C001") + [sourceEndpoint: "EF"])
    expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: refused (the plug answered unsupported manufacturer-specific command)", "${d.events}")
    def w = newDriver()
    w.setWifi("Home Net", "correct horse 42")
    deliver(w, wifiFrame("0B", ["00", "86"]))                                                // a refresh's read failed
    expect(w.state.wifiPending?.network == "Home Net", "still staged: ${w.events}")
    deliver(w, wifiFrame("0B", ["02", "84"]))
    expect(w.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: refused (the plug answered unsupported manufacturer-specific command)", "${w.events}")
}

check("plug settings: a slow transfer that keeps being acknowledged is not restarted") {
    def d = newDriver(powerLimitWatts: null, ledMode: "switch", ledOnColor: "green", ledOffColor: "red", ledBrightness: 50, ledNightMode: "on")
    d.onHubCommand = null
    d.updated(); d.advance(30_000)
    int frames = d.state.rpcPending.chunks.size() + 1                                        // TxCtl and the chunks
    expect(frames >= 6, "a long request: ${frames} writes")
    frames.times { d.advance(5_000); deliver(d, rpcWriteAck) }                               // 5 s per acknowledgement
    d.advance(2_000)
    expect(rpcRequests(d).size() == 1 && d.state.rpcPending != null, "no retry while progress is made: ${rpcRequests(d)}")
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "LED settings: accepted", "${d.events}")
}

check("switch: a report that is neither 00 nor 01 is ignored") {
    def d = newDriver(logEnable: true)
    deliver(d, frame("0006", "0000", "10", "00"))
    deliver(d, frame("0006", "0000", "10", "FF"))
    expect(d.lastValue("switch") == "off" && d.eventsNamed("switch").size() == 1, "${d.events}")
    expect(d.logsMatching("switch: FF is not an on/off value, ignored").size() == 1, "${d.logLines}")
}

check("plug settings: the RPC id wraps from 9 to 1; Configure keeps what the plug accepted") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.state.rpcId = 9
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":1500}}}'], "${rpcRequests(d)}")
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.state.plugSettings == [power_limit: 1500], "${d.state}")
    d.configure()
    expect(d.state.plugSettings == [power_limit: 1500] && d.state.startUpOnOff == null, "not sent again: ${d.state}")
}

check("trip: plug A's sequence of 2026-10-13 19:10 (on, 1986 W, off 2 s later by the plug) counts as a trip") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on()
    d.advance(500)
    deliver(d, frame("0006", "0000", "10", "01"))                                             // on [digital]
    d.advance(1_300)
    deliver(d, frame("0B04", "0505", "21", hex(11440, 4), [more("0508", "21", hex(17349, 4)), more("050B", "29", hex(1986, 4))]))
    d.advance(1_100)
    deliver(d, frame("0006", "0000", "10", "00"))                                             // off, not from the hub
    expect(d.eventsNamed("switch").last().type == "physical", "${d.eventsNamed('switch')}")
    expect(d.lastValue("tripCount") == 1, "one trip: ${d.events}")
    expect(d.lastValue("lastTrip") == "switched itself off 2 s after it was switched on, at up to 1986 W (limit 1800 W): likely its overcurrent or overpower protection",
           "${d.lastValue('lastTrip')}")
    expect(d.logsMatching("WARN Test Plug: switched itself off").size() == 1, "${d.logLines}")
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(2_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 2 && d.eventsNamed("lastTrip").size() == 2, "the second trip counts too: ${d.events}")
}

check("trip: a button press long after on at a light load is not a trip; a hub-sent off never is") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(300, 4)))
    d.advance(600_000)
    deliver(d, frame("0006", "0000", "10", "00"))                                             // physical, 10 min later, 300 W
    expect(d.lastValue("tripCount") == null, "no trip: ${d.events}")
    d.on(); d.advance(1_000); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1750, 4)))
    d.off(); d.advance(1_000); deliver(d, frame("0006", "0000", "10", "00"))                  // digital, even right after on
    expect(d.lastValue("tripCount") == null, "a commanded off is not a trip: ${d.events}")
}

check("trip: an off at 90% of the confirmed cutoff counts even long after on; a refused preference does not count") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1750, 4)))
    d.advance(600_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("(limit 1800 W)"), "${d.events}")
    def e = newDriver(powerLimitWatts: 500)
    giveUnits(e, UNITS_020000FF)
    e.state.plugSettings = [power_limit: 500]                                               // the plug confirmed 500 W
    e.on(); e.advance(500); deliver(e, frame("0006", "0000", "10", "01"))
    deliver(e, frame("0B04", "050B", "29", hex(600, 4)))
    e.advance(600_000)
    deliver(e, frame("0006", "0000", "10", "00"))
    expect(e.lastValue("tripCount") == 1 && e.lastValue("lastTrip")?.contains("(limit 500 W)"), "${e.events}")
    def f = newDriver(powerLimitWatts: 500)                                                  // asked for 500 W; the plug still has 1800
    giveUnits(f, UNITS_020000FF)
    f.state.plugSettings = [power_limit: 1800]
    f.on(); f.advance(500); deliver(f, frame("0006", "0000", "10", "01"))
    deliver(f, frame("0B04", "050B", "29", hex(600, 4)))
    f.advance(600_000)
    deliver(f, frame("0006", "0000", "10", "00"))
    expect(f.lastValue("tripCount") == null, "600 W is no trip at the plug's real 1800 W cutoff: ${f.events}")
}

check("power factor: int8 hundredths, negative too; unsupported is remembered and not read again") {
    def d = newDriver()
    d.configure()
    expect(d.zigbee.reads.any { it.cluster == 0x0B04 && it.attrs == [0x0510] }, "probed on Configure: ${d.zigbee.reads}")
    deliver(d, frame("0B04", "0510", "28", "62", null, "01"))
    expect(d.lastValue("powerFactor").toString() == "0.98" && d.state.powerFactorSupported == true, "${d.events}")
    deliver(d, frame("0B04", "0510", "28", "9C", null, "01"))
    expect(d.lastValue("powerFactor").toString() == "-1.00", "${d.lastValue('powerFactor')}")
    giveUnits(d, UNITS_020000FF)
    d.applyReporting()
    expect(d.zigbee.reportingFor(0x0B04, 0x0510)?.type == 0x28 && d.zigbee.reportingFor(0x0B04, 0x0510).change == 5, "reported once supported: ${d.zigbee.reporting}")
    expect(d.refresh().any { it.contains("0x0B04 0x0510") }, "and refreshed")
    def e = newDriver()
    deliver(e, catchall("0B04", "01", ["10", "05", "86"]))
    expect(e.state.powerFactorSupported == false && e.logsMatching("does not offer 0B04/0510").size() == 1, "${e.state} ${e.logLines}")
    expect(!e.refresh().any { it.contains("0x0B04 0x0510") }, "not read again")
}

// --------------------------------------------------------------------------- refresh, logging

check("refresh: reads switch, the four electrical values, energy and build; units only while missing") {
    def d = newDriver()
    List<String> cmds = d.refresh()
    expect(d.zigbee.reads.any { it.cluster == 0x0B04 && it.attrs == [0x0505, 0x0508, 0x050B, 0x0300] }, "${d.zigbee.reads}")
    expect(d.zigbee.reads.any { it.cluster == 0x0006 } && d.zigbee.reads.any { it.cluster == 0x0702 && it.attrs == [0x0000] }, "${d.zigbee.reads}")
    expect(cmds.any { it.contains("0x0B04 0x0600") }, "units read while unknown: ${cmds}")
    giveUnits(d, UNITS_020000FF)
    expect(!d.refresh().any { it.contains("0x0B04 0x0600") }, "not once known")
    expect(d.zigbee.switchCommands.isEmpty(), "no relay command")
}

check("logging: debug only when enabled; descriptionText follows txtEnable; logsOff turns debug off") {
    def d = newDriver(txtEnable: false)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "050B", "29", hex(1028, 4)))
    expect(d.logLines.findAll { it.startsWith("INFO") || it.startsWith("DEBUG") }.isEmpty(), "quiet: ${d.logLines}")
    d.settings.logEnable = true
    d.settings.txtEnable = true
    d.updated()
    expect(d.dueAt.logsOff == d.clockMs + 1_800_000, "logsOff in 30 min: ${d.dueAt}")
    deliver(d, frame("0B04", "050B", "29", hex(1029, 4)))
    expect(!d.logsMatching("DEBUG Test Plug: parse:").isEmpty() && d.logsMatching("INFO Test Plug power is 1029.0 W").size() == 1, "${d.logLines}")
    deliver(d, frame("0B04", "050B", "29", hex(1029, 4)))
    expect(d.logsMatching("INFO Test Plug power is 1029.0 W").size() == 1, "an unchanged reading is not logged again: ${d.logLines}")
    d.logsOff()
    expect(d.device.updatedSettings.logEnable == [value: "false", type: "bool"], "${d.device.updatedSettings}")
}

check("parse: a message the hub could not map, or one for another cluster, is ignored quietly") {
    def d = newDriver()
    d.parse("never registered")
    deliver(d, frame("0004", "0000", "21", "0000"))
    deliver(d, catchall("0B04", "FF", ["00"]))
    expect(d.events.findAll { it.name != "healthStatus" }.isEmpty() && d.logLines.findAll { it.startsWith("WARN") }.isEmpty(), "${d.events} ${d.logLines}")
}

// --------------------------------------------------------------------------- fourth review (WOR-793, 1.4.4)

check("plug settings: the cutoff guard runs before every chunk: a load that rose or a preference that changed mid-transfer ends the write") {
    def d = newDriver(powerLimitWatts: 500)
    d.onHubCommand = null                                                                    // acknowledgements by hand
    knownPower(d, 100)
    d.updated(); d.advance(30_000)
    expect(d.state.rpcPending?.sent == 0 && d.state.rpcPending.chunks.size() == 3, "TxCtl out, nothing else: ${d.state.rpcPending}")
    deliver(d, rpcWriteAck)                                                                  // TxCtl acknowledged: the first chunk goes out
    d.advance(1_000)
    expect(d.state.rpcPending?.sent == 1 && rpcRequests(d)[0].length() == 40, "${d.state.rpcPending}")
    knownPower(d, 1500)                                                                      // the heater came on
    deliver(d, rpcWriteAck)                                                                  // the first chunk acknowledged
    d.advance(1_000)
    expect(d.state.rpcPending == null && d.lastValue("lastSettingsWrite") == "power limit 500 W: partially sent (the plug is drawing 1500.0 W and would switch itself off)", "${d.events}")
    expect(rpcRequests(d).size() == 1 && rpcRequests(d)[0].length() == 40, "the transfer stopped after one chunk: ${rpcRequests(d)}")
    expect(!d.state.wanted.containsKey("power_limit"), "not tried again before the next Save: ${d.state.wanted}")
    d.advance(60_000)
    expect(rpcRequests(d).size() == 1, "${rpcRequests(d)}")
    def e = newDriver(powerLimitWatts: 500)
    e.onHubCommand = null
    knownPower(e, 100)
    e.updated(); e.advance(30_000)
    deliver(e, rpcWriteAck)
    e.advance(1_000)
    e.settings.remove("powerLimitWatts")                                                     // cleared and saved meanwhile
    deliver(e, rpcWriteAck)
    e.advance(1_000)
    expect(e.state.rpcPending == null && e.lastValue("lastSettingsWrite") == "power limit 500 W: partially sent (the preference changed in the meantime)", "${e.events}")
    expect(e.pendingPlugSettings().power_limit == null, "nothing to send, the preference is gone: ${e.state.wanted}")
}

check("plug settings: a preference saved while the old write was still out is sent, not skipped with the old one") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 100)
    d.updated(); d.advance(30_000)                                                           // 500 W sent and acknowledged, no answer
    d.advance(10_000)
    d.settings.powerLimitWatts = 800; d.updated()                                            // saved 10 s in
    d.advance(15_000)                                                                        // the old write's 25 s run out
    expect(d.lastValue("lastSettingsWrite") == "power limit 500 W: unconfirmed (all of it was sent, the answer is missing, and it is not sent again: the preference changed in the meantime)", "${d.events}")
    expect(d.state.wanted.power_limit == 800, "the failure belongs to 500 W, not to the key: ${d.state.wanted}")
    d.advance(2_000)
    expect(rpcRequests(d).size() == 2 && rpcRequests(d)[1].contains('"power_limit":800'), "800 W goes out: ${rpcRequests(d)}")
}

check("plug settings: a cutoff needs a power reading from the current reporting period, not one from half an hour ago") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 100)
    d.advance(31 * 60_000 + 30_000)                                                          // only voltage since
    deliver(d, frame("0B04", "0505", "21", hex(12000, 4)))
    d.updated(); d.advance(30_000)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite") == "power limit 500 W: not sent (the plug's last power reading is 32 min old; refresh, then run sendSettings)", "${d.events}")
    knownPower(d, 100)
    d.sendSettings()
    expect(rpcRequests(d).size() == 1, "sent on a fresh reading: ${rpcRequests(d)}")
    def e = newDriver(powerLimitWatts: 500)
    knownPower(e, 100)
    e.advance(9 * 60_000)                                                                    // within the 10 min reporting period and its minute of grace
    e.updated(); e.advance(30_000)
    expect(rpcRequests(e).size() == 1, "a reading from this reporting period counts: ${rpcRequests(e)}")
}

check("plug settings: a reply judged from its tail is judged again when the length arrives after the text") {
    def d = newDriver(powerLimitWatts: 1800)
    d.updated(); d.advance(32_000)                                                           // id 1, polled
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))                       // a src one character longer
    deliver(d, rpcReply('lt":{"restart_required":false}}', 31))
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "without the length the tail proves nothing: ${d.events}")
    rpcLength(d, 81)
    expect(d.lastValue("lastSettingsWrite") == "power limit 1800 W: accepted", "judged as soon as the length arrives: ${d.events}")
    d.advance(30_000)
    expect(rpcRequests(d).size() == 1, "no retry: ${rpcRequests(d)}")
}

check("plug settings: a reply length before the first poll belongs to an earlier reply and is ignored") {
    def d = newDriver(powerLimitWatts: 1800)
    d.updated(); d.advance(30_000)                                                           // id 1 sent and acknowledged, not yet polled
    rpcLength(d, 81)                                                                         // a late answer to an earlier poll
    expect(d.state.rpcPending?.replyLength == null, "${d.state.rpcPending}")
    d.advance(2_000)                                                                         // the first poll
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))                       // a src one character longer
    deliver(d, rpcReply('lt":{"restart_required":false}}', 31))                              // a repeat of the earlier tail
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "not confirmed on a stale length: ${d.events}")
    rpcLength(d, 112)
    expect(d.state.rpcPending != null, "an error's length and a success tail do not add up: ${d.events}")
    deliver(d, rpcReply('r":{"code":-103,"message":"Missing or bad argum', 50))
    expect(d.lastValue("lastSettingsWrite") == "power limit 1800 W: refused (error -103)", "${d.events}")
}

check("plug settings: a late tail or length of the previous reply decides nothing about this one") {
    def d = newDriver(powerLimitWatts: 1500, powerOnState: "previous")
    knownPower(d, 0)
    d.updated(); d.advance(32_000)                                                           // id 1, the power-on state, polled
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","e', 50))              // refused; its tail is still out
    expect(d.lastValue("lastSettingsWrite") == "power-on state previous: refused (error, its code cut off)", "${d.events}")
    d.advance(2_000); d.advance(2_000)                                                       // id 2, the cutoff, sent and polled
    rpcLength(d, 112)
    deliver(d, rpcReply('":{"code":-103,"message":"Missing or bad argum', 50))               // reply 1's tail, answered late
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == "power-on state previous: refused (error, its code cut off)", "a tail decides nothing on its own: ${d.events}")
    deliver(d, rpcReply('{"id":2,"src":"shellyplugusg4-aabbcc000001","r', 50))
    expect(d.state.rpcPending != null, "reply 1's length says nothing about a restart: ${d.events}")
    rpcLength(d, 81)
    deliver(d, rpcReply('lt":{"restart_required":false}}', 31))
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: accepted", "its own length and tail do: ${d.events}")
    def e = newDriver()                                                                      // and the other way round
    e.setBluetooth("on"); e.advance(2_000)
    rpcLength(e, 81)
    deliver(e, rpcReply('lt":{"restart_required":false}}', 31))
    deliver(e, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc000001","e', 50))
    expect(e.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: refused (error, its code cut off)", "${e.events}")
}

check("trip: two 0 W reports before the off still show the load the plug cut") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(100, 4)))
    d.advance(60_000)                                                                        // past the quick window
    deliver(d, frame("0B04", "050B", "29", hex(2000, 4)))
    d.advance(5_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                     // the cut, reported
    d.advance(3_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                     // and read back
    d.advance(2_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("at up to 2000 W"), "${d.events}")
    expect(d.state.prevWatts == null && d.state.watts.size() == 4, "a few readings are kept: ${d.state.watts}")
}

check("configure: keeps the cutoff the plug confirmed, so a trip after Configure is judged against it") {
    def d = newDriver(powerLimitWatts: 500)
    giveUnits(d, UNITS_020000FF)
    knownPower(d, 100)
    d.updated(); d.advance(32_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.state.plugSettings == [power_limit: 500], "${d.state}")
    d.configure()
    expect(d.state.plugSettings == [power_limit: 500], "the plug still runs 500 W: ${d.state}")
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(600, 4)))
    d.advance(60_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("(limit 500 W)"), "${d.events}")
}

check("plug settings: a default response refusing the 0006/4003 write falls back to RPC; one to a read does not") {
    def d = newDriver(powerOnState: "on")
    deliver(d, frame("0006", "4003", "30", "00", null, "01"))
    d.updated(); d.advance(30_000)
    expect(d.zigbee.writes.size() == 1, "${d.zigbee.writes}")
    deliver(d, catchall("0006", "0B", ["02", "82"]))                                         // UNSUP_GENERAL_COMMAND to the write
    expect(d.lastValue("lastSettingsWrite") == "power-on state on: refused (0006/4003 write: unsupported general command; trying RPC)" && d.state.startUpWritable == false, "${d.events}")
    d.advance(2_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"initial_state":"on"}}}'], "${rpcRequests(d)}")
    def e = newDriver(powerOnState: "on")
    deliver(e, frame("0006", "4003", "30", "00", null, "01"))
    e.updated(); e.advance(30_000)
    deliver(e, catchall("0006", "0B", ["00", "82"]))                                         // to a read: not about the write
    expect(e.state.startUpPending != null && e.lastValue("lastSettingsWrite") == null, "${e.events}")
}

check("wifi: each frame gets its own 30 s to be acknowledged; three slow acknowledgements still complete the setup") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    4.times { d.advance(12_000); deliver(d, wifiAck()) }                                     // 48 s in all
    expect(d.lastValue("lastSettingsWrite")?.startsWith("Wi-Fi Home Net: accepted"), "${d.events}")
    def e = newDriver()
    e.setWifi("Home Net", "correct horse 42")
    deliver(e, wifiAck())
    e.advance(33_000)                                                                        // the second frame waits in vain
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: unconfirmed (not every write was acknowledged in 30 s; run setWifi again)", "${e.events}")
}

// --------------------------------------------------------------------------- fifth review (WOR-798, 1.4.5)

check("plug settings: request ids stay 1 to 9, so the cut-short opening always names the outcome on this plug") {
    def d = newDriver()
    (1..10).each { int n ->
        d.setBluetooth("on"); d.advance(2_000)
        expect(rpcRequests(d).last().startsWith('{"id":' + (((n - 1) % 9) + 1) + ','), "request ${n}: ${rpcRequests(d).last()}")
        chunk(d, '{"id":' + (((n - 1) % 9) + 1) + ',"src":"shellyplugusg4-aabbcc000001","r')  // 46 bytes: the r of result is in
        expect(d.lastValue("lastSettingsWrite") == "RPC over Bluetooth on: accepted" && d.state.rpcPending == null, "request ${n}: ${d.events.last()}")
    }
    expect(d.state.rpcId == 1, "wrapped: ${d.state.rpcId}")
}

check("plug settings: a tail-only success needs the exact length for the restart_required value the tail shows, with no one-byte tolerance") {
    def d = newDriver(powerLimitWatts: 1500, powerOnState: "previous")
    knownPower(d, 0)
    d.updated(); d.advance(32_000)                                                           // id 1, polled
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')                                 // accepted on its opening
    d.advance(2_000); d.advance(2_000)                                                       // id 2 sent and polled
    rpcLength(d, 80)                                                                         // reply 1's length (id 1, this plug's src), answered late
    chunk(d, 't":{"restart_required":false}}')                                               // and reply 1's tail
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc0000011","')                                // an opening cut on the quote (src one longer)
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == "power-on state previous: accepted", "80 is not 81: ${d.events}")
    rpcLength(d, 103)
    chunk(d, 'r":{"code":-103,"message":"Missing or bad argum')
    expect(d.lastValue("lastSettingsWrite") == "power limit 1500 W: refused (error -103)", "${d.events}")
    def e = newDriver(powerLimitWatts: 1800)                                                 // a true value is one byte shorter, and exact too
    e.updated(); e.advance(32_000)
    rpcLength(e, 80)
    deliver(e, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))
    deliver(e, rpcReply('lt":{"restart_required":true}}', 30))
    expect(e.lastValue("lastSettingsWrite")?.startsWith("power limit 1800 W: restart required ("), "${e.events}")
}

check("trip: the load counts only readings since the plug was switched on; an earlier cycle's 2000 W is not this cycle's") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(2000, 4)))
    d.advance(1_000); d.off(); d.advance(500); deliver(d, frame("0006", "0000", "10", "00"))   // the hub switched it off
    d.advance(1_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))
    d.advance(2_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                     // unplugged
    d.advance(3_000); deliver(d, frame("0006", "0000", "10", "01"))                          // the button: on
    d.advance(1_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                     // nothing plugged in
    d.advance(2_000); deliver(d, frame("0006", "0000", "10", "00"))                          // the button: off, 11 s after the 2000 W
    expect(d.lastValue("tripCount") == null, "an empty cycle is no trip: ${d.events}")
    d.advance(1_000); deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000); deliver(d, frame("0B04", "050B", "29", hex(1700, 4)))
    d.advance(20_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "a loaded cycle still is: ${d.events}")
}

check("upgrade from 1.4.3: the last reading counts for a trip before the first new report; Configure and Save keep the confirmed cutoff") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.state.lastWatts = 2000; d.state.lastWattsMs = d.clockMs; d.state.remove("watts")      // state as 1.4.3 left it
    d.advance(60_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("at up to 2000 W"), "${d.events}")
    def e = newDriver()
    giveUnits(e, UNITS_020000FF)
    e.state.plugSettings = [power_limit: 500]                                                // 1.4.3 confirmed 500 W, no copy yet
    e.state.remove("schema")
    e.configure()
    expect(e.state.plugSettings == [power_limit: 500], "${e.state}")
    e.on(); e.advance(500); deliver(e, frame("0006", "0000", "10", "01"))
    deliver(e, frame("0B04", "050B", "29", hex(600, 4)))
    e.advance(60_000); deliver(e, frame("0006", "0000", "10", "00"))
    expect(e.lastValue("tripCount") == 1 && e.lastValue("lastTrip")?.contains("(limit 500 W)"), "${e.events}")
    def f = newDriver()
    f.state.remove("schema"); f.state.cutoffWatts = 500                                     // Configure had cleared plugSettings
    f.updated()
    expect(f.state.plugSettings == [power_limit: 500] && f.state.cutoffWatts == null, "Save imports the copy: ${f.state}")
    def g = newDriver()
    g.state.remove("schema"); g.state.plugSettings = [power_limit: 500]; g.state.cutoffWatts = 1000                   // what the plug confirmed last wins
    g.configure()
    expect(g.state.plugSettings == [power_limit: 1000], "${g.state}")
}

check("wifi: a setup still being acknowledged is not forgotten as stale after 60 s") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    d.advance(25_000); deliver(d, wifiAck())                                                 // frame 2 at 25 s
    d.advance(25_000); deliver(d, wifiAck())                                                 // the password goes at 52 s
    d.advance(11_000); d.applyPlugSettings()                                                 // 61 s: the stale check runs
    expect(d.state.wifiPending?.network == "Home Net" && d.logsMatching("forgetting a Wi-Fi write").isEmpty(), "${d.state} ${d.logLines}")
    d.advance(14_000); deliver(d, wifiAck())                                                 // 75 s
    d.advance(5_000); deliver(d, wifiAck())                                                  // Action 1
    expect(d.lastValue("lastSettingsWrite")?.startsWith("Wi-Fi Home Net: accepted"), "${d.events}")
}

check("trip: a cycle whose one power report was parsed before its on report, or whose on report was lost, still counts its load") {
    def d = newDriver()                                                                      // the 2000 W report overtakes the on report
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "00"))
    deliver(d, frame("0B04", "050B", "29", hex(2000, 4)))
    d.advance(200); deliver(d, frame("0006", "0000", "10", "01"))                            // physical on, stamped after the reading
    d.advance(30_000); deliver(d, frame("0B04", "050B", "29", hex(0, 4)))                    // the cut
    d.advance(1_000); deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("at up to 2000 W"), "${d.events}")
    def e = newDriver()                                                                      // the on report was lost: the driver still shows off
    giveUnits(e, UNITS_020000FF)
    deliver(e, frame("0006", "0000", "10", "00"))
    deliver(e, frame("0B04", "050B", "29", hex(2000, 4)))
    e.advance(300_000); deliver(e, frame("0006", "0000", "10", "01"))                        // a read-back shows on, 5 min in
    e.advance(60_000); deliver(e, frame("0006", "0000", "10", "00"))                         // the plug cuts out, no new report (steady load)
    expect(e.lastValue("tripCount") == 1, "the reading of this reporting period is the load: ${e.events}")
    def f = newDriver()                                                                      // but not a reading from before the period
    giveUnits(f, UNITS_020000FF)
    deliver(f, frame("0006", "0000", "10", "00"))
    deliver(f, frame("0B04", "050B", "29", hex(2000, 4)))
    f.advance(720_000); deliver(f, frame("0006", "0000", "10", "01"))                        // 12 min later
    f.advance(60_000); deliver(f, frame("0006", "0000", "10", "00"))
    expect(f.lastValue("tripCount") == null, "a 13 min old reading says nothing: ${f.events}")
    def g = newDriver()                                                                      // nor when the on itself is older than the period
    giveUnits(g, UNITS_020000FF)
    deliver(g, frame("0B04", "050B", "29", hex(2000, 4)))
    g.advance(100); deliver(g, frame("0006", "0000", "10", "01"))
    g.advance(700_000); deliver(g, frame("0006", "0000", "10", "00"))                        // silent for longer than it reports
    expect(g.lastValue("tripCount") == null, "${g.events}")
    def h = newDriver()                                                                      // nor a reading at the on, once reports are overdue
    giveUnits(h, UNITS_020000FF)
    deliver(h, frame("0B04", "050B", "29", hex(2000, 4)))
    deliver(h, frame("0006", "0000", "10", "01"))
    h.advance(700_000); deliver(h, frame("0006", "0000", "10", "00"))
    expect(h.lastValue("tripCount") == null, "${h.events}")
}

check("plug settings: a reply to another request drops its length too, so it cannot confirm this request's cut opening") {
    def d = newDriver(powerLimitWatts: 1800)
    d.updated(); d.advance(32_000)                                                           // id 1, polled
    rpcLength(d, 81)                                                                         // an earlier reply's length, answered late
    deliver(d, rpcReply('{"id":7,"src":"shellyplugusg4-aabbcc0000011","r', 50))               // and its opening: not ours
    expect(d.state.rpcPending?.replyLength == null && d.state.rpcPending?.head == null, "${d.state.rpcPending}")
    deliver(d, rpcReply('{"id":1,"src":"shellyplugusg4-aabbcc0000011","', 50))                // ours, cut on the quote (src one longer)
    deliver(d, rpcReply('lt":{"restart_required":false}}', 31))                              // the earlier reply's tail
    expect(d.state.rpcPending != null && d.lastValue("lastSettingsWrite") == null, "no length of our own yet: ${d.events}")
    rpcLength(d, 103)
    deliver(d, rpcReply('r":{"code":-103,"message":"Missing or bad argum', 50))
    expect(d.lastValue("lastSettingsWrite") == "power limit 1800 W: refused (error -103)", "${d.events}")
}

// --------------------------------------------------------------------------- 1.5.0: auto-off timer, current and voltage limits, wifiOff

check("metadata: 1.5.0 adds the auto-off, current limit and voltage limit preferences, empty by default, and a Wi-Fi off command") {
    def d = newDriver()
    def md = d.metadataRecord
    ["autoOffSeconds", "currentLimitAmps", "voltageLimitVolts"].each { String name ->
        expect(md.inputNamed(name) != null && md.inputNamed(name).defaultValue == null, "${name}: ${md.inputNamed(name)}")
    }
    expect(md.inputNamed("autoOffSeconds").range == "0..86400" && md.inputNamed("currentLimitAmps").range == "1..15" && md.inputNamed("voltageLimitVolts").range == "100..300", "${md.inputs}")
    expect(md.commands.contains("wifiOnOff"), "${md.commands}")
}
check("metadata: one Wi-Fi tile with on and off to choose from, no separate wifiOn and wifiOff") {
    def md = newDriver().metadataRecord
    List args = md.commandArgs["wifiOnOff"]
    expect(args?.size() == 1 && args[0].type == "ENUM" && args[0].constraints == ["on", "off"], "${args}")
    expect(!md.commands.contains("wifiOn") && !md.commands.contains("wifiOff"), "${md.commands}")
}
check("wifiOnOff: on and off in any case, everything else is refused and nothing is sent") {
    [null, "", "true", "toggle"].each { String bad ->
        def d = newDriver()
        d.wifiOnOff(bad)
        expect(rpcRequests(d).isEmpty() && d.state.rpcPending == null, "${bad}: ${rpcRequests(d)}")
        expect(d.lastValue("lastSettingsWrite") == "Wi-Fi: not sent (use on or off)" && d.logsMatching("WARN Test Plug: wifiOnOff").size() == 1, "${bad}: ${d.events} ${d.logLines}")
    }
    def d = newDriver()
    d.wifiOnOff(" On ")
    expect(rpcRequests(d) == ['{"id":1,"method":"WiFi.SetConfig","params":{"config":{"sta":{"enable":true}}}}'], "${rpcRequests(d)}")
}

check("metadata: 1.6.0 declares no power limit default, so a new install keeps the plug's own protection") {
    def d = newDriver()
    def md = d.metadataRecord
    expect(md.inputNamed("powerLimitWatts").defaultValue == null && md.inputNamed("powerLimitWatts").range == "100..1800", "${md.inputNamed('powerLimitWatts')}")
    expect(md.inputNamed("powerLimitWatts").description.contains("1800 W (resistive load)"), "${md.inputNamed('powerLimitWatts')}")
    expect(!d.settings.containsKey("powerLimitWatts"), "${d.settings}")
}

check("plug settings: the auto-off timer goes out as auto_off plus its delay, 0 turns it off, empty leaves the plug alone, a delay beyond a day is ignored") {
    def d = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"auto_off":true,"auto_off_delay":600}}}'], "${rpcRequests(d)}")
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "auto-off after 600 s: accepted" && d.state.plugSettings.auto_off == 600, "${d.events} ${d.state.plugSettings}")
    d.settings.autoOffSeconds = 0
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d).last() == '{"id":2,"method":"Switch.SetConfig","params":{"id":0,"config":{"auto_off":false}}}', "0 turns the timer off: ${rpcRequests(d)}")
    d.advance(2_000)
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "auto-off off: accepted" && d.state.plugSettings.auto_off == 0, "${d.events} ${d.state.plugSettings}")
    def e = newDriver(powerLimitWatts: null)
    e.updated()
    e.advance(30_000)
    expect(rpcRequests(e).isEmpty(), "empty sends nothing: ${rpcRequests(e)}")
    def c = newDriver(powerLimitWatts: null, autoOffSeconds: 90000)
    c.updated()
    c.advance(30_000)
    expect(rpcRequests(c).isEmpty() && c.logsMatching("autoOffSeconds = 90000 is not a number from 0 to 86400").size() == 1, "${rpcRequests(c)} ${c.logLines}")
    [d, e, c].each { expect(it.zigbee.switchCommands.isEmpty(), "the relay is not touched") }
}

check("trip: an off when the auto-off timer the driver set is due is logged as the timer, not counted as a trip; an early off under load still is") {
    def d = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    giveUnits(d, UNITS_020000FF)
    d.updated()
    d.advance(30_000)
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.state.plugSettings.auto_off == 600, "positive control: the timer was accepted: ${d.state.plugSettings}")
    d.on()
    d.advance(500)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(597_000)
    deliver(d, frame("0B04", "050B", "29", hex(1986, 4)))
    d.advance(500)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.eventsNamed("switch").last().type == "physical", "the off is still a physical off: ${d.eventsNamed('switch')}")
    expect(d.lastValue("tripCount") == 1 && d.logsMatching("the auto-off timer was also due").size() == 1, "597.5 s under 1986 W: counted, and said to be ambiguous: ${d.logLines}")
    d.on()
    d.advance(500)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_300)
    deliver(d, frame("0B04", "050B", "29", hex(1986, 4)))
    d.advance(1_100)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.logsMatching("WARN Test Plug: switched itself off").size() == 2 && d.lastValue("tripCount") == 2, "an off 2 s after the on under 1986 W is a trip: ${d.logLines}")
}

check("wifiOnOff off: sends WiFi.SetConfig with the station disabled, waits for another write, reads the Wi-Fi state back when accepted or unconfirmed") {
    def d = newDriver()
    d.wifiOnOff("off")
    expect(rpcRequests(d) == ['{"id":1,"method":"WiFi.SetConfig","params":{"config":{"sta":{"enable":false}}}}'], "${rpcRequests(d)}")
    expect(d.logsMatching("INFO Test Plug: turning Wi-Fi off").size() == 1, "${d.logLines}")
    d.wifiOnOff("off")
    expect(rpcRequests(d).size() == 1 && d.lastValue("lastSettingsWrite") == "Wi-Fi off: not sent (another write is in progress; try again in a minute)", "${d.events}")
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi off: accepted, checking the connection", "${d.events}")
    expect(d.state.wifiReadsLeft == 4 && d.dueAt.wifiRead == d.clockMs + 10_000, "the Wi-Fi state is read back: ${d.state} ${d.dueAt}")
    expect(!d.state.wanted, "a command is not a preference: ${d.state}")
    def t = newDriver()
    t.wifiOnOff("off")
    t.advance(50_000)
    expect(t.lastValue("lastSettingsWrite") == "Wi-Fi off: unconfirmed (no readable answer in 2 tries; run wifiOnOff again)", "${t.events}")
    expect(!t.state.wanted && t.state.wifiReadsLeft == 4 && t.dueAt.wifiRead == t.clockMs + 10_000, "read back after an unconfirmed off too, the plug may have run it: ${t.state} ${t.dueAt}")
    def w = newDriver()
    w.setWifi("Home Net", "correct horse 42")
    w.wifiOnOff("off")
    expect(rpcRequests(w).isEmpty() && w.lastValue("lastSettingsWrite") == "Wi-Fi off: not sent (a Wi-Fi setup is still being sent; try again in a minute)", "${w.events}")
    [d, t, w].each { expect(it.zigbee.switchCommands.isEmpty(), "the relay is not touched") }
}

check("plug settings: a current limit is held back under a load near it or without a reading, sent with a fresh reading under it, and 15 A needs no reading") {
    def d = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "0508", "21", hex(17349, 4)))
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d).isEmpty(), "${rpcRequests(d)}")
    expect(d.lastValue("lastSettingsWrite") == "current limit 10 A: not sent (the plug is drawing 17.349 A and would switch itself off)", "${d.events}")
    def n = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
    n.updated()
    n.advance(30_000)
    expect(rpcRequests(n).isEmpty() && n.lastValue("lastSettingsWrite") == "current limit 10 A: not sent (the plug has not reported its current yet; refresh, then run sendSettings)", "${n.events}")
    def s = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
    giveUnits(s, UNITS_020000FF)
    deliver(s, frame("0B04", "0508", "21", hex(2000, 4)))
    s.updated()
    s.advance(30_000)
    expect(rpcRequests(s) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"current_limit":10}}}'], "${rpcRequests(s)}")
    s.advance(2_000)
    chunk(s, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(s.lastValue("lastSettingsWrite") == "current limit 10 A: accepted" && s.state.plugSettings.current_limit == 10, "${s.events} ${s.state.plugSettings}")
    def c = newDriver(powerLimitWatts: null, currentLimitAmps: 20)
    c.updated()
    c.advance(30_000)
    expect(rpcRequests(c).isEmpty() && c.logsMatching("currentLimitAmps = 20 is not a number from 1 to 15").size() == 1, "20 A is over the plug's maximum: ${rpcRequests(c)} ${c.logLines}")
    def m = newDriver(powerLimitWatts: null, currentLimitAmps: 15)
    m.updated()
    m.advance(30_000)
    expect(rpcRequests(m) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"current_limit":15}}}'], "15 A needs no reading: ${rpcRequests(m)}")
    [d, n, s, c].each { expect(it.zigbee.switchCommands.isEmpty(), "the relay is not touched") }
}

check("plug settings: a voltage limit is held back while the mains is within 5% of it, without a reading or with a stale one, sent otherwise, and ignored outside 100 to 300 V") {
    def d = newDriver(powerLimitWatts: null, voltageLimitVolts: 110)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0505", "21", hex(11440, 4)))
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite") == "voltage limit 110 V: not sent (the mains is at 114.4 V and the plug would switch itself off at 110 V)", "${d.events}")
    def n = newDriver(powerLimitWatts: null, voltageLimitVolts: 130)
    n.updated()
    n.advance(30_000)
    expect(rpcRequests(n).isEmpty() && n.lastValue("lastSettingsWrite") == "voltage limit 130 V: not sent (the plug has not reported its voltage yet; refresh, then run sendSettings)", "${n.events}")
    def o = newDriver(powerLimitWatts: null, voltageLimitVolts: 130)
    giveUnits(o, UNITS_020000FF)
    deliver(o, frame("0B04", "0505", "21", hex(11440, 4)))
    o.advance(1_770_000)
    o.updated()
    o.advance(30_000)
    expect(rpcRequests(o).isEmpty() && o.lastValue("lastSettingsWrite") == "voltage limit 130 V: not sent (the plug's last voltage reading is 30 min old; refresh, then run sendSettings)", "${o.events}")
    def s = newDriver(powerLimitWatts: null, voltageLimitVolts: 130)
    giveUnits(s, UNITS_020000FF)
    deliver(s, frame("0B04", "0505", "21", hex(11440, 4)))
    s.updated()
    s.advance(30_000)
    expect(rpcRequests(s) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"voltage_limit":130}}}'], "${rpcRequests(s)}")
    s.advance(2_000)
    chunk(s, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(s.lastValue("lastSettingsWrite") == "voltage limit 130 V: accepted" && s.state.plugSettings.voltage_limit == 130, "${s.events} ${s.state.plugSettings}")
    def m = newDriver(powerLimitWatts: null, voltageLimitVolts: 118)
    giveUnits(m, UNITS_020000FF)
    deliver(m, frame("0B04", "0505", "21", hex(11440, 4)))
    m.updated()
    m.advance(30_000)
    expect(rpcRequests(m).isEmpty() && m.lastValue("lastSettingsWrite") == "voltage limit 118 V: not sent (the mains is at 114.4 V and the plug would switch itself off at 118 V)", "within 5% of the mains: ${m.events}")
    def c = newDriver(powerLimitWatts: null, voltageLimitVolts: 500)
    giveUnits(c, UNITS_020000FF)
    deliver(c, frame("0B04", "0505", "21", hex(11440, 4)))
    c.updated()
    c.advance(30_000)
    expect(rpcRequests(c).isEmpty() && c.logsMatching("voltageLimitVolts = 500 is not a number from 100 to 300").size() == 1, "over 300 V: ${rpcRequests(c)} ${c.logLines}")
    def l = newDriver(powerLimitWatts: null, voltageLimitVolts: 50)
    giveUnits(l, UNITS_020000FF)
    deliver(l, frame("0B04", "0505", "21", hex(11440, 4)))
    l.updated()
    l.advance(30_000)
    expect(rpcRequests(l).isEmpty() && l.logsMatching("voltageLimitVolts = 50 is not a number from 100 to 300").size() == 1, "${rpcRequests(l)} ${l.logLines}")
    [d, n, o, s, m, c, l].each { expect(it.zigbee.switchCommands.isEmpty(), "the relay is not touched") }
}

check("plug settings: the Switch.SetConfig fields go out one write at a time, power limit first, then auto-off, then the current limit") {
    def d = newDriver(powerLimitWatts: 1200, autoOffSeconds: 600, currentLimitAmps: 10)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0505", "21", hex(11440, 4), [more("0508", "21", hex(2000, 4)), more("050B", "29", hex(230, 4))]))
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.SetConfig","params":{"id":0,"config":{"power_limit":1200}}}'], "${rpcRequests(d)}")
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    d.advance(2_000)
    expect(rpcRequests(d).size() == 2 && rpcRequests(d)[1] == '{"id":2,"method":"Switch.SetConfig","params":{"id":0,"config":{"auto_off":true,"auto_off_delay":600}}}', "${rpcRequests(d)}")
    d.advance(2_000)
    chunk(d, '{"id":2,"src":"shellyplugusg4-aabbcc000001","r')
    d.advance(2_000)
    expect(rpcRequests(d).size() == 3 && rpcRequests(d)[2] == '{"id":3,"method":"Switch.SetConfig","params":{"id":0,"config":{"current_limit":10}}}', "${rpcRequests(d)}")
    d.advance(2_000)
    chunk(d, '{"id":3,"src":"shellyplugusg4-aabbcc000001","r')
    d.advance(60_000)
    expect(rpcRequests(d).size() == 3 && d.state.plugSettings == [power_limit: 1200, auto_off: 600, current_limit: 10], "nothing more: ${rpcRequests(d)} ${d.state.plugSettings}")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

check("trip: the auto-off timer is judged from the latest switch-on and the delay in force then, within a window; the marker survives Configure") {
    def timerOn = { int seconds, int id ->
        def x = newDriver(powerLimitWatts: null, autoOffSeconds: seconds)
        giveUnits(x, UNITS_020000FF)
        x.updated()
        x.advance(30_000)
        x.advance(2_000)
        chunk(x, '{"id":' + id + ',"src":"shellyplugusg4-aabbcc000001","r')
        expect(x.state.plugSettings.auto_off == seconds, "positive control: the timer was accepted: ${x.state.plugSettings}")
        x.on()
        x.advance(500)
        deliver(x, frame("0006", "0000", "10", "01"))
        return x
    }
    String timer600 = "INFO Test Plug: switched itself off by its auto-off timer (600 s after it was switched on)"
    // a repeated on restarts the plug's timer: an off 2 s after it is a trip, 600 s after the first on or not
    def d = timerOn(600, 1)
    d.advance(598_000)
    d.on()
    d.advance(500)
    deliver(d, frame("0B04", "050B", "29", hex(1986, 4)))
    d.advance(1_500)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.logsMatching(timer600).isEmpty(), "not the timer: ${d.logLines}")
    expect(d.logsMatching("WARN Test Plug: switched itself off under load, at up to 1986 W (limit 1800 W)").size() == 1 && d.lastValue("tripCount") == 1, "${d.logLines}")
    // an off 600 s after a repeated on is the timer, 900 s after the first on
    def e = timerOn(600, 1)
    e.advance(300_000)
    e.on()
    e.advance(500)
    deliver(e, frame("0B04", "050B", "29", hex(1986, 4)))
    e.advance(599_500)
    deliver(e, frame("0006", "0000", "10", "00"))
    expect(e.lastValue("tripCount") == 1 && e.logsMatching("the auto-off timer was also due").size() == 1, "${e.logLines}")
    // an off long after the timer was due is not the timer: the timer had fired already, or was not running
    def f = timerOn(600, 1)
    f.advance(699_000)
    deliver(f, frame("0B04", "050B", "29", hex(1986, 4)))
    f.advance(500)
    deliver(f, frame("0006", "0000", "10", "00"))
    expect(f.logsMatching(timer600).isEmpty() && f.lastValue("tripCount") == 1, "700 s after the on: ${f.logLines}")
    // the delay in force at the on counts: 60 s accepted while the plug runs on 600 s does not make an off at 61 s the timer
    def g = timerOn(600, 1)
    g.settings.autoOffSeconds = 60
    g.updated()
    g.advance(30_000)
    expect(rpcRequests(g).size() == 2 && rpcRequests(g)[1].contains('"auto_off_delay":60'), "${rpcRequests(g)}")
    g.advance(2_000)
    chunk(g, '{"id":2,"src":"shellyplugusg4-aabbcc000001","r')
    expect(g.state.plugSettings.auto_off == 60 && g.state.timerSeconds == 600, "${g.state.plugSettings} ${g.state.timerSeconds}")
    g.advance(28_000)
    deliver(g, frame("0B04", "050B", "29", hex(1986, 4)))
    g.advance(500)
    deliver(g, frame("0006", "0000", "10", "00"))
    expect(g.logsMatching("INFO Test Plug: switched itself off by its auto-off timer").isEmpty() && g.lastValue("tripCount") == 1, "61 s after the on: ${g.logLines}")
    g.on()
    g.advance(500)
    deliver(g, frame("0006", "0000", "10", "01"))
    g.advance(59_500)
    deliver(g, frame("0006", "0000", "10", "00"))
    expect(g.logsMatching("INFO Test Plug: switched itself off by its auto-off timer (60 s after it was switched on)").size() == 1 && g.lastValue("tripCount") == 1, "the new delay from the next on: ${g.logLines}")
    // Configure forgets the plug's settings, not the delay it confirmed: the running timer and the next one are still judged
    def h = timerOn(600, 1)
    h.advance(100_000)
    h.configure()
    expect(h.state.plugSettings?.auto_off == 600, "kept: ${h.state}")
    h.advance(499_500)
    deliver(h, frame("0006", "0000", "10", "00"))
    expect(h.logsMatching(timer600).size() == 1, "${h.logLines}")
    h.on()
    expect(h.state.timerSeconds == 600, "the next cycle still knows the delay: ${h.state.timerSeconds}")
    [d, e, f, g, h].each { expect(it.zigbee.switchCommands.every { it == "on" }, "only the test's own on commands: ${it.zigbee.switchCommands}") }
}

check("trip: an off while the plug carried at least 90% of the current limit it confirmed is an overcurrent trip; the limit survives Configure") {
    def limited = {
        def x = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
        giveUnits(x, UNITS_020000FF)
        deliver(x, frame("0B04", "0508", "21", hex(2000, 4)))
        x.updated()
        x.advance(30_000)
        x.advance(2_000)
        chunk(x, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
        expect(x.state.plugSettings.current_limit == 10, "positive control: the limit was accepted: ${x.state.plugSettings}")
        return x
    }
    def cycle = { x, int mA, int w ->
        x.on()
        x.advance(500)
        deliver(x, frame("0006", "0000", "10", "01"))
        x.advance(20_000)
        deliver(x, frame("0B04", "0508", "21", hex(mA, 4), [more("050B", "29", hex(w, 4))]))
        x.advance(1_000)
        deliver(x, frame("0B04", "0508", "21", hex(0, 4), [more("050B", "29", hex(0, 4))]))   // the load is cut before the off report
        x.advance(500)
        deliver(x, frame("0006", "0000", "10", "00"))
    }
    String text = "switched itself off under load, at up to 9.5 A (limit 10 A): likely its overcurrent protection"
    def d = limited()
    cycle(d, 9500, 1100)
    expect(d.logsMatching("WARN Test Plug: " + text).size() == 1 && d.lastValue("tripCount") == 1 && d.lastValue("lastTrip") == text, "${d.logLines} ${d.events}")
    d.configure()
    expect(d.state.plugSettings?.current_limit == 10, "kept: ${d.state}")
    cycle(d, 9500, 1100)
    expect(d.lastValue("tripCount") == 2, "judged against the kept limit after Configure: ${d.logLines}")
    def e = limited()
    cycle(e, 5000, 600)
    expect(e.logsMatching("WARN Test Plug: switched itself off").isEmpty() && e.lastValue("tripCount") == null, "5 A under a 10 A limit is no trip: ${e.logLines}")
    def n = newDriver(powerLimitWatts: null)
    giveUnits(n, UNITS_020000FF)
    cycle(n, 9500, 1100)
    expect(n.logsMatching("WARN Test Plug: switched itself off").isEmpty(), "9.5 A without a limit (15 A) is no trip: ${n.logLines}")
}

check("trip: an off while the mains was within 2% of the voltage limit the plug confirmed is an overvoltage trip; not without a limit or with a stale reading; the limit survives Configure") {
    def limited = {
        def x = newDriver(powerLimitWatts: null, voltageLimitVolts: 130)
        giveUnits(x, UNITS_020000FF)
        deliver(x, frame("0B04", "0505", "21", hex(11440, 4)))
        x.updated()
        x.advance(30_000)
        x.advance(2_000)
        chunk(x, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
        expect(x.state.plugSettings.voltage_limit == 130, "positive control: the limit was accepted: ${x.state.plugSettings}")
        return x
    }
    def cycle = { x, int cV, long gapMs ->
        x.on()
        x.advance(500)
        deliver(x, frame("0006", "0000", "10", "01"))
        x.advance(20_000)
        deliver(x, frame("0B04", "0505", "21", hex(cV, 4)))
        x.advance(gapMs)
        deliver(x, frame("0006", "0000", "10", "00"))
    }
    String text = "switched itself off at 128.0 V on the mains (limit 130 V): likely its overvoltage protection"
    def d = limited()
    cycle(d, 12800, 1_000)
    expect(d.logsMatching("WARN Test Plug: " + text).size() == 1 && d.lastValue("tripCount") == 1 && d.lastValue("lastTrip") == text, "${d.logLines} ${d.events}")
    d.configure()
    expect(d.state.plugSettings?.voltage_limit == 130, "kept: ${d.state}")
    cycle(d, 12800, 1_000)
    expect(d.lastValue("tripCount") == 2, "judged against the kept limit after Configure: ${d.logLines}")
    def e = limited()
    cycle(e, 12000, 1_000)
    expect(e.logsMatching("WARN Test Plug: switched itself off").isEmpty(), "120 V under a 130 V limit is no trip: ${e.logLines}")
    def s = limited()
    cycle(s, 12800, 1_770_000)
    expect(s.logsMatching("WARN Test Plug: switched itself off").isEmpty(), "a 30 min old reading does not count: ${s.logLines}")
    def n = newDriver(powerLimitWatts: null)
    giveUnits(n, UNITS_020000FF)
    cycle(n, 12800, 1_000)
    expect(n.logsMatching("WARN Test Plug: switched itself off").isEmpty(), "no limit, no overvoltage trip: ${n.logLines}")
}

check("wifiOnOff off: refused while a setWifi setup is staged for a quiet channel, not only while it is being sent") {
    def q = newDriver()
    justWrote(q)
    expect(q.state.wifiBusyMs == q.clockMs, "positive control: a Wi-Fi write just went out: ${q.state}")
    q.setWifi("Home Net", "correct horse 42")
    expect(q.state.wifiPending != null && q.state.wifiPending.sent == 0 && q.dueAt.wifiStart != null, "staged, not sent: ${q.state.wifiPending} ${q.dueAt}")
    q.wifiOnOff("off")
    expect(rpcRequests(q).isEmpty() && q.lastValue("lastSettingsWrite") == "Wi-Fi off: not sent (a Wi-Fi setup is still being sent; try again in a minute)", "${q.events}")
    expect(q.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

// --------------------------------------------------------------------------- 1.5.3 (WOR-1748)

/** The plug answers a read, which keeps it online but is no report. */
def answersRead = { drv -> deliver(drv, frame("0006", "0000", "10", "01", null, "01")) }

check("health: one or two lost pings do not mark the plug offline") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_920_000)
    d.healthCheck()
    d.advance(125_000)                                                  // the first two go unanswered, the third is out
    expect(d.sentCommands().count { it.startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000") } == 3, "three pings: ${d.hubCommands}")
    answersRead(d)
    d.advance(300_000)
    expect(d.eventsNamed("healthStatus").every { it.value == "online" } && d.logsMatching("offline").isEmpty(), "${d.events}")
    expect(d.state.healthPings == null && d.state.healthPingMs == null, "settled: ${d.state}")
}

check("reporting: set up again when the plug only answers reads, at most every 6 hours, never touching the relay") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.applyReporting()
    int before = d.zigbee.reporting.size()
    d.advance(1_740_000); answersRead(d); d.healthCheck()
    expect(d.zigbee.reporting.size() == before, "29 min without a report: not yet")
    d.advance(180_000); answersRead(d); d.healthCheck()
    int once = d.zigbee.reporting.size()
    expect(once > before && d.logsMatching("setting up reporting again").size() == 1, "32 min: set up again: ${d.logLines}")
    d.advance(3_600_000); answersRead(d); d.healthCheck()
    expect(d.zigbee.reporting.size() == once, "an hour later: not again")
    d.advance(18_060_000); answersRead(d); d.healthCheck()
    expect(d.zigbee.reporting.size() > once, "after 6 hours: again")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched: ${d.zigbee.switchCommands}")
}

check("reporting: also set up again when the plug is heard only through the health ping") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.applyReporting()
    d.advance(1_920_000); d.healthCheck()
    int before = d.zigbee.reporting.size()
    d.advance(3_000); answersRead(d)
    d.advance(60_000)
    expect(d.zigbee.reporting.size() > before, "${d.logLines}")
}

check("reporting: left alone after a report, right after an update from 1.5.2, and while a write is in flight") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    int before = d.zigbee.reporting.size()
    d.advance(1_860_000)
    deliver(d, frame("0006", "0000", "10", "01"))                        // every attribute has reported
    ["0505", "0508", "050B", "0300"].each { deliver(d, frame("0B04", it, "21", "0001")) }
    deliver(d, frame("0702", "0000", "25", "000000000001"))
    d.healthCheck()
    expect(d.zigbee.reporting.size() == before, "a fresh report: nothing to do")
    def e = newDriver()
    giveUnits(e, UNITS_020000FF)
    answersRead(e)
    e.state.remove("reportingSinceMs")
    e.healthCheck()
    expect(e.zigbee.reporting.isEmpty() && e.state.reportingSinceMs == e.clockMs, "1.5.2 kept no stamp: count from here: ${e.state}")
    ["rpcPending", "startUpPending", "wifiPending"].each { String key ->
        def f = newDriver()
    giveUnits(f, UNITS_020000FF)
        answersRead(f)
        f.state.reportingSinceMs = f.clockMs - 7_200_000L
        f.state[key] = [key: "led", at: f.clockMs]
        f.healthCheck()
        expect(f.zigbee.reporting.isEmpty(), "${key}: waits")
    }
}

/** A driver that set the power-on state to off, heard and reporting just now, its last daily read long ago. */
def powerOnSet = { Map state ->
    def d = newDriver(powerOnState: "off")
    deliver(d, frame("0006", "0000", "10", "01"))
    d.state.plugSettings = [initial_state: "off", led: "x"]
    d.state.putAll(state)
    d
}

check("power-on check: read once a day over 0006/4003; a change made elsewhere warns once and sends nothing until Save") {
    def d = powerOnSet(startUpOnOff: true)
    def reads = { d.zigbee.reads.count { it.cluster == 0x0006 && it.attrs == [0x4003] } }
    d.healthCheck()
    expect(reads() == 1 && rpcRequests(d).isEmpty(), "${d.zigbee.reads}")
    deliver(d, frame("0006", "4003", "30", "00", null, "01"))
    expect(d.logsMatching("changed outside Hubitat").isEmpty() && d.state.plugSettings.initial_state == "off", "same value: silent: ${d.logLines}")
    d.advance(900_000); answersRead(d); d.healthCheck()
    expect(reads() == 1, "not again the same day")
    d.advance(86_400_000)
    deliver(d, frame("0006", "0000", "10", "01")); d.healthCheck()
    expect(reads() == 2, "again a day later")
    2.times { deliver(d, frame("0006", "4003", "30", "01", null, "01")) }
    expect(d.logsMatching("the plug's power-on state is on, not off as this driver set it").size() == 1, "warned once: ${d.logLines}")
    expect(d.lastValue("powerOnState") == "on" && d.state.plugSettings == [led: "x"], "${d.state}")
    d.advance(60_000)
    expect(d.zigbee.writes.isEmpty() && rpcRequests(d).isEmpty() && d.zigbee.switchCommands.isEmpty(), "nothing sent: ${d.hubCommands}")
    d.updated(); d.advance(30_000)
    expect(d.zigbee.writes == [[cluster: 0x0006, attr: 0x4003, type: 0x30, value: 0x00]], "Save sends it again: ${d.zigbee.writes}")
}

check("power-on check: nothing is read when this driver never set a power-on state") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    d.healthCheck()
    expect(d.zigbee.reads.every { it.attrs != [0x4003] } && rpcRequests(d).isEmpty() && d.state.configReadMs == null, "${d.hubCommands}")
}

/** The plug's Switch.GetConfig reply, laid out as a real one, in the 46 of every 50 bytes Hubitat hands over. */
def configChunks = { String id, String value ->
    String text = '{"id":' + id + ',"src":"shellyplugusg4-aabbccddeeff","result":{"id":0, "name":"Test Plug 123","initial_state":"' + value + '", "auto_on":false,"auto_on_delay":60.00,"auto_off":false}}'
    assert text.indexOf('"initial_state"') == 84 + id.length()
    [text.length(), (0..<text.length()).step(50).collect { int at -> text.substring(at, Math.min(at + 46, text.length())) }]
}
def sendConfig = { drv, String id, String value ->
    def (int len, List chunks) = configChunks(id, value)
    chunks.each { deliver(drv, rpcReply(it as String, len)) }
}

check("power-on check: over RPC a value cut in the first reply is read whole in the second, and a change warns") {
    def d = powerOnSet(startUpOnOff: false)
    d.healthCheck()
    expect(rpcRequests(d) == ['{"id":1,"method":"Switch.GetConfig","params":{"id":0}}'], "${rpcRequests(d)}")
    expect(d.state.rpcPending != null, "waiting")
    d.advance(3_000)
    sendConfig(d, "1", "on")                                      // the pair falls on the bytes Hubitat drops
    expect(d.state.rpcPending != null && d.logsMatching("changed outside Hubitat").isEmpty(), "a cut value is not guessed: ${d.logLines}")
    d.advance(40_000)
    List<String> asked = rpcRequests(d)
    expect(asked.size() == 2 && asked[1] == '{"id":"' + "1".padRight(16, "-") + '","method":"Switch.GetConfig","params":{"id":0}}', "${asked}")
    sendConfig(d, '"' + "1".padRight(16, "-") + '"', "on")
    expect(d.state.rpcPending == null && d.lastValue("powerOnState") == "on", "${d.state} ${d.events}")
    expect(d.logsMatching("the plug's power-on state is on, not off as this driver set it").size() == 1, "${d.logLines}")
    expect(d.lastValue("lastSettingsWrite") == null && d.zigbee.switchCommands.isEmpty(), "a read is no settings write: ${d.events}")
}

check("power-on check: over RPC the same value, restore_last included, stays silent") {
    [off: "off", restore_last: "previous"].each { String raw, String shown ->
        def d = powerOnSet(startUpOnOff: false)
        d.state.plugSettings = [initial_state: shown]
        d.healthCheck()
        d.advance(3_000)
        sendConfig(d, "1", raw)
        if (d.state.rpcPending != null) {                         // cut: the next try moves the reply
            d.advance(30_000)
            sendConfig(d, '"' + "1".padRight(16, "-") + '"', raw)
        }
        expect(d.lastValue("powerOnState") == shown && d.logLines.every { !it.startsWith("WARN") }, "${raw}: ${d.events} ${d.logLines}")
        expect(d.state.plugSettings == [initial_state: shown] && d.state.rpcPending == null, "${d.state}")
    }
}

check("power-on check: an RPC read that gets no answer ends without a warning or a settings event") {
    def d = powerOnSet(startUpOnOff: false)
    d.healthCheck()
    d.advance(300_000)
    expect(d.state.rpcPending == null && d.lastValue("lastSettingsWrite") == null, "${d.state} ${d.events}")
    expect(d.logLines.every { !it.startsWith("WARN") } && d.state.plugSettings.initial_state == "off" && !d.state.unsure, "${d.logLines} ${d.state}")
}

check("power-on state: an RPC write the plug accepted is shown as powerOnState") {
    def d = newDriver(powerOnState: "off")
    d.state.startUpOnOff = false
    d.updated(); d.advance(32_000)
    expect(rpcRequests(d).size() == 1, "${rpcRequests(d)}")
    String reply = '{"id":1,"src":"shellyplugusg4-aabbccddeeff","result":{"restart_required":false}}'
    [0, 50].each { int at -> deliver(d, rpcReply(reply.substring(at, Math.min(at + 46, reply.length())), reply.length())) }
    expect(d.lastValue("lastSettingsWrite") == "power-on state off: accepted" && d.lastValue("powerOnState") == "off", "${d.events} ${d.logLines}")
}

// --------------------------------------------------------------------------- a plug that does not answer

def NOT_ANSWERING = "WARN Test Plug: the plug does not answer"

check("not answering: Configure on a silent plug gives one warning about the pairing, sets nothing up and marks it offline in about 3 minutes") {
    def d = newDriver()
    d.configure()
    d.advance(7_999)
    expect(d.logsMatching(NOT_ANSWERING).isEmpty(), "it gets 8 s to answer: ${d.logLines}")
    d.advance(1)
    expect(d.logsMatching(NOT_ANSWERING).size() == 1, "${d.logLines}")
    expect(d.logsMatching("has not reported its units").isEmpty(), "not about the units: ${d.logLines}")
    expect(d.zigbee.reportingFor(0x0B04, 0x050B) == null && d.logsMatching("reporting every").isEmpty(), "nothing is configured on a plug that is not there: ${d.logLines}")
    d.advance(179_000)
    expect(d.lastValue("healthStatus") != "offline", "three pings, a minute each: ${d.events}")
    d.advance(2_000)
    expect(d.lastValue("healthStatus") == "offline", "${d.events}")
    expect(d.logsMatching(NOT_ANSWERING).size() == 1, "said once: ${d.logLines}")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

check("not answering: a plug that answers Configure is set up without the warning and stays online") {
    def d = newDriver()
    d.configure()
    giveUnits(d, UNITS_020000FF)
    d.advance(8_000)
    expect(d.zigbee.reportingFor(0x0B04, 0x050B) != null, "reporting is set up")
    d.advance(200_000)
    expect(d.logsMatching(NOT_ANSWERING).isEmpty() && d.lastValue("healthStatus") == "online", "${d.logLines} ${d.events}")
    expect(d.logsMatching("its setup continues").isEmpty(), "nothing to resume: ${d.logLines}")
}

check("not answering: network housekeeping (ZDO) is not an answer") {
    def d = newDriver()
    d.configure()
    deliver(d, catchall("0000", "00", ["01", "2A", "1B"], "0000"))
    d.advance(8_000)
    expect(d.logsMatching(NOT_ANSWERING).size() == 1, "${d.logLines}")
    deliver(d, catchall("0000", "00", ["02", "2A", "1B"], "0000"))
    expect(d.dueAt.resumeSetup == null, "ZDO does not resume the setup: ${d.dueAt}")
}

check("not answering: when the plug answers late, its whole setup runs again by itself") {
    def d = newDriver()
    d.configure()
    d.advance(200_000)
    expect(d.lastValue("healthStatus") == "offline", "${d.events}")
    d.zigbee.reads.clear()
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("healthStatus") == "online" && d.dueAt.resumeSetup == d.clockMs + 3_000, "${d.events} ${d.dueAt}")
    d.advance(3_000)
    expect(d.logsMatching("INFO Test Plug: the plug answers now, so its setup continues; the relay is not switched").size() == 1, "${d.logLines}")
    expect(d.dueAt.applyReporting == d.clockMs + 8_000, "${d.dueAt}")
    giveUnits(d, UNITS_020000FF)
    d.advance(8_000)
    expect(d.zigbee.reportingFor(0x0B04, 0x050B) != null, "reporting is set up now")
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.dueAt.resumeSetup == null, "resumed once: ${d.dueAt}")
    expect(d.logsMatching(NOT_ANSWERING).size() == 1 && d.zigbee.switchCommands.isEmpty(), "${d.logLines}")
}

check("not answering: an answer seconds after an earlier message still counts") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "00"))           // stamps the last message, then not again for a minute
    long before = d.state.lastRxMs as long
    d.advance(5_000)
    d.configure()
    d.advance(1_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect((d.state.lastRxMs as long) == before + 6_000, "stamped past the throttle: ${d.state.lastRxMs - before}")
    d.advance(7_000)
    expect(d.logsMatching(NOT_ANSWERING).isEmpty(), "${d.logLines}")
}

check("not answering: Configure on a plug that was heard minutes ago and is silent now says so") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(120_000)
    d.configure()
    d.advance(8_000)
    expect(d.logsMatching(NOT_ANSWERING).size() == 1, "${d.logLines}")
}

check("not answering: Save Preferences on a plug never heard from says so too") {
    def d = newDriver()
    d.state.remove("lastRxMs")
    d.updated()
    d.advance(10_000)                                       // 2 s, then 8 s for the units it asks for
    expect(d.logsMatching(NOT_ANSWERING).size() == 1 && d.logsMatching("has not reported its units").isEmpty(), "${d.logLines}")
}

check("wifiOnOff on: sends WiFi.SetConfig with only the station enabled, waits for another write, reads the Wi-Fi state back") {
    def d = newDriver()
    expect(d.metadataRecord.commands.contains("wifiOnOff"), "${d.metadataRecord.commands}")
    d.wifiOnOff("on")
    expect(rpcRequests(d) == ['{"id":1,"method":"WiFi.SetConfig","params":{"config":{"sta":{"enable":true}}}}'], "no network name or password: ${rpcRequests(d)}")
    expect(d.logsMatching("INFO Test Plug: turning Wi-Fi on").size() == 1, "${d.logLines}")
    d.wifiOnOff("on")
    expect(rpcRequests(d).size() == 1 && d.lastValue("lastSettingsWrite") == "Wi-Fi on: not sent (another write is in progress; try again in a minute)", "${d.events}")
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi on: accepted, checking the connection", "${d.events}")
    expect(d.state.wifiReadsLeft == 4 && d.dueAt.wifiRead == d.clockMs + 10_000, "the Wi-Fi state is read back: ${d.state} ${d.dueAt}")
    def t = newDriver()
    t.wifiOnOff("on")
    t.advance(50_000)
    expect(t.lastValue("lastSettingsWrite") == "Wi-Fi on: unconfirmed (no readable answer in 2 tries; run wifiOnOff again)", "${t.events}")
    def w = newDriver()
    w.setWifi("Home Net", "correct horse 42")
    w.wifiOnOff("on")
    expect(rpcRequests(w).isEmpty() && w.lastValue("lastSettingsWrite") == "Wi-Fi on: not sent (a Wi-Fi setup is still being sent; try again in a minute)", "${w.events}")
    [d, t, w].each { expect(it.zigbee.switchCommands.isEmpty(), "the relay is not touched") }
}

// --------------------------------------------------------------------------- 1.6.0 preference sync

// Answers the request with this id with a success opening, on the first poll.
def acceptRpc = { d, int id ->
    d.advance(2_000)
    chunk(d, '{"id":' + id + ',"src":"shellyplugusg4-aabbcc000001","r')
}

check("1.6.0 preferences: a first Save with untouched defaults sends the plug nothing") {
    def d = newDriver()
    d.installed()
    d.updated()
    d.advance(120_000)
    expect(rpcRequests(d).isEmpty() && d.zigbee.writes.isEmpty(), "${rpcRequests(d)} ${d.zigbee.writes}")
    expect(d.zigbee.switchCommands.isEmpty(), "the relay is not touched")
}

check("1.6.0 preferences: Configure keeps what the plug confirmed; a Wi-Fi or Bluetooth command sends no settings") {
    def d = newDriver(autoOffSeconds: 600)
    d.installed()
    deliver(d, frame("0006", "0000", "10", "00"))                       // settings wait for a plug that has answered
    d.updated()
    d.advance(30_000)
    acceptRpc(d, 1)
    d.advance(30_000)
    expect(rpcRequests(d).size() == 1 && d.state.plugSettings == [auto_off: 600], "${rpcRequests(d)} ${d.state}")
    d.configure()
    d.advance(30_000)
    expect(d.state.plugSettings == [auto_off: 600], "Configure keeps it: ${d.state.plugSettings}")
    d.wifiOnOff("on")
    acceptRpc(d, 2)
    d.advance(60_000)
    d.setBluetooth("on")
    acceptRpc(d, 3)
    d.advance(60_000)
    expect(rpcRequests(d).size() == 3 && !rpcRequests(d).drop(1).any { it.contains("Switch.SetConfig") }, "${rpcRequests(d)}")
}

check("1.6.0 preferences: a rejected radio command has no side effects") {
    def d = newDriver()
    d.installed()
    d.settings.autoOffSeconds = 600                                           // stored, never saved through updated()
    d.state.rpcPending = [id: 9, key: "config", at: d.clockMs]                // a write is in progress
    d.wifiOnOff("on")
    d.setBluetooth("on")
    d.state.remove("rpcPending")
    d.advance(10_000)
    expect(rpcRequests(d).isEmpty() && d.dueAt.applyPlugSettings == null, "${rpcRequests(d)} ${d.dueAt}")
}

check("1.6.0 preferences: only a changed value is sent; a failed one is retried by sendSettings only") {
    def d = newDriver(autoOffSeconds: 600)
    d.installed()
    deliver(d, frame("0006", "0000", "10", "00"))                       // settings wait for a plug that has answered
    d.updated()
    d.advance(100_000)                                                        // two tries, no reply
    expect(rpcRequests(d).size() == 2, "${rpcRequests(d)}")
    d.configure()
    d.advance(100_000)
    expect(rpcRequests(d).size() == 2, "Configure does not retry: ${rpcRequests(d)}")
    deliver(d, frame("0006", "0000", "10", "00"))                       // nothing is sent to a silent plug
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d).size() == 2, "an unchanged Save does not retry: ${rpcRequests(d)}")
    d.sendSettings()
    expect(rpcRequests(d).size() == 3, "sendSettings retries: ${rpcRequests(d)}")
    acceptRpc(d, 2)
    d.advance(30_000)
    d.updated()
    d.advance(60_000)
    expect(rpcRequests(d).size() == 3, "an unchanged Save sends nothing: ${rpcRequests(d)}")
    d.settings.autoOffSeconds = 900
    d.updated()
    d.advance(30_000)
    expect(rpcRequests(d).size() == 4 && rpcRequests(d)[-1].contains('"auto_off_delay":900'), "${rpcRequests(d)}")
}

check("1.6.0 upgrade: stored preferences become the baseline and nothing is sent") {
    def d = newDriver(powerLimitWatts: 1800, currentLimitAmps: 10, powerOnState: "off")
    d.state.firmware = "old"                                                  // a driver that has run before
    d.state.plugSettings = [power_limit: 1800]
    d.state.remove("schema")
    d.configure()
    d.updated()
    d.updated()
    d.advance(120_000)
    expect(rpcRequests(d).isEmpty() && d.zigbee.writes.isEmpty(), "${rpcRequests(d)} ${d.zigbee.writes}")
    def adopted = d.logsMatching("kept as they are")
    expect(adopted.size() == 1 && adopted[0].contains("current limit 10 A") && adopted[0].contains("power-on state off"), "${d.logLines}")
    deliver(d, frame("0006", "0000", "10", "00"))                       // the plug answers
    d.settings.currentLimitAmps = 12
    d.updated()
    d.advance(30_000)
    expect(d.lastValue("lastSettingsWrite").toString().startsWith("current limit 12 A"), "${d.events}")
}

check("1.7.1 upgrade: preferences the plug has not confirmed are not sent by the first Save, whatever it changed") {
    def upgraded = {
        def d = newDriver(autoOffSeconds: 900, powerOnState: "off")
        d.state.firmware = "old"
        d.state.plugSettings = [auto_off: 600]
        d.state.remove("schema")
        d.updated()
        d.advance(30_000)
        expect(rpcRequests(d).isEmpty() && d.zigbee.writes.isEmpty(), "nothing is sent: ${rpcRequests(d)} ${d.zigbee.writes}")
        expect(d.state.plugSettings == [auto_off: 600], "the confirmation stays: ${d.state}")
        expect(d.logsMatching("WARN Test Plug: upgrade: preferences the plug has not confirmed").size() == 1, "said once: ${d.logLines}")
        d
    }
    def d = upgraded()
    d.updated(); d.advance(30_000)
    expect(rpcRequests(d).isEmpty() && d.logsMatching("upgrade: preferences").size() == 1, "nor by a second Save: ${rpcRequests(d)}")
    d.settings.autoOffSeconds = 1200                                                         // the user's own change
    d.updated(); d.advance(30_000)
    expect(rpcRequests(d).size() == 1 && rpcRequests(d)[0].contains('"auto_off_delay":1200'), "a later change is sent: ${rpcRequests(d)}")
    expect(d.zigbee.writes.isEmpty(), "and only that: ${d.zigbee.writes}")
    def e = upgraded()
    e.sendSettings(); e.advance(120_000)
    expect(rpcRequests(e).any { it.contains('"auto_off_delay":900') }, "sendSettings sends them all: ${rpcRequests(e)}")
}

check("1.6.0 upgrade: the frame sequence number survives the migration") {
    def d = newDriver()
    d.state.zclSeq = 77
    d.updated()
    d.configure()
    expect(d.state.zclSeq == 77, "${d.state}")
}

// --------------------------------------------------------------------------- 1.6.0 cutoff guard

def powerFrame = { int w -> frame("0B04", "050B", "29", hex(w, 4)) }
def buildFrame = { String b -> frame("0000", "4000", "42", b, null, "01") }
def saveAndApply = { d -> d.updated(); d.advance(30_000) }

check("1.6.0 guard: an on the plug has not reported yet invalidates the reading from before it") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, frame("0006", "0000", "10", "00"))
    knownPower(d, 0)
    d.on()
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite").toString().contains("not sent (the plug was told to switch on and has not reported it yet"), "${rpcRequests(d)} ${d.events}")
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    deliver(d, powerFrame(100))
    d.sendSettings()
    expect(rpcRequests(d).size() == 1, "sent once the on and a reading after it are in: ${rpcRequests(d)}")
}

check("1.6.0 guard: an on commanded while a write is out stops it before the next chunk") {
    def d = newDriver(powerLimitWatts: 500)
    d.onHubCommand = null
    deliver(d, frame("0006", "0000", "10", "00"))
    knownPower(d, 0)
    saveAndApply(d)
    d.on()
    deliver(d, rpcWriteAck)
    d.advance(1_000)
    expect(rpcRequests(d).every { !it } && d.state.rpcPending == null, "no chunk of the request went out: ${rpcRequests(d)} ${d.state}")
}

check("1.6.0 guard: a reading in fallback units, or in units that have changed since, lets no cutoff out") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, powerFrame(0))                                                 // no unit reported: fallback
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "${rpcRequests(d)}")
    def e = newDriver(powerLimitWatts: 500)
    knownPower(e, 0)
    giveUnits(e, [power: [1, 10]])                                            // the divisor moved
    saveAndApply(e)
    expect(rpcRequests(e).isEmpty() && e.state.lastWatts == null && e.state.watts == null, "${rpcRequests(e)} ${e.state}")
    deliver(e, powerFrame(100))
    e.sendSettings()
    expect(rpcRequests(e).size() == 1, "${rpcRequests(e)}")
}

check("1.6.0 guard: a firmware change drops the readings and their history") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, buildFrame("2.0.1"))
    knownPower(d, 100)
    deliver(d, frame("0B04", "0508", "21", hex(100, 4)))
    deliver(d, frame("0B04", "0505", "21", hex(11440, 4)))
    deliver(d, buildFrame("2.0.2"))
    expect(["lastWatts", "lastWattsMs", "watts", "lastAmps", "amps", "lastVolts", "guard"].every { d.state[it] == null }, "${d.state}")
    giveUnits(d, UNITS_020000FF)
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "no reading since the change: ${rpcRequests(d)}")
}

check("1.6.0 firmware: a second update inside the settle window is read again; the other label of the same one is not") {
    def d = newDriver()
    d.device.data.firmwareMT = "1490-1852-020000FF"
    deliver(d, buildFrame("2.0.1"))
    deliver(d, buildFrame("2.0.2"))
    d.advance(5_000)
    d.device.data.firmwareMT = "1490-1852-020002FF"                           // the hub catches up
    deliver(d, buildFrame("2.0.2"))
    expect(d.logsMatching("firmware changed").size() == 1, "${d.logLines}")
    d.advance(60_000)
    giveUnits(d, UNITS_020000FF)
    deliver(d, buildFrame("2.0.3"))                                           // a second update
    expect(d.logsMatching("firmware changed").size() == 2 && d.state.scale == null, "${d.logLines} ${d.state}")
}

check("1.6.0 preferences: a malformed or negative value is ignored, not read as 0") {
    ["soon", "-1", "1e9"].each { String bad ->
        def d = newDriver(autoOffSeconds: bad)
        saveAndApply(d)
        expect(rpcRequests(d).isEmpty() && d.logsMatching("autoOffSeconds = ${bad} is not a number").size() == 1, "${bad}: ${rpcRequests(d)} ${d.logLines}")
    }
}

// --------------------------------------------------------------------------- 1.6.0 RPC outcomes and transport

def savedLimit = { Map prefs = [powerLimitWatts: 500] ->
    def d = newDriver(prefs)
    d.onHubCommand = null
    deliver(d, frame("0006", "0000", "10", "00"))
    knownPower(d, 0)
    d.updated()
    d.advance(30_000)
    expect(d.state.rpcPending != null, "the limit is not being written: ${d.state}")
    d
}
def ackAll = { d -> (d.state.rpcPending.chunks.size() + 1).times { deliver(d, rpcWriteAck); d.advance(1_000) } }
def replyWith = { d, String result ->
    String text = '{"id":' + d.state.rpcPending.id + ',"src":"shellyplugusg4-aabbcc000001",' + result + '}'
    d.advance(2_000)
    rpcLength(d, text.length())
    (0..<text.length()).step(50).each { int at -> chunk(d, text.substring(at, Math.min(at + 46, text.length()))) }
}

check("1.6.0 rpc: a fully sent request whose answer is lost and may not be repeated is unconfirmed, not 'not sent'") {
    def d = savedLimit()
    ackAll(d)
    knownPower(d, 900)                                          // the retry is now unsafe
    d.advance(30_000)
    String last = d.lastValue("lastSettingsWrite")
    expect(last.startsWith("power limit 500 W: unconfirmed (") && d.state.plugSettings?.power_limit == null, last)
}

check("1.6.0 rpc: a request stopped between chunks is partially sent; one never acknowledged is not sent") {
    def d = savedLimit()
    deliver(d, rpcWriteAck)
    d.advance(1_000)
    deliver(d, rpcWriteAck)                                     // the first chunk is in
    knownPower(d, 900)
    d.advance(1_000)
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: partially sent ("), d.lastValue("lastSettingsWrite"))
    def e = savedLimit()
    e.advance(60_000)
    expect(e.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: not sent ("), e.lastValue("lastSettingsWrite"))
}

check("1.6.0 rpc: after an unconfirmed write, saving the last confirmed value again does send it") {
    def d = savedLimit()
    d.state.plugSettings = [power_limit: 1500]
    ackAll(d)
    d.advance(60_000)
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: unconfirmed") && d.state.plugSettings.power_limit == 1500, "${d.events} ${d.state}")
    d.hubCommands.clear()
    d.settings.powerLimitWatts = 1500
    d.updated(); d.advance(30_000)
    expect(d.state.rpcPending?.value == 1500, "the plug may be running 500 W: ${d.state}")
}

check("1.6.0 rpc: restart_required is reported, not taken as the running setting, and nothing restarts the plug") {
    def d = savedLimit()
    ackAll(d)
    replyWith(d, '"result":{"restart_required":true}')
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: restart required"), "${d.lastValue('lastSettingsWrite')} ${d.logLines}")
    expect(d.state.plugSettings?.power_limit == null, "${d.state}")
    d.advance(120_000)
    expect(d.state.rpcPending == null && !d.sentCommands().any { it.contains("Reboot") }, "no resend loop: ${d.state}")
}

check("1.6.0 rpc: an empty acknowledgement and a frame from another endpoint or manufacturer advance nothing") {
    def d = savedLimit()
    d.hubCommands.clear()
    deliver(d, rpcWriteAck + [data: []])
    deliver(d, rpcWriteAck + [sourceEndpoint: "01"])
    deliver(d, rpcWriteAck + [manufacturerId: "1234"])
    deliver(d, rpcWriteAck + [direction: "00"])
    expect(d.hubCommands.isEmpty() && d.state.rpcPending.sent == 0, "${d.hubCommands}")
}

check("1.6.0 rpc: an early timeout callback does not restart a request that is making progress") {
    def d = savedLimit()
    d.advance(20_000)
    deliver(d, rpcWriteAck)
    d.hubCommands.clear()
    d.rpcTimeout()
    expect(d.hubCommands.isEmpty() && d.state.rpcPending.attempt == 1, "${d.hubCommands}")
}

check("1.6.0 rpc: a write interrupted by a hub restart is remembered as possibly applied") {
    def d = savedLimit()
    ackAll(d)
    d.unschedule("rpcTimeout"); d.unschedule("rpcPoll")
    d.advance(600_000)
    d.applyPlugSettings()
    expect((d.state.unsure ?: [:]).containsKey("power_limit"), "${d.state}")
}

/** A Switch.GetConfig reply as Hubitat hands it over: 46 of every 50 bytes. */
def configReply = { String wireId, String name, String value ->
    String text = '{"id":' + wireId + ',"src":"shellyplugusg4-aabbccddeeff","result":{"id":0, "name":"' + name + '","initial_state":"' + value + '", "auto_on":false,"auto_on_delay":60.00,"auto_off":false}}'
    (0..<text.length()).step(50).collect { int at -> text.substring(at, Math.min(at + 46, text.length())) }
}
def wireIdOf = { d ->
    expect(!rpcRequests(d).isEmpty(), "no request was sent")
    def m = rpcRequests(d).last() =~ /^\{"id":("[^"]*"|\d+)/
    expect(m.find(), "a request without an id: ${rpcRequests(d).last()}")
    m.group(1)
}

check("1.6.0 readback: restore_last is read whole at every one of the 50 alignments") {
    List<Integer> missed = []
    (0..<50).each { int pad ->
        def d = powerOnSet(startUpOnOff: false)
        d.state.plugSettings = [initial_state: "previous"]
        d.healthCheck()
        String name = "Living Room Outlet A" + ("x" * pad)
        for (int attempt = 0; attempt < 3 && d.state.rpcPending != null; attempt++) {
            d.advance(3_000)
            configReply(wireIdOf(d), name, "restore_last").each { chunk(d, it) }
            if (d.state.rpcPending != null) d.advance(26_000)
        }
        if (d.lastValue("powerOnState") != "previous" || d.state.powerOnStateVerifiedMs == null) missed << pad
    }
    expect(missed.isEmpty(), "missed ${missed.size()} of 50: ${missed}")
}

check("1.6.0 readback: a reply to another request changes nothing; an unread one keeps the last verified time") {
    def d = powerOnSet(startUpOnOff: false)
    d.state.powerOnStateVerifiedMs = 5L
    d.healthCheck()
    d.advance(3_000)
    configReply("7", "Test Plug", "on").each { chunk(d, it) }
    expect(d.lastValue("powerOnState") != "on" && d.state.plugSettings.initial_state == "off", "${d.events} ${d.state}")
    d.advance(120_000)
    expect(d.state.rpcPending == null && d.state.powerOnStateVerifiedMs == 5L, "${d.state}")
    expect(d.logsMatching("could not be read back").size() == 1, "${d.logLines}")
}

check("1.6.0 readback: the value arriving before the opening counts once the opening is ours") {
    def d = powerOnSet(startUpOnOff: false)
    d.healthCheck()
    d.advance(3_000)
    String id = wireIdOf(d)
    List chunks = (0..<50).collect { int pad -> configReply(id, "Test Plug" + ("x" * pad), "on") }
                         .find { List c -> c.findIndexOf { it.contains('"initial_state":"on"') } > 0 }
    int at = chunks.findIndexOf { it.contains('"initial_state":"on"') }
    chunk(d, chunks[at])
    expect(d.state.rpcPending != null && d.lastValue("powerOnState") != "on", "not ours yet: ${d.events}")
    chunk(d, chunks[0])
    expect(d.state.rpcPending == null && d.lastValue("powerOnState") == "on", "${d.state} ${d.events}")
}

check("1.6.0 rpc: duplicate and stale acknowledgements never make an outcome, and send nothing past the request") {
    def d = savedLimit()
    ackAll(d)
    d.hubCommands.clear()
    5.times { deliver(d, rpcWriteAck) }
    expect(d.hubCommands.isEmpty() && d.lastValue("lastSettingsWrite") == null && d.state.plugSettings?.power_limit == null, "${d.hubCommands} ${d.events}")
    replyWith(d, '"result":{"restart_required":false}')
    deliver(d, rpcWriteAck)
    expect(d.state.rpcPending == null && d.lastValue("lastSettingsWrite") == "power limit 500 W: accepted", "${d.events}")
}

// --------------------------------------------------------------------------- 1.6.0 health, Wi-Fi, lifecycle, trips

def healthPings = { d -> d.sentCommands().count { it.startsWith("he rattr 0x1A2B 0x01 0x0006 0x0000") } }

check("1.6.0 health: ZDO and malformed frames after a health ping do not keep the plug online") {
    def d = newDriver()
    d.configure()
    d.advance(9_000)
    deliver(d, catchall("0000", "00", ["01", "2A", "1B"], "0000"))
    deliver(d, [cluster: "0B04"])                                       // neither an attribute nor a command
    d.advance(200_000)
    expect(d.lastValue("healthStatus") == "offline", "${d.events}")
    deliver(d, catchall("0000", "00", ["02", "2A", "1B"], "0000"))
    deliver(d, [cluster: "0B04"])
    Exception thrown = null
    try { deliver(d, [raw: "garbled"]) } catch (Exception e) { thrown = e }
    expect(thrown == null, "a frame without a cluster is ignored, not an error: ${thrown}")
    expect(d.lastValue("healthStatus") == "offline" && d.dueAt.resumeSetup == null, "nothing cancels the verdict: ${d.events}")
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("healthStatus") == "online" && d.dueAt.resumeSetup != null, "${d.events}")
}

check("1.6.0 health: repeated saves and Configures on a silent plug warn once and do not restart the offline clock") {
    def d = newDriver()
    d.configure()
    d.advance(70_000)
    d.updated(); d.advance(40_000)
    d.configure(); d.advance(75_000)                                    // 185 s
    d.advance(5_000)
    expect(d.lastValue("healthStatus") == "offline", "three minutes after Configure: ${d.events}")
    d.updated(); d.advance(40_000)
    expect(d.logsMatching(NOT_ANSWERING).size() == 1, "one warning per outage: ${d.logLines}")
}

check("1.6.0 health: no settings write goes to a plug that does not answer; it goes out once after the answer") {
    def d = newDriver(powerOnState: "off")
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(1_920_000); d.healthCheck(); d.advance(200_000)
    expect(d.lastValue("healthStatus") == "offline", "${d.events}")
    d.updated(); d.advance(120_000)
    expect(rpcRequests(d).isEmpty() && d.zigbee.writes.isEmpty(), "nothing written: ${rpcRequests(d)} ${d.zigbee.writes}")
    expect(d.logsMatching("settings are not sent while the plug does not answer").size() == 1, "${d.logLines}")
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(31_000)
    expect(rpcRequests(d).count { it.contains("initial_state") } >= 1, "sent after the answer: ${d.logLines}")
}

check("1.6.0 health: an abandoned write (hub restart) cannot hold up reporting recovery") {
    ["rpcPending", "startUpPending", "wifiPending"].each { String key ->
        def d = newDriver()
        giveUnits(d, UNITS_020000FF)
        deliver(d, frame("0006", "0000", "10", "01"))
        d.applyReporting()
        int before = d.zigbee.reporting.size()
        d.advance(3_600_000)
        d.state[key] = [key: "led", at: d.clockMs - 600_000L]           // its timeout job was lost
        answersRead(d)
        d.healthCheck()
        expect(d.state[key] == null && d.zigbee.reporting.size() > before, "${key}: ${d.state}")
    }
}

check("1.6.0 health: only the reporting that has gone quiet is set up again") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.applyReporting()
    int before = d.zigbee.reporting.size()
    d.advance(1_900_000)
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "0505", "21", hex(11960, 4)))
    deliver(d, frame("0B04", "0508", "21", hex(100, 4)))
    deliver(d, frame("0B04", "050B", "29", hex(10, 4)))
    deliver(d, frame("0B04", "0300", "21", hex(6000, 4)))
    d.healthCheck()
    List added = d.zigbee.reporting.drop(before)
    expect(added.size() == 1, "energy alone went quiet: ${added}")
    expect(d.zigbee.reportingFor(0x0702, 0x0000) != null && d.zigbee.switchCommands.isEmpty(), "${added}")
}

check("1.6.0 wifi: setWifi waits for a pending or retrying wifiOnOff") {
    ["off", "on"].each { String cmd ->
        def d = newDriver()
        d.wifiOnOff(cmd)
        d.setWifi("Home Net", "correct horse 42")
        expect(wifiSent(d).isEmpty() && d.state.wifiPending == null, "${cmd}: ${wifiSent(d)}")
        d.advance(26_000)                                              // the RPC is retrying
        d.setWifi("Home Net", "correct horse 42")
        expect(wifiSent(d).isEmpty() && d.lastValue("lastSettingsWrite")?.contains("not sent"), "${cmd}: ${d.events}")
    }
}

check("1.6.0 wifi: Action 0 is the first acknowledged step, and a duplicate acknowledgement advances nothing") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    expect(wifiSent(d) == [["02", "0200" + "20" + "00"]], "${wifiSent(d)}")
    deliver(d, wifiAck()); deliver(d, wifiAck()); deliver(d, wifiAck())
    expect(wifiSent(d).size() == 1, "nothing until the gap has passed: ${wifiSent(d)}")
    d.advance(2_000)
    expect(wifiSent(d).size() == 2 && wifiSent(d)[1][1].startsWith("0400"), "${wifiSent(d)}")
    d.advance(5_000)
    expect(wifiSent(d).size() == 2, "the duplicates earned nothing: ${wifiSent(d)}")
}

def ackWifi = { d, int n -> n.times { deliver(d, wifiAck()); d.advance(2_000) } }

check("1.6.0 wifi: a status refresh writes nothing") {
    def d = newDriver()
    d.configure(); d.advance(3_000)
    d.refresh(); d.advance(1_000)
    expect(!wifiSent(d).isEmpty() && wifiSent(d).every { it[0] == "00" }, "${wifiSent(d)}")
    expect(d.state.wifiBusyMs == null, "${d.state}")
}

check("1.6.0 wifi: a partial address, another network or no got-ip state does not end verification") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(10_000)
    deliver(d, wifiStatusReply("connecting", "192.0.2.44", "Home Net"))
    expect(d.state.wifiTarget != null && d.dueAt.wifiRead != null, "not connected yet: ${d.state}")
    deliver(d, wifiStatusReply("got ip", "192.0.2.9", "Old Net"))
    expect(d.state.wifiTarget != null, "another network: ${d.state}")
    Map cut = wifiStatusReply("got ip", "192.0.2.44")
    cut.data = cut.data.take(cut.data.size() - 4)                       // the address arrives cut short
    deliver(d, cut)
    expect(d.lastValue("wifiIp") != "192." && d.state.wifiTarget != null && !d.events.any { it.name == "wifiIp" && it.value != "none" && !(it.value ==~ /\d+(\.\d+){3}/) }, "${d.events}")
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    expect(d.state.wifiTarget == null && d.dueAt.wifiRead == null && d.logsMatching("Wi-Fi Home Net: connected").size() == 1, "${d.state} ${d.logLines}")
}

check("1.6.0 wifi: a setup the plug never connects with is reported as not verified, once") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    10.times { d.advance(10_000); deliver(d, wifiStatusReply("connecting", "0.0.0.0", "Home Net")) }
    d.advance(60_000)
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: not verified (the plug answered status connecting, address none)", "${d.events}")
    expect(d.state.wifiTarget == null && d.logsMatching("not verified").size() == 1, "${d.logLines}")
}

check("1.6.0 wifi: Wi-Fi off is verified by a disconnected station") {
    def d = newDriver()
    d.wifiOnOff("off"); acceptRpc(d, 1)
    d.advance(10_000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44"))
    expect(d.state.wifiTarget != null, "${d.state}")
    deliver(d, wifiStatusReply("disconnected", "0.0.0.0"))
    expect(d.state.wifiTarget == null && d.logsMatching("Wi-Fi off: accepted, the station reports disconnected").size() == 1, "${d.logLines}")
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi off: accepted, the station reports disconnected", "a terminal result: ${d.events}")
}

check("1.6.0 wifi: password frames are dropped when they expire, when the network id changes and on uninstall") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    expect(!driverClass.WIFI_FRAMES.isEmpty(), "staged")
    d.device.deviceNetworkId = "3C4D"
    deliver(d, wifiAck()); d.advance(2_000)
    expect(driverClass.WIFI_FRAMES.isEmpty() && d.state.wifiPending == null && wifiSent(d).size() == 1, "${wifiSent(d)} ${d.state}")
    def e = newDriver()
    e.setWifi("Home Net", "correct horse 42")
    e.uninstalled()
    expect(driverClass.WIFI_FRAMES.isEmpty(), "uninstalled")
    def f = newDriver()
    f.setWifi("Home Net", "correct horse 42")
    f.dueAt.remove("wifiTimeout")                                      // the job never fires
    f.state.remove("wifiPending")                                      // and the state is gone (driver changed back and forth)
    f.advance(600_000); f.healthCheck()
    expect(driverClass.WIFI_FRAMES.isEmpty(), "expired")
}

check("1.6.0 bluetooth: only on or off is sent; anything else is refused and sends nothing") {
    ["", "toggle", "enable", "of", "1", null].each { String bad ->
        def d = newDriver()
        d.setBluetooth(bad)
        expect(rpcRequests(d).isEmpty() && d.logsMatching("use on or off").size() == 1, "'${bad}': ${rpcRequests(d)} ${d.logLines}")
    }
    def on = newDriver(); on.setBluetooth(" ON ")
    expect(rpcRequests(on).size() == 1 && rpcRequests(on)[0].contains('"enable":true'), "${rpcRequests(on)}")
    def off = newDriver(); off.setBluetooth("Off")
    expect(rpcRequests(off)[0].contains('"enable":false') && !rpcRequests(off)[0].toLowerCase().contains("pair"), "${rpcRequests(off)}")
}

check("1.6.0 lifecycle: the driver runs one entry point at a time") {
    expect(newDriver().metadataRecord.definition.singleThreaded == true, "${newDriver().metadataRecord.definition}")
}

check("1.6.0 lifecycle: after a driver swap, stored preferences first seen by Configure or a message are not sent by a Save") {
    [{ it.configure() }, { it.refresh() }, { deliver(it, frame("0006", "0000", "10", "00")) }].each { first ->
        def d = newDriver(powerLimitWatts: 1800, powerOnState: "off")
        d.state.clear()                                                 // a swap leaves no state, only the preferences
        first(d)
        deliver(d, frame("0006", "0000", "10", "00"))
        d.updated(); d.advance(120_000)
        expect(rpcRequests(d).isEmpty() && d.zigbee.writes.isEmpty(), "${rpcRequests(d)}")
        d.settings.powerOnState = "on"
        d.updated(); d.advance(31_000)
        expect(rpcRequests(d).any { it.contains("initial_state") } && !rpcRequests(d).any { it.contains("power_limit") }, "only the change: ${rpcRequests(d)}")
    }
    def n = newDriver(powerOnState: "off")                              // a new device: the first Save sends what was entered
    n.settings.remove("powerOnState")
    n.installed()
    n.settings.powerOnState = "off"
    n.updated()
    deliver(n, frame("0006", "0000", "10", "00"))
    n.advance(31_000)
    expect(rpcRequests(n).any { it.contains("initial_state") }, "${n.logLines}")
}

check("1.6.0 lifecycle: state keys of earlier versions are removed once") {
    def d = newDriver()
    d.state.remove("schema")
    d.state.putAll([lastRxMs: 1L, lastReportMs: 1L, reportingAgainMs: 1L, prevWatts: 5])
    d.refresh()
    expect(d.state.lastReportMs == null && d.state.reportingAgainMs == null && d.state.prevWatts == null, "${d.state}")
}

/** On, with a load, for a plug with a 600 s auto-off timer. */
def timed = { int watts ->
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.state.plugSettings = [auto_off: 600]
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(591_000)
    deliver(d, frame("0B04", "050B", "29", hex(watts, 4)))
    d.advance(6_500)
    deliver(d, frame("0B04", "050B", "29", hex(0, 4)))
    deliver(d, frame("0006", "0000", "10", "00"))
    d
}

check("1.6.0 trip: a load over the limit switched off as the auto-off timer was due still counts, and says so") {
    def d = timed(1986)                                                 // off at 597.5 s of 600 s
    expect(d.lastValue("tripCount") == 1 && d.logsMatching("auto-off timer was also due").size() == 1, "${d.lastValue('lastTrip')} ${d.logLines}")
    def e = timed(400)
    expect(e.lastValue("tripCount") == null && e.logsMatching("auto-off timer").size() == 1, "${e.logLines}")
}

check("1.6.0 trip: a reading older than a reporting period is no evidence of the load at the off") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1750, 4)))
    d.advance(3_600_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == null, "${d.events}")
}

check("1.6.0 trip: a late report of the driver's own off is not counted as a trip") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(1750, 4)))
    d.off(); d.advance(25_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == null && d.logsMatching("late answer to the off command").size() == 1, "${d.logLines}")
}

check("1.6.0 relay: no recovery path switches the relay") {
    def d = newDriver(powerOnState: "off", powerLimitWatts: 1500)
    d.installed(); d.configure(); d.advance(200_000)                    // silent
    d.updated(); d.advance(40_000)
    deliver(d, frame("0006", "0000", "10", "00"))                       // back
    giveUnits(d, UNITS_020000FF); d.advance(120_000)
    d.advance(7_200_000); answersRead(d); d.healthCheck(); d.advance(200_000)
    d.setWifi("Home Net", "correct horse 42"); d.advance(120_000)
    d.wifiOnOff("on"); d.advance(120_000)
    d.wifiOnOff("off"); d.advance(120_000)
    d.setBluetooth("on"); d.advance(120_000)
    d.state.rpcPending = [key: "led", at: 0L]; d.healthCheck(); d.refresh(); d.advance(60_000)
    d.sendSettings(); d.advance(120_000)
    expect(d.zigbee.switchCommands.isEmpty(), "${d.zigbee.switchCommands}")
    expect(!d.sentCommands().any { it.startsWith("he cmd") && it.contains(" 0x0006 ") }, "no On/Off cluster command")
    expect(!rpcRequests(d).any { it.contains('"Switch.Set"') || it.contains("Switch.Toggle") || it.contains('"on":') }, "${rpcRequests(d)}")
}

// --------------------------------------------------------------------------- 1.6.0 guards found by the mutation run

def quietFor = { d, long ms -> giveUnits(d, UNITS_020000FF); deliver(d, frame("0006", "0000", "10", "01")); d.applyReporting(); d.advance(ms) }

check("1.6.0 wifi: an acknowledgement before the setup's first frame does not send it early") {
    def d = newDriver()
    justWrote(d)
    d.setWifi("Home Net", "correct horse 42")
    int before = wifiSent(d).size()
    deliver(d, wifiAck()); d.advance(3_000)
    expect(wifiSent(d).size() == before, "still inside the quiet window: ${wifiSent(d)}")
}

check("1.6.0 wifi: a staged frame does not go to a network id that changed during the pause") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    deliver(d, wifiAck())
    d.device.deviceNetworkId = "3C4D"
    d.advance(2_000)
    expect(wifiSent(d).size() == 1, "${wifiSent(d)}")
}

check("1.6.0 wifi: a setup dropped as stale takes its password frames with it") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    d.dueAt.remove("wifiTimeout")                                      // the job never fires
    d.state.wifiPending = d.state.wifiPending + [at: d.clockMs - 120_000L]
    d.healthCheck()
    expect(d.state.wifiPending == null && driverClass.WIFI_FRAMES.isEmpty(), "${d.state}")
}

check("1.6.0 wifi: timeout callbacks queued before the last progress end nothing") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    d.advance(20_000)
    deliver(d, wifiAck()); d.advance(2_000)
    d.wifiTimeout()
    expect(d.state.wifiPending != null && !driverClass.WIFI_FRAMES.isEmpty(), "${d.events}")
    driverClass.WIFI_FRAMES.clear()
}

check("1.6.0 wifi: the address held before a setup does not count as having joined it") {
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Old Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(10_000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    expect(d.state.wifiTarget != null && d.logsMatching("Wi-Fi Home Net: connected").isEmpty(), "${d.state} ${d.logLines}")
}

check("1.6.0 wifi: a Refresh does not add a status read while a setup is being verified") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    def due = d.dueAt.wifiRead
    d.refresh()
    expect(due != null && d.dueAt.wifiRead == due, "${due} ${d.dueAt}")
}

check("1.6.0 preferences: neither Configure nor the outcome of a radio command schedules a settings write") {
    def d = newDriver()
    d.configure()
    expect(d.dueAt.applyPlugSettings == null, "Configure: ${d.dueAt}")
    d.wifiOnOff("on")
    acceptRpc(d, 1)
    d.state.remove("rpcPending")
    d.settingsOutcome("bluetooth", "on", "accepted", "")
    d.settingsOutcome("wifi", "on", "accepted", "")
    expect(d.dueAt.applyPlugSettings == null, "radio: ${d.dueAt}")
}

check("1.6.0 guard: a reading from before a repeated on lets no cutoff out until a newer one is in") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, frame("0006", "0000", "10", "01"))
    knownPower(d, 0)
    d.advance(5_000)
    d.on()
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite").toString().contains("since the plug was told to switch on"), "${rpcRequests(d)} ${d.events}")
}

check("1.6.0 readback: a reply to another request id changes nothing at any alignment") {
    (0..<50).each { int pad ->
        def d = powerOnSet(startUpOnOff: false)
        d.healthCheck()
        d.advance(3_000)
        configReply("7", "Test Plug" + ("x" * pad), "on").each { chunk(d, it) }
        expect(d.lastValue("powerOnState") != "on" && d.state.plugSettings.initial_state == "off", "pad ${pad}: ${d.events}")
    }
}

check("1.6.0 health: a write that went stale during a ping round does not block recovery when the plug answers") {
    def d = newDriver()
    quietFor(d, 3_600_000)
    d.state.startUpPending = [key: "initial_state", value: "off", at: d.clockMs - 30_000L]   // not stale yet
    d.healthCheck()
    int before = d.zigbee.reporting.size()
    answersRead(d)
    d.advance(61_000)
    expect(d.state.startUpPending == null && d.zigbee.reporting.size() > before, "${d.state}")
}

check("1.6.0 health: a ping round whose job was lost is started again") {
    def d = newDriver()
    quietFor(d, 3_600_000)
    d.healthCheck()
    d.dueAt.remove("healthConfirm")
    d.advance(900_000)
    d.healthCheck()
    expect(d.dueAt.healthConfirm != null, "${d.dueAt} ${d.state}")
}

check("1.6.0 health: Save Preferences sends no reporting setup to a plug marked offline") {
    def d = newDriver()
    quietFor(d, 3_600_000)
    d.healthCheck(); d.advance(200_000)
    expect(d.lastValue("healthStatus") == "offline", "${d.events}")
    int before = d.zigbee.reporting.size()
    d.updated(); d.advance(120_000)
    expect(d.zigbee.reporting.size() == before, "${d.zigbee.reporting.drop(before)}")
}

check("1.6.0 health: the answer to a read does not count as that attribute's report") {
    def d = newDriver()
    quietFor(d, 1_900_000)
    int before = d.zigbee.reporting.size()
    deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "0505", "21", hex(11960, 4)))
    deliver(d, frame("0B04", "0508", "21", hex(100, 4)))
    deliver(d, frame("0B04", "050B", "29", hex(10, 4)))
    deliver(d, frame("0B04", "0300", "21", hex(6000, 4)))
    deliver(d, frame("0702", "0000", "25", hex(1000, 12), null, "01"))
    d.healthCheck()
    expect(d.zigbee.reporting.size() == before + 1, "${d.zigbee.reporting.drop(before)}")
}

check("1.6.0 trip: a cutoff an earlier version kept only in cutoffWatts is what trips are judged against") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.state.remove("schema"); d.state.cutoffWatts = 500
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(120_000)                                                  // well past the quick-trip window
    deliver(d, frame("0B04", "050B", "29", hex(495, 4)))
    d.advance(3_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "${d.events} ${d.logLines}")
}

check("1.6.0 trip: an off long after the timer was due, or after a delay accepted while on, is not taken for the timer") {
    [[900_000, 600], [60_000, 60]].each { int ran, int delayNow ->
        def d = newDriver()
        giveUnits(d, UNITS_020000FF)
        d.state.plugSettings = [auto_off: 600]
        d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
        d.state.plugSettings = [auto_off: delayNow]
        d.advance(ran - 500)
        deliver(d, frame("0006", "0000", "10", "00"))
        expect(d.logsMatching("auto-off timer").isEmpty(), "${ran} ${delayNow}: ${d.logLines}")
    }
}

// --------------------------------------------------------------------------- 1.6.0 remediation

def fc01Sent = { d -> d.sentCommands().findAll { it.contains("0xFC01") } }
def bleOpening = '{"id":1,"src":"shellyplugusg4-aabbcc000001","r'

check("1.6.0 sendSettings: sends an entered value that did not change, and nothing when none is entered; the relay is not touched") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.state.prefSeen = [power_limit: 1500]
    d.state.wanted = [:]                                                                    // given up earlier
    d.sendSettings(); d.advance(30_000)
    expect(rpcRequests(d).any { it.contains('"power_limit":1500') } && d.state.wanted.power_limit == 1500, "${rpcRequests(d)} ${d.state}")
    expect(d.zigbee.switchCommands.isEmpty(), "${d.zigbee.switchCommands}")
    def e = newDriver()
    e.sendSettings(); e.advance(120_000)
    expect(rpcRequests(e).isEmpty() && e.zigbee.writes.isEmpty() && e.logsMatching("nothing is sent").size() == 1, "${rpcRequests(e)} ${e.logLines}")
}

check("1.6.0 preferences: Save lifts the hold only from the preference that changed") {
    def d = newDriver(powerLimitWatts: 500)
    d.state.wanted = [:]; d.state.prefSeen = [power_limit: 500]                              // 500 was given up
    d.updated()
    expect(!d.state.wanted, "${d.state.wanted}")
    d.settings.powerLimitWatts = 600
    d.updated()
    expect(d.state.wanted == [power_limit: 600], "${d.state.wanted}")
}

check("1.6.0 preferences: a saved change whose job the hub lost is reported and not sent later") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 0)
    d.updated()
    d.unschedule("applyPlugSettings")
    d.advance(400_000)
    knownPower(d, 0)
    d.healthCheck()
    expect(d.logsMatching("the hub lost the job").size() == 1 && !d.state.wanted.containsKey("power_limit"), "${d.logLines} ${d.state}")
    expect(rpcRequests(d).isEmpty(), "${rpcRequests(d)}")
}

check("1.6.0 power-on state: a queued change is no outside change; an outside change names sendSettings") {
    def d = newDriver(powerOnState: "on")
    d.state.wanted = [initial_state: "on"]; d.state.plugSettings = [initial_state: "off"]
    d.comparePowerOnState("previous")
    expect(d.logsMatching("changed outside").isEmpty() && d.state.wanted == [initial_state: "on"], "${d.logLines}")
    def e = newDriver(powerOnState: "off")
    e.state.wanted = [initial_state: "off"]; e.state.plugSettings = [initial_state: "off"]
    e.comparePowerOnState("on")
    expect(e.logsMatching("Run sendSettings to put it back").size() == 1 && !e.state.wanted.containsKey("initial_state"), "${e.logLines} ${e.state}")
}

check("1.6.0 pending: a forgotten write that went out stays possibly applied, is remembered as tried and is not sent again") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 0)
    d.state.wanted = [power_limit: 500]; d.state.prefSeen = [power_limit: 500]
    d.state.rpcPending = [key: "power_limit", value: 500, delivered: true, at: d.now()]
    d.advance(200_000)
    d.refresh()
    expect(d.state.rpcPending == null && d.state.unsure == [power_limit: 500], "${d.state}")
    expect(!d.state.wanted.containsKey("power_limit"), "${d.state}")
    d.state.startUpPending = [value: "off", at: d.now()]
    d.advance(200_000)
    d.refresh()
    expect(d.state.startUpPending == null && d.state.unsure.containsKey("initial_state"), "${d.state}")
}

check("1.6.0 trip: a lower limit that was tried but not confirmed is judged, and called not confirmed") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    d.state.unsure = [power_limit: 500]
    d.on(); d.advance(500); deliver(d, frame("0006", "0000", "10", "01"))
    deliver(d, frame("0B04", "050B", "29", hex(600, 4)))
    d.advance(600_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1 && d.lastValue("lastTrip")?.contains("(limit 500 W, not confirmed)"), "${d.events}")
}

check("1.6.0 guard: a negative power reading still counts as load for a lower limit") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 65536 - 900)
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: not sent ("), "${rpcRequests(d)} ${d.events}")
}

check("1.6.0 rpc: a command during a settings check says a check is in progress") {
    def d = newDriver()
    d.state.rpcPending = [key: "config", at: d.now()]
    d.setBluetooth("on")
    expect(d.lastValue("lastSettingsWrite")?.contains("a check of the plug's settings is in progress"), "${d.events}")
}

check("1.6.0 rpc: a new request waits until the previous one's acknowledgements have had time to arrive") {
    def d = newDriver()
    d.state.rpcBusyMs = d.now()
    d.setBluetooth("on")
    d.advance(9_000)
    expect(fc01Sent(d).isEmpty(), "${fc01Sent(d)}")
    d.advance(2_000)
    expect(!fc01Sent(d).isEmpty() && rpcRequests(d)[0].contains("BLE.SetConfig"), "${fc01Sent(d)}")
}

check("1.6.0 rpc: a lost acknowledgement is followed by a quiet time before the second try") {
    def d = newDriver()
    d.onHubCommand = null
    d.setBluetooth("on")
    d.advance(25_000)
    expect(rpcRequests(d).size() == 1, "${fc01Sent(d)}")
    d.advance(10_000)
    expect(rpcRequests(d).size() == 2, "${fc01Sent(d)}")
}

check("1.6.0 rpc: each chunk goes out after a pause, and an acknowledgement during the pause counts for nothing") {
    def d = newDriver()
    d.onHubCommand = null
    d.setBluetooth("on")
    deliver(d, rpcWriteAck)
    deliver(d, rpcWriteAck)
    expect(fc01Sent(d).size() == 1 && d.state.rpcPending.sent == 1, "${fc01Sent(d)} ${d.state.rpcPending}")
    d.advance(1_000)
    expect(fc01Sent(d).size() == 2, "${fc01Sent(d)}")
}

check("1.6.0 rpc: a delayed request is checked again when it starts, so a load that came on meanwhile stops it") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 0)
    d.updated(); d.advance(29_000)
    d.state.rpcBusyMs = d.now()
    d.advance(1_000)
    expect(d.state.rpcPending != null && fc01Sent(d).isEmpty(), "waiting: ${d.state}")
    knownPower(d, 900)
    d.advance(15_000)
    expect(fc01Sent(d).isEmpty() && d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: not sent ("), "${fc01Sent(d)} ${d.events}")
}

check("1.6.0 rpc: a restart notice in the second part of a reply is not missed") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    String first = '{"id":1,"src":"shellyplugusg4-aabbcc000001","result":{'
    deliver(d, rpcReply(first, first.length()))
    expect(d.state.rpcPending != null, "not judged yet: ${d.events}")
    deliver(d, rpcReply('"restart_required":true}}', 25))
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: restart required"), "${d.events}")
}

check("1.7.1 rpc: a success that never says whether it needs a restart stays unconfirmed, and the confirmed value stays") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    expect(d.state.rpcPending != null, "${d.events}")
    d.advance(6_000)
    expect(d.lastValue("lastSettingsWrite") == "power limit 500 W: unconfirmed (the plug took it but did not say whether it needs a restart, so it may not be in effect)", "${d.events}")
    expect(d.state.plugSettings?.power_limit == null, "not recorded as confirmed: ${d.state}")
}

check("1.6.0 rpc: a success that arrives at the last poll is judged when the time is up, not asked again") {
    def d = savedLimit()
    ackAll(d)
    d.advance(17_000)
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    d.advance(30_000)
    expect(d.lastValue("lastSettingsWrite") == "power limit 500 W: unconfirmed (the plug took it but did not say whether it needs a restart, so it may not be in effect)", "${d.events}")
    expect(d.state.plugSettings?.power_limit == null, "not recorded as confirmed: ${d.state}")
    expect(rpcRequests(d).size() == 1, "${rpcRequests(d)}")
}

check("1.6.0 wifi: a change never verified is forgotten after two minutes, and Refresh reads Wi-Fi again") {
    def d = newDriver()
    d.state.wifiTarget = [network: "Home Net", at: d.now()]
    d.advance(130_000)
    d.unschedule("wifiRead")
    d.refresh()
    expect(d.state.wifiTarget == null && d.dueAt.wifiRead != null, "${d.state} ${d.dueAt}")
}

check("1.7.1 wifi: an answer to an earlier read says nothing about a last read without an answer") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    3.times { d.advance(10_000); deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net")) }
    d.advance(180_000)
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: not verified (no answer from the plug)", "${d.lastValue('lastSettingsWrite')}")
    expect(d.logsMatching("Wi-Fi Home Net: connected").isEmpty(), "${d.logLines}")
}

check("1.7.1 wifi: an unchanged DHCP lease is a normal connection, and never proof of the password") {
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(10_000); deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    expect(d.logsMatching("Wi-Fi Home Net: connected").isEmpty(), "reported before the plug had time to reconnect: ${d.logLines}")
    9.times { d.advance(10_000); deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net")) }
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: connected, address 192.0.2.44 (no reconnect was seen; network and password not verified)", "${d.events}")
    expect(d.logsMatching("Wi-Fi Home Net: connected").size() == 1, "reported more than once: ${d.logLines}")
    def e = newDriver()
    deliver(e, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    e.setWifi("Home Net", "correct horse 42"); ackWifi(e, 4)
    e.advance(10_000)
    deliver(e, wifiStatusReply("connecting", "0.0.0.0", "Home Net"))
    deliver(e, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    expect(e.logsMatching("Wi-Fi Home Net: connected").size() == 1, "it left and came back: ${e.logLines}")
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: connected, address 192.0.2.44 (network and password not verified)", "${e.events}")
}

check("1.6.0 switch: the echoes of commands reversed before the plug answered are digital, and a later press is not") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "00"))
    d.on(); d.advance(200); d.off(); d.advance(200); d.on(); d.advance(200)
    ["01", "00", "01"].each { deliver(d, frame("0006", "0000", "10", it)); d.advance(100) }
    List types = d.eventsNamed("switch").drop(1).collect { it.type }
    expect(types == ["digital", "digital", "digital"], "${d.events}")
    expect(d.state.pendingSwitch == null && d.state.pendingBefore == null, "${d.state}")
    d.advance(1_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.eventsNamed("switch").last().type == "physical", "${d.events}")
}

// Guards the suite did not hold: each of these fails when its guard is taken out.

def shellySuccess = { d -> d.advance(2_000); chunk(d, '{"id":' + d.state.rpcPending.id + ',"src":"shellyplugusg4-aabbcc000001","r') }
def switchSetConfigs = { d -> rpcRequests(d).findAll { it.contains("Switch.SetConfig") } }

check("1.6.0 guard: a negative current reading still counts as load for a lower limit") {
    def d = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0508", "21", hex(9500, 4)))
    d.state.lastAmps = "-9.5"
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite")?.startsWith("current limit 10 A: not sent ("), "${rpcRequests(d)} ${d.events}")
}

check("1.6.0 rpc: a repeated rpcNext sends nothing while a chunk is unacknowledged") {
    def d = newDriver()
    d.onHubCommand = null
    d.setBluetooth("on")
    deliver(d, rpcWriteAck)
    d.advance(1_000)
    int before = fc01Sent(d).size()
    d.rpcNext()
    expect(before == 2 && fc01Sent(d).size() == before, "${fc01Sent(d)}")
}

check("1.6.0 trip: the lowest of two unconfirmed limits is remembered, until one is accepted") {
    def d = newDriver()
    d.settingsOutcome("power_limit", 500, "unconfirmed", "")
    d.settingsOutcome("power_limit", 900, "unconfirmed", "")
    expect(d.state.unsure.power_limit == 500, "${d.state}")
    d.settingsOutcome("power_limit", 1500, "accepted", "")
    expect(!d.state.unsure?.containsKey("power_limit"), "${d.state}")
}

check("1.6.0 sendSettings: a value the plug already confirmed is sent again") {
    def d = newDriver(powerLimitWatts: 1500)
    knownPower(d, 0)
    d.state.plugSettings = [power_limit: 1500]
    d.sendSettings(); d.advance(30_000)
    expect(rpcRequests(d).any { it.contains('"power_limit":1500') }, "${rpcRequests(d)} ${d.state}")
}

check("1.6.0 wifi: that the plug left the network is remembered across the next status read") {
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(10_000)
    deliver(d, wifiStatusReply("connecting", "0.0.0.0", "Home Net"))
    d.advance(16_000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.45", "Home Net"))
    expect(d.logsMatching("Wi-Fi Home Net: connected").size() == 1, "${d.logLines} ${d.state}")
}

check("1.6.0 radio: a successful Bluetooth or Wi-Fi command starts no saved setting that is still unsent") {
    ["setBluetooth", "on", "off"].each { String command ->
        def d = newDriver(powerLimitWatts: 500)
        knownPower(d, 0)
        d.state.wanted = [power_limit: 500]; d.state.prefSeen = [power_limit: 500]
        if (command == "setBluetooth") d.setBluetooth("on") else d.wifiOnOff(command)
        shellySuccess(d)
        expect(d.lastValue("lastSettingsWrite")?.contains(": accepted"), "${command} positive control: ${d.events}")
        d.advance(60_000)
        expect(switchSetConfigs(d).isEmpty(), "${command}: ${rpcRequests(d)}")
    }
}

check("1.6.0 guard: a reading older than a repeated on blocks a lower limit") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    knownPower(d, 0)
    d.advance(1_000)
    d.on()
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite")?.contains("since the plug was told to switch on"), "${rpcRequests(d)} ${d.events}")
}

check("1.6.0 guard: a load of exactly 90 % of a new current or power limit blocks it") {
    def d = newDriver(powerLimitWatts: null, currentLimitAmps: 10)
    giveUnits(d, UNITS_020000FF)
    deliver(d, frame("0B04", "0508", "21", hex(9000, 4)))
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.lastValue("lastSettingsWrite")?.startsWith("current limit 10 A: not sent ("), "${rpcRequests(d)} ${d.events}")
    def e = newDriver(powerLimitWatts: 500)
    knownPower(e, 450)
    saveAndApply(e)
    expect(rpcRequests(e).isEmpty() && e.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: not sent ("), "${rpcRequests(e)} ${e.events}")
}

check("1.6.0 guard: a current or voltage that rises between chunks stops the request") {
    [[prefs: [currentLimitAmps: 10], attr: "0508", before: 0, after: 9500],
     [prefs: [voltageLimitVolts: 130], attr: "0505", before: 12000, after: 12800]].each { Map c ->
        def d = newDriver([powerLimitWatts: null] + c.prefs)
        d.onHubCommand = null
        giveUnits(d, UNITS_020000FF)
        deliver(d, frame("0B04", c.attr as String, "21", hex(c.before as long, 4)))
        saveAndApply(d)
        expect(fc01Sent(d).size() == 1 && d.state.rpcPending != null, "positive control: ${d.events}")
        deliver(d, frame("0B04", c.attr as String, "21", hex(c.after as long, 4)))
        deliver(d, rpcWriteAck)
        d.advance(5_000)
        expect(fc01Sent(d).size() == 1 && d.state.rpcPending == null, "${c.prefs}: ${fc01Sent(d)} ${d.events}")
    }
}

check("1.6.0 preferences: after 'restart required' the previously confirmed value is sent again when saved") {
    def d = newDriver(powerLimitWatts: 500)
    knownPower(d, 0)
    d.state.plugSettings = [power_limit: 500]; d.state.prefSeen = [power_limit: 500]
    d.settings.powerLimitWatts = 600
    saveAndApply(d)
    d.advance(2_000)
    String reply = '{"id":1,"src":"shellyplugusg4-aabbcc000001","result":{"restart_required":true}}'
    rpcLength(d, reply.length())
    chunk(d, reply.substring(0, 46)); chunk(d, reply.substring(50))
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 600 W: restart required"), "${d.events}")
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    d.advance(15_000)
    expect(rpcRequests(d).any { it.contains('"power_limit":500') }, "${rpcRequests(d)} ${d.state}")
}

check("1.6.0 held: nothing is written to a plug not heard from within the health timeout, or asked in vain") {
    def d = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(3 * 3_600_000L)
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty() && d.state.settingsHeld == true, "old: ${rpcRequests(d)} ${d.state}")
    def e = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    deliver(e, frame("0006", "0000", "10", "00"))
    e.state.awaitingAnswer = true
    saveAndApply(e)
    expect(rpcRequests(e).isEmpty() && e.state.settingsHeld == true, "unanswered: ${rpcRequests(e)} ${e.state}")
}

check("1.6.0 health: a plug already offline gets no new ping round from held settings or a repeated silence") {
    def d = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    giveUnits(d, UNITS_020000FF)
    d.sendEvent(name: "healthStatus", value: "offline")
    d.state.setupMissed = true                          // the one warning is out already
    saveAndApply(d)
    expect(d.state.settingsHeld == true && d.state.healthPingMs == null, "held: ${d.state}")
    def e = newDriver()
    e.sendEvent(name: "healthStatus", value: "offline")
    e.state.setupMissed = true
    e.notAnswering()
    expect(e.state.healthPingMs == null, "silent: ${e.state}")
}

check("1.6.0 health: a ping check with no round running marks nothing offline") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "00"))
    d.healthConfirm()
    expect(d.lastValue("healthStatus") != "offline", "${d.events}")
}

check("1.6.0 rpc: a reply length of zero is no reply length") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    rpcLength(d, 0)
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    expect(d.state.rpcPending != null && d.state.rpcPending.replyLength == null, "${d.state} ${d.events}")
}

check("1.6.0 readback: another request's reply lends no value, neither before our opening nor after it") {
    def read = { List<Closure> texts ->
        def d = powerOnSet(startUpOnOff: false)
        d.healthCheck()
        d.advance(3_000)
        String id = wireIdOf(d)
        texts.each { chunk(d, it(id) as String) }
        expect(d.state.rpcPending != null && d.lastValue("powerOnState") == null && d.state.powerOnStateVerifiedMs == null, "${d.state} ${d.events}")
    }
    def value = { id -> '"initial_state":"restore_last",' }
    def foreign = { id -> '{"id":"zz","src":"a",' }
    def ours = { id -> '{"id":' + id + ',"src":"a","result":{' }
    read([value, foreign, ours])
    read([ours, foreign, value])
}

check("1.6.0 wifi: a late wifiNext or wifiStart sends nothing while a frame waits or has gone") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42")
    expect(wifiSent(d).size() == 1, "${wifiSent(d)}")
    d.wifiNext()
    d.wifiStart()
    expect(wifiSent(d).size() == 1, "${wifiSent(d)}")
}

check("1.6.0 wifi: a stray acknowledgement before the first frame does not cut the quiet window short") {
    def d = newDriver()
    d.setWifi("Old Net", "correct horse 42"); ackWifi(d, 4)
    d.setWifi("Home Net", "correct horse 42")
    def writes = { d.sentCommands().count { it.contains(" 0xFC02 ") && it =~ /\{049014[0-9A-F]{2}02/ } }
    int before = writes()
    expect(before == 4 && d.state.wifiPending?.sent == 0, "positive control, the second setup waits: ${before} ${d.state}")
    deliver(d, wifiAck())
    d.advance(3_000)
    expect(writes() == before, "${wifiSent(d)}")
}

check("1.6.0 wifi: the old address under the new network name is no proof of the new network") {
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Old Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(10_000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))
    expect(d.logsMatching("Wi-Fi Home Net: connected").isEmpty(), "${d.logLines}")
}

check("1.6.0 wifi: a new setup ends the check of the one before") {
    def d = newDriver()
    d.state.wifiTarget = [network: "Old Net", at: d.now()]
    d.setWifi("Home Net", "correct horse 42")
    expect(d.state.wifiTarget == null, "${d.state}")
}

check("1.6.0 trip: an off long after an off command that never arrived is no late answer to it") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    knownPower(d, 1800)
    d.off()
    d.advance(70_000)
    knownPower(d, 1800)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "${d.logLines} ${d.events}")
}

check("1.6.0 switch: a stale report just after a command leaves the command waiting for its echo") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "00"))
    d.on(); d.advance(500)
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(500)
    deliver(d, frame("0006", "0000", "10", "01"))
    expect(d.eventsNamed("switch").last().type == "digital", "${d.events}")
}

check("1.6.0 trip: an off well after the auto-off timer was due is not put down to the timer") {
    def d = newDriver(powerLimitWatts: null, autoOffSeconds: 600)
    giveUnits(d, UNITS_020000FF)
    saveAndApply(d)
    d.advance(2_000)
    chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    d.on(); d.advance(500)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(700_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.state.plugSettings.auto_off == 600, "positive control: ${d.state}")
    expect(d.logsMatching("auto-off timer").isEmpty(), "${d.logLines}")
}

check("1.6.0 wifi and rpc: a frame from another endpoint or manufacturer is no answer of the plug's") {
    [[sourceEndpoint: "01"], [manufacturerId: "1234"]].each { Map other ->
        def d = newDriver()
        d.setWifi("Home Net", "correct horse 42")
        4.times { deliver(d, wifiAck() + other); d.advance(2_000) }
        expect(wifiSent(d).size() == 1, "${other}: ${wifiSent(d)}")
        deliver(d, wifiAck()); d.advance(2_000)
        expect(wifiSent(d).size() == 2, "positive control: ${wifiSent(d)}")
    }
    def e = newDriver()
    deliver(e, wifiStatusReply("got ip", "192.0.2.44") + [sourceEndpoint: null, manufacturerId: null])
    expect(e.lastValue("wifiIp") == "192.0.2.44", "a missing field is accepted: ${e.events}")
}

check("1.6.0 preferences: a fraction is not cut or rounded: it is not sent and the log says what to enter") {
    def d = newDriver(powerLimitWatts: 1500.5, autoOffSeconds: "600.9", currentLimitAmps: "7.5", voltageLimitVolts: "250.0")
    knownPower(d, 0)
    d.updated()
    expect(d.state.wanted == [voltage_limit: 250], "${d.state.wanted}")
    ["autoOffSeconds = 600.9", "powerLimitWatts = 1500.5", "currentLimitAmps = 7.5"].each { String text ->
        expect(d.logsMatching(text + ": enter a whole number").size() == 1, "${text}: ${d.logLines}")
    }
}

// Review of v1.7.0. Add these to the existing behavioral suite before fixing the driver.

check("upgrade: saving only logging first must not replay a legacy higher cutoff") {
    def d = newDriver(powerLimitWatts: 1800)
    d.state.remove("schema")
    d.state.plugSettings = [power_limit: 500]
    d.state.settingsSkip = ["power_limit"]
    d.state.lastRxMs = d.now()
    d.settings.txtEnable = false
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "a logging edit sent a plug setting: ${rpcRequests(d)}")
    expect(d.state.plugSettings.power_limit == 500, "lost the previously confirmed setting")
}

check("guard: an unchanged on echo is not a power reading after an on request") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, frame("0006", "0000", "10", "01"))
    knownPower(d, 0)
    d.advance(5_000)
    d.on()
    deliver(d, frame("0006", "0000", "10", "01"))
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "the old reading authorized a cutoff: ${rpcRequests(d)}")
    knownPower(d, 100)
    d.sendSettings()
    expect(rpcRequests(d).any { it.contains('"power_limit":500') }, "fresh low load must allow explicit resend")
}

check("guard: changing the reporting interval cannot revive an expired sample") {
    def d = newDriver(reportMaxSeconds: 600)
    knownPower(d, 0)
    d.advance(1_200_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    d.settings.reportMaxSeconds = 3600
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "a stale power reading became fresh again")
}

check("rpc: a rejected retry cannot resolve an earlier fully sent write") {
    def d = savedLimit()
    d.state.plugSettings = [power_limit: 1500]
    ackAll(d)
    d.advance(26_000)
    expect(d.state.rpcPending?.attempt == 2 && d.state.rpcPending?.awaiting == true, "expected retry TxCtl")
    deliver(d, rpcWriteAck + [data: ["87", "01", "00"]])
    expect(d.lastValue("lastSettingsWrite")?.contains("unconfirmed") == true, "the first write may have taken effect")
    d.settings.powerLimitWatts = 1500
    saveAndApply(d)
    expect(d.state.rpcPending?.value == 1500, "must be possible to restore the old limit")
}

check("rpc: a result prefix without a restart answer cannot confirm an active limit") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    d.advance(6_000)
    expect(d.state.plugSettings?.power_limit != 500, "restart state unknown")
}

check("trip: a fully transmitted lower cutoff counts before its answer arrives") {
    def d = newDriver(powerLimitWatts: 500)
    deliver(d, frame("0006", "0000", "10", "01"))
    knownPower(d, 100)
    saveAndApply(d)
    expect(d.state.rpcPending?.delivered == true, "expected the full cutoff to be sent")
    knownPower(d, 550)
    d.advance(1_000)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("tripCount") == 1, "missed a possible trip while awaiting the reply")
}

check("health: first Save without Configure holds settings until the plug answers") {
    def d = newDriver(autoOffSeconds: 600)
    d.onHubCommand = null
    d.installed()
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "TxCtl went to a plug that never answered")
    deliver(d, frame("0006", "0000", "10", "00"))
    d.advance(30_000)
    expect(rpcRequests(d).size() == 1, "one settings request should start after a real response")
}

check("health: a report with no records cannot revive the plug") {
    def d = newDriver()
    d.configure()
    d.advance(9_000)
    deliver(d, catchall("0B04", "0A", []))
    expect(d.lastValue("healthStatus") != "online" && d.dueAt.resumeSetup == null, "empty report revived setup")
    d.advance(200_000)
    expect(d.lastValue("healthStatus") == "offline", "silence must still reach the offline verdict")
}

check("reporting: a valid raw report updates the same timestamp as a decoded report") {
    def d = newDriver()
    giveUnits(d, [power: [1, 1]])
    deliver(d, catchall("0B04", "0A", ["0B", "05", "29", "64", "00"]))
    expect(d.state.lastWatts == 100, "test frame was not decoded")
    expect(d.state.reportMs?.get("0B04/050B") == d.now(), "missing report timestamp for active power")
}

check("wifi: an empty FC02 write response cannot authorize the next setup frame") {
    def d = newDriver()
    d.setWifi("Test Net", "test-only-123")
    expect(wifiSent(d).size() == 1, "expected the initial reset")
    deliver(d, wifiAck() + [data: []])
    d.advance(2_000)
    expect(wifiSent(d).size() == 1, "an empty response advanced setup")
}

// ---- 1.7.1: controls for the repaired guards

check("1.7.1 health: a frame from another endpoint neither stamps health nor resumes setup, the plug's own endpoint does") {
    def d = newDriver(); giveUnits(d, UNITS_020000FF)
    d.state.lastRxMs = d.now() - 1000L; d.state.setupMissed = true
    long before = d.state.lastRxMs
    d.advance(120_000)
    deliver(d, frame("0B04", "050B", "29", "0064") + [endpoint: "02"])
    expect(d.state.lastRxMs == before, "endpoint 02 changed the health time")
    expect(d.state.setupMissed == true, "endpoint 02 resumed the setup")
    deliver(d, frame("0B04", "050B", "29", "0064"))
    expect(d.state.lastRxMs > before, "positive control: endpoint 01 did not count")
    expect(!d.state.setupMissed, "positive control: endpoint 01 did not resume the setup")
}

check("1.7.1 health: the invalid value counts as an answer but not as a report, a real value counts as both") {
    def d = newDriver(); giveUnits(d, UNITS_020000FF)
    d.state.reportMs = [:]
    d.state.lastRxMs = d.now() - 60000L
    long before = d.state.lastRxMs
    deliver(d, frame("0B04", "050B", "29", "8000"))
    expect(d.state.lastRxMs > before, "the plug answered, but health was not stamped")
    expect(!(d.state.reportMs ?: [:])["0B04/050B"], "an invalid value counted as a report: ${d.state.reportMs}")
    deliver(d, frame("0B04", "050B", "29", "0064"))
    expect((d.state.reportMs ?: [:])["0B04/050B"] != null, "positive control: a real value did not count")
}

check("1.7.1 health: decoded, additional and raw attributes stamp their report time alike") {
    ["decoded": { d -> deliver(d, frame("0B04", "050B", "29", "0064")) },
     "additional": { d -> deliver(d, frame("0B04", "0505", "21", "2EE0", [more("050B", "29", "0064")])) },
     "raw": { d -> deliver(d, catchall("0B04", "0A", ["0B", "05", "29", "64", "00"])) }].each { shape, send ->
        def d = newDriver(); giveUnits(d, UNITS_020000FF)
        d.state.reportMs = [:]
        send(d)
        expect((d.state.reportMs ?: [:])["0B04/050B"] == d.now(), "${shape}: ${d.state.reportMs}")
    }
}

check("1.7.1 health: a read answer proves the plug is there but is no periodic report") {
    def d = newDriver(); giveUnits(d, UNITS_020000FF)
    d.state.reportMs = [:]
    d.state.lastRxMs = d.now() - 60000L
    deliver(d, frame("0B04", "050B", "29", "0064", null, "01"))
    expect(d.state.lastRxMs == d.now(), "a read answer did not count for health")
    expect(!(d.state.reportMs ?: [:])["0B04/050B"], "a read answer counted as a report")
}

check("1.7.1 health: settings held for a plug never heard from go out once, after its first answer") {
    def d = newDriver([powerOnState: "off", powerLimitWatts: null])
    d.state.remove("lastRxMs")
    d.updated(); d.advance(60000)
    expect(switchSetConfigs(d).isEmpty(), "settings went to a plug that never answered")
    deliver(d, frame("0B04", "0505", "21", "2EE0"))
    d.advance(32_000); shellySuccess(d); d.advance(60000)
    int sent = switchSetConfigs(d).size()
    expect(sent == 1, "expected one write after the first answer, got ${sent}")
    deliver(d, frame("0B04", "0505", "21", "2EE0"))
    d.advance(60000)
    expect(switchSetConfigs(d).size() == sent, "the second answer sent the settings again")
}

check("1.7.1 wifi: a malformed write response is no acknowledgement, exactly one 00 is") {
    [[], ["00", "01"]].each { data ->
        def d = newDriver()
        d.setWifi("Home Net", "correct horse 42"); d.advance(100)
        int sent = wifiSent(d).size()
        deliver(d, wifiFrame("04", data)); d.advance(2_100)
        expect(wifiSent(d).size() == sent, "${data} moved the setup on")
        deliver(d, wifiAck()); d.advance(2_100)
        expect(wifiSent(d).size() > sent, "positive control after ${data}: 00 did not move the setup on")
    }
}

check("1.7.1 wifi: an address from before a new connection attempt is not the new address") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4); d.advance(10000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44"))
    deliver(d, wifiStatusReply("connecting", ""))
    d.advance(1000)
    expect(!(d.lastValue("lastSettingsWrite")?.contains("connected, address")), "verified without a new address: ${d.lastValue('lastSettingsWrite')}")
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net")); d.advance(1000)
    expect(d.lastValue("lastSettingsWrite")?.contains("connected, address 192.0.2.44"), "positive control, same address after reconnecting: ${d.lastValue('lastSettingsWrite')}")
    expect(d.lastValue("lastSettingsWrite")?.contains("network and password not verified"), "the result claims more than a connection")
}

check("1.7.1 wifi: a newer command reports the check it replaces, both ways") {
    def d = newDriver()
    d.wifiOnOff("on"); d.advance(2_000); chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi on: accepted, checking the connection", "intermediate: ${d.lastValue('lastSettingsWrite')}")
    d.setWifi("Home Net", "correct horse 42")
    expect(d.events.any { "${it.value}".contains("Wi-Fi on: not verified (replaced by a newer Wi-Fi command)") }, "on, then setWifi: nothing said")
    ackWifi(d, 4)
    d.wifiOnOff("off")
    expect(d.events.any { "${it.value}".contains("Home Net: not verified (replaced by a newer Wi-Fi command)") }, "setWifi, then off: nothing said")
}

check("1.7.1 wifi: the password reaches no log, event or saved state after the setup") {
    def d = newDriver([logEnable: true])
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4)
    d.advance(120000)
    ["log": d.logLines, "events": d.events, "state": d.state].each { where, what ->
        expect(!"${what}".contains("correct horse 42"), "the password is in ${where}")
    }
    expect("${d.logLines}".contains("Home Net"), "positive control: the log holds nothing about the setup")
}

check("1.7.1 bluetooth: only firmware known to be older than 2.0.0 gets the old enable setting") {
    ["1.6.2": true, "2.0.0": false, "2.2.2": false, "2.2.0-beta1": false, "020202FF": false, (null): false].each { build, legacy ->
        def d = newDriver()
        if (build) d.device.updateDataValue("softwareBuild", "${build}")
        d.setBluetooth("off"); d.advance(3000)
        def cfg = new groovy.json.JsonSlurper().parseText(rpcRequests(d).find { it.contains("BLE.SetConfig") } ?: "{}").params?.config
        expect(cfg?.rpc?.enable == false, "${build}: rpc.enable missing: ${cfg}")
        expect(cfg?.containsKey("enable") == legacy, "${build}: ${cfg}")
    }
}

// The two follow-ups of the review of 1.7.1, and guards whose loss no test noticed.
def onOffFrame = { frame("0006", "0000", "10", "00") }
def wifiText = { String attr, String text -> [attr, "00", "00", "42", String.format("%02X", text.length())] + textBytes(text) }

check("1.7.1 health: a limit held for a silent plug gets a fresh reading first and goes out once") {
    def d = newDriver([powerLimitWatts: 1000])
    knownPower(d, 0)
    d.advance(3_660_000)
    d.sendSettings(); d.advance(40_000)
    expect(d.state.settingsHeld == true && !d.state.setupMissed, "set-up: the settings were not held: ${d.state}")
    int before = d.sentCommands().size()
    deliver(d, onOffFrame())
    def reads = d.sentCommands().drop(before).findAll { it.contains("0x0B04") && it.contains("0x050B") }
    expect(reads.size() == 1, "no power reading asked for: ${d.sentCommands().drop(before)}")
    d.advance(1_000); knownPower(d, 0)
    d.advance(32_000)
    expect(switchSetConfigs(d).size() == 1, "the held limit did not go out: ${d.lastValue('lastSettingsWrite')}, wanted ${d.state.wanted}")
}

check("1.7.1 health: answers that keep coming do not put off the held settings") {
    def d = newDriver([powerOnState: "off", powerLimitWatts: null])
    d.state.remove("lastRxMs")
    d.updated(); d.advance(60_000)
    expect(d.state.settingsHeld == true, "set-up: the settings were not held")
    3.times { deliver(d, onOffFrame()); d.advance(20_000) }
    expect(switchSetConfigs(d).size() >= 1, "each answer put the settings off again")
}

check("1.7.1 health: a report without a value does not count as an answer, one with a value does") {
    def d = newDriver(); giveUnits(d, UNITS_020000FF)
    d.state.lastRxMs = d.now() - 1000L
    long before = d.state.lastRxMs
    d.advance(120_000)
    deliver(d, frame("0B04", "050B", "29", "0064") + [value: null])
    expect(d.state.lastRxMs == before, "an empty report changed the health time")
    deliver(d, frame("0B04", "050B", "29", "0064"))
    expect(d.state.lastRxMs > before, "positive control: a real report did not count")
}

check("1.7.1 guard: a reading keeps the shorter of the two intervals when the setting is lowered") {
    def d = newDriver(reportMaxSeconds: 3600)
    knownPower(d, 0)
    d.settings.reportMaxSeconds = 600
    d.advance(1_200_000)
    deliver(d, onOffFrame())
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "a reading older than the present interval was used")
    knownPower(d, 0)
    d.sendSettings(); d.advance(5_000)
    expect(switchSetConfigs(d).size() == 1, "positive control: a new reading did not release the limit: ${d.lastValue('lastSettingsWrite')}")
}

// The unloaded-plug test of this guard: the plug is pulled from the wall, so the refresh a Save sends brings no new reading.
check("1.7.1 guard: a reading taken at a 60 s interval is too old after three minutes, whatever interval the same Save sets") {
    def d = newDriver(reportMaxSeconds: 60)
    deliver(d, frame("0006", "0000", "10", "00"))
    knownPower(d, 0)
    expect(d.state.readingMax?.power == 60, "the reading was not stored with its interval: ${d.state.readingMax}")
    d.advance(160_000)
    d.settings.reportMaxSeconds = 3600
    d.settings.powerLimitWatts = 1000
    saveAndApply(d)
    expect(rpcRequests(d).isEmpty(), "a reading older than its own limit was used")
    expect(d.lastValue("lastSettingsWrite")?.contains("the plug's last power reading is 3 min old"), "${d.lastValue('lastSettingsWrite')}")
    deliver(d, frame("0006", "0000", "10", "00"))
    knownPower(d, 0)
    d.sendSettings(); d.advance(5_000)
    expect(switchSetConfigs(d).size() == 1, "positive control: a new reading did not release the limit: ${d.lastValue('lastSettingsWrite')}")
}

check("1.7.1 rpc: a reply whose text and length disagree about the restart is unconfirmed") {
    [[0, "accepted"], [-1, "unconfirmed (the plug took it but gave conflicting answers on"]].each { int off, String outcome ->
        def d = savedLimit()
        ackAll(d)
        String text = bleOpening + 'esult":{"restart_required":false}}'
        d.advance(2_000)
        rpcLength(d, text.length() + off)
        chunk(d, text.substring(50)); chunk(d, text.substring(0, 46))              // the last part first: the opening is judged with both
        d.advance(6_000)
        expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: ${outcome}"), "length off by ${off}: ${d.lastValue('lastSettingsWrite')}")
        expect((d.state.plugSettings?.power_limit != null) == (off == 0), "length off by ${off}: ${d.state.plugSettings}")
    }
}

check("1.7.1 rpc: a write response with more than its one status byte does not move the request on") {
    def d = savedLimit()
    def frames = { d.sentCommands().count { it.contains(" 0xFC01 ") } }
    int sent = frames()
    deliver(d, rpcWriteAck + [data: ["00", "01"]]); d.advance(1_000)
    expect(frames() == sent, "a malformed response moved the request on")
    deliver(d, rpcWriteAck); d.advance(1_000)
    expect(frames() > sent, "positive control: a proper response did not")
}

check("1.7.1 wifi: a read during the setup does not hide the change of network") {
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Old Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 3)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net"))         // the staged name, the old connection
    ackWifi(d, 1); d.advance(10_000)
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Home Net")); d.advance(1_000)
    expect(!d.lastValue("lastSettingsWrite")?.contains("connected, address"), "the old address was taken as the new one")
    deliver(d, wifiStatusReply("got ip", "192.0.2.60", "Home Net")); d.advance(1_000)
    expect(!d.lastValue("lastSettingsWrite")?.contains("connected, address"), "a new address alone was taken as a new connection: ${d.lastValue('lastSettingsWrite')}")
    deliver(d, wifiStatusReply("connecting", "", "Home Net"))
    deliver(d, wifiStatusReply("got ip", "192.0.2.60", "Home Net")); d.advance(1_000)
    expect(d.lastValue("lastSettingsWrite")?.contains("connected, address 192.0.2.60"), "positive control, seen reconnecting: ${d.lastValue('lastSettingsWrite')}")
}

check("1.7.1 wifi: a connection through a fallback network is never reported as the typed network") {
    // A wrong password: the plug drops off, then its second saved network answers. 0x0005 keeps the name that was written.
    def d = newDriver()
    deliver(d, wifiStatusReply("got ip", "192.0.2.44", "Old Net"))
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4); d.advance(10_000)
    deliver(d, wifiStatusReply("connecting", "", "Home Net"))
    deliver(d, wifiStatusReply("got ip", "192.0.2.77", "Home Net")); d.advance(1_000)
    expect(d.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: connected, address 192.0.2.77 (network and password not verified)", "${d.lastValue('lastSettingsWrite')}")
    // The plug reports another network than the typed one, even after a reconnect
    def e = newDriver()
    e.setWifi("Home Net", "correct horse 42"); ackWifi(e, 4); e.advance(10_000)
    deliver(e, wifiStatusReply("connecting", "", "Old Net"))
    10.times { deliver(e, wifiStatusReply("got ip", "192.0.2.77", "Old Net")); e.advance(10_000) }
    expect(e.logsMatching("Wi-Fi Home Net: connected").isEmpty(), "${e.logLines}")
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: not verified (the plug answered status got ip, address 192.0.2.77, and is set to network Old Net)", "${e.lastValue('lastSettingsWrite')}")
    // It never says which network it is set to
    def f = newDriver()
    f.setWifi("Home Net", "correct horse 42"); ackWifi(f, 4)
    10.times { f.advance(10_000); deliver(f, wifiStatusReply("got ip", "192.0.2.77")) }
    expect(f.lastValue("lastSettingsWrite") == "Wi-Fi Home Net: not verified (the plug answered status got ip, address 192.0.2.77, and not which network it is set to)", "${f.lastValue('lastSettingsWrite')}")
}

check("1.7.1 wifi: on without a network saved on the plug is not verified and points to setWifi") {
    ["disconnected": "status disconnected", "connecting": "status connecting"].each { String status, String seen ->
        def d = newDriver()
        d.wifiOnOff("on"); d.advance(2_000); chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
        10.times { d.advance(10_000); deliver(d, wifiStatusReply(status, "")) }
        String said = "${d.lastValue('lastSettingsWrite')}"
        expect(said.startsWith("Wi-Fi on: not verified (") && said.contains(seen), "${said}")
        expect(said.endsWith("on uses the network and password saved on the plug, and if it has none, run setWifi)"), "${said}")
        expect(d.logsMatching("Wi-Fi on: connected").isEmpty(), "${d.logLines}")
    }
    def e = newDriver()
    e.wifiOnOff("on"); e.advance(2_000); chunk(e, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r')
    e.advance(10_000); deliver(e, wifiStatusReply("got ip", "192.0.2.44")); e.advance(1_000)
    expect(e.lastValue("lastSettingsWrite") == "Wi-Fi on: connected, address 192.0.2.44 (network not verified)", "positive control: ${e.lastValue('lastSettingsWrite')}")
}

check("1.7.1 wifi: the write-only password attribute is never read") {
    def d = newDriver()
    d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4); d.advance(130_000)
    d.refresh(); d.advance(5_000)
    d.wifiOnOff("on"); d.advance(2_000); chunk(d, '{"id":1,"src":"shellyplugusg4-aabbcc000001","r'); d.advance(130_000)
    List reads = wifiSent(d).findAll { it != null && it[0] == "00" }
    List attrs = reads.collectMany { it[1].toList().collate(4)*.join() }
    expect(attrs.contains("0500") && attrs.contains("0000"), "positive control: no status or network read: ${reads}")
    expect(!attrs.contains("0600"), "the password attribute was read: ${reads}")
}

check("1.7.1 wifi: an address counts only together with the connection it was read in") {
    ["read before the plug left": [wifiText("00", "got ip") + wifiText("01", "192.0.2.44"), wifiText("00", "connecting")],
     "read while still connecting": [wifiText("00", "connecting") + wifiText("01", "192.0.2.44")]].each { what, answers ->
        def d = newDriver()
        d.setWifi("Home Net", "correct horse 42"); ackWifi(d, 4); d.advance(10_000)
        answers.each { deliver(d, wifiFrame("01", it)) }
        deliver(d, wifiFrame("01", wifiText("00", "got ip") + wifiText("05", "Home Net"))); d.advance(1_000)
        expect(!d.lastValue("lastSettingsWrite")?.contains("connected, address"), "${what}: ${d.lastValue('lastSettingsWrite')}")
        deliver(d, wifiFrame("01", wifiText("01", "192.0.2.44"))); d.advance(1_000)
        expect(d.lastValue("lastSettingsWrite")?.contains("connected, address 192.0.2.44"), "positive control, ${what}: ${d.lastValue('lastSettingsWrite')}")
    }
}

check("1.7.1 wifi: an empty status changes nothing") {
    def d = newDriver()
    deliver(d, wifiFrame("01", wifiText("00", "got ip")))
    deliver(d, wifiFrame("01", wifiText("00", "")))
    expect(d.lastValue("wifiStatus") == "got ip", "wifiStatus became '${d.lastValue('wifiStatus')}'")
    deliver(d, wifiFrame("01", wifiText("00", "disconnected")))
    expect(d.lastValue("wifiStatus") == "disconnected", "positive control")
}

// --------------------------------------------------------------------------- upgrades from recorded states
// tests/groovy/upgrade_states.json holds what the released drivers 1.5.3 and 1.7.0 themselves left behind in the stub
// (make_upgrade_states.sh records it): the plug confirmed 500 W, the preference says 1800 W, and the work was
// interrupted at different points. The hub keeps state, preferences and scheduled jobs across a driver update.
def upgradeStates = new groovy.json.JsonSlurper().parse(new File("tests/groovy/upgrade_states.json")) as Map

/** This driver on a device as the recorded release left it. sentLimits collects every power limit a request carried. */
def restore = { String name, List sentLimits ->
    Map f = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(upgradeStates[name])) as Map
    def d = newDriver()
    d.settings.clear(); d.settings.putAll(f.settings as Map)
    d.state.clear(); d.state.putAll(f.state as Map)
    d.clockMs = f.clockMs as Long
    d.dueAt.clear(); (f.jobs as Map).each { k, v -> d.dueAt[k as String] = d.clockMs + (v as Long) }
    d.periodic.clear(); (f.periodic as Map).each { k, v -> d.periodic[k as String] = v as Integer }
    def ack = d.onHubCommand
    d.onHubCommand = { List<String> cmds ->
        // Looked at frame by frame: the rest of a request that an earlier version began has no opening of its own.
        if (cmds.any { it ==~ /.*0xFC01 \{049014[0-9A-F]{2}02.*/ } && d.state.rpcPending?.key == "power_limit") {
            sentLimits << (d.state.rpcPending.value as BigDecimal).intValue()
        }
        ack(cmds)
    }
    d
}
/** The plug is there, idle and reporting, for an hour and then a day. */
def plugAnswers = { d ->
    giveUnits(d, [current: [1, 1000]])
    7.times {
        deliver(d, frame("0006", "0000", "10", "00"))
        knownPower(d, 0)
        deliver(d, frame("0B04", "0508", "21", "0000"))
        d.advance(600_000)
    }
    d.advance(86_400_000L)
    knownPower(d, 0)
    deliver(d, frame("0B04", "0508", "21", "0000"))
    d.advance(120_000)
}
def entryPoints = { String name ->
    Map entries = [
        "a Save that only changes a logging switch": { d -> d.settings.txtEnable = !d.settings.txtEnable; d.updated() },
        "Configure": { d -> d.configure() },
        "Refresh": { d -> d.refresh() },
        "a power report": { d -> knownPower(d, 0) },
        "a write acknowledgement": { d -> deliver(d, rpcWriteAck) },
        "the hub's restart": { d -> d.advance(1) },
    ]
    (upgradeStates[name].jobs as Map).keySet().each { String job ->
        entries["the scheduled ${job}".toString()] = { d -> d.dueAt.remove(job); d."$job"(); d.persistState() }
    }
    entries["the periodic healthCheck"] = { d -> d.healthCheck(); d.persistState() }
    entries
}
def NOT_AUTHORIZED = upgradeStates.keySet().findAll { it.startsWith("1.5.3") || it.startsWith("1.7.0 mistake") }

check("upgrade: the recorded states are the ones the tests need") {
    expect(NOT_AUTHORIZED.size() == 12, "12 recorded states hold an unasked 1800 W, got ${NOT_AUTHORIZED}")
    upgradeStates.each { String name, Map f ->
        expect((f.state.schema == 3) == name.startsWith("1.7.0"), "${name}: schema ${f.state.schema}")
    }
    NOT_AUTHORIZED.each { String name ->
        Map f = upgradeStates[name] as Map
        expect((f.settings.powerLimitWatts as int) == 1800, "${name}: preference ${f.settings.powerLimitWatts}")
        expect((f.state.cutoffWatts as int) == 500, "${name}: confirmed ${f.state.cutoffWatts}")
        if (name.startsWith("1.7.0")) expect((f.state.wanted.power_limit as int) == 1800, "${name}: wanted ${f.state.wanted}")
    }
}
NOT_AUTHORIZED.each { String name ->
    check("upgrade from ${name}: whatever runs first, the old 1800 W is not sent over the confirmed 500 W") {
        entryPoints(name).each { String entry, Closure run ->
            List limits = []
            def d = restore(name, limits)
            run(d)
            plugAnswers(d)
            expect(!limits.contains(1800), "${entry} first: a request with 1800 W went out ${limits.count(1800)} times")
            expect((d.state.plugSettings.power_limit as int) == 500, "${entry} first: the confirmed limit became ${d.state.plugSettings}")
            expect(d.logsMatching("upgrade:").size() == 1, "${entry} first: ${d.logsMatching('upgrade:')}")
            expect(d.logsMatching("upgrade:").every { it.toString().contains("1800 W") }, "${entry} first: names the limit: ${d.logsMatching('upgrade:')}")
            expect(d.state.rpcPending == null, "${entry} first: nothing is left pending: ${d.state.rpcPending}")
        }
    }
    check("upgrade from ${name}: an edit made afterwards, and sendSettings, still work") {
        List limits = []
        def d = restore(name, limits)
        d.refresh()
        plugAnswers(d)
        expect(limits.isEmpty(), "nothing before the edit: ${limits}")
        d.settings.powerLimitWatts = 1200
        saveAndApply(d)
        d.advance(5_000)
        expect(limits.contains(1200), "the edited 1200 W is sent: ${limits}")
        expect(!limits.contains(1800), "and only that: ${limits}")
        limits = []
        d = restore(name, limits)
        d.refresh()
        plugAnswers(d)
        d.sendSettings()
        d.advance(60_000)
        expect(limits.contains(1800), "sendSettings sends the stored 1800 W: ${limits}")
    }
}
check("upgrade from 1.7.0: 1800 W saved while the plug was offline is withdrawn when it comes back") {
    String name = "1.7.0 raised to 1800 W while offline, held"
    def offline = { List limits ->
        def d = restore(name, limits)
        d.device.current.healthStatus = "offline"                     // the hub keeps the attribute; the recording does not
        expect(d.state.settingsHeld == true && (d.state.wanted.power_limit as int) == 1800, "1.7.0 held the 1800 W: ${d.state}")
        expect((d.state.cutoffWatts as int) == 500, "over the confirmed 500 W: ${d.state.cutoffWatts}")
        d
    }
    // The order an owner would see: the plug answers, a Save changes only logging, then Refresh and Configure.
    List limits = []
    def d = offline(limits)
    deliver(d, frame("0006", "0000", "10", "00"))
    expect(d.lastValue("healthStatus") == "online", "the plug is back")
    knownPower(d, 0)
    d.advance(60_000)
    d.settings.txtEnable = !d.settings.txtEnable
    saveAndApply(d)
    d.refresh(); d.advance(60_000)
    d.configure(); d.advance(60_000)
    plugAnswers(d)
    expect(limits.isEmpty(), "no power limit is sent: ${limits}")
    expect(d.zigbee.switchCommands.isEmpty(), "no relay command: ${d.zigbee.switchCommands}")
    def said = d.logsMatching("upgrade:")
    expect(said.size() == 1 && said[0].toString().contains("withdrawn") && said[0].toString().contains("1800 W"), "the log names it once: ${said}")
    expect((d.state.plugSettings.power_limit as int) == 500, "the confirmed limit stays: ${d.state.plugSettings}")
    expect((d.settings.powerLimitWatts as int) == 1800, "the preference keeps what was entered: ${d.settings.powerLimitWatts}")
    def accepts = {                                                   // the plug answers the request that is out with a success
        d.advance(2_000)
        String reply = '{"id":' + d.state.rpcPending.id + ',"src":"shellyplugusg4-aabbcc000001","result":{"restart_required":false}}'
        rpcLength(d, reply.length())
        deliver(d, rpcReply(reply, reply.length()))
        d.advance(10_000)
    }
    d.settings.powerLimitWatts = 1200
    saveAndApply(d)
    expect(limits.unique(false) == [1200], "a later edit is sent, and only that: ${limits}")
    accepts()
    expect(rpcRequests(d).count { it } == 1 && limits.unique(false) == [1200] && (d.state.plugSettings.power_limit as int) == 1200, "and confirmed: ${limits} ${d.state.plugSettings}")
    d.settings.powerLimitWatts = 1800
    d.sendSettings()
    accepts()
    expect(rpcRequests(d).count { it } == 2 && limits.unique(false) == [1200, 1800] && (d.state.plugSettings.power_limit as int) == 1800, "sendSettings sends what is entered: ${limits} ${d.state.plugSettings}")
    // And whatever runs first after the update.
    entryPoints(name).each { String entry, Closure run ->
        List sent = []
        def n = offline(sent)
        run(n)
        plugAnswers(n)
        expect(sent.isEmpty(), "${entry} first: sent ${sent}")
        expect(n.zigbee.switchCommands.isEmpty(), "${entry} first: relay ${n.zigbee.switchCommands}")
        expect(n.logsMatching("upgrade:").size() == 1, "${entry} first: ${n.logsMatching('upgrade:')}")
    }
}
check("upgrade from 1.7.0: a lower limit that waited for the load is still sent") {
    entryPoints("1.7.0 lowered to 500 W, held").each { String entry, Closure run ->
        List limits = []
        def d = restore("1.7.0 lowered to 500 W, held", limits)
        run(d)
        plugAnswers(d)
        expect(limits.contains(500), "${entry} first: the 500 W the user entered must go out")
        expect(d.logsMatching("upgrade:").isEmpty(), "${entry} first: nothing was withdrawn: ${d.logsMatching('upgrade:')}")
    }
}
check("upgrade from 1.7.0: a first current limit and an LED setting that waited are still sent") {
    ["1.7.0 first current limit, held": '"current_limit":10', "1.7.0 LED colour, held": "PLUGS_UI.SetConfig"].each { String name, String wants ->
        entryPoints(name).each { String entry, Closure run ->
            List limits = []
            def d = restore(name, limits)
            run(d)
            plugAnswers(d)
            expect(rpcRequests(d).any { it.contains(wants) }, "${name}, ${entry} first: ${wants} is sent")
            expect(limits.isEmpty(), "${name}, ${entry} first: no power limit: ${limits}")
        }
    }
}
check("upgrade from 1.7.0 with nothing waiting: nothing is sent and nothing is said") {
    entryPoints("1.7.0 settled at 500 W").each { String entry, Closure run ->
        List limits = []
        def d = restore("1.7.0 settled at 500 W", limits)
        run(d)
        plugAnswers(d)
        expect(limits.isEmpty(), "${entry} first: ${limits}")
        expect(d.logsMatching("upgrade:").isEmpty(), "${entry} first: ${d.logsMatching('upgrade:')}")
        expect((d.state.wanted?.power_limit as Integer) == 500, "${entry} first: wanted ${d.state.wanted}")
    }
}
check("upgrade from 1.7.0: only a waiting change that loosens a protection is withdrawn, in every setting") {
    // key: [preference values, confirmed on the plug, waiting, withdrawn?]
    [["power_limit", 500, 1800, true], ["power_limit", 1800, 500, false],
     ["current_limit", 5, 10, true], ["current_limit", 10, 5, false],
     ["voltage_limit", 250, 280, true], ["voltage_limit", 280, 250, false],
     ["auto_off", 600, 0, true], ["auto_off", 600, 3600, true], ["auto_off", 600, 60, false], ["auto_off", 0, 60, false],
     ["initial_state", "off", "on", true], ["initial_state", "off", "restore_last", true], ["initial_state", "on", "off", false],
     ["initial_state", "on", "restore_last", true],
     ["led", [mode: "power"], [mode: "off"], false]].each { List row ->
        String key = row[0]
        List limits = []
        def d = restore("1.7.0 settled at 500 W", limits)
        d.state.remove("cutoffWatts")
        d.state.plugSettings = [(key): row[1]]
        d.state.wanted = [(key): row[2]]
        d.refresh()
        d.persistState()
        expect((d.state.wanted ?: [:]).containsKey(key) != row[3], "${key} ${row[1]} to ${row[2]}: wanted is now ${d.state.wanted}")
        expect(d.logsMatching("upgrade:").size() == (row[3] ? 1 : 0), "${key} ${row[1]} to ${row[2]}: ${d.logsMatching('upgrade:')}")
    }
}
check("upgrade from 1.5.3: a request whose last part went out ends as unconfirmed, a partial one as partially sent") {
    ["1.5.3 awaiting the answer": "unconfirmed", "1.5.3 between chunks": "partially sent"].each { String name, String outcome ->
        List limits = []
        def d = restore(name, limits)
        d.healthCheck(); d.persistState()
        d.advance(120_000)
        expect("${d.lastValue('lastSettingsWrite')}".contains(outcome), "${name}: ${d.lastValue('lastSettingsWrite')}")
        // The request's own timeout can be the first thing that runs after the update.
        def e = restore(name, limits)
        e.dueAt.clear()
        e.clockMs += 60_000
        e.rpcTimeout(); e.persistState()
        e.advance(120_000)
        expect("${e.lastValue('lastSettingsWrite')}".contains(outcome), "${name}, timeout first: ${e.lastValue('lastSettingsWrite')}")
    }
}

check("upgrade: a limit kept only in the old copy is imported once, and saving something else does not send the old preference") {
    [["power_limit", "cutoffWatts", 1500], ["auto_off", "autoOffSeconds", 600], ["current_limit", "cutoffAmps", 10],
     ["voltage_limit", "cutoffVolts", 250]].each { List row ->
        def d = restore("1.5.3 stored", [])
        d.state.remove("plugSettings"); d.state.remove("cutoffWatts")
        d.state[row[1]] = row[2]
        d.refresh()
        expect(d.state.plugSettings == [(row[0]): row[2]] && !d.state.containsKey(row[1]), "${row}: ${d.state.plugSettings}")
    }
    List limits = []
    def d = restore("1.5.3 stored", limits)
    d.settings.powerLimitWatts = 1800; d.state.cutoffWatts = 1800; d.state.remove("plugSettings")
    d.refresh(); plugAnswers(d)
    d.settings.autoOffSeconds = 30; d.updated(); d.advance(120_000)
    expect(limits.isEmpty(), "power limits sent: ${limits}")
}

check("upgrade: an on sent by 1.7.0 and not yet echoed makes the reading before it too old for a lower cutoff") {
    def d = newDriver()
    giveUnits(d, UNITS_020000FF)
    knownPower(d, 0)
    deliver(d, frame("0006", "0000", "10", "01"))
    long before = d.clockMs
    d.advance(5_000)
    d.state.remove("onRequestMs")
    expect(d.readingBlocker("power", before, "power") == null, "control, no on since: ${d.readingBlocker('power', before, 'power')}")
    d.state.pendingSwitch = [value: "on", at: d.clockMs]
    expect(d.readingBlocker("power", before, "power")?.contains("since the plug was told to switch on"), "${d.readingBlocker('power', before, 'power')}")
}

// Review of 848d548. Schema 3 cases below are synthetic variants of existing tests.
// The recorded upgrade_states.json file stays unchanged.
check("review: an unanswered 500 W may be active when a queued 1800 W crosses the upgrade") {
    List sent = []
    def d = restore("1.7.0 lowered to 500 W, held", sent)
    expect(d.state.cutoffWatts == 1800 && d.state.settingsHeld, "need a held change with 1800 W confirmed")
    // The plug got all of 500 W without a readable answer. The user queued 1800 W again while offline.
    d.state.unsure = ["power_limit"]
    d.state.tried = [power_limit: 500]
    d.state.wanted = [power_limit: 1800]
    d.state.prefSeen = [power_limit: 1800]
    d.settings.powerLimitWatts = 1800
    knownPower(d, 0)
    d.advance(35_000)
    expect(!sent.contains(1800), "an increase over a possible 500 W crossed the upgrade: ${sent}")
    d.sendSettings()
    d.advance(5_000)
    expect(sent.contains(1800), "an explicit request after the upgrade must still work")
}

check("review: an unchanged ON echo after migration must not revive a pre-command zero") {
    def d = newDriver()
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    knownPower(d, 0)
    d.advance(1_000)
    d.on()
    d.state.schema = 3
    d.state.remove("onRequestMs")
    d.state.remove("readingMax")
    d.advance(1_000)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    expect(switchSetConfigs(d).isEmpty(), "sent on the zero from before ON: ${rpcRequests(d)}")
}

check("review: an expired 60 second sample without capture metadata stays expired after migration") {
    def d = newDriver(reportMaxSeconds: 60)
    deliver(d, onOffFrame())
    knownPower(d, 0)
    d.state.schema = 3
    d.state.remove("readingMax")
    d.advance(160_000)
    d.settings.reportMaxSeconds = 3600
    d.settings.powerLimitWatts = 1000
    saveAndApply(d)
    expect(switchSetConfigs(d).isEmpty(), "an inherited 190 second old sample was used: ${rpcRequests(d)}")
}

check("review: a switch report alone cannot release a held cutoff using a pre-outage zero") {
    def d = newDriver(reportMaxSeconds: 600)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    knownPower(d, 0)
    d.configure()
    d.advance(189_000)
    expect(d.lastValue("healthStatus") == "offline", "setup did not reach offline")
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    expect(d.state.settingsHeld == true, "setup did not hold the cutoff")
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(35_000)  // All requests for new measurements went unanswered.
    expect(switchSetConfigs(d).isEmpty(), "pre-outage zero released the cutoff: ${rpcRequests(d)}")
    knownPower(d, 0)
    d.sendSettings()
    d.advance(5_000)
    expect(switchSetConfigs(d).size() == 1, "a new zero should permit an explicit retry")
}

check("review: restart conflict stays unconfirmed when the opening arrives before the tail") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    String reply = bleOpening + 'esult":{"restart_required":true}}'
    expect(reply.length() == 79 && bleOpening.length() == 46, "reply geometry changed")
    rpcLength(d, 80)  // Length of the other possible answer, restart_required false.
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    String tail = reply.substring(50)
    deliver(d, rpcReply(tail, tail.length()))
    d.advance(6_000)
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: unconfirmed"),
           "accepted before seeing the contrary tail: ${d.lastValue('lastSettingsWrite')}")
    expect(d.state.plugSettings?.power_limit != 500, "restart conflict became a confirmed cutoff")
}

check("timing: reconnect before the settings job must invalidate a pre-outage zero") {
    def d = newDriver(reportMaxSeconds: 600)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    knownPower(d, 0)
    d.configure()
    d.advance(189_000)
    expect(d.lastValue("healthStatus") == "offline", "setup did not reach offline")
    d.settings.powerLimitWatts = 500
    d.updated()
    d.advance(5_000)   // Restore connectivity well before the 30 second settings job.
    expect(d.lastValue("healthStatus") == "offline", "setup lost offline status too early")
    deliver(d, frame("0006", "0000", "10", "01"))
    expect(d.lastValue("healthStatus") == "online", "the switch report must restore connectivity")
    d.advance(35_000)  // No new power report has arrived.
    expect(switchSetConfigs(d).isEmpty(), "pre-outage zero released the cutoff: ${rpcRequests(d)}")
    knownPower(d, 0)
    d.sendSettings()
    d.advance(5_000)
    expect(switchSetConfigs(d).size() == 1, "a new zero should permit an explicit retry")
}

check("timing: a hold before the offline verdict must invalidate the earlier zero") {
    def d = newDriver(reportMaxSeconds: 600)
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(1_000)
    knownPower(d, 0)
    d.configure()                     // not answered
    d.settings.powerLimitWatts = 500
    saveAndApply(d)
    expect(d.state.settingsHeld == true, "setup did not hold the cutoff")
    expect(d.lastValue("healthStatus") != "offline", "the hold must come before the offline verdict")
    deliver(d, frame("0006", "0000", "10", "01"))
    d.advance(35_000)                 // no new power report has arrived
    expect(switchSetConfigs(d).isEmpty(), "a zero from before the silence released the cutoff: ${rpcRequests(d)}")
    knownPower(d, 0)
    d.sendSettings()
    d.advance(5_000)
    expect(switchSetConfigs(d).size() == 1, "a new zero should permit an explicit retry")
}

check("timing: a second length response cannot outrun the restart flag in the same poll") {
    def d = savedLimit()
    ackAll(d)
    d.advance(2_000)
    String reply = bleOpening + 'esult":{"restart_required":true}}'
    expect(reply.length() == 79 && bleOpening.length() == 46, "reply geometry changed")
    rpcLength(d, 80)  // Length of the other possible answer, restart_required false.
    deliver(d, rpcReply(bleOpening, bleOpening.length()))
    expect(d.state.rpcPending?.polls == 1, "the opening must arrive in the first poll")
    d.advance(2_000)
    expect(d.state.rpcPending?.polls == 2, "expected a second poll")
    rpcLength(d, 80)  // RxCtl can answer before the data that follows it.
    d.advance(300)
    String tail = reply.substring(50)
    deliver(d, rpcReply(tail, tail.length()))
    d.advance(6_000)
    expect(d.lastValue("lastSettingsWrite")?.startsWith("power limit 500 W: unconfirmed"),
           "second length answered before the contrary tail: ${d.lastValue('lastSettingsWrite')}")
    expect(d.state.plugSettings?.power_limit != 500, "restart conflict became a confirmed cutoff")
}

check("review: a schema 3 retry refused after upgrade cannot settle the missing first reply") {
    def d = savedLimit()
    d.state.plugSettings = [power_limit: 1500]
    ackAll(d)
    d.advance(26_000)
    expect(d.state.rpcPending?.attempt == 2 && d.state.rpcPending?.awaiting && d.state.rpcPending?.delivered,
           "need a delivered first attempt with retry awaiting acknowledgement")
    d.state.schema = 3
    d.state.cutoffWatts = 1500
    d.state.unsure = []
    d.state.tried = [:]
    d.state.remove("readingMax")
    d.state.rpcPending.remove("earlier")
    deliver(d, rpcWriteAck + [data: ["87", "01", "00"]])
    expect(d.lastValue("lastSettingsWrite")?.contains("unconfirmed"), "lost reply classified as ${d.lastValue('lastSettingsWrite')}")
    knownPower(d, 0)
    d.settings.powerLimitWatts = 1500
    saveAndApply(d)
    expect(d.state.rpcPending?.value == 1500, "must be possible to restore the old cutoff")
}

// --------------------------------------------------------------------------- summary

System.exit(harness.summary(driverFile.name))
