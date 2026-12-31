# Changelog

Release notes for the Shelly Plug US Gen4 (Zigbee) driver, newest first.

## 1.7.1 (2026-12-29)

After an update from 1.5.x or older no entered setting is sent before you change it or run sendSettings, whatever runs first. After an update from 1.6.0 or 1.7.0 a change that was still waiting goes out, unless it loosens a protection: a higher limit, measured against the lowest limit that may be in force, a power-on state other than off, a longer or switched-off auto-off. Such a change is withdrawn and named in the log. Its value stays in the preferences, and sendSettings sends every entered value, a withdrawn one included. A cutoff needs a reading of its own quantity from after the last on command, confirmed or not, and from after the update or a silence of the plug. An unclear answer stays unconfirmed: a refused repeat, a reply without restart information, a late refusal. A success known only from the length of the reply waits two polls for the rest of it. Trips are judged by the lower limit meanwhile. Settings saved while the plug is silent wait for it. Frames from another endpoint, empty ones and invalid readings no longer count. Wi-Fi results report a connection and its address, never which network it is or whether the password was right. setBluetooth switches RPC over Bluetooth, as firmware 2.0.0 and later has it.

## 1.7.0 (2026-12-29)

One command wifiOnOff, with on and off to choose from, replaces wifiOn and wifiOff: one tile on the device page instead of two. A rule that ran either of them has to be changed to wifiOnOff.

## 1.6.0 (2026-12-29)

Only a changed preference writes to the plug. Configure, Refresh, radio commands and recovery never do, and powerLimitWatts has no default any more. A lower cutoff needs a fresh reading of the current switch-on, in the plug's present units. Settings outcomes tell not sent, partly sent, unconfirmed, refused, accepted and restart required apart. Only readings and answers count for health, and only quiet readings get their reporting set up again. setWifi verifies the network and the new address, and Wi-Fi commands never overlap. An off at the timer's due time under a heavy load counts as a trip. New command sendSettings sends every entered plug setting. RPC requests keep a pause between parts and after a lost acknowledgement. A Wi-Fi network the plug is already on counts as verified only after it was seen to leave. Echoes of quickly reversed switch commands stay digital. A limit or auto-off time with a fraction is not sent. Runs single threaded (platform 2.2.9).

## 1.5.4 (2026-12-29)

A plug that answers nothing after Configure gets one warning with what to do about the pairing, not one per reading about its units, and counts as offline after about 3 minutes. Its setup runs by itself once it answers. New command wifiOn: Wi-Fi back on with the network the plug has saved (WOR-1749). Never released on its own: part of 1.6.0.

## 1.5.3 (2026-12-28)

Reporting the plug has stopped sending is set up again (at most every 6 hours). A health ping is asked three times before the plug counts as offline. The plug's power-on state is read once a day and a warning says when it was changed outside Hubitat. powerOnState also follows a power-on state that was written over RPC (WOR-1748).

## 1.5.2 (2026-10-21)

The overpower cutoff preference defaults to 1800 W, the plug's maximum and its own default, so a new install shows the limit the plug runs at and sends it on the first save. An empty field still keeps the plug's setting (WOR-862).

## 1.5.1 (2026-10-21)

Review of 1.5.0: an off by the auto-off timer is judged from the latest switch-on and the delay in force then, within a window, so an off seconds after a re-sent on or long after the timer was due counts as a trip. The auto-off delay, current limit and voltage limit outlive Configure like the power limit, and a trip is judged against the current and voltage limits too. A voltage limit within 5 % of the mains is held back, and one outside 100 to 300 V is clamped. wifiOff waits for a staged Wi-Fi setup. The Wi-Fi state is read back after a refused or unconfirmed wifiOff as well (WOR-851).

## 1.5.0 (2026-10-20)

Auto-off timer, current limit and voltage limit as plug settings (Switch.SetConfig), each limit guarded like the power limit. wifiOff command (WiFi.SetConfig). An off by the auto-off timer is logged, not counted as a trip (WOR-848).

## 1.4.6 (2026-10-15)

Review of 1.4.5: a cycle whose only power report was parsed before its on report (or whose on report was lost) starts from the newest reading of the current reporting period, so the trip is still counted. A reply to another request also drops its length (WOR-801).

## 1.4.5 (2026-10-15)

Fifth review: request ids stay 1 to 9, so the cut-short opening always shows the outcome on this plug. A tail-only success needs the exact length for its own restart_required value. The trip load counts only readings since the last switch-on and falls back to the last reading after an upgrade. Configure and Save carry a cutoff confirmed under 1.4.3 into cutoffWatts. A Wi-Fi setup that is still being acknowledged is not forgotten after 60 s (WOR-798).

## 1.4.4 (2026-10-15)

Fourth review: the cutoff guard runs again before every chunk and needs a reading from the current reporting period. A preference saved while an old write was out is not skipped with it. The driver sends its Wi-Fi reads itself, so the quiet window is measured from the real send. An RPC reply is judged by its opening, by its tail only with the reply length, and again when the length comes last. Trips keep a few readings, so two 0 W reports still show the load. Configure keeps the confirmed cutoff. Bluetooth off also clears rpc.enable. A default response refusing the power-on write falls back to RPC. Each Wi-Fi frame gets its own 30 s (WOR-793).

## 1.4.3 (2026-10-15)

Trips are judged on the recent load and the confirmed cutoff. A tail-only RPC success must match the reply length. A cutoff needs a power reading since the last switch-on, in the plug's own watts. Default responses to reads are not refusals. Each acknowledged chunk restarts the write timeout. Only 00 and 01 are switch states (WOR-793).

## 1.4.2 (2026-10-15)

A 0 W report right before an off no longer hides a trip. A stale Wi-Fi error no longer cancels a setup that has not started yet (WOR-793).

## 1.4.1 (2026-10-15)

Review fixes: a cutoff is re-checked against the load before every attempt and not sent while the draw is unknown. Wi-Fi setup waits for a quiet channel and ignores stray acknowledgements. A feature reported late gets its reporting. A refused power-on write stays on RPC. A trip under load uses the recent load. An empty Wi-Fi password clears the old one. A firmware change probes the optional features again. Network names decode as UTF-8 (WOR-793).

## 1.4.0 (2026-10-15)

LED ring colour, mode and night mode as preferences (PLUGS_UI over RPC). Review fixes: a quick trip needs a hub-sent on or some load. A write that never finished expires. An RPC retry keeps its id and chunks before the first poll are ignored. A firmware change is noticed once. Configure forgets the Bluetooth attribute. More ZCL types are decoded (WOR-786).

## 1.3.2 (2026-10-15)

An RPC reply cut at the key after src (two-digit request id) is judged from its tail (WOR-784).

## 1.3.1 (2026-10-15)

setWifi no longer writes DHCP (read-only on the plug, which refused the whole setup). 0.0.0.0 counts as no Wi-Fi address. wifiNetwork shows the network the plug is set to join.

## 1.3.0 (2026-10-15)

setWifi command, wifiStatus and wifiIp, over Shelly's Wi-Fi setup cluster (WOR-781).

## 1.2.0 (2026-10-15)

setBluetooth command, for the Shelly app (Wi-Fi setup, firmware updates). RPC request chunks wait for the plug's acknowledgement, and an unanswered write is asked once more (WOR-780).

## 1.1.0 (2026-10-15)

Identify, light level, trip detection, power-on state and power limit settings, power factor where offered (WOR-759).

## 1.0.1 (2026-10-15)

The health check pings before it marks a plug offline (WOR-777).

## 1.0.0 (2026-10-12)

First release (WOR-758).
