// Makes tests/groovy/upgrade_states.json: what an earlier driver version leaves on the hub, for the upgrade tests.
//
// The states are not written by hand. Each scenario runs the released driver source itself on the stubbed hub and
// saves what it stored: state as the hub's JSON, the preferences, and the jobs still scheduled. The file is committed,
// so the tests need no git history. Make it again with tests/groovy/make_upgrade_states.sh.
//
// arguments: <1.5.3 driver file> <1.7.0 driver file> <output file>
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.codehaus.groovy.control.CompilerConfiguration

def config = new CompilerConfiguration()
config.scriptBaseClass = HubitatDriverStub.name
def load = { String path -> new GroovyShell(HubitatDriverStub.classLoader, new Binding(), config).parse(new File(path)).getClass() }
Class v153 = load(args[0])
Class v170 = load(args[1])

int seq = 0
def deliver = { d, Map m ->
    String key = "g${++seq}"
    d.zigbee.descriptions[key] = m
    d.parse(key)
    d.persistState()
}
def report = { d, String cluster, String attr, String enc, String value, List extra = null ->
    Map m = [raw: "test", dni: "1A2B", endpoint: "01", cluster: cluster, size: "0C", attrId: attr, encoding: enc, command: extra ? "01" : "0A",
             value: value, clusterInt: Integer.parseInt(cluster, 16), attrInt: Integer.parseInt(attr, 16)]
    if (extra) m.additionalAttrs = extra
    deliver(d, m)
}
def rpc = { d, String command, List data ->
    deliver(d, [raw: "catchall", profileId: "C001", clusterId: "FC01", clusterInt: 0xFC01, sourceEndpoint: "EF", destinationEndpoint: "01",
                options: "0040", messageType: "00", dni: "1A2B", isClusterSpecific: false, isManufacturerSpecific: true,
                manufacturerId: "1490", command: command, direction: "01", data: data])
}
def ack = { d -> rpc(d, "04", ["00"]) }
def hex2 = { int n -> String.format("%02X", n & 0xFF) }
def power = { d, int w ->
    report(d, "0B04", "0604", "21", "0001", [[value: "0001", encoding: "21", attrId: "0605", consumedBytes: 5, attrInt: 0x0605]])
    report(d, "0B04", "050B", "29", String.format("%04X", w))
}
/** The plug takes the whole request and answers that it was accepted. */
def accept = { d ->
    assert d.state.rpcPending != null: "nothing is being written: ${d.logLines}"
    for (int i = 0; i < 20 && d.state.rpcPending.sent < d.state.rpcPending.chunks.size(); i++) { ack(d); d.advance(1_000) }
    ack(d)
    d.advance(2_000)
    String text = '{"id":' + d.state.rpcPending.id + ',"src":"shellyplugusg4-aabbcc000001","result":{"restart_required":false}}'
    rpc(d, "01", ["02", "00", "00", "23", hex2(text.length()), hex2(text.length() >> 8), "00", "00"])
    (0..<text.length()).step(50).each { int at ->
        if (d.state.rpcPending == null) return
        byte[] part = text.substring(at, Math.min(at + 46, text.length())).getBytes("UTF-8")
        int size = Math.min(50, text.length() - at)
        rpc(d, "01", ["00", "00", "00", "42", hex2(size)] + part.collect { hex2(it as int) })
    }
}
/** An installed device: units and a 0 W reading, relay off. */
def device = { Class version, Map prefs ->
    def d = version.getDeclaredConstructor().newInstance()
    d.run()
    d.metadataRecord.inputs.each { if (it.defaultValue != null) d.settings[it.name as String] = it.defaultValue }
    d.settings.putAll(prefs)
    d.device.onRemoveSetting = { String n -> d.settings.remove(n) }
    d.onHubCommand = null                                             // the plug answers only when a scenario says so
    d.installed(); d.persistState()
    report(d, "0006", "0000", "10", "00")
    power(d, 0)
    d
}
def save = { d, Map prefs = [:] -> d.settings.putAll(prefs); d.updated(); d.persistState() }
/** A power limit the plug confirmed, through the driver's own write. */
def confirmed = { Class version, int watts, Map prefs = [:] ->
    def d = device(version, [powerLimitWatts: watts] + prefs)
    save(d)
    for (int i = 0; i < 6 && d.state.rpcPending == null; i++) d.advance(10_000)
    accept(d)
    assert d.state.plugSettings?.power_limit == watts && d.state.cutoffWatts == watts: "${watts} W is not confirmed: ${d.state} ${d.logLines}"
    // Whatever else is due runs out, and the plug reports again.
    d.advance(120_000)
    assert d.state.rpcPending == null: "${d.state.rpcPending}"
    report(d, "0006", "0000", "10", "00")
    power(d, 0)
    d
}
Map out = new LinkedHashMap()
def keep = { String name, d ->
    d.persistState()
    out[name] = [version: d.driverVersion(), clockMs: d.clockMs, state: d.state, settings: d.settings,
                 jobs: d.dueAt.collectEntries { k, v -> [k, v - d.clockMs] }, periodic: d.periodic]
}
/** The same device on another driver version, as after an HPM update: state, preferences and jobs stay. */
def updateTo = { Class version, d ->
    def n = version.getDeclaredConstructor().newInstance()
    n.run()
    n.clockMs = d.clockMs
    n.settings.putAll(d.settings)
    n.state = new JsonSlurper().parseText(JsonOutput.toJson(d.state)) as Map
    n.dueAt.putAll(d.dueAt)
    n.periodic.putAll(d.periodic)
    n.device.onRemoveSetting = { String name -> n.settings.remove(name) }
    n.onHubCommand = null
    n
}
def untilPending = { d -> for (int i = 0; i < 6 && d.state.rpcPending == null; i++) d.advance(10_000); assert d.state.rpcPending != null: "${d.logLines}" }

// ------------------------------------------------------------- 1.5.3: the plug confirmed 500 W, 1800 W is stored
def stored = { def d = confirmed(v153, 500); d.settings.powerLimitWatts = 1800; d }
keep("1.5.3 stored", stored())
def d = confirmed(v153, 500); save(d, [powerLimitWatts: 1800])
keep("1.5.3 queued", d)
d = confirmed(v153, 500); save(d, [powerLimitWatts: 1800]); untilPending(d); ack(d)
assert d.state.rpcPending.sent > 0 && d.state.rpcPending.sent < d.state.rpcPending.chunks.size()
keep("1.5.3 between chunks", d)
d = confirmed(v153, 500); save(d, [powerLimitWatts: 1800]); untilPending(d)
while (d.state.rpcPending.sent < d.state.rpcPending.chunks.size()) ack(d)
ack(d)
keep("1.5.3 awaiting the answer", d)
d = confirmed(v153, 500); save(d, [powerLimitWatts: 1800]); untilPending(d); d.advance(300_000)
assert d.state.rpcPending == null && d.state.settingsSkip?.contains("power_limit"): "${d.state}"
keep("1.5.3 given up", d)

// ------------------------------------------------------------- 1.7.0: the first thing after the update was a Save
/** 1.7.0's mistake: a Save that only switched logging on authorized the stored 1800 W. */
def mistaken = { boolean silent = false ->
    def n = updateTo(v170, stored())
    if (silent) n.clockMs += 3 * 3_600_000L
    save(n, [logEnable: true])
    assert n.state.schema == 3 && n.state.wanted?.power_limit != null: "1.7.0 authorized nothing: ${n.state}"
    n
}
keep("1.7.0 mistake, queued", mistaken())
d = mistaken(true); d.advance(60_000)
assert d.state.rpcPending == null && d.zigbee.writes.isEmpty()
keep("1.7.0 mistake, held for a silent plug", d)
d = mistaken(); untilPending(d)
keep("1.7.0 mistake, request handed over", d)
// The part is never acknowledged: 1.7.0 lets the channel go quiet before its second try, and rpcStart is that job.
for (int i = 0; i < 60 && d.dueAt.rpcStart == null; i++) d.advance(1_000)
assert d.dueAt.rpcStart != null: "${d.dueAt} ${d.state.rpcPending}"
keep("1.7.0 mistake, waiting for a quiet channel", d)
d = mistaken(); untilPending(d); ack(d)
keep("1.7.0 mistake, between chunks", d)
d = mistaken(); untilPending(d)
for (int i = 0; i < 20 && d.state.rpcPending.sent < d.state.rpcPending.chunks.size(); i++) { ack(d); if (d.dueAt.remove("rpcNext") != null) { d.rpcNext(); d.persistState() } }
ack(d)
keep("1.7.0 mistake, awaiting the answer", d)
d = mistaken(); untilPending(d); d.advance(300_000)
assert d.state.rpcPending == null
keep("1.7.0 mistake, given up", d)

// ------------------------------------------------------------- 1.7.0: changes the user made, still waiting
def genuine = { int limit, Map edit ->
    def n = confirmed(v170, limit)
    n.clockMs += 3 * 3_600_000L                                       // silent, so the change waits for an answer
    save(n, edit)
    n.advance(60_000)
    n
}
keep("1.7.0 lowered to 500 W, held", genuine(1800, [powerLimitWatts: 500]))
keep("1.7.0 first current limit, held", genuine(500, [currentLimitAmps: 10]))
keep("1.7.0 LED colour, held", genuine(500, [ledMode: "off"]))
keep("1.7.0 settled at 500 W", confirmed(v170, 500))
// The plug is marked offline first, then 1800 W is saved over the confirmed 500 W: the write is held, nothing is sent.
d = confirmed(v170, 500)
d.clockMs += 3 * 3_600_000L
d.healthCheck(); d.persistState()
d.advance(300_000)
assert d.device.currentValue("healthStatus") == "offline": "${d.logLines}"
int written = d.zigbee.writes.size()
save(d, [powerLimitWatts: 1800])
d.advance(60_000)
assert d.device.currentValue("healthStatus") == "offline" && d.zigbee.writes.size() == written && d.state.rpcPending == null: "${d.state}"
assert d.state.settingsHeld && d.state.wanted?.power_limit == 1800 && d.state.cutoffWatts == 500: "${d.state}"
keep("1.7.0 raised to 1800 W while offline, held", d)

new File(args[2]).text = JsonOutput.prettyPrint(JsonOutput.toJson(out)).replaceAll(/(?m)[ \t]+$/, "") + "\n"
out.each { k, v -> println "${k}: wanted=${v.state.wanted} cutoff=${v.state.cutoffWatts} skip=${v.state.settingsSkip} rpc=${v.state.rpcPending?.with { [value: it.value, sent: it.sent, of: it.chunks.size(), started: it.started] }} jobs=${v.jobs.keySet()}" }
