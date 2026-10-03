# Midea Matter AC — Hubitat driver

A single-file Hubitat driver for Midea room air conditioners that connect over
Matter.

Hubitat's built-in Generic Matter Thermostat works with these units, but it
models them as a generic thermostat: you lose Dry, Fan Only, and the real
five-speed fan, and it adds heating controls the appliance doesn't have. Other
generic Matter controllers are expected to do the same, because they render
only what the firmware advertises, and Midea's Thermostat cluster advertises a
cooling-only thermostat.

This driver exposes what the hardware actually does. Testing proved that
SystemMode accepts Auto, Dry, and Fan Only writes even though the Thermostat
FeatureMap advertises cooling only.

Hardware testing verified the appliance behavior described below. The 1.6.1
recovery guard has local regression coverage and still needs on-hub validation.
For the evidence, the wrong turns, and the platform lessons, see
[LEARNINGS.md](LEARNINGS.md).

---

## What you get

| | Generic Matter Thermostat | This driver |
|---|---|---|
| AC modes | Off, Cool | **Off, Auto, Cool, Fan Only, Dry** |
| Fan | Generic thermostat fan (Auto, On) | **Off, Low, Medium, High, Auto** through Fan Control `0x0202` |
| Power | Folded into thermostat mode | Real appliance power (On/Off `0x0006`), with mode preserved across power cycles |
| Setpoint | Sent as-is; the device silently alters it | Snapped to the verified 0.5 °C device resolution, clamped to advertised limits, and read-back verified |
| Failed writes and commands | Invisible | Detected and logged as warnings |
| Compressor state | Opaque | Estimated, and labeled as an estimate |
| Diagnostics | — | One `diagnose` command that prints a full snapshot at warn level |

You also get two optional child-device features, described in
[Design: honest capabilities, with adapters](#design-honest-capabilities-with-adapters).
Both are off by default. They make the device visible to integrations without
adding capabilities the hardware doesn't have.

---

## Requirements

- A Midea room air conditioner, or a Midea-manufactured unit, with Matter support
- A Hubitat hub running platform 2.3.9 or later, with Matter enabled

The driver uses `matter.cleanSubscribe()`, added in the 2.3.9 series; see
[Hubitat's discussion of the new Matter methods](https://community.hubitat.com/t/how-to-use-the-new-matter-methods-in-2-3-9-getmatterendpoint-and-cleansublsribe/144680).

Many brands are Midea-built. If your unit enumerates the Thermostat `0x0201`
and Fan Control `0x0202` clusters, it's worth trying. Run `diagnose` and
compare the output against
[Verified device behavior](#verified-device-behavior).

---

## Installation

### Install the driver

1. Select **Drivers Code > New Driver**, paste in
   [Midea_Matter_AC.groovy](Midea_Matter_AC.groovy), and click **Save**. This is the only file
   you need. The optional child devices use Hubitat's built-in component
   drivers.
2. Open the AC device, set **Type** to Midea Matter AC, and click **Save
   Device**.
3. Click **Configure**. Refresh isn't enough.
4. Review **Preferences**, then click **Save Preferences**.

Click **Configure** after every driver update. Configure re-subscribes, purges
state left by earlier versions or by the generic driver, migrates preferences,
and re-runs optional-attribute discovery. Save Preferences also runs the state
purge, but only Configure re-runs discovery.

---

## Design: honest capabilities, with adapters

The driver declares `ThermostatCoolingSetpoint`, `ThermostatOperatingState`,
`FanControl`, `Switch`, and `TemperatureMeasurement`, plus housekeeping
capabilities. It deliberately doesn't declare the monolithic `Thermostat`
capability, which would advertise Heat, Emergency Heat, and Fan Circulate that
this appliance lacks.

The cost is that capability-filtered consumers can't see the device. The
dashboard Thermostat tile, Thermostat Controller, Thermostat Scheduler, the
built-in HomeKit, Alexa, and Google integrations, and Homebridge all select
devices by `capability.thermostat`.

To work around this, the driver offers two optional child devices. Both are off
by default, and both are built entirely from Hubitat's own component drivers,
so you don't need to install anything else.

### Thermostat child

Preference: **Create thermostat child device**

This child uses Hubitat's built-in Generic Component Thermostat driver and
declares the standard `Thermostat` capability. It mirrors the parent and
forwards commands back, following the driver's central rule: On/Off is power,
and SystemMode is mode. If you select Cool while the unit is off, the driver
powers the unit on first and applies the mode only when the confirmed On
report arrives. It never fires the mode command blindly alongside the power
command.

The thermostat shape has these limits:

- The child offers only `off` and `cool`. `thermostatMode` has no Dry or Fan
  Only values, and Auto is left out for the same reason there's no Auto
  switch (see below), so the child reports Auto, Dry, and Fan Only all as
  `cool`. To use those modes, use the parent or the mode switches.
- The child declines `heat`, `emergencyHeat`, `setHeatingSetpoint`,
  `fanCirculate`, and `setSchedule`, and logs a warning. `heatingSetpoint` is an
  inert placeholder that the capability requires.
- The fan is reduced to `auto` and `on`. The five real speeds stay on the
  parent.

### Mode switches

Preference: **Create Dry / Fan Only mode switch child devices**

These children expose Dry and Fan Only as plain switches, using the built-in
Generic Component Switch driver. A switch is the most widely supported device
shape, so you can use it from dashboards, voice assistants, rules, and any
integration.

Turning a switch on enters the mode, and powers the unit on first if needed,
using the same confirmed-power-on sequence. Turning it off returns the unit to
Cool. At most one switch is on at a time. A powered-off unit shows both
switches off, and changes you make at the AC itself sync back within seconds
through the subscription.

There's no Auto switch. The firmware reports Cool within seconds of entering
Auto, so an Auto switch would visibly flip itself off.

---

## Attributes, commands, and preferences

| Attribute | Values |
|---|---|
| `switch` | `on`, `off` — appliance power |
| `thermostatMode` | `off`, `auto`, `cool`, `fan`, `dry` |
| `thermostatOperatingState` | `idle`, `cooling`, `fan only` |
| `coolingSetpoint`, `temperature` | The hub's temperature scale |
| `speed`, `supportedFanSpeeds` | From the unit's `FanModeSequence` |
| `networkStatus` | `online`, `offline` — synthetic, derived from Matter traffic recency. See [Using this in Rule Machine](#using-this-in-rule-machine) |

| Command | Notes |
|---|---|
| `on`, `off` | Power. `on` restores the prior mode, fan, and setpoint |
| `setThermostatMode(mode)` | `off`, `auto`, `cool`, `fan`, `dry` |
| `setCoolingSetpoint(temp)` | Snapped to device resolution, and clamped to limits |
| `setSpeed`, `cycleSpeed` | Five real speeds |
| `refresh`, `configure` | Read all attributes, or run a full re-initialization |
| `diagnose` | Prints a snapshot at warn level, which logging preferences never silence |

| Preference | Default | Purpose |
|---|---|---|
| Periodic refresh interval | 30 min | Safety net for missed subscription reports |
| Setpoint resolution | 0.5 °C | Matches writes to what the device stores |
| Create thermostat child device | Off | Adapter for `capability.thermostat` |
| Create Dry / Fan Only mode switches | Off | Exposes modes as switches |
| Probe optional running-state attributes | Off | Runs a one-shot probe for native compressor state |
| Reverse setpoint byte order | Off | Escape hatch. Leave it off |
| Debug and description logging | On | Debug logging auto-disables after 30 min |

### Using this in Rule Machine

Hubitat's own "Network Status" field on the device page is rendered by the
hub's Matter subsystem, not by this driver, so it can't be selected in Rule
Machine. `networkStatus` is a driver-published stand-in: it goes `online` the
instant any Matter message is parsed, and a background check declares
`offline` once traffic goes quiet for roughly 2.5x the refresh interval (see
the Attributes table above).

To gate a rule on it: **Required Expression** (or any condition list) → add
condition → **Custom Attribute** → select this device → attribute
`networkStatus` → operator `=` → value `online`.

---

## Verified device behavior

The following behavior is established on the tested unit. To check your own
unit, run `diagnose`.

### Modes

In the Thermostat cluster `0x0201`, SystemMode uses these values: `Off=0`,
`Auto=1`, `Cool=3`, `FanOnly=7`, and `Dry=8`. Testing exercised all of them end
to end, and the device acknowledged every write. Entering Dry forces the fan to
low.

Auto has a quirk. The AC and the Midea app both enter Auto, but the firmware
then reports `Cool`. The driver logs a note when you select Auto, and reports
the Matter value rather than inventing state.

### Setpoint

The setpoint resolution is 0.5 °C, and the device rounds rather than truncates:

| Requested | Stored | Rules out |
|---|---|---|
| 22.22 °C | 22.00 °C | 0.25 °C and finer |
| 22.78 °C | 23.00 °C | Truncation |
| 22.50 °C | 22.50 °C | 1.0 °C |

On a Fahrenheit hub, that gives 29 reachable setpoints across 60.8–86.0 °F.
Some adjacent Fahrenheit values collapse onto one stored temperature, because
0.5 °C is about 0.9 °F.

The device accepts setpoint writes in any mode and applies them when cooling
resumes. The driver clamps out-of-range requests before transmission.

### Power

Power is independent of mode. Off drives SystemMode and FanMode to 0. On
restores the previous mode and fan, and the setpoint survives the power cycle.

The unit pushes unsolicited subscription reports, so changes you make at the
AC, in the Midea app, or from another Matter fabric appear in Hubitat
automatically.

### Operating state

In Cool, operating state is an estimate. The unit exposes none of
`PICoolingDemand (0x0007)`, `ThermostatRunningMode (0x001E)`, or
`ThermostatRunningState (0x0029)`, so no attribute reports whether the
compressor runs.

- Cool uses a temperature-versus-setpoint estimate with 0.20 °C hysteresis.
- Dry reports `idle`, because its compressor cycles on humidity, which the
  driver can't observe.
- `fan only` is reported only when SystemMode is FanOnly.

To find out whether your unit exposes the native attributes, turn on the
optional probe. If the attributes exist, the driver uses them.

---

## Troubleshooting

Click **Diagnose** first. It prints at warn level, so it works even when
logging preferences are unset. The output reports the driver version, the
effective settings, the endpoint, the parse variant, the last report time, the
setpoint limits and observed resolution, the operating-state source, the child
status, the last rejected write or command, and the hub platform version.

| Symptom | Check |
|---|---|
| No logging at all | `diagnose` still prints. `parse variant seen: NONE` means no report has ever arrived, so re-pair the device or click **Configure** |
| The setpoint is ignored | Check the `he wattrs` line. The payload must be big-endian, because the hub byte-swaps it |
| The setpoint lands elsewhere | Match **Setpoint resolution** to your unit, and watch for the "no coarser than" line |
| Values are stale | `state.lastReportAt` should advance between polls. If it doesn't, the subscription died, so click **Configure**. The `networkStatus` attribute automates this same check for use in rules — see [Using this in Rule Machine](#using-this-in-rule-machine) |
| Mode or speed does nothing | Look for `write REJECTED` or `command REJECTED` warnings |
| A child is missing from an app | Migration recreates children, so re-select them in the app |

Starting in **1.6.1**, repeated automatic `initialize()` calls share a
60-second cooldown for subscription setup and its full read. A burst schedules
one trailing attempt at the original cooldown deadline; it does not continually
postpone recovery. Local setup and periodic schedules restore immediately,
including after a reboot. **Configure** and **Save Preferences** apply
immediately and cancel a pending recovery attempt. Only Configure resets the
optional-attribute discovery flag. Diagnose includes the last attempt and any
deferred deadline. Normal refreshes and user commands keep their existing timing.

This limits a possible Matter error/reinitialization loop; it does not establish
that such a loop caused a hub outage. Keep the optional running-state probe off
on the tested Midea, which supports none of those optional attributes.

### Local regression checks

From this repository, run `groovy tests/MatterInitializationTest.groovy`.
The harness loads the full driver with stubbed Hubitat APIs and checks burst
coalescing, recovery deadlines, explicit configuration, saved preferences,
reboot scheduling, clock rollback, and one-shot discovery. It does not simulate
the Hubitat sandbox, scheduler, Matter stack, or appliance; saving the driver
and checking it on the hub remain necessary.

---

## Report results from other models

The most valuable reports cover:

- Units that expose any of `0x0007`, `0x001E`, or `0x0029`. Turn on the probe
  and click **Configure**. The driver announces what it discovers.
- Different `FanModeSequence` values.
- Different setpoint resolution. To test, use a value that lands on an exact
  half degree Celsius.
- Anything logged as REJECTED.

Include the `diagnose` output and the device's **Model** data value.

---

## License

Licensed under the Apache License, Version 2.0. 

## Credits

The byte-order behavior of `matter.attributeWriteRequest()` was first inferred
from a Hubitat community thread by jvm33 and kkossev about writing Matter
attributes, and then confirmed on hardware. The component-driver contract was
verified against Hubitat's published Generic Component examples and the
HE-HA-control project. No code was copied from either.
