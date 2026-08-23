# Learnings

This document records everything established while building and testing the
Midea Matter AC driver for Hubitat, from v1.0.1 through v1.5.0.

Each entry states what the author believed, what turned out to be true, and the
evidence. Where a belief turned out to be wrong, the entry records the mistake
instead of quietly correcting it. The wrong turns are the useful part.

---

## 1. Hubitat platform

### 1.1 The hub byte-swaps attribute writes for you

Belief: Matter TLV is little-endian, so you reverse the payload before you pass
it to `matter.attributeWriteRequest()`.

Reality: Hubitat converts the value itself. Pass big-endian.

Because the driver reversed the bytes, the value went out swapped twice. The bug
survived four versions because `SystemMode` and `FanMode` are single-byte
writes, where a swap does nothing. Only the two-byte setpoint was corrupted,
which is why the reported symptom was "modes work but temperature doesn't."

```
21.00 °C = 2100 = 0x0834
driver sent 3408 → hub swapped → 0834 on the wire → decoded 0x3408 = 13320 = 133.20 °C
```

Every setpoint in the unit's 16–30 °C range landed between 133 °C and 471 °C, so
the AC rejected all of them.

Hardware confirmed the corrected behavior:

```
setCoolingSetpoint(72.5°F) -> 22.50°C, raw=2250, matterHex=08CA
he wattrs [{"ep":"0x01","cluster":"0x0201","attr":"0x0011","data":"01CA08"}]
                                            type tag 01 ──┘└── little-endian CA08 = 2250
WriteAttributes ... sucess:true
```

### 1.2 Command arguments arrive as strings

A method typed as `void setCoolingSetpoint(BigDecimal degrees)` fails Groovy
dispatch when the device page or Rule Machine passes a NUMBER argument, because
those arrive as `String`. The command dies before it executes a single line.

```
arg = "72" (String)     typed → MissingMethodException     untyped → works
arg = 72   (Integer)    typed → works (Groovy widens)       untyped → works
arg = 72.0 (BigDecimal) typed → works                      untyped → works
```

The Integer case works because of Groovy's numeric parameter coercion, not
anything Hubitat does. Leave command parameters untyped and coerce the value
inside the method. A dashboard tile sends a real number, so this bug stays
invisible if you test only that way.

### 1.3 `defaultValue` doesn't set a preference

`defaultValue:` only pre-fills the input box. Until you click **Save
Preferences**, the setting is `null`, so `if (logEnable)` evaluates to false and
the driver looks completely silent.

The `diagnose` output confirmed this: `logEnable=null`, `txtEnable=null`, and
`refreshInterval=null` on a device that had been in use for some time.

The fix needs two parts together. Treat `null` as the documented default, and
write the defaults into settings. Write them from `initialize()`, not only from
`updated()`, because the **Configure** button routes straight to `initialize()`.
Otherwise a user who only ever clicks **Configure** keeps null settings.

### 1.4 `device.currentValue()` lags a just-sent event

Don't use `device.currentValue()` as a change detector inside a report burst. A
full refresh delivers about 14 attributes in tens of milliseconds, so two
handlers that publish the same attribute back to back can both read the stale
prior value.

```
12:51:45.446  SystemMode=3    → "AC mode is cool"
12:51:45.493  OnOff report    → "AC mode is cool"   ← duplicate, 47 ms later
12:51:46.320  SystemMode=3    → (silent — currentValue had caught up)
```

Reading before `sendEvent` rather than after it doesn't help, because the
platform value simply lags. Track values in driver-owned state instead.

This isn't only a logging concern. Two pieces of control logic read
`currentValue("switch")` to decide whether the appliance was powered. After an
Off report, the driver republished `thermostatMode = cool` because the stale read
still said `on`:

```
12:44:11.885  "Kitchen A/C is off"        ← switch now off
              publishThermostatMode() reads currentValue → still "on"
              → republishes thermostatMode = cool
12:44:13.243  SystemMode=0 → "AC mode is off"
```

That left `switch=off` beside `thermostatMode=cool` for about 1.4 seconds, which
is the exact disagreement the code existed to prevent. Capture the authoritative
value from the Matter report and use that.

### 1.5 The Groovy sandbox blocks reflection

The sandbox rejects `getClass()`, `.class`, `metaClass`, `System.*`, `Runtime.*`,
`new File`, `Class.forName`, and similar calls at save time:

```
Expression [MethodCallExpression] is not allowed: rawDegrees?.getClass()
```

The sandbox executes code inside `${...}` interpolation like any other code, so a
reflection call in a log message is still a reflection call.

`groovyc` compiles all of this without complaint, so a clean compile proves
nothing about whether the hub accepts the file. A sandbox linter was written for
that check (it lives outside this repository). The linter's first version also
passed the bad file, because it stripped string literals to reduce false
positives and threw away the GString that contained the bug. Test a linter
against a known-bad input before you trust it.

### 1.6 Callbacks arrive by type, not only as value reports

`parse()` receives write acknowledgements, command responses, and subscription
bookkeeping through the same entry point:

```
[callbackType:Report, endpointInt:1, clusterInt:513, attrInt:17, value:2250]
[callbackType:WriteAttributes, endpointInt:1, clusterInt:513, attrInt:17, sucess:true]
[callbackType:Invoke, status:0, endpointInt:1, clusterInt:6, commandInt:1]
[callbackType:SubscriptionResult, subscriptionId:2678923699]
```

Route on `callbackType` first. If you feed a `WriteAttributes` callback into the
attribute handlers, you get spurious "null/unparseable" noise, and, more
seriously, the driver silently discards rejected writes. The same applies to
`Invoke` and its `status` field.

The key name `sucess` is misspelled in the platform output. Accept both
spellings.

Filter on `endpointInt` as well. Only the subscribed endpoint reports today, but
a root-node or second-endpoint report would otherwise be mis-attributed, and an
On/Off from another endpoint would flip the switch attribute.

### 1.7 `parse(Map)` is the live path

With the `newParse` data value set to `true`, reports arrive at `parse(Map)`.
`parse(String)` never fired on the tested firmware. Keep the String form as a
fallback, but don't assume it runs. The driver records which overload fires in
`state.parseVariant`, so a different platform release or unit can be checked
rather than guessed at.

### 1.8 Hubitat calls `initialize()` on device errors

kkossev reported this behavior, and it's the reason optional-attribute probing is
opt-in here. It also creates a loop hazard, because the very error a state reset
is meant to prevent can re-trigger that reset:

```
probe unsupported attribute → device error → Hubitat calls initialize()
→ one-shot flag cleared → probe again → …
```

Put user-initiated resets in `configure()`, which a device error never triggers.

### 1.9 Capabilities are static, so use children instead

A driver's capabilities are fixed in its `metadata` block, and no preference can
add or remove one. A child device, though, is a separate device with its own
driver, so a preference can create and delete one freely. That turns
"conditionally expose a capability" from impossible into a clean adapter
pattern. The parent stays an honest description of the appliance, and the child
declares `Thermostat` purely so that capability-filtered consumers can see it:
the dashboard Thermostat tile, Thermostat Controller and Scheduler, the built-in
HomeKit, Alexa, and Google integrations, and Homebridge.

Building it surfaced several problems:

- A driver can't read its own namespace at runtime. The first attempt read
  `getDataValue("namespace")`, an API that doesn't exist, and would have silently
  returned the fallback for anyone who set a real namespace. Verify that a
  platform API exists before you build on it. For 1.1.x through 1.3.x this meant
  the namespace had to be stated in three places that stayed identical. 1.4.0
  eliminated the problem by building both children on Hubitat's own component
  drivers (`"hubitat"` namespace, present on every hub), which also removed the
  second driver file.
- Don't name a method after a preference. A `createThermostatChild()` method next
  to a `createThermostatChild` setting invites Groovy property-versus-method
  ambiguity. The method is `addThermostatChild()`.
- The adapter is lossy, and it should say so. Hubitat's `thermostatMode` enum
  (`off`, `cool`, `heat`, `emergency heat`, `auto`) can't express Fan Only or
  Dry, so the child reports `cool` for both, and the documentation says so
  rather than hiding it. The child declines `heat`, `emergencyHeat`,
  `setHeatingSetpoint`, `fanCirculate`, and `setSchedule` with warnings instead
  of swallowing them silently, and it publishes `heatingSetpoint` as an inert
  placeholder because the capability requires the attribute to exist.
- Generic Component Thermostat forwards `off()` to `componentOff`, not to
  `componentSetThermostatMode("off")`. With mode switches also using
  `componentOn`/`componentOff`, route by child identity or the two collide.
- `thermostatFanMode` has no value for a stopped fan. Mapping it to `on` put
  `fanMode=on` beside `thermostatMode=off` at every power-down, because Matter
  FanMode goes to 0 when the unit powers off. `auto` is the least misleading
  choice in an enum with no `off`.
- `supportedThermostatModes` and `supportedThermostatFanModes` are typed
  `JSON_OBJECT`. One review suggested plain Lists from staff examples; a later
  one cited the documented type. The tiebreaker was the parent's
  `supportedFanSpeeds`, which uses `JsonOutput.toJson` and is proven on
  hardware. When two inferences disagree, prefer consistency with code that
  already works.

### 1.10 Two asynchronous Matter commands must not be fired back-to-back

Selecting a mode while the unit is off requires two commands: On/Off `0x0006`
On, then a SystemMode write. The first implementation sent both at once. Their
interleaving was never tested and can't be guaranteed.

The fix parks the requested mode in state and applies it only when the
authoritative On report arrives, with a 30-second staleness guard so a
confirmation that comes minutes later (a failed On, a manual power-on in
between) doesn't surprise whoever is standing at the unit. Hardware verified the
sequence: power-on, On report, pending mode applied, `SystemMode=8` read back,
switch synced, in about 400 ms with no race.

The thermostat child originally skipped this entirely and wrote SystemMode
without powering on, which is the exact power-versus-mode distinction the
driver establishes. All child mode requests now share one path.

### 1.11 Scheduled-job hygiene

- **Shared `runIn` job names are shared state.** Every command's read-back was
  scheduled as `refreshDynamic`. An `unschedule("refreshDynamic")` on setpoint
  confirmation, meant to save one round trip, could cancel a read-back that a
  different command was owed. The optimization was removed outright; since
  `overwrite: true` already coalesces back-to-back read-backs into one, the only
  thing the `unschedule` ever bought was the hole.
- **Reschedule before doing the work.** A chained `runIn` dies permanently if
  the work throws before the next `runIn` is issued. The periodic refresh now
  reschedules first and wraps `refresh()` in a try/catch.
- **Don't do cleanup on every `initialize()`.** With the `Initialize`
  capability, that fires on every hub reboot. Eight `deleteCurrentState` calls
  for attributes gone since 1.0.2 belong in `configure()` and `updated()`.
- `runIn()` handlers must be public methods.

### 1.12 Pending-write bookkeeping needs a lifecycle

The driver records each setpoint request so the read-back can reveal the
device's quantization. Review found three interacting holes:

- A rejected write never cleared the entry, so the next unrelated report (a
  remote-control adjustment an hour later) was misread as the device quantizing
  a request that never took effect.
- The entry's timestamp was stored but never read.
- A read response already in flight when the write was sent could land first,
  carrying the old value, and be judged as a mismatch.

All three were fixed together: rejected writes clear the entry, entries older
than 10 s are discarded, and a report matching the pre-write value is treated
as an echo and the entry kept. The echo guard has a known blind spot: a request
the device rounds back to the current value looks like an echo and loses its
quantization warning. With the default 0.5 °C snapping the request is already
on-grid, so the case doesn't arise; it's documented rather than fixed.

### 1.13 Miscellaneous

- The subscription max interval `0xFFFF` is about 18 hours. A dropped report can
  leave values stale that long, so schedule a slow safety-net refresh.
- Devices push unsolicited subscription reports. A temperature update arrived
  with no preceding read while the appliance was powered off.
- A new driver's `defaultValue` doesn't overwrite existing preferences. Changing
  a default in a release doesn't change it on existing installs.
- Warn once per distinct value for things that report on every subscription
  cycle, such as an unmapped SystemMode. Re-arm the once-list on Configure so a
  firmware change can re-warn.
- Component drivers log `descriptionText` for every event they accept, so an
  event without one logs "null". Give every child event a description.
- Observed once and unexplained: a `componentOn` call with a null child
  argument, 78 ms after the parent sent a Matter On invoke, alongside a normal
  call from the Dry switch. The canonical component pattern always passes
  `this.device`, which can't be null, so the caller is outside that pattern. It
  was harmless and is now logged distinctly so a recurrence can be correlated
  with whatever preceded it.

---

## 2. This Midea's Matter implementation

### 2.1 What the endpoint exposes

Thermostat `0x0201`: `0x0000` LocalTemperature, `0x0005` and `0x0006` absolute
setpoint limits, `0x0011` OccupiedCoolingSetpoint, `0x0017` and `0x0018` setpoint
limits, `0x001B` ControlSequenceOfOperation (0 = CoolingOnly), `0x001C`
SystemMode, and `0xFFFC` FeatureMap (2 = Cooling only).

Fan Control `0x0202`: `0x0000` FanMode, `0x0001` FanModeSequence (2), `0x0002`
PercentSetting (reports null), and `0x0003` PercentCurrent.

On/Off `0x0006`: real appliance power.

Absent: `PICoolingDemand (0x0007)`, `ThermostatRunningMode (0x001E)`,
`ThermostatRunningState (0x0029)`, humidity, heating, and swing or rocking.

### 2.2 Modes

SystemMode uses `Off=0`, `Auto=1`, `Cool=3`, `FanOnly=7`, and `Dry=8`. The device
accepted all of them, and every write returned `sucess:true`.

Fan Only and Dry are standard Matter modes, not vendor extensions. The generic
driver simply wasn't surfacing them.

Entering Dry forces FanMode to low (1). The dehumidify cycle pins the fan, so a
fan-speed request in Dry may be overridden.

Auto has a quirk. Writing Auto changes the physical AC and the Midea app to Auto,
but Matter then reports `SystemMode=3` (Cool). Testing reproduced this exactly:
write `0401`, get `sucess:true`, read back `3`. The right response is to document
the behavior and report the Matter value, rather than faking an Auto state that
the device won't confirm. The same quirk is why there's no Auto mode switch and
why the thermostat child doesn't offer Auto: any stateful Auto selection
visibly flips to Cool within seconds.

### 2.3 Setpoint resolution is 0.5 °C, rounded

This answer took three tests, with a wrong answer in between.

| Requested | Stored | 1.0 °C | 0.5 °C | 0.25 °C | Truncation |
|---|---|---|---|---|---|
| 22.22 | 22.00 | ✓ | ✓ | ✗ | ✓ |
| 22.78 | 23.00 | ✓ | ✓ | — | ✗ |
| 22.50 | 22.50 | ✗ | ✓ | — | — |

The first two observations were taken as proof of 1.0 °C and written into the
header as "verified." They were never capable of distinguishing 1.0 from 0.5,
because both rules predict identical results for both values. The wrong default
shipped for three versions and silently halved the reachable setpoints.

The discriminating test is a value on an exact half degree. 72.5 °F is exactly
22.5 °C. That test was available the whole time and wasn't run, because the data
already matched the hypothesis.

A read-back only ever proves an upper bound on resolution. A stored 2200 is
divisible by 100, 50, 10, and 1, so it's consistent with 1.0 °C and with every
finer step. Only a non-whole-degree value rules 1.0 out.

### 2.4 Power semantics

On/Off `0x0006` is real appliance power, independent of operating mode. Testing
verified that Off drove SystemMode to 0 and FanMode to 0, On restored SystemMode
3 with FanMode 5, and the cooling setpoint survived unchanged.

This firmware does report `SystemMode=0` while off, so power state and thermostat
mode never disagree here. Other units might differ, which is why the masking
logic stays.

### 2.5 What Apple Home shows when paired directly

Pairing the AC straight to Apple Home as a second Matter fabric works, and it
yields a thermostat tile with setpoint, current temperature, and Off and Cool,
and nothing more. No Auto, no Fan Only or Dry, and no fan speeds.

That's the advertised capability set rendered faithfully. `FeatureMap=2` and
`ControlSequenceOfOperation=0` describe a cooling-only thermostat, and Apple
doesn't offer modes that a device doesn't claim. This driver offers them because
testing proved that the firmware accepts SystemMode writes it never advertises
(`Auto=1`, `FanOnly=7`, `Dry=8`). A general-purpose controller can't take that
liberty, but a device-specific driver can, which is the clearest single
justification for this driver's existence. Apple most likely ignores the Fan
Control cluster because the declared device type is Thermostat rather than Room
Air Conditioner, and that declaration drives UI selection.

The practical outcome: direct pairing is the best HomeKit path for setpoint and
power, and the Homebridge child became a fallback rather than the plan. Modes
that no thermostat model can express, such as Dry and Fan Only, reach HomeKit as
plain switches instead. That's the standard pattern for unrepresentable modes,
and building it on Hubitat's own Generic Component Switch means the feature ships
without an extra driver file. Both fabrics coexist, and changes made in Apple
Home reach Hubitat through the unit's unsolicited subscription reports.

### 2.6 Other observations

- The device accepts setpoint writes in any mode, including Fan Only. It stores
  the value for when cooling resumes, so you don't need to gate writes on mode.
- The driver clamps out-of-range requests before transmission. A request for
  95 °F clamped to the advertised maximum of 86 °F, or 30 °C.
- The advertised range is 16–30 °C, or 60.8–86.0 °F.
- Neither rejection path, write or command, could be triggered from this driver.
  The mode enum and the setpoint clamp prevent invalid values from reaching the
  wire.

---

## 3. Design conclusions

Split capabilities beat the monolithic `Thermostat`. Declaring `Thermostat` would
advertise Heat, Emergency Heat, and Fan Circulate that the appliance lacks. The
cost is real: no thermostat dashboard tile, degraded HomeKit, Alexa, and Google
representation, and invisibility to `capability.thermostat` apps. Accuracy is
worth that cost. Humidity, incidentally, isn't part of `Thermostat`; it comes
from `RelativeHumidityMeasurement`.

Don't invent states you can't observe. With no compressor attribute available,
Cool mode uses a temperature-versus-setpoint estimate with 0.20 °C hysteresis,
and the driver says so. Dry reports `idle` rather than reusing that inference,
because Midea's dehumidify cycle runs on humidity, not on the cooling setpoint. A
running fan in Cool mode doesn't prove the compressor is off either.

Snap requests to the device's resolution. Otherwise the value written never
equals the value read back, and rules that compare against a requested setpoint
never match.

Surface failures loudly. Rejected writes and commands are warnings. Silence is
how three separate bugs survived.

Gate speculative features per attribute, not per feature. The optional
running-state probe went through three review rounds, and two of them found bugs
introduced to fix the previous one:

- "Confirmed" meant that any attribute was found, but the path builder returned
  all three. A unit that exposed one attribute got two unsupported ones in its
  subscription, which is the exact risk the gate existed to prevent.
- Newly discovered attributes were never subscribed, because the subscription was
  built before discovery ran and nothing rebuilt it.
- One shared freshness timestamp let a chatty attribute keep a stale one looking
  current.

All of that is code for hardware that neither the reviewer nor the author
possesses. You can't test speculative portability code, so it accumulates errors
invisibly. Budget review effort accordingly, or leave the code out and document
the gap.

Apply a design argument everywhere it applies. The no-Auto-switch reasoning was
built in 1.2.0 and then forgotten when the thermostat child's supported-modes
list was written, handing dashboard users the exact flip-back the argument
called "reads as broken." When you rule something out in one place, grep for
the other places.

---

## 4. Method

Two consistent observations aren't confirmation. Ask what else the data is
consistent with, then design a test that separates the hypotheses. The moment
data matches your expectation is the moment to be most suspicious, not least.

Compiling isn't validating. `groovyc` accepted a file that the hub rejected
outright. Different layers enforce different rules, so test against the layer
that matters.

Test your tests. A sandbox linter passed a known-bad file. A verification script
reported a bug as still present after it was fixed, because it sliced a method
body by guessing which method came next instead of matching braces. Both tools
looked authoritative and measured the wrong thing. (Neither tool ships with this
repository.)

Watch shell exit codes in chained commands. `grep && cp` silently skips the copy
when grep finds nothing, and "finds nothing" was the success condition. The file
was never delivered, and the failure looked like corruption.

Symptoms mislead across abstraction layers. "Modes work, temperature doesn't"
looked like a temperature-handling bug. The actual cause was byte order, and
modes were unaffected only because they happen to be one byte wide.

Logs beat reasoning about the platform. The byte order, the setpoint resolution,
the duplicate logging, the power-state race, and the `Invoke` status gap were all
found by reading real output, several of them after the code had been reasoned
about and declared correct.

A fix can be simpler than any of the options offered. The shared-job-name
problem came with two proposed fixes (a separate job name, or a conditional
`unschedule`). The right answer was to delete the `unschedule`, because the
platform's `overwrite: true` already provided the coalescing it was trying to
add. Before choosing between fixes, ask whether the code being fixed needs to
exist.
