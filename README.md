# Shelly Plug US Gen4 (Zigbee) for Hubitat

A Hubitat Elevation driver for the Shelly Plug US Gen4 (model S4PL-00116US) running its Zigbee
firmware. It switches the plug and reports power, energy, voltage, current and AC frequency. It also
marks the plug offline when it stops talking.

## Why another driver

Hubitat has no driver of its own for this plug: it pairs as a Generic Zigbee Outlet, and many owners
move it to the Shelly 1PM Gen 4 Zigbee driver by joaomf and kkossev. That driver was written for the 1PM
relay. Switching works, but two things go wrong on the plug:

- **Units.** The 1PM driver divides power and current by 100. Plug firmware 020000FF sends power in
  watts and current in milliamps, so a 1000 W load shows up as 10 W and 9 A as 90 A. Zigbee has
  standard attributes where a device states its own multiplier and divisor. This driver reads them and
  scales every reading with them, so the numbers stay right when a firmware update changes the units.
- **Bundled reports.** The plug often sends current and power in the same message. A driver that only
  reads the first value of a message leaves power frozen while current keeps updating. This driver
  reads every value in the message.

Configure also leaves the relay alone. Hubitat's built-in Generic Zigbee Outlet driver turns the outlet
off and on again while it configures, which cuts power to whatever is plugged in.

## Safety

**Do not use this plug to automate a portable space heater.** The US Consumer Product Safety Commission
[tells you to plug heaters directly into a wall outlet](https://www.cpsc.gov/Newsroom/News-Releases/2026/Keep-Warm-and-Safe-This-Winter-Tips-for-Using-Generators-Furnaces-and-Space-Heaters),
never into an extension cord or power strip, and to turn them off when you sleep. It does not mention smart
plugs. Applying its advice to this one is our reading, because a plug sits between the heater and the
outlet and can switch it on with nobody in the room.

- Shelly rates the plug for 15 A and 1800 W, resistive load only. Motors and compressors are not resistive.
- The cutoffs and the auto-off timer run inside the plug. The driver sends the settings and nothing more.
  It cannot stop the plug from switching, and it cannot switch the plug off while the hub or the Zigbee
  network is down.
- `accepted` means the plug took a setting. It does not prove the cutoff works. Test a cutoff before you
  rely on it.
- Trip detection is a guess from timing and the last readings. It misses some trips and reports some that
  were none. Use `tripCount` to stop a rule from switching the plug back on, not as proof that all is well.
- Only on, off, your rules and the plug's own button or protection move the relay. Configure, Refresh, the
  settings and the Bluetooth and Wi-Fi commands leave it alone.
- After a factory reset the plug is back at its own defaults, and the driver does not notice. Run
  **sendSettings** to send your values again (see [Plug settings](#plug-settings)).

## Requirements

- A Hubitat Elevation hub on platform 2.3.0 or later.
- A Shelly Plug US Gen4 on its Zigbee firmware (see [Pair a new plug](#pair-a-new-plug)).

## Install

**Hubitat Package Manager:** choose Install, then Search by Keywords, and search for
`Shelly Plug US Gen4`. If the search does not find it yet, choose From a URL and paste:

```
https://raw.githubusercontent.com/chsbusch-dot/hubitat-shelly-gen4-zigbee/main/packageManifest.json
```

**By hand:** in Drivers Code, choose New Driver, then Import, paste the URL below and save.

```
https://raw.githubusercontent.com/chsbusch-dot/hubitat-shelly-gen4-zigbee/main/drivers/Shelly-Plug-US-Gen4-Zigbee.groovy
```

## Set up a plug

### Pair a new plug

The plug ships with Shelly's Matter firmware, and Zigbee is a separate firmware on the same plug. The
button presses below come from [Shelly's page for this plug](https://kb.shelly.cloud/knowledge-base/shelly-plug-us-gen4).

1. Install this driver on the hub (see [Install](#install)).
2. Plug the plug in close to the hub. If it still runs the Matter firmware, press its button **five times**
   to switch it to Zigbee. Let it finish and restart, and leave it plugged in: one owner unplugged it soon
   after the switch and found it back on Matter.
3. On the hub, start Zigbee discovery.
4. Press the button **three times**. The LED flashes slow purple while the plug looks for a network.
5. The plug shows up as a new device with this driver, and the hub runs Configure.

**Check that it worked.** `healthStatus` takes a while to notice a plug that dropped off, so look at these:

- `voltage` shows a fresh reading near 120 V.
- Pressing the plug's button once changes `switch` in Hubitat.
- If the plug is on Wi-Fi, its web page says `joined`.

### If it does not pair, or goes quiet

Work down this list and stop when it works. The first three steps lose nothing.

1. **Pair again, next to the hub.** Start discovery, then press the button three times. Skip this if the hub
   already shows fresh readings: in testing, a joined plug that was told to search again left the network.
2. **Restart the plug.** Unplug it, wait a few seconds and plug it back in.
3. **Update the firmware.** Shelly's
   [changelog](https://shelly-api-docs.shelly.cloud/gen2/changelog/) for 2.2.2 lists a fix for Gen4 plugs
   that work as Zigbee routers and ignore commands after a few hours. That is a different fault from a plug
   that never joins. See [Firmware updates](#firmware-updates).
4. **Turn Bluetooth off and pair in strict Zigbee 3.0 mode.** Both come from
   [one owner's write-up](https://community.hubitat.com/t/168431), who changed them together. Nobody has shown
   which one helped, and Shelly documents no conflict between Bluetooth and Zigbee.
5. **Clear the Zigbee configuration** on the plug's web page, then pair again.
6. **Factory reset**, as the last resort: hold the button for ten seconds within a minute of plugging in.
   This erases the plug's Wi-Fi, limits and timer.

| What you see | What it means |
|---|---|
| The log says "the plug does not answer" | The plug has most likely left the Zigbee network. Start at step 1. When it answers again, the driver finishes its setup by itself. |
| The plug flashes slow purple, or its web page says `steering` | It is looking for a network. Start discovery on the hub. |
| The device is called "Device" and has no states | Set its Type to *Shelly Plug US Gen4 (Zigbee)*, click Save Device, then Configure. |
| The plug is on Zigbee but off Wi-Fi | No reset needed. Run **setWifi** on the device page. |
| The plug is on neither Zigbee nor Wi-Fi | Start at step 1. Users report that the Zigbee firmware offers no Wi-Fi access point. A factory reset and a switch back to Matter then leads to the plug's web page. |

### After pairing

**A plug you pair from now on** gets this driver on its own: the fingerprint matches manufacturer
`Shelly`, model `Plug US`. The hub runs Configure after pairing.

**A plug that is already paired** (on the 1PM driver or on the Generic Zigbee Outlet, for example):

1. Open the device, set Type to *Shelly Plug US Gen4 (Zigbee)* and click Save Device.
2. Click Configure. The relay stays as it is.
3. Wait about half a minute and open the logs. With descriptionText logging on you should see a line
   like `power units from the plug: x1/1` for each reading. A warning that says the plug "has not
   reported its units" means the driver is using its built-in defaults (see [Units](#units)). A warning
   that says it "does not answer" is about the Zigbee link (see
   [If it does not pair, or goes quiet](#if-it-does-not-pair-or-goes-quiet)).

If you had used the 1PM driver's calibration settings to correct the units (a power calibration of
9900%, for example), the driver removes them during Configure and logs a warning that names each one.
Those corrections would make the new readings wrong. The 1PM driver's leftover attributes (`rpcStatus`,
`rpcResponse`, `producedEnergy`) are deleted as well.

## Settings

| Setting | Default | What it does |
|---|---|---|
| Longest time between reports | 600 s | The plug reports at least this often, even when nothing changes. The health check uses it too. |
| Report power when it changes by | 5 W | How much power has to change before the plug reports it. |
| Power, voltage, current adjustment | 0 % | Leave at 0 unless your readings are off against a meter you trust. 2 reads 2% higher. |
| AC frequency offset | 0 Hz | Added to every frequency reading. |
| After a power cut, the plug turns | keep | Off, on, or back to how it was. "Keep" leaves the plug's own setting alone. |
| Switch off above (W) | empty | The plug's own overpower cutoff, 100 to 1800 W. The plug is rated for 1800 W. Empty leaves the plug's setting alone. |
| Switch off by itself after | empty | The plug's auto-off timer: it switches itself off this many seconds after each switch-on, from the hub or from its button. 0 turns the timer off, 86400 (a day) is the most the driver sends. Empty leaves the plug's setting alone. |
| Switch off above (A) | empty | The plug's own overcurrent cutoff, 1 to 15 A. Empty leaves the plug's setting alone. |
| Switch off above (V) | empty | The plug's own overvoltage cutoff. The driver takes 100 to 300 V, a range of its own: Shelly does not publish one for this plug. A limit within 5% of the mains reading is held back, since a normal swing would trip it. Empty leaves the plug's setting alone. |
| LED ring | keep | What the plug's LED shows: a colour that follows the power draw, one colour when on and another when off, or nothing. |
| LED colour when on, when off | keep | The two colours for the one-colour mode. |
| LED brightness | empty | 1 to 100 percent. Empty keeps the plug's setting. |
| LED at night | keep | Dims the LED, or switches it off, between two times of day (22:00 to 06:00 by default). |
| descriptionText logging | on | One log line per reading. |
| Debug logging | off | Raw Zigbee messages. Turns itself off after 30 minutes. |

Save Preferences sends the reporting setup to the plug. Of the plug's own settings (power-on state, cutoffs,
auto-off timer, LED ring) it sends only the ones you changed, about 30 seconds later and one at a time.
To send every entered value again, run **sendSettings**.
Leaving a field empty keeps what the plug has, and a value outside its range is ignored with a warning in
the log. A limit or an auto-off time with a fraction (such as 7.5) is not sent either, and the log asks for a
whole number.

The plug starts the auto-off timer again on every switch-on, a repeated one included. A rule that sends on
every few minutes keeps the plug on for as long as the rule runs.

## Attributes

| Attribute | Unit | Notes |
|---|---|---|
| `switch` | | `on` or `off`. Type is `digital` when it follows a command from the hub, `physical` for the button on the plug. |
| `power` | W | |
| `energy` | kWh | The plug's own counter. |
| `voltage` | V | |
| `amperage` | A | |
| `acFrequency` | Hz | |
| `healthStatus` | | `online`, `offline` or `unknown`. |
| `checkInterval` | s | How long the plug may stay silent before it counts as offline. |
| `tripCount` | | How often the plug switched itself off (see [Trips](#trips)). |
| `lastTrip` | | When and at what load it last did. |
| `lightLevel` | | `dark`, `twilight` or `bright`, from the plug's light sensor (firmware 2.0.1 and later). |
| `powerOnState` | | What the plug does after a power cut, as last read from the plug or accepted by it. |
| `lastSettingsWrite` | | The outcome of the last plug setting or radio command sent (see [Plug settings](#plug-settings)). |
| `bluetooth` | | `on` or `off`: the last RPC over Bluetooth setting the plug accepted, not a reading of its radio. Configure clears it, since a reset plug forgets the setting. |
| `wifiStatus` | | The plug's Wi-Fi as the plug reports it, for example `connecting` or `got ip`. |
| `wifiIp` | | The plug's Wi-Fi address, or `none` while it has none. |
| `wifiNetwork` | | The Wi-Fi network the plug is set to join, or `none`, as last read from the plug. |
| `powerFactor` | | Only on firmware that offers it. 2.0.1 does not. |

## Commands

Besides on, off, refresh and configure:

- **sendSettings** sends every plug setting that is entered in the preferences, changed or not. Use it after
  a factory reset or after a write that failed. The load checks for cutoffs apply (see
  [Plug settings](#plug-settings)), and empty fields send nothing.
- **identify** blinks the plug's LED for a few seconds (10 by default) so you can find it.
- **setBluetooth** takes `on` or `off` and switches Shelly's RPC access over Bluetooth, which the Shelly app
  uses to set the plug up. It does not switch the radio off. Shelly removed the setting for that in firmware
  2.0.0. On older firmware the driver sends the old Bluetooth setting too. The outcome shows in
  `lastSettingsWrite` and `bluetooth`.
- **setWifi** gives the plug a Wi-Fi network: type the network name and its password (leave the password
  empty for an open network). Capital letters count in both. The plug needs Wi-Fi to update its firmware,
  in Zigbee mode too. The password goes to the plug only. The driver does not log it or save it. It sends
  the network in four steps and waits for the plug to acknowledge each one. Then it reads the plug's Wi-Fi
  back. `lastSettingsWrite` first says "accepted" and that the connection is being checked. After a minute
  or so it says "connected" with the address, or "not verified" and why. "Connected" means only that: the
  plug reports a connection and an address. The address can be the same one as before. The plug does not say
  which network it is on, and that can be a second network you saved in Shelly's app. The password can be
  written but never read back, so the driver cannot tell you whether it was right. To check the network, look
  in your router or on the plug's own web page.
- **wifiOnOff** turns the plug's Wi-Fi off, for example after a firmware update, or back on without typing
  anything, for a plug that has joined a network before. Shelly does not document whether the plug keeps the
  password, and the driver cannot check it: an accepted "on" says nothing about the saved network or its
  password. Look for "connected" in `lastSettingsWrite`. A plug without a saved network ends as "not verified":
  use setWifi for it. Before 1.7.0 these were two commands, wifiOn and wifiOff. A rule that uses one of them has
  to be changed to wifiOnOff.

The Wi-Fi commands concern the plug's first Wi-Fi network only, not the second one Shelly's app offers. One
runs at a time: while one is under way, the next is refused and says so. If only the connection check of the
last one is still running, the new command replaces it, and `lastSettingsWrite` says that the old one was not
verified. After each of them `wifiStatus` and
`wifiIp` show what the plug reports. Every command here reaches a plug only while it is on Zigbee.

None of them touches the relay.

## Firmware updates

The plug fetches firmware over Wi-Fi, also in Zigbee mode. No Zigbee update is offered for it. Give it
a network with **setWifi** (or with the Shelly app over Bluetooth), wait until `wifiIp` shows an address,
then update it from the Shelly app or from the plug's own web page at that address. The update restarts
the plug, and it comes back as set under power-on state (see [Plug settings](#plug-settings)). Press
Refresh afterwards: the driver sees the new firmware and reads the plug's units again.

Some plugs need two rounds, first to 2.0.3 and then to 2.2.2. If the second one is refused, wait a few
minutes and try again.

Wi-Fi can stay on. One plug in testing, on firmware 2.0.1, kept dropping off Zigbee while its Wi-Fi was on.
If yours does that, run **wifiOnOff** with off, and with on when the next update is due.

## Trips

The plug has its own protection: above 15 A (1800 W), or above a power, current or voltage limit you
set, it switches itself off. The plug does not say why it switched off, so the driver judges from timing
and the last readings. It counts a trip, logs a warning and updates `tripCount` and `lastTrip` when the
plug turns itself off:

- within ten seconds of the hub switching it on (or of a button press, if it was drawing power by then),
- while its recent load was at least 90% of the power cutoff the plug confirmed (1800 W unless you set one),
- while its recent current was at least 90% of the current limit (15 A unless you set one), or
- while the mains, as the plug last reported it, was within 2% of the voltage limit you set.

A lower limit that the driver sent and the plug never confirmed counts too, since the plug may have it.
`lastTrip` then says "not confirmed".

The recent load is taken from the plug's power (or current) readings since it was last switched on. The
0 W it reports once or twice after cutting the load does not hide what it carried, and readings from before
the last switch-off do not count. A steady load is reported once, and that report can arrive right before the
switch-on it belongs to. The newest reading of the current reporting period counts then. A rule can watch
`tripCount` and stop switching the plug back on.

The auto-off timer is not a trip: an off that arrives when the timer is due, a few seconds either way, is
logged as the timer. If the load was near one of the limits above at that moment, the two look the same. The
driver counts a trip then, and `lastTrip` says that it may have been the timer. The timer starts at the
latest switch-on the driver saw (the plug restarts it on every on, a repeated one included) and runs for the
delay the plug had accepted by then. The driver does not know a timer set elsewhere, in the Shelly app for
example.

An off that fits none of this is reported as `physical` and not counted. It is often the button, but the
plug does not say so.

Configure keeps the limits and the delay the plug confirmed. A factory reset puts the plug back at its
defaults without telling the driver, so run **sendSettings** after one (see [Plug settings](#plug-settings)).

One plug in testing had a load of about 2,000 W. It tripped two seconds after every `on`, every ten
minutes, for hours. If you see trips, the load is too big for the plug.

## Plug settings

Four groups of settings live in the plug: what it does after a power cut, its cutoffs (power, current,
voltage), its auto-off timer and its LED ring. The driver writes one only after you change its value and
save, or when you run **sendSettings**. Configure, Refresh, the health check and the radio commands never
send them.

Each write ends in one of these, shown in `lastSettingsWrite`:

| Outcome | What it means |
|---|---|
| accepted | The plug took the setting. |
| restart required | The plug stored the setting and applies it after a restart. The driver never restarts the plug, so unplug it when convenient. Until then the driver does not count the setting as set. |
| refused | The plug said no. |
| unconfirmed | Everything was sent and no readable answer came back, or a repeat was refused after the first answer was lost. The plug may have the setting. |
| partially sent | The plug got part of the request, which it should not act on. |
| not sent | Nothing went out. The log says why. |

Hubitat cuts the plug's replies short, so an unconfirmed write is not rare. The driver does not count it as
set. A save without a change does not send a failed setting again. Run **sendSettings** for that. While a
cutoff is unconfirmed, the driver judges trips by the lower of the old and the new limit. When only the
length of a reply shows a success, the driver reports it about 6 seconds later, in case the rest of the
reply says otherwise.

If the plug has never answered, or is offline, when you save, the settings wait and go out once it answers.

A power, current or voltage cutoff goes out only when the plug would not trip on it at once. The driver
needs a reading in the unit the plug itself reported, from the current reporting period and taken since the
last switch-on, also when that switch-on was not confirmed. A current limit needs a current reading and a
voltage limit a voltage reading. It holds the write back when the load is at 90% of the new limit or more, or the mains
within 5% of it. The check runs again before every part of the write. A reading from before a driver update
or from before a silence of the plug does not count. If a cutoff shows not sent for that reason, run
**Refresh**, then **sendSettings**.

**After an update from 1.5.x or older** the driver keeps every value you had entered and sends none of
them, whether the first thing after the update is a save, a Refresh, a Configure or a report from the plug.
One warning names those the plug never confirmed. Change one and save, or run **sendSettings** to send them
all.

**After an update from 1.6.0 or 1.7.0** a change that was still waiting to be sent is treated by its
direction. These still go out: a lower power, current or voltage limit, a first limit where the plug had
confirmed none, power-on state off, a first or shorter auto-off, and LED settings. A cutoff among them waits
for a fresh reading, as described above. A change that loosens a protection is withdrawn, and one warning
names it: a higher limit, a power-on state other than off, a longer auto-off or auto-off switched off. The
driver measures a higher limit against the lowest limit that may be in force. That includes one it sent and
the plug never answered.

A withdrawn value stays in the preferences. To send that value alone, change it and save. **sendSettings**
sends every entered value, a withdrawn one included, so check the preferences before you run it.

**After a factory reset** the plug has lost your settings while Hubitat still shows them. Run
**sendSettings**. It sends every entered value. Switch a heavy load off first, so that the load checks let
the cutoffs through.

Once a day the driver reads the power-on state back, if it has set one. When the Shelly app or the plug's web
page has changed it, the log shows one warning and `powerOnState` shows the plug's value. The driver leaves
it that way until you change the preference or run **sendSettings**. An unreadable answer changes nothing. The other plug settings are not read back.

## Reporting

Configure asks the plug to report at most every 10 seconds and at least every "Longest time between
reports". It also asks for a report whenever a reading changes by:

| Reading | Change |
|---|---|
| Power | 5 W (setting) |
| Current | 0.05 A |
| Voltage | 1 V |
| Frequency | 0.1 Hz |
| Energy | 0.01 kWh |

The switch reports right away when it changes. The thresholds are converted into the plug's own units
before they are sent, so they mean the same thing on every firmware.

If the plug still answers but one of these readings has not arrived for as long as the health check allows
(below), the driver sets up the reporting of that reading again, at most once every 6 hours for each. This
never switches the relay.

## Health check

Every 15 minutes the driver checks when the plug last sent a reading or an answer. Zigbee housekeeping
traffic does not count, because a plug can still send it while it ignores the hub's requests. After three
silent reporting periods plus a minute (31 minutes with the default 600 s) the driver asks for the switch
state. An idle plug can stay quiet that long while still reachable, so it asks up to three times, a minute
apart. Only three unanswered questions in a row set `healthStatus` to `offline`. The next reading or answer
sets it back to `online`.

A plug that answers nothing after Configure, or after the first Save Preferences, gets those three questions
right away and shows as `offline` after about three minutes. The log then says once that it does not answer.
Settings you save in the meantime wait, and go out when the plug answers.

## Units

On Configure the driver reads the plug's multiplier and divisor for voltage, current, power and
frequency (Electrical Measurement cluster 0x0B04) and for energy (Metering cluster 0x0702). It reads
them again when the plug reports a new firmware build.

The plugs tested so far report these units:

| Firmware (`softwareBuild`, `firmwareMT`) | Voltage | Current | Power | Frequency | Energy |
|---|---|---|---|---|---|
| 2.0.0, 1490-1852-020000FF | 0.01 V | 1 mA | 1 W | 0.01 Hz | 1 mWh |
| 2.0.1, 1490-1852-020001FF | 0.01 V | 1 mA | 1 W | 0.01 Hz | 1 mWh |
| 2.2.0-beta1, 1490-1852-02020021 | 0.01 V | 1 mA | 1 W | 0.01 Hz | 1 mWh |
| 2.2.2, 1490-1852-020202FF | 0.01 V | 1 mA | 1 W | 0.01 Hz | 1 mWh |

If the plug answers but leaves one of them out, the driver uses the same units and logs a warning that
names the missing attributes:

| Reading | Default unit |
|---|---|
| Voltage | 0.01 V |
| Current | 1 mA |
| Power | 1 W |
| Frequency | 0.01 Hz |
| Energy | 1 mWh |

If a reading then looks 10 or 100 times off, run Configure again. If that does not fix it, use the
adjustment settings and please open an issue (see Help below) with the plug's firmware (the `softwareBuild` and
`firmwareMT` data values) and the log lines from Configure.

## Not supported

- **Readings over Shelly's own channel.** Hubitat cuts its replies short, so only plug settings use it, and
  every reading comes from standard Zigbee.
- **Other Shelly Gen4 plugs.** Only the Plug US is tested. The Power Strip 4 Gen4 has four outlets and
  needs a different driver.

## Help

Questions and bug reports: [open an issue](https://github.com/chsbusch-dot/hubitat-shelly-gen4-zigbee/issues) on GitHub. For a
wrong reading, include the plug's firmware (the `softwareBuild` and `firmwareMT` data values) and the log
lines from Configure.

The release notes of every version are in [CHANGELOG.md](CHANGELOG.md).

## Credits

The Zigbee attribute map and the way messages are parsed follow the
[Shelly 1PM Gen 4 Zigbee Driver](https://github.com/joaomf/hubitat) by joaomf and kkossev (Apache
License 2.0). Zigbee2MQTT's definition for the S4PL-00116US showed which clusters the plug uses and that
its units should be read from the device. The advice on
Bluetooth and strict pairing comes from [lawsonad's write-up](https://community.hubitat.com/t/168431) in the
Hubitat community.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
