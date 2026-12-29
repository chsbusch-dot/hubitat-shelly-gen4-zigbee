# Shelly Plug US Gen4 (Zigbee) for Hubitat

A Hubitat Elevation driver for the Shelly Plug US Gen4 (model S4PL-00116US) running its Zigbee
firmware. It switches the plug and reports power, energy, voltage, current and AC frequency. It also
marks the plug offline when it stops talking.

## Why another driver

Hubitat has no driver of its own for this plug: it pairs as a Generic Zigbee Outlet, and many owners
move it to the Shelly 1PM Gen 4 Zigbee driver by joaomf and kkossev. That driver was written for the 1PM
relay. Switching works, but two things go wrong on the plug:

- **Units.** The 1PM driver divides power and current by 100. Plug firmware 020000FF sends power in
  watts and current in milliamps, so a 1000 W heater shows up as 10 W and 9 A as 90 A. Zigbee has
  standard attributes where a device states its own multiplier and divisor. This driver reads them and
  scales every reading with them, so the numbers stay right when a firmware update changes the units.
- **Bundled reports.** The plug often sends current and power in the same message. A driver that only
  reads the first value of a message leaves power frozen while current keeps updating. This driver
  reads every value in the message.

Configure also leaves the relay alone. Hubitat's built-in Generic Zigbee Outlet driver turns the outlet
off and on again while it configures, which you don't want on a plug that runs a space heater.

## Safety

This driver switches a relay that may run a heater. Read this before you rely on it.

- The plug's own protection (its overcurrent and overpower cutoffs, and the limits you set) runs inside
  the plug. The driver only sends the settings and judges afterwards whether an off was the plug
  protecting itself. It cannot stop the plug from switching, and it cannot switch the plug off while the
  hub or the Zigbee mesh is down.
- The auto-off timer is the one safeguard that needs no hub: the plug runs it by itself. It still needs
  the plug to be working. None of this replaces a heater's own tip-over and overheat protection, or a
  load that fits the plug (15 A, 1800 W).
- Trip detection is a judgement from timing and the last readings, not a message from the plug. It can
  miss a trip, and it can report one that was not. Use `tripCount` to stop a rule from switching the
  plug back on, not as proof that all is well.
- The driver never switches the relay on its own. Configure, Refresh, the settings and the Wi-Fi
  commands leave it alone. Only on, off and your rules move it.
- A plug that was factory reset is back at its defaults (1800 W, no timer). Save the settings again
  after one.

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

The plug ships with Shelly's Matter firmware. Zigbee is a separate firmware that you switch to on the
plug, and pairing is where most of the trouble starts. The order below follows a
[write-up by lawsonad](https://community.hubitat.com/t/168431): the first plug took two hours, the second
one, done this way, five minutes.

1. Install this driver on the hub first (see [Install](#install)).
2. Leave the plug on its Matter firmware and add it to your Wi-Fi with the Shelly app. Then open the
   plug's own web page at its IP address. Do this now: on the Zigbee firmware the plug no longer offers a
   Wi-Fi access point of its own.
3. Update the firmware to the newest stable release, then check for updates once more. Some plugs need two
   rounds, first to 2.0.3 and then to 2.2.2.
4. Switch the plug to its Zigbee firmware on the same web page.
5. Turn Bluetooth off.
6. Restart the plug and give it about five minutes before you unplug it. Check that it still runs the
   Zigbee firmware, with Zigbee on and Bluetooth off. A plug unplugged soon after the switch went back to
   Matter.
7. Clear the Zigbee configuration on the web page, then unplug the plug.
8. On the hub, start Zigbee pairing in strict Zigbee 3.0 mode.
9. Plug the plug back in, close to the hub. It shows up as a new device and gets this driver.

Steps 5 and 8 were changed together, so nobody knows yet whether both are needed. Owners of other Shelly
Gen4 devices also report that Zigbee became stable once Bluetooth was off, while some run both without
trouble. Turn it off for pairing. You can try it again later with **setBluetooth**.

**Check that it worked.** `healthStatus` can say `online` for a while after a plug has dropped off, so look
at these instead:

- `voltage` shows a reading near 120 V.
- Pressing the button on the plug changes `switch` in Hubitat.
- The plug's web page says `joined`.

### If it does not pair, or goes quiet

| What you see | What to do |
|---|---|
| The log says "the plug does not answer" | The plug has most likely dropped off the Zigbee network. Repeat steps 5 to 9. When the plug answers again, the driver finishes its setup by itself. |
| The plug flashes slow purple, or its web page says `steering` | It is looking for a network. Start pairing on the hub again. If the hub already shows the plug with fresh readings, leave it alone: a plug told to search while it is joined leaves the network. |
| The hub stays at "Found a Zigbee device, initializing" | Stop pairing and repeat steps 5 to 9. |
| The device is called "Device" and has no states | Set its Type to *Shelly Plug US Gen4 (Zigbee)*, click Save Device, then Configure. If the log then says that the plug does not answer, repeat steps 5 to 9. |
| The plug is on Zigbee but off Wi-Fi | No factory reset needed. Run **wifiOn** on the device page, or **setWifi** for a new network. |
| The plug is on neither Zigbee nor Wi-Fi | Factory reset it, switch it back to the Matter firmware and start at step 2. |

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
| After a power cut, the plug turns | keep | Off, on, or back to how it was. "Keep" leaves the plug's own setting alone. Pick "on" only if you want a heater to come back by itself. |
| Switch off above (W) | 1800 W | The plug's own overpower cutoff, 100 to 1800 W. 1800 W is the plug's maximum and its own default. Empty leaves the plug's setting alone. |
| Switch off by itself after | empty | The plug's auto-off timer: it switches itself off this many seconds after each switch-on, from the hub or from its button. 0 turns the timer off, 86400 (a day) is the most. Empty leaves the plug's setting alone. |
| Switch off above (A) | empty | The plug's own overcurrent cutoff, 1 to 15 A. Empty leaves the plug's setting alone. |
| Switch off above (V) | empty | The plug's own overvoltage cutoff, 100 to 300 V. A limit within 5% of the last mains reading is held back, since a normal swing would trip it. Empty leaves the plug's setting alone. |
| LED ring | keep | What the plug's LED shows: a colour that follows the power draw, one colour when on and another when off, or nothing. |
| LED colour when on, when off | keep | The two colours for the one-colour mode. |
| LED brightness | empty | 1 to 100 percent. Empty keeps the plug's setting. |
| LED at night | keep | Dims the LED, or switches it off, between two times of day (22:00 to 06:00 by default). |
| descriptionText logging | on | One log line per reading. |
| Debug logging | off | Raw Zigbee messages. Turns itself off after 30 minutes. |

Saving the settings sends the new reporting setup to the plug. The plug's own settings (power-on state,
the cutoffs, the auto-off timer, LED) go out about 30 seconds later, one at a time, and only when they
differ from what the plug last accepted (see [Plug settings](#plug-settings)).

The auto-off timer is worth setting for a heater: with it, a plug that loses contact with the hub still
switches off by itself after the delay. The plug restarts the timer on every switch-on, a repeated on
included, so a rule that sends on every few minutes keeps the plug on for as long as it runs. The timer
is the plug's own and needs the plug to be working. It is no substitute for a heater's own safety cutout.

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
| `lastSettingsWrite` | | The outcome of the last plug setting sent: accepted, refused, unconfirmed or not sent. |
| `bluetooth` | | `on` or `off`, once a setBluetooth command has been accepted. Configure clears it, since a reset plug forgets the setting. |
| `wifiStatus` | | The plug's Wi-Fi as the plug reports it, for example `connecting` or `got ip`. |
| `wifiIp` | | The plug's Wi-Fi address, or `none` while it has none. |
| `wifiNetwork` | | The Wi-Fi network the plug is set to join, or `none`. |
| `powerFactor` | | Only on firmware that offers it; 2.0.1 does not. |

## Commands

Besides on, off, refresh and configure:

- **identify** blinks the plug's LED for a few seconds (10 by default) so you can find it.
- **setBluetooth** turns the plug's Bluetooth on or off, together with Shelly's RPC over Bluetooth, which
  is what the Shelly app uses: in Zigbee mode it reaches the plug only that way, for example to give it
  Wi-Fi so it can update its firmware. The outcome shows in `lastSettingsWrite` and `bluetooth`.
- **setWifi** gives the plug a Wi-Fi network: type the network name and its password (leave the password
  empty for an open network). The plug needs Wi-Fi to update its firmware, in Zigbee mode too. The
  password goes to the plug only; the driver does not log it or keep it. Each of the three writes has
  30 seconds to be acknowledged. The outcome shows in `lastSettingsWrite`, then `wifiStatus` and `wifiIp`
  show whether the plug joined.
- **wifiOff** turns the plug's Wi-Fi off again, for example after a firmware update.
- **wifiOn** turns it back on with the network the plug has saved, so there is nothing to type. A plug that
  never had a network needs setWifi. Like every command here, it only reaches a plug that is on Zigbee. For
  both, the outcome shows in `lastSettingsWrite`, then `wifiStatus` and `wifiIp` show the change.

None of them touches the relay.

## Firmware updates

The plug fetches firmware over Wi-Fi, also in Zigbee mode; Hubitat cannot update it over Zigbee. Give it
a network with **setWifi** (or with the Shelly app over Bluetooth), wait until `wifiIp` shows an address,
then update it from the Shelly app or from the plug's own web page at that address. The update restarts
the plug, and it comes back as set under power-on state (see [Plug settings](#plug-settings)). Press
Refresh afterwards: the driver sees the new firmware and reads the plug's units again.

Wi-Fi can stay on. One plug in testing, on firmware 2.0.1, kept dropping off Zigbee while its Wi-Fi was on.
If yours does that, run **wifiOff**, and **wifiOn** when the next update is due.

## Trips

The plug has its own protection: above 15 A (1800 W), or above a power, current or voltage limit you
set, it switches itself off. The plug does not say why it switched off, so the driver judges from timing
and the last readings. It counts a trip, logs a warning and updates `tripCount` and `lastTrip` when the
plug turns itself off:

- within ten seconds of the hub switching it on (or of a button press, if it was drawing power by then),
- while its recent load was at least 90% of the power cutoff the plug confirmed (1800 W unless you set one),
- while its recent current was at least 90% of the current limit (15 A unless you set one), or
- while the mains, as the plug last reported it, was within 2% of the voltage limit you set.

The recent load is taken from the plug's power (or current) readings since it was last switched on: the
0 W it reports once or twice after cutting the load does not hide what it carried, and an earlier cycle's
load does not count. A steady heater reports its load once, and that report can arrive just before the
switch-on it belongs to. The newest reading of the current reporting period counts then. A rule can watch
`tripCount` and stop switching the plug back on.

Pressing the plug's button on and off is not a trip, and neither is the auto-off timer: an off that
arrives when the timer is due, a few seconds either way, is logged as the timer. The driver takes the
timer to start at the latest switch-on it saw (the plug restarts it on every on, a repeated one included)
with the delay the plug had accepted at that moment. A timer set outside the driver (in the Shelly app,
say) is unknown to it, so its off under a heavy load can count as a trip. Configure keeps the limits and
the delay the plug confirmed. A plug that was factory reset is back at its defaults, so save the settings
again after one.

One plug in testing ran a heater that drew about 2,000 W. It tripped two seconds after every `on`, every
ten minutes, for hours. If you see trips, the load is too big for the plug.

## Plug settings

Four groups of settings live in the plug, not in the hub: what it does after a power cut, its cutoffs
(power, current, voltage), its auto-off timer, and its LED ring. The driver sends them through Shelly's own channel over Zigbee (or, for the power-on state, the
standard Zigbee attribute when the plug offers it; firmware 2.0.1 does not). Hubitat cuts the plug's
replies short, but enough of each reply arrives to tell an accepted setting from a refused one; the
result shows in `lastSettingsWrite`. A setting that comes back refused or unconfirmed is tried again the
next time you save the settings.

The driver will not send a power or current cutoff that the plug's last reported draw already reaches
90% of, nor a voltage limit within 5% of the last mains reading, since the plug would switch off at once
or on the next swing. That check runs before every part of the write goes out, and it needs a power (or current,
or voltage) reading from the current reporting period, taken since the plug was last switched on.
Otherwise the write waits for a Refresh and the next save. A setting you change while an earlier write
is still out is sent on its own, and the earlier write is dropped.

Once a day the driver also reads the power-on state back, if it has set one. When the Shelly app or the
plug's web page has changed it in the meantime, the log shows one warning and `powerOnState` shows the
plug's value. The driver does not change it back by itself: Save Preferences sends your setting again.
If the plug's answer arrives too incomplete to read, nothing is logged and the next try is a day later.
The other plug settings are not read back.

## Reporting

Configure asks the plug to report at most every 10 seconds and at least every "Longest time between
reports". It also asks for a report whenever a reading moves by:

| Reading | Change |
|---|---|
| Power | 5 W (setting) |
| Current | 0.05 A |
| Voltage | 1 V |
| Frequency | 0.1 Hz |
| Energy | 0.01 kWh |

The switch reports right away when it changes. The thresholds are converted into the plug's own units
before they are sent, so they mean the same thing on every firmware.

If the plug still answers but has sent no report for as long as the health check allows (below), the
driver sets reporting up again by itself, at most once every 6 hours. This never switches the relay.

## Health check

Every 15 minutes the driver checks when it last heard from the plug. After three silent reporting
periods plus a minute (31 minutes with the default 600 s) it asks the plug for its switch state. An idle
plug can stay quiet that long while still reachable, so the driver asks up to three times, a minute
apart, and only three unanswered questions in a row set `healthStatus` to `offline`. The next message from the plug sets it back to `online`.

A plug that answers nothing after Configure, or after the first Save Preferences, gets those three questions
right away and shows as `offline` after about three minutes. The log then says once that it does not answer.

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

- **Readings over Shelly's own channel.** Hubitat cuts its replies short, so only plug settings use it;
  every reading comes from standard Zigbee.
- **Other Shelly Gen4 plugs.** Only the Plug US is tested. The Power Strip 4 Gen4 has four outlets and
  needs a different driver.

## Help

Questions and bug reports: [open an issue](https://github.com/chsbusch-dot/hubitat-shelly-gen4-zigbee/issues) on GitHub. For a
wrong reading, include the plug's firmware (the `softwareBuild` and `firmwareMT` data values) and the log
lines from Configure.

## Credits

The Zigbee attribute map and the way messages are parsed follow the
[Shelly 1PM Gen 4 Zigbee Driver](https://github.com/joaomf/hubitat) by joaomf and kkossev (Apache
License 2.0). Zigbee2MQTT's definition for the S4PL-00116US showed which clusters the plug uses and that
its units should be read from the device. The pairing steps are based on
[lawsonad's write-up](https://community.hubitat.com/t/168431) in the Hubitat community.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
