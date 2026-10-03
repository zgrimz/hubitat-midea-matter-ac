/*
 * Midea Matter AC - Hubitat
 *
 * Copyright 2026 Zachary Grimshaw
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Requires Hubitat platform 2.3.9 or later (Matter cleanSubscribe and the
 * Map-form parse). Developed and hardware-verified on 2.4.x-era firmware.
 *
 * Purpose
 * -------
 * A focused Hubitat Matter driver for Midea room air conditioners.
 *
 * Hubitat capabilities:
 *   - ThermostatCoolingSetpoint
 *   - ThermostatOperatingState
 *   - FanControl
 *   - Switch
 *   - TemperatureMeasurement
 *   - Refresh / Configuration / Initialize
 *
 * Intentionally NOT exposed:
 *   - Hubitat monolithic Thermostat capability
 *   - ThermostatMode capability (would add Heat/Auto/Emergency Heat commands)
 *   - ThermostatFanMode capability (would add Fan Circulate / generic Fan On)
 *   - RelativeHumidityMeasurement
 *   - Heating functionality
 *   - Swing / rocking (not advertised by the tested Midea Matter endpoint)
 *   - Other unrelated generic thermostat/sensor capabilities
 *
 * Verified on the target Midea Matter endpoint:
 *   Thermostat cluster 0x0201
 *     0x0000 LocalTemperature
 *     0x0005 AbsMinCoolSetpointLimit
 *     0x0006 AbsMaxCoolSetpointLimit
 *     0x0011 OccupiedCoolingSetpoint
 *     0x0017 MinCoolSetpointLimit
 *     0x0018 MaxCoolSetpointLimit
 *     0x001B ControlSequenceOfOperation
 *     0x001C SystemMode
 *
 *   The tested Midea does NOT expose standard Matter compressor/running
 *   state attributes 0x0007, 0x001E, or 0x0029, so thermostatOperatingState
 *   remains a best-effort Hubitat estimate. "fan only" is reported only when
 *   Matter SystemMode itself is FanOnly (0x07).
 *
 * Verified AC modes over Matter SystemMode:
 *   Off=0, Auto=1, Cool=3, FanOnly=7, Dry=8
 *   All exercised end to end. Every SystemMode write returned sucess:true.
 *   FanOnly reports thermostatOperatingState "fan only"; Dry reports "idle"
 *   (see updateThermostatOperatingState for why Dry must not claim cooling).
 *
 * Verified setpoint clamping:
 *   A request for 95F was clamped to the advertised maximum of 86F (30.00C)
 *   and 3000 was written, so out-of-range values never reach the wire.
 *
 * Verified: setpoint writes are accepted in any mode, including FanOnly. The
 *   unit stores the value and applies it when cooling resumes, so there is no
 *   need to gate setpoint writes on the current mode.
 *
 * Midea Auto quirk:
 *   Writing Auto=1 changes the physical AC / Midea app to Auto, but this
 *   firmware subsequently reports SystemMode=3 (Cool). The driver therefore
 *   exposes Auto as a control but reports the later Matter read-back truth.
 *
 * Verified setpoint behavior:
 *   OccupiedCoolingSetpoint resolution is 0.5 degrees Celsius, and the unit
 *   ROUNDS rather than truncates. Established with three writes:
 *     22.22C (2222) -> stored 22.00C (2200)
 *     22.78C (2278) -> stored 23.00C (2300)   [rules out truncation]
 *     22.50C (2250) -> stored 22.50C (2250)   [rules out 1.0C resolution]
 *   The first two alone do NOT distinguish 1.0C from 0.5C; both rules predict
 *   identical results for them. Versions 1.0.6 to 1.0.8 wrongly defaulted to
 *   1.0C on that basis, which needlessly halved the reachable setpoints.
 *   The third write settles it: 2250 is not a whole degree, and 22.22 -> 22.00
 *   rules out 0.25C and finer, leaving 0.5C as the only surviving rule.
 *
 *   Requests are snapped to 0.5C so the value written matches the value
 *   reported back. On a Fahrenheit hub this gives 29 reachable setpoints
 *   across 60.8-86.0F. Because 0.5C is 0.9F, some adjacent F values still
 *   collapse onto the same stored temperature. That is a limit of the
 *   appliance, not of this driver.
 *
 * Verified power behavior:
 *   Standard Matter On/Off cluster 0x0006 powers the appliance off/on.
 *   On restores the pre-off AC mode, so power and operating mode remain
 *   independent as they should. Confirmed by test: Off drove SystemMode to 0
 *   and FanMode to 0, and On restored SystemMode 3 (Cool) with FanMode 5
 *   (Auto). OccupiedCoolingSetpoint survived the power cycle unchanged.
 *
 *   Note: because this firmware DOES report SystemMode=0 while powered off,
 *   the power-state masking in publishThermostatMode() is redundant here. It
 *   is retained because other units in this family may not, and a switch that
 *   reads "off" beside a thermostatMode that reads "cool" would mislead rules.
 *
 *   The unit also pushes unsolicited subscription reports: a LocalTemperature
 *   update arrived with no preceding read while the appliance was powered off.
 *
 *   Fan Control cluster 0x0202, revision 1
 *     0x0000 FanMode
 *     0x0001 FanModeSequence
 *     0x0002 PercentSetting
 *     0x0003 PercentCurrent
 *
 * Tested FanModeSequence = 2:
 *   Off / Low / Medium / High / Auto
 *
 * Optional child devices (general integration compatibility)
 * ----------------------------------------------------------
 * Because this driver declares only the capabilities the appliance truly has,
 * capability-filtered consumers cannot see it - the dashboard Thermostat tile,
 * Thermostat Controller/Scheduler, the built-in HomeKit / Alexa / Google
 * integrations, and Homebridge all select devices by capability.thermostat.
 *
 * Two OPTIONAL, off-by-default child-device features bridge that, without
 * compromising this device's honest capability set:
 *
 *   1. "Create thermostat child device" creates a child declaring the standard
 *      Thermostat capability as a compatibility adapter. It mirrors this
 *      device's state and forwards commands back. Built on Hubitat's own
 *      Generic Component Thermostat driver, so the entire feature lives in
 *      this one file. Heating-family commands the capability mandates are
 *      declined with warnings. Thermostat-shaped consumers cannot represent
 *      Fan Only or Dry (Hubitat's thermostatMode enum has no such values), so
 *      the child reports "cool" while the unit is in those modes.
 *
 *   2. "Create Dry / Fan Only mode switch child devices" exposes those two
 *      modes as plain switches - the most widely supported device shape - for
 *      dashboards, voice assistants, rules and integrations. Built on
 *      Hubitat's own Generic Component Switch driver; nothing extra to
 *      install. ON enters the mode (powering the unit on first if needed),
 *      OFF returns to Cool.
 *
 * Known trade-offs of the split-capability design
 * -----------------------------------------------
 * Because the monolithic "Thermostat" capability is deliberately NOT declared:
 *   - Hubitat's built-in Thermostat dashboard tile will not work. Build tiles
 *     from the individual attributes instead (switch, temperature,
 *     coolingSetpoint, thermostatMode, speed, thermostatOperatingState).
 *   - The built-in HomeKit / Alexa / Google Home integrations will most likely
 *     expose this device as a switch plus a fan, not as an air conditioner.
 *   - Apps that require capability.thermostat (e.g. Thermostat Controller,
 *     Thermostat Scheduler) will not list this device.
 * This is intentional. Declaring Thermostat would advertise Heat, Emergency
 * Heat and Fan Circulate that this Midea does not implement. (Humidity is not
 * part of Thermostat; it comes from the separate RelativeHumidityMeasurement
 * capability, which this driver simply does not declare.)
 *
 * Changelog
 * ---------
 * 1.6.1
 *   - Coalesce repeated automatic Matter initialization into at most one
 *     subscription/read attempt per minute. Local setup and schedules still
 *     restore immediately; Configure and saved preferences apply immediately.
 *     Optional discovery remains one-shot across automatic initialization.
 *   - Corrected the documented minimum platform to 2.3.9 (cleanSubscribe).
 *
 * 1.6.0
 *   - New networkStatus attribute (online/offline), synthetic and derived
 *     from Matter traffic recency. Hubitat's own "Network Status" for Matter
 *     devices lives in the platform, not in anything a driver can read, so
 *     this exists to give Rule Machine something real to key a Required
 *     Expression off. Goes online the instant any Matter message is parsed;
 *     a 5-minute background check declares offline once lastReportAt goes
 *     stale beyond ~2.5x the refresh interval (20h fallback if periodic
 *     refresh is disabled).
 *
 * 1.5.0
 *   - FIX: pending-setpoint bookkeeping. A rejected setpoint write now clears
 *     the pending entry; entries older than 10s are discarded; and a report
 *     matching the PRE-write value is treated as a stale in-flight echo (the
 *     pending entry is kept) instead of a device mismatch. Previously a stale
 *     entry could turn an unrelated remote-control adjustment into a spurious
 *     quantization warning.
 *   - FIX: removed the unschedule of the post-write read-back on setpoint
 *     confirmation. The job name is shared by every command's read-back, so
 *     the optimization could cancel a read-back some OTHER command was owed.
 *     Cost of removal: one redundant 6-attribute read per setpoint change.
 *   - FIX: the periodic-refresh chain reschedules BEFORE refreshing, inside a
 *     try/catch, so an exception in refresh() can no longer silently kill the
 *     safety net until the next initialize().
 *   - Child supported-modes attributes reverted to JSON strings per Hubitat's
 *     documented JSON_OBJECT schema and this file's proven supportedFanSpeeds
 *     convention (two reviews disagreed; consistency with working code wins).
 *   - "auto" removed from the child's supported modes, for the same reason
 *     there is no Auto mode switch: the firmware's Cool read-back makes any
 *     stateful Auto selection visibly flip. componentAuto still works.
 *   - Reports from other endpoints are now filtered instead of mis-attributed.
 *   - Every child event carries descriptionText (the component driver logs it;
 *     several events previously logged "null" in the child).
 *   - Unmapped SystemMode values warn once per value, not on every report.
 *   - Legacy-state cleanup moved off initialize() (every reboot) to
 *     configure()/updated().
 *   - DRIVER_VERSION constant; Auto-quirk log demoted warn->info; a fan-speed
 *     request during Dry notes that the dehumidify cycle may override it;
 *     fanPercentSetting stored as string; minimum platform noted in header.
 *
 * 1.4.2
 *   - Hardware-verified the sequenced power-on path: with the unit off,
 *     turning the Dry switch on produced power-on, confirmed On report,
 *     pending mode applied, SystemMode=8 read back, switch synced - in ~400ms
 *     with no race. Also observed: entering Dry forces FanMode to low (1),
 *     i.e. the dehumidify cycle pins the fan.
 *   - Instrumented componentOn/Off against an anomaly seen once in testing: a
 *     call with a NULL child argument from outside the canonical component
 *     pattern (children always pass this.device). Null and unrecognized
 *     callers are now distinguished, and unrecognized ones are identified by
 *     display name and DNI.
 *
 * 1.4.1
 *   - FIX: selecting Cool or Auto on the thermostat child while the appliance
 *     was off wrote SystemMode without powering the unit on - the exact
 *     power-vs-mode distinction this driver establishes, honoured by the mode
 *     switches and forgotten by the thermostat child. All child mode requests
 *     now share one path: power on first when needed, and apply the mode only
 *     on the CONFIRMED On report (with a 30s staleness guard), rather than
 *     firing two asynchronous Matter commands back-to-back as the mode
 *     switches previously did.
 *   - FIX: a stopped fan mapped to thermostatFanMode "on", so a powered-off
 *     unit (Matter FanMode 0) showed thermostatMode=off beside fanMode=on.
 *     "off" now maps to "auto", the least-misleading value in an enum with no
 *     off.
 *   - Added componentSetSchedule() as a clean decline; setSchedule is
 *     deprecated but still part of the Thermostat capability, and a forwarded
 *     call would otherwise be a red MissingMethodException.
 *   - supportedThermostatModes / supportedThermostatFanModes are sent as
 *     plain Lists per Hubitat staff examples, not pre-serialized JSON.
 *   - Fixed a duplicated header line and a migration comment that contradicted
 *     the migration log about re-selecting the recreated child in apps.
 *
 * 1.4.0
 *   - The thermostat child now uses Hubitat's BUILT-IN Generic Component
 *     Thermostat driver, eliminating the separate child driver file entirely:
 *     the whole driver is one file again. The componentXxx contract was
 *     verified against a production component-thermostat implementation;
 *     heating-family commands (heat, emergencyHeat, setHeatingSetpoint,
 *     fanCirculate) are declined with warnings, and componentOn/Off route by
 *     child identity so the mode switches and the thermostat child cannot
 *     collide.
 *   - Children created by 1.1.x-1.3.x from the custom child driver are
 *     detected by type and recreated on the built-in driver automatically;
 *     the old custom driver can then be removed from Drivers Code. Apps that
 *     selected the old child need the new one re-selected.
 *   - fanCirculate is now declined rather than quietly mapped to high, for
 *     consistency with the other unsupported thermostat-capability commands.
 *   - Removed childNamespace(); with both child types on the "hubitat"
 *     namespace, this driver's own namespace no longer needs to match
 *     anything.
 *
 * 1.3.0
 *   - Reframed both child-device features as general integration compatibility
 *     rather than HomeKit-specific. No behavioural change - the thermostat
 *     child always was a capability.thermostat adapter useful to the dashboard
 *     Thermostat tile, Thermostat Controller/Scheduler, Alexa/Google, and
 *     Homebridge alike; the wording now says so.
 *   - RENAMES, with migration:
 *       preference createHomeKitChild -> createThermostatChild (saved value
 *         is carried over automatically; the old key is removed)
 *       child driver "Midea Matter AC HomeKit Thermostat" ->
 *         "Midea Matter AC Thermostat Child" (paste the new child code over
 *         the EXISTING driver code entry and the existing child device keeps
 *         working; only fresh creations look the driver up by name)
 *     The child DNI keeps its historical "midea-hk-" prefix so children
 *     created by 1.1.x-1.2.x are found rather than orphaned.
 *
 * 1.2.0
 *   - Added optional Dry and Fan Only mode switch child devices, off by
 *     default. No thermostat model - Apple's or Hubitat's - can represent
 *     these modes, so each is exposed as a plain switch: ON enters the mode
 *     (powering the unit on first if needed), OFF returns to Cool. Built on
 *     Hubitat's own Generic Component Switch driver, so nothing extra needs
 *     installing. Exposed to HomeKit, they make "Hey Siri, turn on AC dry
 *     mode" work. Auto has no switch: the firmware reports Cool back within
 *     seconds, so an Auto switch would visibly flip itself off.
 *
 * 1.1.1
 *   - Filled distribution metadata with working defaults (namespace
 *     mideaMatterAC) so the child-device feature functions out of the box.
 *     Renaming remains possible; the namespace appears in three places that
 *     must stay identical (see childNamespace()).
 *
 * 1.1.0
 *   - Added an OPTIONAL HomeKit thermostat child device, off by default.
 *     A driver's capabilities are fixed in metadata, so a preference cannot add
 *     Thermostat to this device - but a child is a separate device with its own
 *     driver, so a preference can create and remove one freely. This exposes
 *     the AC to Homebridge/HomeKit without compromising the parent's honest
 *     capability set, and users who do not want it never install the child
 *     driver. Enabling the preference without that driver installed logs an
 *     explicit error naming what to install.
 *
 * 1.0.15
 *   - Documentation only, no behavioural change. The byte-order note in
 *     encodeSetpoint() still described the big-endian conclusion as inferred
 *     from a community log; it has since been confirmed directly on this
 *     hardware by observing the outbound TLV and the accepted read-back.
 *   - Annotated the obsolete 1.0.12-era state keys in the cleanup list so a
 *     future reader does not mistake them for dead code and delete them; they
 *     exist to purge orphaned keys on upgrade.
 *
 * 1.0.14
 *   - FIX: the one-shot discovery flag was cleared inside initialize(), which
 *     Hubitat calls when a device returns an error. Probing an unsupported
 *     attribute can cause exactly that error, so the sequence probe -> error
 *     -> initialize -> flag cleared -> probe could repeat indefinitely: the
 *     very loop the flag was added to prevent. The reset now lives in
 *     configure(), a deliberate user action never triggered by device errors.
 *   - resetNativeDiscovery() also clears prior confirmations, so a firmware
 *     update that removes support for an attribute cannot leave a stale
 *     confirmation that re-subscribes to something no longer implemented.
 *   - logsOff is now scheduled on install as well as update. Debug logging
 *     could otherwise stay on forever on a device whose preferences were never
 *     saved, which the null-means-enabled default makes the common case.
 *   - Preference wording updated: probing is one-shot, not every refresh.
 *
 * 1.0.13
 *   - FIX: optional-attribute gating was per-driver, not per-attribute.
 *     confirmedNativeAttributes() returned true once ANY of the three was
 *     seen, and nativeAttributePaths() then returned ALL THREE. A unit
 *     exposing only PICoolingDemand would get two unsupported attributes in
 *     its subscription, which is exactly the risk the gating existed to
 *     prevent. Paths are now built from individually confirmed attributes.
 *   - FIX: a newly discovered attribute was never subscribed, because
 *     subscribeToAttributes() ran only from initialize() and the subscription
 *     was built before discovery. Discovery now schedules a resubscription,
 *     coalesced so finding all three in one burst resubscribes once.
 *   - FIX: one shared freshness timestamp let a chatty attribute keep a silent
 *     one looking current. Since RunningState outranks the others, a long-dead
 *     RunningState could stay authoritative while PICoolingDemand kept
 *     reporting. Each attribute is now timestamped and gated independently.
 *   - Discovery is a one-shot sweep rather than part of every full refresh, so
 *     a unit supporting none of them is not asked repeatedly for attributes it
 *     does not implement. The outcome is reported once. Configure re-probes.
 *   - Removed the unused Fan Control constants (SpeedMax, Rock, Wind,
 *     AirflowDirection); the fan diagnostics that referenced them are gone.
 *
 * 1.0.12
 *   - FIX: publishThermostatMode() and updateThermostatOperatingState() read
 *     power state from device.currentValue("switch"), which lags a just-sent
 *     event. After an Off report the driver could republish thermostatMode as
 *     "cool", leaving switch=off beside thermostatMode=cool until the next
 *     SystemMode report. Both now use applianceIsPowered(), which reads the
 *     authoritative value captured from the On/Off report. 1.0.11 identified
 *     this lag for logging but did not apply it to control logic.
 *   - Native running-state values are now freshness-gated. They are read
 *     rather than subscribed, so a cached "cooling" could otherwise outlive
 *     reality until the next poll. Stale values fall back to the estimate.
 *   - When probing is on, the optional attributes are refreshed after every
 *     command and added to the subscription, but ONLY once a report has proven
 *     the unit implements them. Subscribing blind to unsupported attributes
 *     risks failing the entire subscription, which would be far worse than a
 *     stale optional value.
 *   - Corrected two comments still asserting 1.0C resolution.
 *
 * 1.0.11
 *   - FIX: duplicate description-text log lines during report bursts.
 *     device.currentValue() lags a just-sent event, so two handlers
 *     publishing the same attribute milliseconds apart could both see the
 *     stale value and both log. Change detection now uses a driver-owned map
 *     (state.loggedValues), which is deterministic regardless of platform
 *     event timing. Observed as "AC mode is cool" logged twice, 47ms apart.
 *   - Documented the verified mode, clamping and cross-mode setpoint results.
 *
 * 1.0.10
 *   - FIX: Invoke callbacks were discarded without inspecting their status, so
 *     a REJECTED command (On/Off) left no trace. This is the command-side
 *     equivalent of the WriteAttributes hole closed in 1.0.6. Non-zero Matter
 *     status is now warned about, and a read-back is scheduled because the
 *     cached state can no longer be trusted after a refused command.
 *   - Documented the verified power-cycle behaviour, including that this
 *     firmware does report SystemMode=0 when off, making the mode masking
 *     redundant on this model but retained for others.
 *
 * 1.0.9
 *   - FIX: default setpoint resolution corrected from 1.0C to 0.5C. The 1.0C
 *     claim rested on two observations that never distinguished it from 0.5C,
 *     and a third write (22.50C stored exactly) disproved it. The old default
 *     silently discarded half the reachable setpoints.
 *   - FIX: inferSetpointStep() claimed a whole-degree read-back proved 1.0C
 *     resolution. It proves only an upper bound. Replaced by
 *     coarsestStepConsistentWith() plus recordStepEvidence(), which
 *     accumulates the tightest bound seen and never overstates it.
 *   - Added the missing 0.1C option to the resolution menu, which the old
 *     inference could return but the preference could not express.
 *   - FIX: ThermostatRunningMode (0x001E) was stored but never consulted.
 *     nativeOperatingState() now uses it, ranked below RunningState and
 *     PICoolingDemand since the spec scopes it mainly to Auto.
 *   - FIX: cached native operating-state values persisted after the probe was
 *     switched off and kept overriding the estimate. They are now cleared.
 *   - sendDescribedEvent() reads the previous value before sendEvent() rather
 *     than after. The old ordering did work in testing, but relied on
 *     undocumented platform behaviour.
 *   - Dry mode no longer infers "cooling" from the cooling setpoint. Midea's
 *     dehumidify cycle is driven by humidity, not that setpoint.
 *   - Corrected two comments: parse(String) is dead rather than "believed to
 *     be" live, and Thermostat does not advertise humidity.
 *
 * 1.0.8
 *   - diagnose no longer dumps raw state; the structured lines above already
 *     cover it without leaking internals like epoch-millisecond timestamps.
 *   - diagnose reports the hub platform version, since Matter behaviour has
 *     shifted between Hubitat releases and byte-order handling could too.
 *   - diagnose states whether thermostatOperatingState is native or estimated,
 *     which is the most likely support question for this driver.
 *   - The driver now handles PICoolingDemand (0x0007), ThermostatRunningMode
 *     (0x001E) and ThermostatRunningState (0x0029) if a unit reports them, and
 *     prefers them over the estimate. Reading them is opt-in via the
 *     probeRunningState preference, defaulting OFF because Hubitat is reported
 *     to call initialize() when a device errors on an unsupported attribute.
 *   - The scheduled read-back is cancelled once a subscription report confirms
 *     a setpoint write, saving a redundant round trip per command.
 *
 * 1.0.7
 *   - Snapping is only logged when the adjustment is large enough to see.
 *     With the "no snapping" setting the change is at most 0.005C, which
 *     produced the meaningless line "requested 73.0F snapped to 73.0F".
 *   - When the AC stores a different value than requested, the driver now
 *     infers the device's actual resolution from the stored value and names
 *     it, instead of only reporting that the configured step is wrong.
 *   - Documented the confirmed rounding behaviour in the header.
 *
 * 1.0.6
 *   - Callbacks are now routed by callbackType. A WriteAttributes response was
 *     previously fed into the attribute handlers, producing a spurious
 *     "null/unparseable" log line, and more importantly a REJECTED write was
 *     silently discarded. Rejections are now logged as warnings.
 *   - Setpoint requests are snapped to the resolution the AC actually stores.
 *     The tested unit was believed at the time to quantize to whole degrees
 *     Celsius (disproven in 1.0.9), so a request for 72F
 *     (22.22C) was stored as 71.6F (22.00C) and coolingSetpoint never settled
 *     on the requested value. Configurable via the setpointStep preference.
 *   - The driver now compares each write against its read-back and warns when
 *     the device stores something other than what was asked for.
 *
 *   BYTE ORDER CONFIRMED: a 1.0.5 write of 22.22C logged matterHex=08AE and
 *   went out as data "01AE08" (type tag 01, little-endian AE08 = 2222), with
 *   sucess:true. Hubitat does the byte swap; the driver must pass big-endian.
 *
 * 1.0.5
 *   - FIX: setpoint writes were byte-swapped twice and always rejected.
 *     Hubitat's attributeWriteRequest() already converts a big-endian hex
 *     payload to little-endian TLV, so the manual reverseHexBytes() call
 *     undid it. 21.00C went out as 133.20C, outside the unit's advertised
 *     16-30C range. Single-byte SystemMode and FanMode writes were unaffected,
 *     which is why only the setpoint appeared broken. Added the
 *     reverseSetpointBytes preference as an escape hatch.
 *   - FIX: materializePreferenceDefaults() now runs from initialize() instead
 *     of only installed()/updated(). The Configure button calls initialize()
 *     directly, so pressing Configure alone left every setting null.
 *   - The cooling setpoint range is no longer logged four times per refresh.
 *   - diagnose now prints both candidate encodings and what will be sent.
 *
 * Note: parse(String) is confirmed dead on this firmware. Reports arrive
 * exclusively via parse(Map) with newParse=true. It is retained as a fallback.
 *
 * 1.0.4
 *   - FIX: removed a getClass() call from a log message. The Hubitat Groovy
 *     sandbox blocks reflection, and rejected the driver at save time with
 *     "Expression [MethodCallExpression] is not allowed". Note that the call
 *     sat inside a GString interpolation, where it is just as executable as
 *     anywhere else. Type hints now come from instanceof via describeType().
 *
 * 1.0.3
 *   - FIX: setCoolingSetpoint is no longer typed BigDecimal. Hubitat's device
 *     page and Rule Machine pass NUMBER arguments as Strings, so the typed
 *     signature failed Groovy dispatch and the command died silently before
 *     running any code. The parameter is now untyped and coerced internally.
 *   - FIX: preference defaultValue only pre-fills the input box, it does not
 *     write the setting. logEnable/txtEnable were therefore null until the
 *     user pressed Save Preferences, making the driver appear to log nothing
 *     at all. Defaults are now materialized and null is treated as enabled.
 *   - Added the diagnose command, which logs a full snapshot at warn level so
 *     it cannot be suppressed by the logging preferences.
 *   - sendHubCommand failures are now logged instead of swallowed.
 *
 * 1.0.2
 *   - Description-text logging now actually reaches the log, not just Events.
 *   - Added an optional periodic refresh so a dropped subscription report can
 *     no longer leave the device stale for up to the 0xFFFF max interval.
 *   - thermostatMode now reports "off" whenever appliance power is off, so it
 *     can no longer disagree with the switch attribute. The raw Matter value
 *     is preserved in state.systemMode and the matterSystemMode data value.
 *   - Writes now trigger a light targeted read-back instead of the full
 *     14-attribute refresh.
 *   - Legacy-state cleanup moved out of refresh() into initialize().
 *   - Removed the standalone cool() command; setThermostatMode covers every
 *     supported mode symmetrically.
 *   - Added singleThreaded, importUrl, and parse-variant diagnostics.
 *   - Numeric state values are stored as strings for safe JSON round-tripping.
 *
 * 1.0.1
 *   - Initial split-capability release.
 *
 * Version: 1.5.0
 */

import groovy.json.JsonOutput
import groovy.transform.Field
import hubitat.device.HubAction
import hubitat.device.Protocol
import hubitat.matter.DataType


metadata {
    definition(
        name: "Midea Matter AC",
        namespace: "mideaMatterAC",
        author: "Midea Matter AC project",
        importUrl: "",                   // set to the raw GitHub URL after first push
        singleThreaded: true             // avoid parse() races on subscription bursts
    ) {
        // Deliberately use split capabilities instead of Hubitat's monolithic
        // Thermostat / ThermostatMode / ThermostatFanMode capabilities.
        // Those capabilities automatically expose Heat, Emergency Heat, Auto,
        // Fan Circulate, etc., which this Midea does not support.
        capability "ThermostatCoolingSetpoint"
        capability "ThermostatOperatingState"
        capability "FanControl"
        capability "Switch"
        capability "TemperatureMeasurement"
        capability "Refresh"
        capability "Configuration"
        capability "Initialize"

        // Clean custom mode surface: only modes verified on this Midea.
        attribute "thermostatMode", "enum", ["off", "auto", "cool", "fan", "dry"]

        // Synthetic, not read from the device: Hubitat's own Matter "Network
        // Status" lives in the platform and is not driver-accessible. Derived
        // instead from Matter traffic recency (see state.lastReportAtMillis)
        // so Rule Machine has something real to key a Required Expression on.
        attribute "networkStatus", "enum", ["online", "offline"]

        // No standalone cool()/dry()/fanOnly() commands. setThermostatMode
        // covers every supported mode symmetrically.
        command "setThermostatMode", [[
            name: "AC mode*",
            type: "ENUM",
            description: "AC mode to set",
            constraints: ["off", "auto", "cool", "fan", "dry"]
        ]]

        // Read-only diagnostics. Logs a full snapshot at warn level, which is
        // never suppressed by the logging preferences. Use this whenever the
        // driver appears silent or a command seems to do nothing.
        command "diagnose"
    }

    preferences {
        // Matter subscriptions here use a max interval of 0xFFFF (~18 hours).
        // A dropped report would otherwise leave Hubitat stale until the next
        // manual Refresh, so poll on a slow cadence as a safety net.
        input name: "refreshInterval",
              type: "enum",
              title: "Periodic refresh interval",
              description: "Safety-net poll in case a subscription report is missed",
              options: [
                  "0"  : "Disabled (rely on subscriptions only)",
                  "5"  : "Every 5 minutes",
                  "15" : "Every 15 minutes",
                  "30" : "Every 30 minutes",
                  "60" : "Every hour"
              ],
              defaultValue: "30"

        input name: "probeRunningState",
              type: "bool",
              title: "Probe optional running-state attributes",
              description: "Runs a ONE-TIME probe for PICoolingDemand, " +
                           "ThermostatRunningMode and ThermostatRunningState. Any the " +
                           "device confirms are then monitored automatically and used " +
                           "instead of the estimated operating state; press Configure to " +
                           "probe again. The tested Midea supports none of them. OFF by " +
                           "default because Hubitat is reported to call initialize() when " +
                           "a device returns an error for an unsupported attribute.",
              defaultValue: false

        input name: "setpointStep",
              type: "enum",
              title: "Setpoint resolution supported by the AC",
              description: "The tested unit is verified at 0.5 °C. Requests are " +
                           "snapped to this step so the value written matches the value " +
                           "reported back.",
              options: [
                  "1.0"  : "1.0 °C",
                  "0.5"  : "0.5 °C (tested Midea behaviour)",
                  "0.1"  : "0.1 °C",
                  "0.01" : "No snapping (send exactly what was asked)"
              ],
              defaultValue: "0.5"

        input name: "reverseSetpointBytes",
              type: "bool",
              title: "Reverse setpoint byte order (troubleshooting)",
              description: "Leave OFF. Hubitat byte-swaps 2-byte writes itself. " +
                           "Turn ON only if setpoint writes are ignored and the " +
                           "diagnose output shows the wrong value reaching the AC.",
              defaultValue: false

        input name: "createThermostatChild",
              type: "bool",
              title: "Create thermostat child device",
              description: "OPTIONAL. Creates a child device declaring Hubitat's " +
                           "standard Thermostat capability, for anything that requires " +
                           "capability.thermostat: the dashboard Thermostat tile, " +
                           "Thermostat Controller/Scheduler, the built-in HomeKit / " +
                           "Alexa / Google integrations, Homebridge, and similar. " +
                           "Uses Hubitat's built-in Generic Component Thermostat driver " +
                           "- nothing extra to install. Turning this off deletes the " +
                           "child. Thermostat-" +
                           "shaped consumers cannot represent Fan Only or Dry; the child " +
                           "reports those as cool.",
              defaultValue: false

        input name: "createModeSwitches",
              type: "bool",
              title: "Create Dry / Fan Only mode switch child devices",
              description: "OPTIONAL. Exposes Dry and Fan Only as plain switches - " +
                           "turn one ON to enter that mode, OFF to return to Cool. " +
                           "Switches are the most widely supported device shape, so these " +
                           "work anywhere a thermostat cannot express such modes: " +
                           "dashboards, voice assistants, rules, and integrations. Uses " +
                           "Hubitat's built-in Generic Component Switch driver, so " +
                           "nothing extra needs installing.",
              defaultValue: false

        input name: "logEnable",
              type: "bool",
              title: "Enable debug logging",
              defaultValue: true

        input name: "txtEnable",
              type: "bool",
              title: "Enable description text logging",
              defaultValue: true
    }
}


/* ---------------- Matter constants ---------------- */

@Field static final String DRIVER_VERSION = "1.6.1"
@Field static final Long MATTER_INITIALIZE_COOLDOWN_MS = 60000L

@Field static final Integer CLUSTER_ON_OFF      = 0x0006
@Field static final Integer CLUSTER_THERMOSTAT   = 0x0201
@Field static final Integer CLUSTER_FAN_CONTROL  = 0x0202

// On/Off 0x0006
@Field static final Integer ATTR_ON_OFF = 0x0000
@Field static final Integer CMD_OFF     = 0x00
@Field static final Integer CMD_ON      = 0x01

// Thermostat 0x0201
@Field static final Integer ATTR_LOCAL_TEMPERATURE           = 0x0000
@Field static final Integer ATTR_ABS_MIN_COOL_SETPOINT_LIMIT = 0x0005
@Field static final Integer ATTR_ABS_MAX_COOL_SETPOINT_LIMIT = 0x0006
@Field static final Integer ATTR_OCCUPIED_COOLING_SETPOINT  = 0x0011
@Field static final Integer ATTR_MIN_COOL_SETPOINT_LIMIT     = 0x0017
@Field static final Integer ATTR_MAX_COOL_SETPOINT_LIMIT     = 0x0018
@Field static final Integer ATTR_CONTROL_SEQUENCE            = 0x001B

// Optional Matter attributes that would give a REAL operating state instead of
// this driver's estimate. The tested Midea does not expose any of them, but
// other units in the Midea/TCL family might, so they are probeable.
@Field static final Integer ATTR_PI_COOLING_DEMAND           = 0x0007
@Field static final Integer ATTR_THERMOSTAT_RUNNING_MODE     = 0x001E
@Field static final Integer ATTR_THERMOSTAT_RUNNING_STATE    = 0x0029
@Field static final Integer ATTR_SYSTEM_MODE                 = 0x001C

// Fan Control 0x0202
@Field static final Integer ATTR_FAN_MODE          = 0x0000
@Field static final Integer ATTR_FAN_MODE_SEQUENCE = 0x0001
@Field static final Integer ATTR_PERCENT_SETTING   = 0x0002
@Field static final Integer ATTR_PERCENT_CURRENT   = 0x0003

// Matter global attributes
@Field static final Integer ATTR_FEATURE_MAP      = 0xFFFC

// Thermostat SystemMode values
@Field static final Integer SYSTEM_MODE_OFF      = 0x00
@Field static final Integer SYSTEM_MODE_AUTO     = 0x01
@Field static final Integer SYSTEM_MODE_COOL     = 0x03
@Field static final Integer SYSTEM_MODE_HEAT     = 0x04
@Field static final Integer SYSTEM_MODE_FAN_ONLY = 0x07
@Field static final Integer SYSTEM_MODE_DRY      = 0x08
@Field static final Integer SYSTEM_MODE_SLEEP    = 0x09

// FanMode values
@Field static final Integer FAN_MODE_OFF    = 0x00
@Field static final Integer FAN_MODE_LOW    = 0x01
@Field static final Integer FAN_MODE_MEDIUM = 0x02
@Field static final Integer FAN_MODE_HIGH   = 0x03
@Field static final Integer FAN_MODE_ON     = 0x04
@Field static final Integer FAN_MODE_AUTO   = 0x05
@Field static final Integer FAN_MODE_SMART  = 0x06

// Modes exposed as optional child switches, because no thermostat model -
// Apple's or Hubitat's - can represent them. Auto is deliberately absent: the
// firmware reports Cool back within seconds of entering Auto, so an Auto
// switch would visibly flip itself off and read as broken.
@Field static final Map<String, String> MODE_SWITCHES = [
    "dry": "Dry Mode",
    "fan": "Fan Only Mode"
]

// Parent attributes that the optional thermostat child mirrors.
@Field static final List<String> MIRRORED_ATTRIBUTES = [
    "switch", "temperature", "coolingSetpoint", "thermostatMode",
    "thermostatOperatingState", "speed"
]

@Field static final List<String> DEFAULT_FAN_SPEEDS = [
    "off", "low", "medium", "high", "auto"
]



/* ---------------- Lifecycle ---------------- */

void installed() {
    logInfo("installed()")
    materializePreferenceDefaults()
    scheduleLogsOff()
    initializeDevice(true)
}

private void scheduleLogsOff() {
    // Applies on a fresh install too. Previously only updated() scheduled this,
    // so a device that was installed and never had its preferences saved kept
    // debug logging on indefinitely - which the null-means-enabled default in
    // debugLoggingOn() made the normal case rather than an unlikely one.
    if (debugLoggingOn()) {
        runIn(1800, "logsOff", [overwrite: true])
    }
}

void updated() {
    logInfo("updated()")

    materializePreferenceDefaults()
    scheduleLogsOff()
    cleanLegacyStates()

    initializeDevice(true)
}

private void clearStaleNativeStateIfProbeDisabled() {
    // These keys are intentionally NOT in cleanLegacyStates(), because they
    // must survive a normal initialize when probing is on. But if the probe is
    // switched back off, cached values would keep overriding the estimate in
    // nativeOperatingState() forever, since nothing would ever refresh them.
    if (probeRunningState == true) {
        return
    }

    List<String> nativeKeys = [
        "nativeRunningState",
        "nativePiCoolingDemand",
        "nativeRunningMode",
        "nativeSeen",
        "nativeDiscoveryDone",
        // Obsolete names from 1.0.12 and earlier. Deliberately retained so an
        // upgrade from those versions purges them rather than leaving orphaned
        // keys behind. They are unused by the current implementation.
        "nativeOperatingAttrs",
        "nativeSeenAt"
    ]

    Boolean hadAny = nativeKeys.any { state[it] != null }

    nativeKeys.each { String key ->
        try {
            state.remove(key)
        } catch (Exception ignored) {
        }
    }

    if (hadAny) {
        logInfo("running-state probing is off; cleared cached native operating-state values")
    }
}

private void materializePreferenceDefaults() {
    // Write the documented defaults into settings so their values are real
    // rather than null on a device whose preferences have never been saved.
    if (logEnable == null) {
        device.updateSetting("logEnable", [value: "true", type: "bool"])
    }

    if (txtEnable == null) {
        device.updateSetting("txtEnable", [value: "true", type: "bool"])
    }

    if (refreshInterval == null) {
        device.updateSetting("refreshInterval", [value: "30", type: "enum"])
    }

    if (reverseSetpointBytes == null) {
        device.updateSetting("reverseSetpointBytes", [value: "false", type: "bool"])
    }

    if (setpointStep == null) {
        device.updateSetting("setpointStep", [value: "0.5", type: "enum"])
    }

    if (probeRunningState == null) {
        device.updateSetting("probeRunningState", [value: "false", type: "bool"])
    }

    if (createThermostatChild == null) {
        // Migrate from the 1.1.x-1.2.x name of this setting so an upgrade does
        // not silently delete an existing child by reverting to the default.
        Object legacy = settings?.containsKey("createHomeKitChild") ? settings["createHomeKitChild"] : null

        String migrated = (legacy != null) ? legacy.toString() : "false"
        device.updateSetting("createThermostatChild", [value: migrated, type: "bool"])

        if (legacy != null) {
            device.removeSetting("createHomeKitChild")
            logInfo("migrated preference createHomeKitChild=${migrated} to createThermostatChild")
        }
    }

    if (createModeSwitches == null) {
        device.updateSetting("createModeSwitches", [value: "false", type: "bool"])
    }
}

void initialize() {
    initializeDevice(false)
}

private void initializeDevice(Boolean forceMatterInitialization) {
    logDebug("initialize()")

    // Restore local setup and schedules even when network recovery must wait.
    // The last-attempt timestamp survives a hub reboot, but its jobs may not.
    materializePreferenceDefaults()
    clearStaleNativeStateIfProbeDisabled()

    // Hubitat's current Matter Map parser.
    if (getDataValue("newParse") != "true") {
        device.updateDataValue("newParse", "true")
    }

    manageThermostatChild()
    manageModeSwitches()

    publishSupportedFanSpeeds(
        state.fanModeSequence != null ? (state.fanModeSequence as Integer) : null
    )

    scheduleRefresh()
    scheduleNetworkStatusCheck()
    initializeMatter(forceMatterInitialization)
}

private void initializeMatter(Boolean force) {
    Long currentTime = now()
    Long lastAttempt = state.lastMatterInitializeAt as Long
    Long elapsed = (lastAttempt != null) ? currentTime - lastAttempt : null

    // Matter protocol errors can make the platform call initialize() again.
    // Repeated calls share one deadline, so a burst cannot create a request
    // storm or push the trailing attempt into the future indefinitely.
    // A backwards clock adjustment starts a fresh cooldown instead of waiting
    // until the old wall-clock timestamp is reached again.
    if (!force && elapsed != null && elapsed >= 0L && elapsed < MATTER_INITIALIZE_COOLDOWN_MS) {
        Long remaining = MATTER_INITIALIZE_COOLDOWN_MS - elapsed
        Integer delaySeconds = ((remaining + 999L).intdiv(1000L)) as Integer
        Long dueAt = lastAttempt + MATTER_INITIALIZE_COOLDOWN_MS
        if (state.matterInitializeDeferredUntil != dueAt) {
            logDebug("automatic Matter initialization deferred for ${delaySeconds}s")
        }
        state.matterInitializeDeferredUntil = dueAt
        runIn(delaySeconds, "retryMatterInitialization", [overwrite: true])
        return
    }

    unschedule("retryMatterInitialization")
    state.remove("matterInitializeDeferredUntil")
    // Record BEFORE sending: a rejected subscription/read must not escape the
    // cooldown. singleThreaded serializes subsequent platform callbacks.
    state.lastMatterInitializeAt = currentTime
    subscribeToAttributes()
    refresh()
}

void retryMatterInitialization() {
    // A one-shot trailing attempt, not a self-perpetuating retry loop.
    // A callback already queued before Configure/Save Preferences cancelled
    // it must not create a second recovery after that explicit initialization.
    if (state.matterInitializeDeferredUntil == null) {
        return
    }
    initializeMatter(false)
}

void configure() {
    logInfo("configure()")

    // Legacy-state cleanup runs on the explicit re-init paths, not on
    // initialize(): that fires on every hub reboot, and eight
    // deleteCurrentState calls for attributes gone since 1.0.2 are wasted
    // work there.
    cleanLegacyStates()

    // Discovery is reset ONLY here, never in initialize().
    //
    // Hubitat is reported to call initialize() when a device returns an error,
    // which is exactly what probing an unsupported attribute can provoke.
    // Resetting the one-shot flag from initialize() therefore created the loop
    // the flag exists to prevent: probe -> error -> initialize -> flag cleared
    // -> probe again. Configure is a deliberate user action and is never
    // triggered by a device error, so it is the safe place to re-probe.
    resetNativeDiscovery()

    initializeDevice(true)
}

private void resetNativeDiscovery() {
    if (probeRunningState != true) {
        return
    }

    // Clear prior confirmations as well as the flag. Otherwise a firmware
    // update that REMOVES support for an attribute would leave a stale
    // confirmation behind, and that now-unsupported attribute would be put
    // back into the subscription before fresh discovery could correct it.
    [
        "nativeDiscoveryDone",
        "nativeSeen",
        "nativeRunningState",
        "nativePiCoolingDemand",
        "nativeRunningMode"
    ].each { String key ->
        try {
            state.remove(key)
        } catch (Exception ignored) {
        }
    }

    logInfo("native running-state discovery reset; the next refresh will probe again")
}

private void scheduleRefresh() {
    unschedule("scheduledRefresh")

    Integer minutes
    try {
        minutes = ((refreshInterval ?: "30") as String).toInteger()
    } catch (Exception ignored) {
        minutes = 30
    }

    if (minutes <= 0) {
        logInfo("periodic refresh disabled; relying on Matter subscriptions only")
        return
    }

    logDebug("scheduling periodic refresh every ${minutes} minute(s)")
    runIn(minutes * 60, "scheduledRefresh", [overwrite: true])
}

void scheduledRefresh() {
    logDebug("scheduledRefresh()")

    // Reschedule FIRST. With refresh() first, any exception it ever throws
    // would kill the chain and silently remove the safety net until the next
    // initialize().
    scheduleRefresh()

    try {
        refresh()
    } catch (Exception e) {
        log.warn "${device.displayName}: periodic refresh failed: ${e.message}"
    }
}

private void scheduleNetworkStatusCheck() {
    unschedule("checkNetworkStatus")
    runIn(300, "checkNetworkStatus", [overwrite: true])
}

void checkNetworkStatus() {
    // Reschedule first, matching scheduledRefresh(): nothing below should be
    // able to silently kill this safety net.
    scheduleNetworkStatusCheck()

    Long lastMillis = state.lastReportAtMillis as Long
    if (lastMillis == null) {
        // No Matter message has ever been parsed yet; leave networkStatus
        // unpublished rather than guessing.
        return
    }

    Long ageMinutes = (now() - lastMillis).intdiv(60000)

    if (ageMinutes > networkStatusTimeoutMinutes()) {
        publishNetworkStatus("offline")
    }
}

private Integer networkStatusTimeoutMinutes() {
    Integer minutes
    try {
        minutes = ((refreshInterval ?: "30") as String).toInteger()
    } catch (Exception ignored) {
        minutes = 30
    }

    if (minutes <= 0) {
        // Periodic refresh is disabled, so the only liveness signal left is
        // the Matter subscription itself. subscribeToAttributes() sets a max
        // interval of 0xFFFF seconds (~18h12m), which a live subscription is
        // required to keep up with on its own even absent changes. 20h adds
        // headroom beyond that.
        return 20 * 60
    }

    // Tolerate ~2 missed refresh cycles before declaring offline, so one
    // dropped response does not cause a false trip.
    return Math.max(15, (minutes * 5).intdiv(2))
}

private void publishNetworkStatus(String value) {
    sendDescribedEvent("networkStatus", value, "${device.displayName} network status is ${value}")
}

void logsOff() {
    log.warn "${device.displayName}: debug logging disabled"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}


/* ---------------- Hubitat Thermostat / Switch commands ---------------- */

void on() {
    logDebug("on() -> Matter On/Off cluster command On")
    sendMatter(
        matter.invoke(
            matterEndpoint(),
            CLUSTER_ON_OFF,
            CMD_ON
        )
    )
    runIn(2, "refreshDynamic", [overwrite: true])
}

void off() {
    logDebug("off() -> Matter On/Off cluster command Off")
    sendMatter(
        matter.invoke(
            matterEndpoint(),
            CLUSTER_ON_OFF,
            CMD_OFF
        )
    )
    runIn(2, "refreshDynamic", [overwrite: true])
}


void setThermostatMode(String mode) {
    String requested = mode?.trim()?.toLowerCase()

    switch (requested) {
        case "off":
            // "Off" is real appliance power, not merely a cooling-mode change.
            off()
            break

        case "auto":
            // Demoted from warn: the quirk is documented in the header and
            // this fires on every legitimate use of a working feature.
            logInfo("setting Auto. Known Midea quirk: the AC enters Auto, but Matter may subsequently report SystemMode=Cool (3)")
            writeSystemMode(SYSTEM_MODE_AUTO)
            break

        case "cool":
            writeSystemMode(SYSTEM_MODE_COOL)
            break

        case "fan":
        case "fanonly":
        case "fan only":
            writeSystemMode(SYSTEM_MODE_FAN_ONLY)
            break

        case "dry":
            writeSystemMode(SYSTEM_MODE_DRY)
            break

        default:
            log.warn "${device.displayName}: unsupported AC mode '${mode}'. Supported: off, auto, cool, fan, dry"
            break
    }
}

void setCoolingSetpoint(rawDegrees) {
    // IMPORTANT: this parameter is deliberately untyped.
    //
    // The Hubitat device detail page and Rule Machine both pass NUMBER command
    // arguments as Strings. A parameter declared as BigDecimal therefore fails
    // Groovy method dispatch with MissingMethodException and the command dies
    // silently before any of the code below runs. Accept anything, then coerce.
    BigDecimal degrees = toBigDecimal(rawDegrees)

    if (degrees == null) {
        // Note: getClass() and .class are blocked by the Hubitat Groovy
        // sandbox, so derive a type hint with instanceof instead.
        log.warn "${device.displayName}: setCoolingSetpoint could not interpret '${rawDegrees}' " +
                 "(${describeType(rawDegrees)}) as a number"
        return
    }

    BigDecimal requestedC = hubitatToCelsius(degrees)
    BigDecimal targetC = requestedC

    BigDecimal minC = effectiveMinCoolSetpointC()
    BigDecimal maxC = effectiveMaxCoolSetpointC()

    if (minC != null && targetC < minC) {
        log.warn "${device.displayName}: requested cooling setpoint ${formatTemperatureForLog(requestedC)} " +
                 "is below the Midea minimum ${formatTemperatureForLog(minC)}; clamping to minimum"
        targetC = minC
    }

    if (maxC != null && targetC > maxC) {
        log.warn "${device.displayName}: requested cooling setpoint ${formatTemperatureForLog(requestedC)} " +
                 "is above the Midea maximum ${formatTemperatureForLog(maxC)}; clamping to maximum"
        targetC = maxC
    }

    // The AC stores setpoints at a coarser resolution than 0.01C. Snapping to
    // that step before writing means the value we send is the value that comes
    // back, so coolingSetpoint settles where the caller expects instead of
    // drifting to whatever the device rounded to. Without this, asking for
    // 72F (22.22C) silently becomes 71.6F (22.00C).
    BigDecimal preSnapC = targetC
    targetC = snapToDeviceStep(targetC)

    // Only report a snap the user could actually observe. With the "no
    // snapping" setting the adjustment is at most 0.005C, which vanishes at
    // display precision and produced the nonsense line
    // "requested 73.0F snapped to 73.0F".
    BigDecimal snapDelta = (targetC - preSnapC).abs()

    if (snapDelta > new BigDecimal("0.05")) {
        logInfo(
            "requested ${formatTemperatureForLog(preSnapC)} snapped to " +
            "${formatTemperatureForLog(targetC)}, the nearest value this AC supports " +
            "(step ${setpointStepC()}°C)"
        )
    }

    Integer raw = Math.round(targetC.doubleValue() * 100.0d) as Integer

    // Remember what we asked for, so the read-back can reveal the device's
    // real quantization rule rather than us assuming one.
    state.pendingSetpointRaw = raw
    state.pendingSetpointAt = now()

    String data = encodeSetpoint(raw)

    logDebug(
        "setCoolingSetpoint(${degrees}°${location.temperatureScale}) -> " +
        "${targetC.setScale(2, BigDecimal.ROUND_HALF_UP)}°C, raw=${raw}, matterHex=${data}"
    )

    List<Map<String, String>> writes = [
        matter.attributeWriteRequest(
            matterEndpoint(),
            CLUSTER_THERMOSTAT,
            ATTR_OCCUPIED_COOLING_SETPOINT,
            DataType.INT16,
            data
        )
    ]

    sendMatter(matter.writeAttributes(writes))
    runIn(2, "refreshDynamic", [overwrite: true])
}



/* ---------------- Hubitat FanControl commands ---------------- */

void setSpeed(String speed) {
    String requested = speed?.trim()?.toLowerCase()

    List<String> supported = supportedFanSpeedsForSequence(
        state.fanModeSequence != null ? (state.fanModeSequence as Integer) : null
    )

    if (!(requested in supported)) {
        log.warn "${device.displayName}: unsupported fan speed '${speed}'. Supported: ${supported}"
        return
    }

    Integer matterMode = hubitatSpeedToMatterFanMode(requested)
    if (matterMode == null) {
        log.warn "${device.displayName}: cannot map fan speed '${speed}' to Matter FanMode"
        return
    }

    if (device.currentValue("thermostatMode")?.toString() == "dry") {
        logInfo("fan speed requested while in Dry; the dehumidify cycle pins the fan " +
                "(observed: low) and may override this")
    }

    logDebug("setSpeed(${requested}) -> Matter FanMode ${matterMode}")
    writeFanMode(matterMode)
}

void cycleSpeed() {
    List<String> supported = supportedFanSpeedsForSequence(
        state.fanModeSequence != null ? (state.fanModeSequence as Integer) : null
    )

    // Use a deterministic order. Off is included so repeated cycling can stop the fan.
    List<String> order = ["off", "low", "medium", "high", "auto"].findAll { supported.contains(it) }

    if (!order) {
        log.warn "${device.displayName}: no supported fan speeds are available to cycle"
        return
    }

    String current = device.currentValue("speed")?.toString()
    Integer index = order.indexOf(current)
    String nextSpeed = (index < 0 || index >= order.size() - 1) ? order[0] : order[index + 1]

    logDebug("cycleSpeed(): ${current} -> ${nextSpeed}")
    setSpeed(nextSpeed)
}


/* ---------------- Refresh / subscriptions ---------------- */

void refresh() {
    logDebug("refresh()")

    // Legacy-state cleanup lives in initialize()/configure() rather than here.
    // Running deleteCurrentState on every poll is wasted work; if remnants of
    // the Generic Matter Thermostat linger, hit Configure once.

    Integer ep = matterEndpoint()

    List<Map<String, String>> paths = [
        // Authoritative appliance power state.
        matter.attributePath(ep, CLUSTER_ON_OFF, ATTR_ON_OFF),

        // Thermostat: all attributes verified present in this Midea's AttributeList.
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_LOCAL_TEMPERATURE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_ABS_MIN_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_ABS_MAX_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_OCCUPIED_COOLING_SETPOINT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_MIN_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_MAX_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_CONTROL_SEQUENCE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_SYSTEM_MODE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_FEATURE_MAP),

        // Fan Control: verified supported by this Midea endpoint.
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_FAN_MODE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_FAN_MODE_SEQUENCE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_PERCENT_SETTING),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_PERCENT_CURRENT)
    ]

    if (probeRunningState == true) {
        if (state.nativeDiscoveryDone != true) {
            // One-shot discovery sweep. Reading attributes a device does not
            // implement can draw an error response, and Hubitat is reported to
            // call initialize() on those, so this must not repeat forever.
            logDebug("probing optional running-state attributes (discovery sweep)")
            paths.addAll(nativeDiscoveryPaths(ep))
            state.nativeDiscoveryDone = true

            // Report the outcome once the replies have had time to land.
            runIn(10, "reportDiscoveryOutcome", [overwrite: true])
        } else {
            paths.addAll(nativeAttributePaths(ep))
        }
    }

    sendMatter(matter.readAttributes(paths))
}

void reportDiscoveryOutcome() {
    if (confirmedNativeAttributes()) {
        logInfo("native operating-state attributes confirmed: ${(state.nativeSeen as Map).keySet()}")
        return
    }

    log.warn "${device.displayName}: probed for optional running-state attributes and this " +
             "unit reported none of them, matching the tested Midea. thermostatOperatingState " +
             "will stay an estimate. Turn the 'Probe optional running-state attributes' " +
             "preference off; press Configure to probe again."
}

void refreshDynamic() {
    // Lightweight read-back used after a write. Static values such as the
    // setpoint limits, ControlSequenceOfOperation and FeatureMap do not change
    // in response to a command, so re-reading all 14 attributes every time a
    // rule nudges the setpoint is needless Matter traffic.
    logDebug("refreshDynamic()")

    Integer ep = matterEndpoint()

    List<Map<String, String>> paths = [
        matter.attributePath(ep, CLUSTER_ON_OFF, ATTR_ON_OFF),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_LOCAL_TEMPERATURE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_OCCUPIED_COOLING_SETPOINT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_SYSTEM_MODE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_FAN_MODE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_PERCENT_CURRENT)
    ]

    // Only re-read the optional attributes that this unit has actually been
    // seen to report. Asking for attributes a device does not implement risks
    // an error response, and Hubitat is reported to call initialize() on those.
    if (probeRunningState == true && confirmedNativeAttributes()) {
        paths.addAll(nativeAttributePaths(ep))
    }

    sendMatter(matter.readAttributes(paths))
}

private Boolean confirmedNativeAttributes() {
    Map seen = (state.nativeSeen instanceof Map) ? (state.nativeSeen as Map) : [:]
    return !seen.isEmpty()
}

private List<Map<String, String>> nativeAttributePaths(Integer ep) {
    // ONLY individually confirmed attributes. Returning all three as soon as
    // any one was found (the 1.0.12 behaviour) put unsupported attributes into
    // the subscription of a unit that implements just one of them, defeating
    // the whole reason this list is gated.
    Map seen = (state.nativeSeen instanceof Map) ? (state.nativeSeen as Map) : [:]

    List<Map<String, String>> paths = []

    if (seen.containsKey("piCoolingDemand")) {
        paths << matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_PI_COOLING_DEMAND)
    }

    if (seen.containsKey("runningMode")) {
        paths << matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_THERMOSTAT_RUNNING_MODE)
    }

    if (seen.containsKey("runningState")) {
        paths << matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_THERMOSTAT_RUNNING_STATE)
    }

    return paths
}

private List<Map<String, String>> nativeDiscoveryPaths(Integer ep) {
    // Discovery reads every candidate once. Used only by the full refresh, and
    // only until discovery has been attempted, so a unit that supports none of
    // them is not asked repeatedly for attributes it does not have.
    return [
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_PI_COOLING_DEMAND),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_THERMOSTAT_RUNNING_MODE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_THERMOSTAT_RUNNING_STATE)
    ]
}

private void subscribeToAttributes() {
    Integer ep = matterEndpoint()

    List<Map<String, String>> paths = [
        // Authoritative appliance power state.
        matter.attributePath(ep, CLUSTER_ON_OFF, ATTR_ON_OFF),

        // Dynamic thermostat values
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_LOCAL_TEMPERATURE),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_OCCUPIED_COOLING_SETPOINT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_MIN_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_MAX_COOL_SETPOINT_LIMIT),
        matter.attributePath(ep, CLUSTER_THERMOSTAT, ATTR_SYSTEM_MODE),

        // Dynamic fan values
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_FAN_MODE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_FAN_MODE_SEQUENCE),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_PERCENT_SETTING),
        matter.attributePath(ep, CLUSTER_FAN_CONTROL, ATTR_PERCENT_CURRENT)
    ]

    // Subscribe only to the optional attributes a read has PROVEN this unit
    // reports, one by one. Including unsupported attributes in the
    // subscribe request risks failing the whole subscription, which would cost
    // us live updates for everything, not just the optional extras. A stale
    // optional value is a far smaller problem, and freshness gating covers it.
    if (probeRunningState == true && confirmedNativeAttributes()) {
        logDebug("including confirmed native running-state attributes in the subscription")
        paths.addAll(nativeAttributePaths(ep))
    }

    logDebug("subscribing to Midea power + thermostat + Fan Control attributes")

    // min interval = 1 second, max interval = 0xFFFF
    sendMatter(matter.cleanSubscribe(1, 0xFFFF, paths))
}


/* ---------------- Matter parsing ---------------- */

def parse(String description) {
    // CONFIRMED DEAD on the tested firmware: with newParse=true every report
    // arrives via parse(Map) instead. Retained only as a fallback in case a
    // platform release or a different unit routes through the String form.
    // See state.parseVariant for what is actually being used.
    noteParseVariant("String")
    logDebug("parse(String): ${description}")

    Map msg = matter.parseDescriptionAsMap(description)
    if (msg) {
        processMatterMessage(msg)
    }
}

def parse(Map msg) {
    // newParse=true form:
    // [callbackType:Report, endpointInt:1, clusterInt:514, attrInt:0, value:5]
    // Kept as a defensive fallback. Check the parseVariant state value to see
    // whether this overload is ever actually reached on your firmware.
    noteParseVariant("Map")
    logDebug("parse(Map): ${msg}")

    if (msg) {
        processMatterMessage(msg)
    }
}

private void noteParseVariant(String variant) {
    // Diagnostic: records which parse() overload the platform is calling so a
    // future version can drop the dead one. Harmless to leave enabled.
    if (state.parseVariant != variant) {
        state.parseVariant = variant
        logInfo("Matter reports are arriving via parse(${variant})")
    }
}

private void processMatterMessage(Map msg) {
    // Ignore traffic from endpoints we did not subscribe. Today only the AC's
    // endpoint reports, but a root-node (ep 0) or second-endpoint report would
    // otherwise be mis-attributed to the appliance - an On/Off from another
    // endpoint would flip the switch attribute.
    Integer msgEp = (msg.endpointInt != null) ? safeMatterInt(msg.endpointInt) : safeHexToInt(msg.endpoint)

    if (msgEp != null && msgEp != matterEndpoint()) {
        logDebug("ignoring report from endpoint ${msgEp}: ${msg}")
        return
    }

    // Route by callback type first. Hubitat delivers write acknowledgements
    // and subscription bookkeeping through the same parse() entry point as
    // value reports. Feeding a WriteAttributes callback into the attribute
    // handlers produced a bogus "null/unparseable" debug line and, worse,
    // meant a REJECTED write was silently discarded.
    String callbackType = msg.callbackType?.toString()

    if (callbackType == "WriteAttributes") {
        handleWriteResponse(msg)
        return
    }

    if (callbackType == "Invoke") {
        handleInvokeResponse(msg)
        return
    }

    if (callbackType != null && callbackType != "Report") {
        logDebug("ignoring '${callbackType}' callback: ${msg}")
        return
    }

    Integer cluster = (msg.clusterInt != null) ?
        safeMatterInt(msg.clusterInt) :
        safeHexToInt(msg.cluster)

    Integer attrId = (msg.attrInt != null) ?
        safeMatterInt(msg.attrInt) :
        safeHexToInt(msg.attrId)

    if (cluster == null || attrId == null) {
        logDebug("ignoring Matter callback without cluster/attribute: ${msg}")
        return
    }

    // Staleness diagnostic: if this stops advancing, the subscription has
    // silently died and only the periodic refresh is keeping things current.
    state.lastReportAt = new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone)
    state.lastReportAtMillis = now()
    publishNetworkStatus("online")

    Object value = msg.value

    switch (cluster) {
        case CLUSTER_THERMOSTAT:
            handleThermostatAttribute(attrId, value, msg)
            break

        case CLUSTER_FAN_CONTROL:
            handleFanAttribute(attrId, value, msg)
            break

        case CLUSTER_ON_OFF:
            handleOnOffAttribute(attrId, value, msg)
            break

        default:
            logDebug("ignoring unhandled cluster 0x${String.format('%04X', cluster)}: ${msg}")
            break
    }
}


/* ---------------- On/Off reports ---------------- */

private void handleOnOffAttribute(Integer attrId, Object value, Map msg) {
    if (attrId != ATTR_ON_OFF) {
        logDebug("unhandled On/Off attribute: ${msg}")
        return
    }

    Integer raw = parseUnsigned8(value)

    if (raw == null) {
        logDebug("OnOff attribute was null/unparseable: ${value}")
        return
    }

    Boolean powered = (raw != 0)

    state.lastMatterOnOff = powered
    state.lastMatterOnOffAt = now()

    sendDescribedEvent(
        "switch",
        powered ? "on" : "off",
        "${device.displayName} is ${powered ? 'on' : 'off'}"
    )

    // A mode command issued while the unit was off is applied only now, on the
    // confirmed On report, never fired blindly alongside the power command.
    if (powered) {
        applyPendingModeAfterPowerOn()
    } else {
        // Powering off cancels any queued mode.
        state.remove("pendingModeAfterPowerOn")
        state.remove("pendingModeAfterPowerOnAt")
    }

    // Power state gates the reported mode, so republish it before the
    // operating-state estimate reads back the switch attribute.
    publishThermostatMode()

    // updateThermostatOperatingState() already short-circuits to "idle" when
    // the switch is off, so there is no need to special-case it here.
    updateThermostatOperatingState()
}


/* ---------------- Thermostat reports ---------------- */

private void handleInvokeResponse(Map msg) {
    // Command responses carry a Matter status code. 0 is SUCCESS; anything
    // else means the appliance refused the command. Previously these were
    // discarded wholesale, so a rejected On/Off left no trace at all. This is
    // the command-side counterpart of handleWriteResponse().
    Integer status = safeMatterInt(msg.status)

    Integer cluster = (msg.clusterInt != null) ? safeMatterInt(msg.clusterInt) : safeHexToInt(msg.cluster)
    Integer command = (msg.commandInt != null) ? safeMatterInt(msg.commandInt) : safeHexToInt(msg.command)

    String label = describeCommand(cluster, command)

    if (status == null) {
        logDebug("Invoke response without a status: ${msg}")
        return
    }

    if (status == 0) {
        logDebug("command accepted: ${label}")
        return
    }

    log.warn "${device.displayName}: command REJECTED - ${label} returned Matter status " +
             "${status} (0x${String.format('%02X', status)}). Response: ${msg}"

    state.lastCommandRejectedAt = new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone)
    state.lastCommandRejectedTarget = label

    // The appliance did not do what was asked, so the cached attribute values
    // are no longer trustworthy. Re-read rather than leave a stale switch state.
    runIn(2, "refreshDynamic", [overwrite: true])
}

private String describeCommand(Integer cluster, Integer command) {
    if (cluster == CLUSTER_ON_OFF) {
        if (command == CMD_OFF) return "On/Off cluster 0x0006 command Off"
        if (command == CMD_ON)  return "On/Off cluster 0x0006 command On"
    }

    String clusterHex = (cluster != null) ? String.format('%04X', cluster) : "????"
    String commandHex = (command != null) ? String.format('%02X', command) : "??"

    return "cluster 0x${clusterHex} command 0x${commandHex}"
}

private void handleWriteResponse(Map msg) {
    // Hubitat currently spells the key "sucess". Accept the corrected spelling
    // too, so this keeps working if the platform ever fixes the typo.
    Object flag = (msg.containsKey("sucess")) ? msg.sucess : msg.success

    Integer cluster = (msg.clusterInt != null) ? safeMatterInt(msg.clusterInt) : safeHexToInt(msg.cluster)
    Integer attrId  = (msg.attrInt != null) ? safeMatterInt(msg.attrInt) : safeHexToInt(msg.attrId)

    String target = "cluster 0x${cluster != null ? String.format('%04X', cluster) : '????'}" +
                    " attribute 0x${attrId != null ? String.format('%04X', attrId) : '????'}"

    Boolean ok = (flag == true) || (flag?.toString()?.toLowerCase() == "true")

    if (ok) {
        logDebug("write accepted for ${target}")
        return
    }

    // A rejected setpoint write must clear the pending entry, or the next
    // unrelated setpoint report would be misread as the device quantizing a
    // request that never took effect.
    if (cluster == CLUSTER_THERMOSTAT && attrId == ATTR_OCCUPIED_COOLING_SETPOINT) {
        state.remove("pendingSetpointRaw")
        state.remove("pendingSetpointAt")
    }

    // A rejected write is the single most useful failure signal this driver
    // can surface, so it is a warning rather than a debug line.
    log.warn "${device.displayName}: write REJECTED for ${target} (response: ${msg}). " +
             "The value may be out of range, the attribute read-only, or the mode incompatible."

    state.lastWriteRejectedAt = new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone)
    state.lastWriteRejectedTarget = target
}

private void handleThermostatAttribute(Integer attrId, Object value, Map msg) {
    switch (attrId) {
        case ATTR_LOCAL_TEMPERATURE:
            handleTemperature(value)
            break

        case ATTR_ABS_MIN_COOL_SETPOINT_LIMIT:
            handleCoolingLimit("absMin", value)
            break

        case ATTR_ABS_MAX_COOL_SETPOINT_LIMIT:
            handleCoolingLimit("absMax", value)
            break

        case ATTR_OCCUPIED_COOLING_SETPOINT:
            handleCoolingSetpoint(value)
            break

        case ATTR_MIN_COOL_SETPOINT_LIMIT:
            handleCoolingLimit("min", value)
            break

        case ATTR_MAX_COOL_SETPOINT_LIMIT:
            handleCoolingLimit("max", value)
            break

        case ATTR_CONTROL_SEQUENCE:
            handleControlSequence(value)
            break

        case ATTR_SYSTEM_MODE:
            handleSystemMode(value)
            break

        case ATTR_FEATURE_MAP:
            handleThermostatFeatureMap(value)
            break

        case ATTR_PI_COOLING_DEMAND:
            Integer demand = parseUnsigned8(value)
            if (demand != null) {
                noteNativeOperatingSupport("piCoolingDemand", "PICoolingDemand (0x0007)")
                state.nativePiCoolingDemand = demand
                updateThermostatOperatingState()
            }
            break

        case ATTR_THERMOSTAT_RUNNING_MODE:
            Integer runningMode = parseUnsigned8(value)
            if (runningMode != null) {
                noteNativeOperatingSupport("runningMode", "ThermostatRunningMode (0x001E)")
                state.nativeRunningMode = runningMode
                updateThermostatOperatingState()
            }
            break

        case ATTR_THERMOSTAT_RUNNING_STATE:
            Integer runningState = parseUnsigned16Bitmap(value)
            if (runningState != null) {
                noteNativeOperatingSupport("runningState", "ThermostatRunningState (0x0029)")
                state.nativeRunningState = runningState
                updateThermostatOperatingState()
            }
            break

        default:
            logDebug("unhandled thermostat attribute: ${msg}")
            break
    }
}


private void handleCoolingLimit(String kind, Object value) {
    Integer raw = parseSigned16(value)

    if (raw == null) {
        logDebug("cooling limit ${kind} was null/unparseable: ${value}")
        return
    }

    BigDecimal celsius = new BigDecimal(raw).divide(new BigDecimal("100"))

    switch (kind) {
        case "absMin":
            state.absMinCoolSetpointC = celsius.toString()
            break

        case "absMax":
            state.absMaxCoolSetpointC = celsius.toString()
            break

        case "min":
            state.minCoolSetpointC = celsius.toString()
            break

        case "max":
            state.maxCoolSetpointC = celsius.toString()
            break
    }

    updateCoolingRangeData()
}

private void handleControlSequence(Object value) {
    Integer sequence = parseUnsigned8(value)

    if (sequence == null) {
        return
    }

    state.controlSequence = sequence
    String name = controlSequenceName(sequence)

    device.updateDataValue(
        "matterControlSequence",
        "${sequence} - ${name}"
    )

    if (!(sequence in [0, 1])) {
        log.warn "${device.displayName}: unexpected thermostat ControlSequenceOfOperation=${sequence} (${name}); this driver intentionally exposes a cooling-only Hubitat interface"
    }
}

private void handleThermostatFeatureMap(Object value) {
    Integer featureMap = parseUnsigned32(value)

    if (featureMap == null) {
        return
    }

    state.thermostatFeatureMap = featureMap

    List<String> features = thermostatFeatureNames(featureMap)

    device.updateDataValue(
        "matterThermostatFeatures",
        features ? features.join(", ") : "none"
    )

    // The target Midea reported 0x00000002: Cooling only.
    if ((featureMap & 0x02) == 0) {
        log.warn "${device.displayName}: Thermostat FeatureMap does not advertise the Cooling feature"
    }
}

private void handleTemperature(Object value) {
    Integer raw = parseSigned16(value)

    if (raw == null) {
        logDebug("LocalTemperature was null/unparseable: ${value}")
        return
    }

    BigDecimal celsius = new BigDecimal(raw).divide(new BigDecimal("100"))
    BigDecimal display = celsiusToHubitat(celsius)
    BigDecimal rounded = roundTemperature(display)

    state.localTemperatureC = celsius.toString()

    sendDescribedEvent(
        "temperature",
        rounded,
        "${device.displayName} temperature is ${rounded}${temperatureUnit()}",
        temperatureUnit()
    )

    updateThermostatOperatingState()
}

private void handleCoolingSetpoint(Object value) {
    Integer raw = parseSigned16(value)

    if (raw == null) {
        logDebug("OccupiedCoolingSetpoint was null/unparseable: ${value}")
        return
    }

    // Compare against what we last asked for, with two guards added after
    // review:
    //   - Age gate: a pending entry is only meaningful for a few seconds. A
    //     stale one (e.g. left behind by a rejected write) must not turn an
    //     unrelated report - someone using the remote an hour later - into a
    //     spurious quantization warning.
    //   - Stale-echo detection: a read response already in flight when the
    //     write was sent (periodic refresh) can land first, carrying the OLD
    //     setpoint. That is not the device disagreeing with the request; the
    //     pending entry is kept and the real confirmation judged instead.
    Integer pending = (state.pendingSetpointRaw != null) ? (state.pendingSetpointRaw as Integer) : null

    if (pending != null) {
        Long queuedAt = (state.pendingSetpointAt != null) ? (state.pendingSetpointAt as Long) : 0L
        Boolean fresh = (now() - queuedAt) <= 10000L

        BigDecimal prevC = stateDecimal("coolingSetpointC")
        Integer prevRaw = (prevC != null) ?
            (Math.round(prevC.doubleValue() * 100.0d) as Integer) : null

        if (!fresh) {
            state.remove("pendingSetpointRaw")
            state.remove("pendingSetpointAt")
            logDebug("discarding stale pending setpoint ${pending}; report ${raw} judged on its own")
        } else if (raw == pending) {
            state.remove("pendingSetpointRaw")
            state.remove("pendingSetpointAt")
            state.lastQuantizationDelta = "exact match"
        } else if (prevRaw != null && raw == prevRaw) {
            // Old value echoed by an in-flight read; the write's own
            // confirmation is still coming. Keep waiting.
            logDebug("report ${raw} matches the pre-write setpoint; treating as a stale echo")
        } else {
            state.remove("pendingSetpointRaw")
            state.remove("pendingSetpointAt")
            state.lastQuantizationDelta = "asked ${new BigDecimal(pending).divide(new BigDecimal('100'))}C, stored ${new BigDecimal(raw).divide(new BigDecimal('100'))}C"

            String bound = coarsestStepConsistentWith(raw)

            log.warn "${device.displayName}: the AC stored " +
                     "${formatTemperatureForLog(new BigDecimal(raw).divide(new BigDecimal('100')))} " +
                     "after a request for " +
                     "${formatTemperatureForLog(new BigDecimal(pending).divide(new BigDecimal('100')))}. " +
                     "Its resolution is no coarser than ${bound}°C, but a single read-back " +
                     "cannot prove it is exactly that. Configured step is ${setpointStepC()}°C. " +
                     "To pin the real value down, set 'No snapping' and request a temperature " +
                     "that lands on an exact half degree Celsius."
        }
    }

    recordStepEvidence(raw)

    BigDecimal celsius = new BigDecimal(raw).divide(new BigDecimal("100"))
    BigDecimal display = celsiusToHubitat(celsius)
    BigDecimal rounded = roundTemperature(display)

    state.coolingSetpointC = celsius.toString()

    sendDescribedEvent(
        "coolingSetpoint",
        rounded,
        "${device.displayName} cooling setpoint is ${rounded}${temperatureUnit()}",
        temperatureUnit()
    )

    updateThermostatOperatingState()
}

private void handleSystemMode(Object value) {
    Integer mode = parseUnsigned8(value)

    if (mode == null) {
        logDebug("SystemMode was null/unparseable: ${value}")
        return
    }

    state.systemMode = mode

    // Always keep the raw Matter truth visible, even when the reported
    // thermostatMode is masked to "off" because the appliance is powered down.
    device.updateDataValue(
        "matterSystemMode",
        "${mode} - ${systemModeName(mode)}"
    )

    if (driverModeForSystemMode(mode) == null) {
        // Warned once per distinct value; an unmapped mode reports on every
        // subscription cycle and would otherwise flood the log. thermostatMode
        // deliberately keeps its last mapped value - inventing a name for a
        // mode this driver does not understand would be worse than lagging.
        List warned = (state.warnedSystemModes instanceof List) ? (state.warnedSystemModes as List) : []

        if (!(mode in warned)) {
            warned << mode
            state.warnedSystemModes = warned
            log.warn "${device.displayName}: Matter SystemMode=${mode} (${systemModeName(mode)}) " +
                     "is not mapped by this driver (warned once per value)"
        } else {
            logDebug("unmapped SystemMode=${mode} reported again")
        }
    }

    publishThermostatMode()
    updateThermostatOperatingState()
}

private String driverModeForSystemMode(Integer mode) {
    // Known Midea quirk: after Auto is commanded, this firmware may report
    // Cool=3 even while the physical unit and the Midea app remain in Auto.
    // Report the actual Matter value rather than inventing state.
    Map<Integer, String> map = [
        (SYSTEM_MODE_OFF)      : "off",
        (SYSTEM_MODE_AUTO)     : "auto",
        (SYSTEM_MODE_COOL)     : "cool",
        (SYSTEM_MODE_FAN_ONLY) : "fan",
        (SYSTEM_MODE_DRY)      : "dry"
    ]

    return (mode != null) ? map[mode] : null
}

private Boolean applianceIsPowered() {
    // Prefer the value taken straight from the last On/Off report over
    // device.currentValue("switch").
    //
    // currentValue() lags a just-sent event. handleOnOffAttribute() stores the
    // authoritative result, publishes the switch event, then calls into here
    // via publishThermostatMode() and updateThermostatOperatingState() - and
    // at that moment currentValue() can still return the PREVIOUS power state.
    // Observed in testing: after an Off report, thermostatMode was republished
    // as "cool" because the stale read still said "on", leaving switch=off
    // beside thermostatMode=cool for ~1.4 seconds until the next SystemMode
    // report corrected it. That is precisely the disagreement the masking in
    // publishThermostatMode() is meant to prevent.
    //
    // currentValue() remains the fallback for startup, before the first
    // 0x0006 report has arrived.
    if (state.lastMatterOnOff != null) {
        return (state.lastMatterOnOff as Boolean)
    }

    return (device.currentValue("switch")?.toString() != "off")
}

private void publishThermostatMode() {
    // Appliance power is authoritative over SystemMode. Some Midea firmware
    // keeps reporting SystemMode=Cool after the On/Off cluster has powered the
    // unit down, which would otherwise leave switch=off next to
    // thermostatMode=cool and mislead any rule reading the mode alone.
    Boolean powered = applianceIsPowered()

    String reported

    if (!powered) {
        reported = "off"
    } else {
        Integer mode = (state.systemMode != null) ? (state.systemMode as Integer) : null
        reported = driverModeForSystemMode(mode)
    }

    if (reported == null) {
        return
    }

    sendDescribedEvent(
        "thermostatMode",
        reported,
        "${device.displayName} AC mode is ${reported}"
    )
}

/* ---------------- Fan Control reports ---------------- */

private void handleFanAttribute(Integer attrId, Object value, Map msg) {
    switch (attrId) {
        case ATTR_FAN_MODE:
            Integer mode = parseUnsigned8(value)
            if (mode != null) {
                handleFanMode(mode)
            }
            break

        case ATTR_FAN_MODE_SEQUENCE:
            Integer sequence = parseUnsigned8(value)
            if (sequence != null) {
                state.fanModeSequence = sequence
                // Surface which fan ladder this particular unit advertises;
                // the tested Midea reported 2 (off/low/medium/high/auto).
                device.updateDataValue(
                    "matterFanModeSequence",
                    "${sequence} - ${fanModeSequenceName(sequence)}"
                )
                publishSupportedFanSpeeds(sequence)
            }
            break

        case ATTR_PERCENT_SETTING:
            state.fanPercentSetting = value?.toString()
            break

        case ATTR_PERCENT_CURRENT:
            Integer current = parseUnsigned8(value)
            if (current != null) {
                state.fanPercentCurrent = current
                updateThermostatOperatingState()
            }
            break

        default:
            logDebug("unhandled Fan Control attribute: ${msg}")
            break
    }
}


private void handleFanMode(Integer mode) {
    String speed = matterFanModeToHubitatSpeed(mode)

    if (speed == null) {
        log.warn "${device.displayName}: unrecognized Matter FanMode ${mode} (${fanModeName(mode)})"
        return
    }

    sendDescribedEvent(
        "speed",
        speed,
        "${device.displayName} fan speed is ${speed}"
    )
}


/* ---------------- Matter writes ---------------- */

private void writeSystemMode(Integer mode) {
    String data = String.format("%02X", mode & 0xFF)

    List<Map<String, String>> writes = [
        matter.attributeWriteRequest(
            matterEndpoint(),
            CLUSTER_THERMOSTAT,
            ATTR_SYSTEM_MODE,
            DataType.UINT8,
            data
        )
    ]

    sendMatter(matter.writeAttributes(writes))
    runIn(2, "refreshDynamic", [overwrite: true])
}

private void writeFanMode(Integer mode) {
    String data = String.format("%02X", mode & 0xFF)

    List<Map<String, String>> writes = [
        matter.attributeWriteRequest(
            matterEndpoint(),
            CLUSTER_FAN_CONTROL,
            ATTR_FAN_MODE,
            DataType.UINT8,
            data
        )
    ]

    sendMatter(matter.writeAttributes(writes))
    runIn(2, "refreshDynamic", [overwrite: true])
}

private void sendMatter(String cmd) {
    if (!cmd) {
        log.warn "${device.displayName}: attempted to send an empty Matter command"
        return
    }

    logDebug("Matter command: ${cmd}")

    try {
        sendHubCommand(new HubAction(cmd, Protocol.MATTER))
    } catch (Exception e) {
        // Never fail silently. A rejected HubAction was previously invisible.
        log.error "${device.displayName}: sendHubCommand failed for '${cmd}': ${e.message}"
    }
}


/* ---------------- Capability setup / cleanup ---------------- */

private void cleanLegacyStates() {
    // Remove Current States left behind by the Generic Matter Thermostat and
    // earlier versions of this custom driver. None of these belong to the
    // clean split-capability interface.
    [
        "humidity",
        "heatingSetpoint",
        "thermostatSetpoint",
        "thermostatFanMode",
        "supportedThermostatFanModes",
        "supportedThermostatModes",
        "thermostatSetpointMode",
        "scheduledSetpoint"
    ].each { String attributeName ->
        try {
            device.deleteCurrentState(attributeName)
        } catch (Exception ignored) {
            logDebug("could not remove stale state '${attributeName}'")
        }
    }

    // Remove obsolete internal state created by the experimental native
    // operating-state discovery versions.
    [
        "lastManualFanSpeed",
        "operatingSupportSignature",
        "supportsPICoolingDemand",
        "supportsRunningMode",
        "supportsRunningState",
        "thermostatRunningState",
        "thermostatRunningMode",
        "piCoolingDemand",
        "nativeOperatingStateUpdated",
        "nativeRunningModeUpdated",
        "piCoolingDemandUpdated",
        "modeTestTarget",
        "modeTestLabel",
        "modeTestStarted",
        "modeTestUntil",
        "modeTestResultLogged",
        "modeTestOriginalMode",
        "powerTestTargetOn",
        "powerTestStarted",
        "powerTestUntil",
        "powerTestOriginalSystemMode",
        // 1.0.1 stored these as raw BigDecimals, which do not JSON round-trip
        // cleanly. 1.0.2 stores strings; drop the old values so the next
        // report repopulates them in the new format.
        "localTemperatureC",
        "coolingSetpointC",
        // Re-baseline log change-detection on Configure, so the first report
        // after a driver update logs current values rather than staying silent.
        "loggedValues"
    ].each { String stateName ->
        try {
            state.remove(stateName)
        } catch (Exception ignored) {
        }
    }
}

private void publishSupportedFanSpeeds(Integer sequence) {
    List<String> speeds = supportedFanSpeedsForSequence(sequence)

    sendEvent(
        name: "supportedFanSpeeds",
        value: JsonOutput.toJson(speeds)
    )
}

private List<String> supportedFanSpeedsForSequence(Integer sequence) {
    switch (sequence) {
        case 0:
            return ["off", "low", "medium", "high"]

        case 1:
            return ["off", "low", "high"]

        case 2:
            return ["off", "low", "medium", "high", "auto"]

        case 3:
            return ["off", "low", "high", "auto"]

        case 4:
            return ["off", "on", "auto"]

        case 5:
            return ["off", "on"]

        default:
            // Target Midea unit was verified as sequence 2.
            return DEFAULT_FAN_SPEEDS
    }
}


/* ---------------- Thermostat operating-state estimate ---------------- */

private void noteNativeOperatingSupport(String key, String attributeName) {
    // Per-attribute bookkeeping. 1.0.12 kept a single flat list plus ONE shared
    // timestamp, which broke the safety property it claimed:
    //   - confirmedNativeAttributes() was true as soon as ANY attribute was
    //     seen, and nativeAttributePaths() then returned all three. A unit
    //     exposing only PICoolingDemand would end up with two unsupported
    //     attributes in its subscription, which is the exact failure the design
    //     was meant to avoid.
    //   - One shared timestamp meant a chatty attribute kept a silent one
    //     looking fresh. Since nativeOperatingState() prefers RunningState, a
    //     long-dead RunningState could stay authoritative because
    //     PICoolingDemand was still reporting.
    Map seen = (state.nativeSeen instanceof Map) ? (state.nativeSeen as Map) : [:]

    Boolean isNew = !seen.containsKey(key)

    // Timestamp per attribute, refreshed on every report.
    seen[key] = now()
    state.nativeSeen = seen

    if (!isNew) {
        return
    }

    log.warn "${device.displayName}: this unit reports ${attributeName}, which the " +
             "tested Midea did not. thermostatOperatingState can be real rather than " +
             "estimated here. Please report this along with your Model data value."

    // A newly discovered attribute is not in the current subscription, because
    // the subscription was built before it was known to exist. Rebuild it.
    // Coalesced so discovering all three in one refresh burst resubscribes once.
    logDebug("scheduling resubscription to include newly discovered ${attributeName}")
    runIn(5, "resubscribeAfterDiscovery", [overwrite: true])
}

void resubscribeAfterDiscovery() {
    logInfo("resubscribing to include newly discovered native operating-state attributes")
    subscribeToAttributes()
}

private Long nativeSeenAt(String key) {
    Map seen = (state.nativeSeen instanceof Map) ? (state.nativeSeen as Map) : [:]
    Object stamp = seen[key]
    return (stamp != null) ? (stamp as Long) : null
}

private Boolean nativeValueIsFresh(String key) {
    // Freshness is evaluated per attribute so a stale value can never ride on
    // another attribute's recency.
    Long stamp = nativeSeenAt(key)

    if (stamp == null) {
        return false
    }

    Integer minutes
    try {
        minutes = ((refreshInterval ?: "30") as String).toInteger()
    } catch (Exception ignored) {
        minutes = 30
    }

    // Two refresh cycles, with a floor so a disabled or very long poll
    // interval does not make the data trusted indefinitely.
    Long windowMs = Math.max(10L * 60L * 1000L, (minutes * 2L) * 60L * 1000L)

    return (now() - stamp) <= windowMs
}

private Integer parseUnsigned16Bitmap(Object value) {
    if (value == null) {
        return null
    }

    if (value instanceof Number) {
        return ((Number) value).intValue() & 0xFFFF
    }

    String hex = cleanHex(value)

    if (!hex) {
        return null
    }

    if (hex.length() > 4) {
        hex = hex.substring(hex.length() - 4)
    }

    try {
        return Integer.parseUnsignedInt(hex, 16)
    } catch (Exception ignored) {
        return null
    }
}

private String nativeOperatingState() {
    // Each source is checked for its own freshness before being trusted, and
    // they are ranked by how directly they describe the compressor.
    if (state.nativeRunningState != null && nativeValueIsFresh("runningState")) {
        // ThermostatRunningState 0x0029 is a bitmap: bit0 Heat, bit1 Cool, bit2 Fan.
        Integer bits = state.nativeRunningState as Integer

        if ((bits & 0x02) != 0) return "cooling"
        if ((bits & 0x04) != 0) return "fan only"
        return "idle"
    }

    // PICoolingDemand is a percentage of demanded cooling.
    if (state.nativePiCoolingDemand != null && nativeValueIsFresh("piCoolingDemand")) {
        return ((state.nativePiCoolingDemand as Integer) > 0) ? "cooling" : "idle"
    }

    // ThermostatRunningMode 0x001E is ranked last: per the Matter spec it is
    // chiefly meaningful while SystemMode is Auto, where it reports which mode
    // the thermostat has actually selected. It shares the SystemMode enum.
    if (state.nativeRunningMode != null && nativeValueIsFresh("runningMode")) {
        Integer running = state.nativeRunningMode as Integer

        if (running == SYSTEM_MODE_COOL)     return "cooling"
        if (running == SYSTEM_MODE_FAN_ONLY) return "fan only"
        if (running == SYSTEM_MODE_OFF)      return "idle"
    }

    return null
}

private void updateThermostatOperatingState() {
    // Matter On/Off cluster 0x0006 is authoritative for appliance power.
    if (!applianceIsPowered()) {
        sendDescribedEvent(
            "thermostatOperatingState",
            "idle",
            "${device.displayName} operating state is idle"
        )
        return
    }

    Integer mode = state.systemMode != null ? (state.systemMode as Integer) : null

    if (mode == null) {
        return
    }

    // If this firmware exposes a real running state, trust it over the estimate.
    String native_ = nativeOperatingState()

    if (native_ != null) {
        sendDescribedEvent(
            "thermostatOperatingState",
            native_,
            "${device.displayName} operating state is ${native_}"
        )
        return
    }

    String operatingState = "idle"

    if (mode == SYSTEM_MODE_OFF) {
        operatingState = "idle"
    } else if (mode == SYSTEM_MODE_FAN_ONLY) {
        // Only report "fan only" when the Midea itself is actually in the
        // Matter FanOnly system mode. A running fan while SystemMode=Cool
        // does not prove that the compressor is off.
        operatingState = "fan only"
    } else if (mode == SYSTEM_MODE_DRY) {
        // Do NOT reuse the Cool inference here. Midea's dehumidify algorithm
        // cycles the compressor on humidity, independently of the exposed
        // cooling setpoint, so "temperature > setpoint" says nothing about
        // whether the compressor is actually running. With no compressor
        // attribute available, claiming "cooling" would be inventing a state.
        // Hubitat's thermostatOperatingState enum has no "drying" value, so
        // report idle and let the thermostatMode attribute convey that the
        // unit is in Dry.
        operatingState = "idle"
    } else if (mode == SYSTEM_MODE_COOL) {
        BigDecimal tempC = state.localTemperatureC != null ?
            new BigDecimal(state.localTemperatureC.toString()) :
            null

        BigDecimal setpointC = state.coolingSetpointC != null ?
            new BigDecimal(state.coolingSetpointC.toString()) :
            null

        if (tempC != null && setpointC != null) {
            // This exact Midea Matter implementation does NOT expose
            // PICoolingDemand (0x0007), ThermostatRunningMode (0x001E), or
            // ThermostatRunningState (0x0029). Therefore Hubitat's
            // thermostatOperatingState can only be a best-effort estimate.
            //
            // In Cool/Dry mode, never infer "fan only" merely because the fan
            // is running. The fan can run while cooling is active, during
            // compressor delays, or after the setpoint has been satisfied.
            //
            // 0.20 °C avoids toggling the estimate on tiny sensor/setpoint jitter.
            operatingState = (tempC > setpointC + new BigDecimal("0.20")) ?
                "cooling" :
                "idle"
        } else {
            operatingState = "idle"
        }
    }

    sendDescribedEvent(
        "thermostatOperatingState",
        operatingState,
        "${device.displayName} operating state is ${operatingState}"
    )
}


/* ---------------- Mappings ---------------- */

private String controlSequenceName(Integer sequence) {
    Map<Integer, String> sequences = [
        0: "CoolingOnly",
        1: "CoolingWithReheat",
        2: "HeatingOnly",
        3: "HeatingWithReheat",
        4: "CoolingAndHeating",
        5: "CoolingAndHeatingWithReheat"
    ]

    return sequences[sequence] ?: "Unknown"
}

private List<String> thermostatFeatureNames(Integer map) {
    List<String> features = []

    if ((map & 0x01) != 0) features << "Heating"
    if ((map & 0x02) != 0) features << "Cooling"
    if ((map & 0x04) != 0) features << "Occupancy"
    if ((map & 0x08) != 0) features << "ScheduleConfiguration"
    if ((map & 0x10) != 0) features << "Setback"
    if ((map & 0x20) != 0) features << "AutoMode"
    if ((map & 0x40) != 0) features << "LocalTemperatureNotExposed"

    return features
}

private Integer hubitatSpeedToMatterFanMode(String speed) {
    Map<String, Integer> map = [
        "off"    : FAN_MODE_OFF,
        "low"    : FAN_MODE_LOW,
        "medium" : FAN_MODE_MEDIUM,
        "high"   : FAN_MODE_HIGH,
        "on"     : FAN_MODE_ON,
        "auto"   : FAN_MODE_AUTO
    ]

    return map[speed]
}

private String matterFanModeToHubitatSpeed(Integer mode) {
    Map<Integer, String> map = [
        (FAN_MODE_OFF)    : "off",
        (FAN_MODE_LOW)    : "low",
        (FAN_MODE_MEDIUM) : "medium",
        (FAN_MODE_HIGH)   : "high",
        (FAN_MODE_ON)     : "on",
        (FAN_MODE_AUTO)   : "auto",
        (FAN_MODE_SMART)  : "auto"
    ]

    return map[mode]
}

private String fanModeName(Integer mode) {
    Map<Integer, String> modes = [
        (FAN_MODE_OFF)    : "off",
        (FAN_MODE_LOW)    : "low",
        (FAN_MODE_MEDIUM) : "medium",
        (FAN_MODE_HIGH)   : "high",
        (FAN_MODE_ON)     : "on",
        (FAN_MODE_AUTO)   : "auto",
        (FAN_MODE_SMART)  : "smart"
    ]

    return modes[mode] ?: "unknown"
}

private String fanModeSequenceName(Integer sequence) {
    Map<Integer, String> sequences = [
        0: "off/low/medium/high",
        1: "off/low/high",
        2: "off/low/medium/high/auto",
        3: "off/low/high/auto",
        4: "off/on/auto",
        5: "off/on"
    ]

    return sequences[sequence] ?: "unknown"
}

private String systemModeName(Integer mode) {
    Map<Integer, String> modes = [
        (SYSTEM_MODE_OFF)      : "off",
        (SYSTEM_MODE_AUTO)     : "auto",
        (SYSTEM_MODE_COOL)     : "cool",
        (SYSTEM_MODE_HEAT)     : "heat",
        (SYSTEM_MODE_FAN_ONLY) : "fanOnly",
        (SYSTEM_MODE_DRY)      : "dry",
        (SYSTEM_MODE_SLEEP)    : "sleep"
    ]

    return modes[mode] ?: "unknown"
}




/* ---------------- Thermostat / setpoint helpers ---------------- */



private BigDecimal effectiveMinCoolSetpointC() {
    BigDecimal configured = stateDecimal("minCoolSetpointC")
    return configured != null ?
        configured :
        stateDecimal("absMinCoolSetpointC")
}

private BigDecimal effectiveMaxCoolSetpointC() {
    BigDecimal configured = stateDecimal("maxCoolSetpointC")
    return configured != null ?
        configured :
        stateDecimal("absMaxCoolSetpointC")
}

void diagnose() {
    // Deliberately log.warn throughout: warn is not gated by logEnable or
    // txtEnable, so this produces output even on a device whose preferences
    // have never been saved.
    log.warn "===== ${device.displayName}: Midea Matter AC diagnostics ====="
    log.warn "driver version: ${DRIVER_VERSION}"
    log.warn "settings: logEnable=${logEnable} (effective ${debugLoggingOn()}), " +
             "txtEnable=${txtEnable} (effective ${textLoggingOn()}), " +
             "refreshInterval=${refreshInterval}"
    log.warn "endpointId raw=${device.endpointId}, parsed=0x${String.format('%02X', matterEndpoint())}"
    log.warn "newParse data value: ${getDataValue('newParse')}"
    log.warn "parse variant seen: ${state.parseVariant ?: 'NONE - no Matter report has ever been parsed'}"
    log.warn "last report at: ${state.lastReportAt ?: 'NEVER'}"
    log.warn "Matter initialization: last attempt millis=${state.lastMatterInitializeAt ?: 'NEVER'}, " +
             "deferred until millis=${state.matterInitializeDeferredUntil ?: 'none'}"
    log.warn "current states: switch=${device.currentValue('switch')}, " +
             "thermostatMode=${device.currentValue('thermostatMode')}, " +
             "temperature=${device.currentValue('temperature')}, " +
             "coolingSetpoint=${device.currentValue('coolingSetpoint')}, " +
             "speed=${device.currentValue('speed')}, " +
             "operatingState=${device.currentValue('thermostatOperatingState')}"
    log.warn "setpoint limits (C): min=${state.minCoolSetpointC}, max=${state.maxCoolSetpointC}, " +
             "absMin=${state.absMinCoolSetpointC}, absMax=${state.absMaxCoolSetpointC}"
    log.warn "effective clamp (C): ${effectiveMinCoolSetpointC()} .. ${effectiveMaxCoolSetpointC()}"
    log.warn "hub temperature scale: ${location.temperatureScale}"
    log.warn "systemMode=${state.systemMode} (${systemModeName(state.systemMode as Integer)}), " +
             "fanModeSequence=${state.fanModeSequence}"
    log.warn "setpoint step preference: ${setpointStep} (effective ${setpointStepC()}C)"
    log.warn "last quantization result: ${state.lastQuantizationDelta ?: 'no setpoint written yet'}"
    log.warn "observed resolution bound: no coarser than ${state.observedStepBoundC ?: 'unknown'}°C"
    log.warn "last rejected write: ${state.lastWriteRejectedTarget ?: 'none'} " +
             "${state.lastWriteRejectedAt ?: ''}"
    log.warn "last rejected command: ${state.lastCommandRejectedTarget ?: 'none'} " +
             "${state.lastCommandRejectedAt ?: ''}"
    log.warn "thermostat child: preference=${createThermostatChild}, " +
             "device=${getThermostatChild() ? getThermostatChild().displayName : 'not created'}"
    log.warn "hub platform version: ${location.hub?.firmwareVersionString ?: 'unknown'}"
    log.warn "operating-state source: ${nativeOperatingState() != null ? 'NATIVE (device reports it)' : 'ESTIMATED from temperature vs setpoint'}"
    log.warn "optional running-state attributes seen: ${(state.nativeSeen instanceof Map) ? (state.nativeSeen as Map).keySet() : 'none'}"
    log.warn "  discovery attempted: ${state.nativeDiscoveryDone == true}"
    ["runningState", "piCoolingDemand", "runningMode"].each { String key ->
        Long stamp = nativeSeenAt(key)
        if (stamp != null) {
            log.warn "  ${key}: fresh=${nativeValueIsFresh(key)} last seen " +
                     "${new Date(stamp).format('yyyy-MM-dd HH:mm:ss', location.timeZone)}"
        }
    }
    log.warn "  (tested Midea exposes no PICoolingDemand 0x0007, ThermostatRunningMode 0x001E,"
    log.warn "   or ThermostatRunningState 0x0029, so 'idle' while running is expected. Enable"
    log.warn "   the 'Probe optional running-state attributes' preference to test your unit.)"

    // Prove the outbound path works and show exactly what would be written.
    BigDecimal probe = effectiveMinCoolSetpointC()
    if (probe != null) {
        Integer raw = Math.round(probe.doubleValue() * 100.0d) as Integer
        String bigEndian = String.format('%04X', raw & 0xFFFF)
        String swapped = reverseHexBytes(bigEndian)
        log.warn "setpoint encoding for ${probe}C (raw=${raw}): " +
                 "big-endian=${bigEndian}, byte-swapped=${swapped}, " +
                 "reverseSetpointBytes=${reverseSetpointBytes} -> sending ${encodeSetpoint(raw)}"
        log.warn "Hubitat swaps 2-byte writes itself, so the value on the wire should " +
                 "decode back to ${raw}. If the AC ignores setpoint writes, compare the " +
                 "'he wattrs' line in the debug log against this."
    } else {
        log.warn "no setpoint limits known yet; the device has not reported them"
    }

    log.warn "issuing a full refresh now; watch for inbound parse() lines"
    refresh()
    log.warn "===== end diagnostics ====="
}


private String encodeSetpoint(Integer raw) {
    // BYTE ORDER, THE IMPORTANT BIT
    //
    // Versions up to 1.0.4 reversed the bytes here, on the assumption that the
    // payload had to be little-endian to match Matter TLV. That is wrong:
    // Hubitat's matter.attributeWriteRequest() performs the conversion itself.
    // A community log shows an input of "4000" emitted on the wire as
    // ...0040, i.e. the platform reverses what you hand it.
    //
    // Reversing here therefore reversed it twice and the value went out
    // byte-swapped. It went unnoticed because SystemMode and FanMode are
    // single-byte writes where a swap is a no-op, so only the 2-byte setpoint
    // was corrupted. 21.00C (2100 = 0x0834) reached the device as 0x3408 =
    // 13320 = 133.20C, far outside the advertised 16-30C, so the AC silently
    // rejected every write.
    //
    // Pass big-endian and let the platform swap.
    //
    // CONFIRMED DIRECTLY on this hardware, not merely inferred: a request for
    // 22.22C logged matterHex=08AE and went out as data "01AE08" - type tag 01
    // (signed 2-byte) followed by little-endian AE08 = 2222. The write returned
    // sucess:true and the device reported the new setpoint back. Verified again
    // at 22.50C -> 08CA -> "01CA08" -> stored 2250 exactly.
    //
    // The preference below is retained only as an escape hatch for firmware or
    // a future platform release that behaves differently. It should stay OFF.
    String bigEndian = String.format("%04X", raw & 0xFFFF)

    return (reverseSetpointBytes == true) ? reverseHexBytes(bigEndian) : bigEndian
}

private String coarsestStepConsistentWith(Integer storedRaw) {
    // storedRaw is hundredths of a degree C.
    //
    // A stored value only ever proves an UPPER BOUND on the step: 2200 is
    // divisible by 100, 50, 10 and 1, so it is consistent with 1.0C and with
    // every finer resolution. Only a value that is NOT a whole degree, such as
    // 2250, rules 1.0C out.
    //
    // Versions up to 1.0.8 wrongly treated a whole-degree read-back as proof
    // of 1.0C resolution, and the header claimed 1.0C was "verified" on the
    // strength of two observations that never distinguished it from 0.5C.
    if (storedRaw == null) {
        return "1.0"
    }

    Integer magnitude = Math.abs(storedRaw)

    if ((magnitude % 100) == 0) return "1.0"
    if ((magnitude % 50) == 0)  return "0.5"
    if ((magnitude % 10) == 0)  return "0.1"

    return "0.01"
}

private void recordStepEvidence(Integer storedRaw) {
    // Accumulate the tightest bound seen so far across every read-back, rather
    // than drawing a conclusion from whichever write happened most recently.
    String bound = coarsestStepConsistentWith(storedRaw)

    BigDecimal candidate = new BigDecimal(bound)
    BigDecimal known = (state.observedStepBoundC != null) ?
        new BigDecimal(state.observedStepBoundC.toString()) : null

    if (known == null || candidate < known) {
        state.observedStepBoundC = bound
        logInfo("setpoint resolution is no coarser than ${bound}°C (observed a stored value of ${storedRaw})")
    }
}

private BigDecimal setpointStepC() {
    // Verified on the tested Midea as 0.5C: a request of 22.50C was stored
    // exactly, which rules out 1.0C, while 22.22C -> 22.00C rules out 0.25C
    // and finer. Exposed as a preference because other Midea firmware may
    // differ, and because resolution can only be established by testing a
    // value that discriminates between the candidate steps.
    try {
        return new BigDecimal((setpointStep ?: "0.5") as String)
    } catch (Exception ignored) {
        return new BigDecimal("0.5")
    }
}

private BigDecimal snapToDeviceStep(BigDecimal celsius) {
    BigDecimal step = setpointStepC()

    if (step == null || step.compareTo(BigDecimal.ZERO) <= 0) {
        return celsius
    }

    // Round to nearest multiple of the step.
    BigDecimal multiples = celsius.divide(step, 0, BigDecimal.ROUND_HALF_UP)
    BigDecimal snapped = multiples.multiply(step)

    // Never let snapping push the value outside the device's own limits.
    BigDecimal minC = effectiveMinCoolSetpointC()
    BigDecimal maxC = effectiveMaxCoolSetpointC()

    if (minC != null && snapped < minC) {
        snapped = minC
    }

    if (maxC != null && snapped > maxC) {
        snapped = maxC
    }

    return snapped
}

private String describeType(Object value) {
    // The Hubitat sandbox rejects getClass() and .class, so report the few
    // types a command argument can realistically arrive as.
    if (value == null)                return "null"
    if (value instanceof BigDecimal)  return "BigDecimal"
    if (value instanceof Integer)     return "Integer"
    if (value instanceof Long)        return "Long"
    if (value instanceof Double)      return "Double"
    if (value instanceof Float)       return "Float"
    if (value instanceof Number)      return "Number"
    if (value instanceof CharSequence) return "String"
    if (value instanceof Boolean)     return "Boolean"
    if (value instanceof Map)         return "Map"
    if (value instanceof List)        return "List"
    return "other"
}

private BigDecimal toBigDecimal(Object value) {
    if (value == null) {
        return null
    }

    if (value instanceof BigDecimal) {
        return (BigDecimal) value
    }

    if (value instanceof Number) {
        return new BigDecimal(value.toString())
    }

    try {
        return new BigDecimal(value.toString().trim())
    } catch (Exception ignored) {
        return null
    }
}

private BigDecimal stateDecimal(String key) {
    Object value = state[key]

    if (value == null) {
        return null
    }

    try {
        return new BigDecimal(value.toString())
    } catch (Exception ignored) {
        return null
    }
}

private void updateCoolingRangeData() {
    BigDecimal minC = effectiveMinCoolSetpointC()
    BigDecimal maxC = effectiveMaxCoolSetpointC()

    if (minC == null || maxC == null) {
        return
    }

    BigDecimal minDisplay = roundTemperature(celsiusToHubitat(minC))
    BigDecimal maxDisplay = roundTemperature(celsiusToHubitat(maxC))

    String range = "${minDisplay}–${maxDisplay} ${temperatureUnit()}"

    device.updateDataValue("coolingSetpointRange", range)

    // Four limit attributes arrive per refresh and each one landed here, so
    // this line appeared four times per poll. Only log an actual change.
    if (state.lastLoggedRange != range) {
        state.lastLoggedRange = range
        logDebug(
            "effective cooling setpoint range: " +
            "${minDisplay}–${maxDisplay}${temperatureUnit()} " +
            "(${minC}–${maxC}°C)"
        )
    }
}

private String formatTemperatureForLog(BigDecimal celsius) {
    BigDecimal display = roundTemperature(celsiusToHubitat(celsius))
    return "${display}${temperatureUnit()}"
}


/* ---------------- General helpers ---------------- */


private Integer matterEndpoint() {
    Object raw = device.endpointId

    if (raw instanceof Number) {
        return (raw as Number).intValue()
    }

    String value = raw?.toString()?.trim()

    if (!value) {
        log.warn "${device.displayName}: no endpointId found; defaulting to endpoint 0x01"
        return 0x01
    }

    value = value.replaceFirst(/^0[xX]/, "")

    try {
        return Integer.parseUnsignedInt(value, 16)
    } catch (Exception ignored) {
        log.warn "${device.displayName}: unable to parse endpointId '${raw}', defaulting to 0x01"
        return 0x01
    }
}

private Integer safeMatterInt(Object raw) {
    if (raw == null) {
        return null
    }

    if (raw instanceof Number) {
        return ((Number) raw).intValue()
    }

    try {
        return Integer.parseInt(raw.toString(), 10)
    } catch (Exception ignored) {
        return null
    }
}

private Integer safeHexToInt(Object raw) {
    if (raw == null) {
        return null
    }

    if (raw instanceof Number) {
        return ((Number) raw).intValue()
    }

    String value = raw.toString().trim().replaceFirst(/^0[xX]/, "")

    if (!value) {
        return null
    }

    try {
        return Integer.parseUnsignedInt(value, 16)
    } catch (Exception ignored) {
        return null
    }
}

private Integer parseUnsigned8(Object value) {
    if (value == null) {
        return null
    }

    if (value instanceof Boolean) {
        return value ? 1 : 0
    }

    if (value instanceof Number) {
        return ((Number) value).intValue() & 0xFF
    }

    String hex = cleanHex(value)

    if (!hex) {
        return null
    }

    if (hex.length() > 2) {
        hex = hex.substring(hex.length() - 2)
    }

    try {
        return Integer.parseUnsignedInt(hex, 16)
    } catch (Exception ignored) {
        return null
    }
}

private Integer parseUnsigned32(Object value) {
    if (value == null) {
        return null
    }

    if (value instanceof Number) {
        return ((Number) value).intValue()
    }

    String hex = cleanHex(value)

    if (!hex) {
        return null
    }

    if (hex.length() > 8) {
        hex = hex.substring(hex.length() - 8)
    }

    try {
        Long parsed = Long.parseUnsignedLong(hex, 16)
        return parsed.intValue()
    } catch (Exception ignored) {
        return null
    }
}

private Integer parseSigned16(Object value) {
    if (value == null) {
        return null
    }

    // newParse=true normally supplies decoded numeric values.
    if (value instanceof Number) {
        Integer number = ((Number) value).intValue()

        if (number > 32767 && number <= 65535) {
            return number - 65536
        }

        return number
    }

    String hex = cleanHex(value)

    if (!hex) {
        return null
    }

    if (hex.length() > 4) {
        hex = hex.substring(hex.length() - 4)
    }

    while (hex.length() < 4) {
        hex = "0" + hex
    }

    try {
        Integer unsigned = Integer.parseUnsignedInt(hex, 16)
        return (unsigned & 0x8000) ?
            unsigned - 0x10000 :
            unsigned
    } catch (Exception ignored) {
        return null
    }
}

private String reverseHexBytes(String hex) {
    if (!hex || (hex.length() % 2) != 0) {
        return hex
    }

    List<String> bytes = []

    for (Integer index = 0; index < hex.length(); index += 2) {
        bytes.add(hex.substring(index, index + 2))
    }

    return bytes.reverse().join("")
}

private String cleanHex(Object value) {
    if (value == null) {
        return null
    }

    String hex = value.toString()
                      .trim()
                      .replace("0x", "")
                      .replace("0X", "")
                      .replaceAll(/[^0-9A-Fa-f]/, "")

    return hex ?: null
}

private BigDecimal hubitatToCelsius(BigDecimal value) {
    if (location.temperatureScale == "F") {
        return value.subtract(new BigDecimal("32"))
                    .multiply(new BigDecimal("5"))
                    .divide(
                        new BigDecimal("9"),
                        4,
                        BigDecimal.ROUND_HALF_UP
                    )
    }

    return value
}

private BigDecimal celsiusToHubitat(BigDecimal value) {
    if (location.temperatureScale == "F") {
        return value.multiply(new BigDecimal("9"))
                    .divide(
                        new BigDecimal("5"),
                        4,
                        BigDecimal.ROUND_HALF_UP
                    )
                    .add(new BigDecimal("32"))
    }

    return value
}

private BigDecimal roundTemperature(BigDecimal value) {
    return value.setScale(1, BigDecimal.ROUND_HALF_UP)
}

private String temperatureUnit() {
    return "°${location.temperatureScale}"
}

private void sendDescribedEvent(String name, Object value, String description, String unit = null) {
    // descriptionText is always attached so the Events page stays readable,
    // but Hubitat does NOT echo it to the log by itself. Emit the log line
    // explicitly, otherwise the "description text logging" preference has no
    // observable effect at all.
    Map event = [
        name: name,
        value: value,
        descriptionText: description
    ]

    if (unit != null) {
        event.unit = unit
    }

    // Change detection uses a value the DRIVER tracks, not device.currentValue().
    //
    // currentValue() does not reflect an event immediately. During a report
    // burst (a refresh delivers ~14 attributes in tens of milliseconds) two
    // handlers can publish the same attribute back to back and both still see
    // the stale prior value, producing duplicate log lines. That was observed
    // as "AC mode is cool" logged twice 47ms apart, once from the SystemMode
    // report and once from publishThermostatMode() reacting to the following
    // On/Off report. Reading before or after sendEvent does not help; the
    // platform value simply lags. A driver-owned map is deterministic.
    Map logged = (state.loggedValues instanceof Map) ? (state.loggedValues as Map) : [:]

    String newValue = value?.toString()
    String previous = logged[name]?.toString()

    sendEvent(event)

    if (textLoggingOn() && previous != newValue) {
        log.info description
    }

    logged[name] = newValue
    state.loggedValues = logged

    // Mirror to the optional thermostat child. Coalesced, because a full refresh
    // publishes several of these within milliseconds and the child only needs
    // the settled result.
    if (name in MIRRORED_ATTRIBUTES && getThermostatChild() != null) {
        runIn(1, "syncThermostatChild", [overwrite: true])
    }

    // Mode switches track thermostatMode, and power state gates them: a
    // powered-off unit is in no mode, so both switches read off.
    if (name in ["thermostatMode", "switch"] && createModeSwitches == true) {
        runIn(1, "syncModeSwitches", [overwrite: true])
    }
}

/* ---------------- Optional Dry / Fan Only mode switches ---------------- */

private String modeSwitchDni(String mode) {
    return "midea-mode-${device.id}-${mode}"
}

private void manageModeSwitches() {
    MODE_SWITCHES.each { String mode, String label ->
        def child = getChildDevice(modeSwitchDni(mode))

        if (createModeSwitches == true) {
            if (child == null) {
                try {
                    // "hubitat" namespace: the platform's own component driver,
                    // present on every hub, so this feature needs no extra file.
                    addChildDevice(
                        "hubitat",
                        "Generic Component Switch",
                        modeSwitchDni(mode),
                        [
                            name : "Generic Component Switch",
                            label: "${device.displayName} ${label}",
                            isComponent: false
                        ]
                    )

                    logInfo("created '${label}' switch")
                } catch (Exception e) {
                    log.error "${device.displayName}: could not create the '${label}' " +
                              "switch: ${e.message}"
                }
            }
        } else if (child != null) {
            logInfo("removing the '${label}' switch")

            try {
                deleteChildDevice(modeSwitchDni(mode))
            } catch (Exception e) {
                log.warn "${device.displayName}: could not delete the '${label}' switch: ${e.message}"
            }
        }
    }

    if (createModeSwitches == true) {
        runIn(2, "syncModeSwitches", [overwrite: true])
    }
}

void syncModeSwitches() {
    // A switch is on only when the appliance is powered AND in that mode, so
    // exactly one (or neither) is ever on.
    Boolean powered = applianceIsPowered()
    String mode = device.currentValue("thermostatMode")?.toString()

    MODE_SWITCHES.each { String m, String label ->
        def child = getChildDevice(modeSwitchDni(m))

        if (child == null) {
            return
        }

        String value = (powered && mode == m) ? "on" : "off"

        child.parse([[
            name: "switch",
            value: value,
            descriptionText: "${child.displayName} is ${value}"
        ]])
    }
}

private String modeForSwitchChild(childDevice) {
    String dni = childDevice?.deviceNetworkId
    return MODE_SWITCHES.keySet().find { String m -> dni == modeSwitchDni(m) }
}

void componentOn(childDevice) {
    // Route by child identity: the mode switches own these, but be defensive
    // about the built-in thermostat child too, in case a platform release
    // routes its off()/on() through componentOff/componentOn instead of
    // setThermostatMode.
    if (childDevice?.deviceNetworkId == thermostatChildDni()) {
        on()
        return
    }

    if (childDevice == null) {
        // Observed once in testing: a componentOn with a NULL argument, 78ms
        // after the parent sent a Matter On invoke, alongside a legitimate call
        // from the Dry switch that worked normally. Per Hubitat's canonical
        // component pattern a child always passes this.device, which cannot be
        // null, so the caller is outside the documented pattern. Harmless (the
        // requested action had already been taken), but logged so a recurrence
        // can be correlated with whatever UI or app action preceded it.
        log.warn "${device.displayName}: componentOn called with a null child argument; " +
                 "ignoring. If this recurs, note what was tapped or which app acted " +
                 "immediately before."
        return
    }

    String mode = modeForSwitchChild(childDevice)

    if (mode == null) {
        log.warn "${device.displayName}: componentOn from unrecognized child " +
                 "'${childDevice.displayName}' (dni=${childDevice.deviceNetworkId})"
        return
    }

    logDebug("mode switch requested '${mode}'")

    // Same sequenced path as the thermostat child: power on first if needed,
    // and apply the mode only on the confirmed On report. The previous version
    // fired on() and the SystemMode write back-to-back, racing two
    // asynchronous Matter commands whose interleaving was never tested.
    setModeFromChild(mode)
}

void componentOff(childDevice) {
    if (childDevice?.deviceNetworkId == thermostatChildDni()) {
        // A thermostat's off is a mode, which on this appliance means power off.
        setThermostatMode("off")
        return
    }

    if (childDevice == null) {
        log.warn "${device.displayName}: componentOff called with a null child argument; " +
                 "ignoring. See the matching note in componentOn."
        return
    }

    String mode = modeForSwitchChild(childDevice)

    if (mode == null) {
        log.warn "${device.displayName}: componentOff from unrecognized child " +
                 "'${childDevice.displayName}' (dni=${childDevice.deviceNetworkId})"
        return
    }

    if (device.currentValue("thermostatMode")?.toString() == mode) {
        // Off means "leave this mode", and Cool is the sensible place to land
        // on a cooling appliance - NOT power-off, which the parent switch and
        // any thermostat-shaped consumer already provide.
        logDebug("mode switch '${mode}' off -> returning to cool")
        setThermostatMode("cool")
    } else {
        // Already not in that mode; just re-sync the switch state.
        runIn(1, "syncModeSwitches", [overwrite: true])
    }
}


/* ---------------- Optional thermostat child device ---------------- */

private String thermostatChildDni() {
    // "hk" is historical (the feature began as a HomeKit shim). Kept so that
    // children created by 1.1.x-1.2.x are found rather than orphaned and
    // recreated on upgrade. The DNI is an internal identifier; nothing else
    // depends on its spelling.
    return "midea-hk-${device.id}"
}

private def getThermostatChild() {
    return getChildDevice(thermostatChildDni())
}

private void manageThermostatChild() {
    def child = getThermostatChild()

    if (createThermostatChild == true) {
        if (child == null) {
            addThermostatChild()
        } else {
            migrateLegacyThermostatChild(child)
            syncThermostatChild()
        }
        return
    }

    if (child != null) {
        logInfo("removing the thermostat child device")

        try {
            deleteChildDevice(thermostatChildDni())
        } catch (Exception e) {
            log.warn "${device.displayName}: could not delete the child device: ${e.message}"
        }
    }
}

private void addThermostatChild() {
    // NOTE: deliberately not named createThermostatChild(), which is the name of
    // the preference. A method and a setting sharing a name invites Groovy
    // property-vs-method ambiguity.
    try {
        // "hubitat" namespace: the platform's own Generic Component Thermostat,
        // present on every hub. Nothing extra to install - the entire feature
        // lives in this one file.
        addChildDevice(
            "hubitat",
            "Generic Component Thermostat",
            thermostatChildDni(),
            [
                name : "Generic Component Thermostat",
                label: "${device.displayName} Thermostat",
                isComponent: false
            ]
        )

        logInfo("created thermostat child device")
        runIn(2, "syncThermostatChild", [overwrite: true])
    } catch (Exception e) {
        log.error "${device.displayName}: could not create the thermostat child device: ${e.message}"
    }
}

private void migrateLegacyThermostatChild(child) {
    // 1.1.x-1.3.x created the child from a separate custom driver
    // ("Midea Matter AC HomeKit Thermostat" / "Midea Matter AC Thermostat
    // Child"). 1.4.0 uses the platform's built-in Generic Component Thermostat
    // so no second file is needed. Recreate a legacy-typed child on the
    // built-in driver. Recreation produces a NEW device: any app that had
    // selected the old child must have the new one re-selected (also stated in
    // the log line below).
    String typeName = null

    try {
        typeName = child?.typeName?.toString()
    } catch (Exception ignored) {
        // Cannot determine the type; leave the child alone. It keeps working
        // as long as the old custom driver remains installed.
        return
    }

    if (typeName == null || typeName == "Generic Component Thermostat") {
        return
    }

    logInfo("recreating thermostat child on the built-in Generic Component Thermostat " +
            "driver (was '${typeName}'). The old custom child driver can be removed " +
            "from Drivers Code. Re-select the new child in any app that used the old one.")

    try {
        deleteChildDevice(thermostatChildDni())
    } catch (Exception e) {
        log.warn "${device.displayName}: could not delete the legacy child: ${e.message}"
        return
    }

    addThermostatChild()
}

void syncThermostatChild() {
    def child = getThermostatChild()

    if (child == null) {
        return
    }

    String childMode = childThermostatModeFor(device.currentValue("thermostatMode")?.toString())
    String setpoint = device.currentValue("coolingSetpoint")?.toString()
    String temperature = device.currentValue("temperature")?.toString()

    List<Map> events = []

    if (temperature != null) {
        events << [name: "temperature", value: temperature, unit: temperatureUnit(),
                   descriptionText: "temperature is ${temperature}${temperatureUnit()}"]
    }

    if (setpoint != null) {
        events << [name: "coolingSetpoint", value: setpoint, unit: temperatureUnit(),
                   descriptionText: "cooling setpoint is ${setpoint}${temperatureUnit()}"]

        // thermostatSetpoint is the "active" setpoint. This unit only cools, so
        // it always tracks the cooling setpoint.
        events << [name: "thermostatSetpoint", value: setpoint, unit: temperatureUnit(),
                   descriptionText: "thermostat setpoint is ${setpoint}${temperatureUnit()}"]

        // The Thermostat capability requires heatingSetpoint to exist, and some
        // consumers error without it. This appliance cannot heat, so publish
        // the minimum supported temperature as an inert placeholder. Writes to
        // it are declined by the child.
        BigDecimal minC = effectiveMinCoolSetpointC()
        if (minC != null) {
            events << [name: "heatingSetpoint",
                       value: roundTemperature(celsiusToHubitat(minC)),
                       unit: temperatureUnit(),
                       descriptionText: "heating setpoint placeholder (cooling-only appliance)"]
        }
    }

    if (childMode != null) {
        events << [name: "thermostatMode", value: childMode,
                   descriptionText: "thermostat mode is ${childMode}"]
    }

    String operating = device.currentValue("thermostatOperatingState")?.toString()
    if (operating != null) {
        events << [name: "thermostatOperatingState", value: operating,
                   descriptionText: "operating state is ${operating}"]
    }

    // Map the real fan speed onto the values the Thermostat capability allows
    // (on/circulate/auto). Necessarily lossy; detail lives on the parent. A
    // stopped fan maps to "auto" - the enum has no "off", and reporting "on"
    // beside thermostatMode=off (which is exactly what happens at power-down,
    // when Matter FanMode goes to 0) would be actively misleading.
    String speed = device.currentValue("speed")?.toString()
    if (speed != null) {
        String childFan = (speed in ["auto", "off"]) ? "auto" : "on"
        events << [name: "thermostatFanMode", value: childFan,
                   descriptionText: "thermostat fan mode is ${childFan}"]
    }

    // JSON strings, matching Hubitat's documented JSON_OBJECT attribute schema
    // and this file's own supportedFanSpeeds convention, which is proven on
    // hardware. (One review suggested plain Lists per staff examples, a later
    // one pushed back citing the docs; consistency with the working parent
    // form decides it. If your child shows unquoted values, report it.)
    //
    // "auto" is deliberately absent, for the same reason there is no Auto mode
    // switch: the firmware reports Cool back within seconds of entering Auto,
    // so consumers offering Auto show a selection that visibly flips to Cool.
    // componentAuto/setThermostatMode("auto") still work from the parent for
    // anyone who wants the behaviour despite the read-back.
    events << [name: "supportedThermostatModes",
               value: groovy.json.JsonOutput.toJson(["off", "cool"]),
               descriptionText: "supported thermostat modes set"]
    events << [name: "supportedThermostatFanModes",
               value: groovy.json.JsonOutput.toJson(["auto", "on"]),
               descriptionText: "supported thermostat fan modes set"]

    child.parse(events)
}

private String childThermostatModeFor(String parentMode) {
    if (parentMode == null) {
        return null
    }

    // Hubitat's thermostatMode enum (like thermostat models generally, HomeKit's
    // included) has no representation for Fan
    // Only or Dry. The appliance is powered and running in a cooling-family
    // mode, so "cool" is the least misleading of the available values. This is
    // documented in the child driver header.
    // "auto" also maps to cool: it is not in the child's supported list (see
    // syncThermostatChild for why), and the firmware flips to Cool within
    // seconds anyway, so the child would only ever show it as a blink.
    switch (parentMode) {
        case "off":  return "off"
        case "auto": return "cool"
        case "cool": return "cool"
        case "fan":  return "cool"
        case "dry":  return "cool"
        default:     return "cool"
    }
}


/* ---------------- Child -> parent command handlers ---------------- */

void componentSetCoolingSetpoint(childDevice, temperature) {
    logDebug("child requested cooling setpoint ${temperature}")
    setCoolingSetpoint(temperature)
}

// The commands below exist because the Thermostat capability mandates them on
// the child. The appliance is cooling-only, so heating-family requests are
// declined loudly rather than silently swallowed.

void componentSetHeatingSetpoint(childDevice, temperature) {
    declineFromChild("setHeatingSetpoint")
}

void componentHeat(childDevice) {
    declineFromChild("heat")
}

void componentEmergencyHeat(childDevice) {
    declineFromChild("emergency heat")
}

void componentFanCirculate(childDevice) {
    declineFromChild("fanCirculate")
}

void componentSetSchedule(childDevice, schedule) {
    // Deprecated but still part of the Thermostat capability, so the built-in
    // child may forward it; without this handler that would be a red
    // MissingMethodException instead of a clean decline.
    declineFromChild("setSchedule")
}

void componentAuto(childDevice) {
    setModeFromChild("auto")
}

void componentCool(childDevice) {
    setModeFromChild("cool")
}

void componentFanAuto(childDevice) {
    setSpeed("auto")
}

void componentFanOn(childDevice) {
    // A request for a definite (non-auto) fan; high is the least surprising.
    setSpeed("high")
}

private void declineFromChild(String what) {
    log.warn "${device.displayName}: '${what}' is not supported - this is a " +
             "cooling-only air conditioner. The command was ignored."
}

void componentSetThermostatMode(childDevice, String mode) {
    logDebug("child requested thermostat mode '${mode}'")
    setModeFromChild(mode?.trim()?.toLowerCase())
}

private void setModeFromChild(String mode) {
    // Shared by the thermostat child and the mode switches. A thermostat
    // compatibility adapter must honour thermostat semantics: selecting Cool
    // (or any running mode) while Off means "turn on and cool". A SystemMode
    // write alone does NOT power the appliance, so a mode command against a
    // powered-off unit must power it on as well.
    //
    // The two Matter commands are asynchronous, so they are NOT fired
    // back-to-back. The requested mode is parked and applied only when the
    // authoritative On report from the 0x0006 cluster arrives, which makes the
    // sequence deterministic instead of a race.
    if (mode == null) {
        return
    }

    if (mode == "off") {
        setThermostatMode("off")
        return
    }

    if (!applianceIsPowered()) {
        state.pendingModeAfterPowerOn = mode
        state.pendingModeAfterPowerOnAt = now()
        logDebug("appliance is off; powering on first, mode '${mode}' will be applied " +
                 "when the On report is confirmed")
        on()
        return
    }

    setThermostatMode(mode)
}

private void applyPendingModeAfterPowerOn() {
    String pending = state.pendingModeAfterPowerOn?.toString()

    if (pending == null) {
        return
    }

    Long queuedAt = (state.pendingModeAfterPowerOnAt != null) ?
        (state.pendingModeAfterPowerOnAt as Long) : 0L

    state.remove("pendingModeAfterPowerOn")
    state.remove("pendingModeAfterPowerOnAt")

    // A pending mode that only gets confirmed minutes later was overtaken by
    // events (a failed On, an intervening manual power-on); applying it then
    // would surprise whoever is standing at the unit.
    if ((now() - queuedAt) > 30000L) {
        log.warn "${device.displayName}: discarding stale pending mode '${pending}' " +
                 "(power-on confirmation arrived too late)"
        return
    }

    logDebug("power-on confirmed; applying pending mode '${pending}'")
    setThermostatMode(pending)
}

void componentSetThermostatFanMode(childDevice, String fanMode) {
    logDebug("child requested fan mode '${fanMode}'")

    // Thermostat fan modes are coarser than the real fan. "auto" maps cleanly;
    // "on" is interpreted as a request for a definite speed, for which high is
    // the least surprising choice.
    switch (fanMode?.toLowerCase()) {
        case "auto":
            setSpeed("auto")
            break

        case "on":
            setSpeed("high")
            break

        case "circulate":
            declineFromChild("fanCirculate")
            break

        default:
            log.warn "${device.displayName}: child sent unsupported fan mode '${fanMode}'"
            break
    }
}

void componentRefresh(childDevice) {
    logDebug("child requested refresh")
    refresh()
}


private Boolean debugLoggingOn() {
    // A preference's defaultValue only pre-fills the input box; it does not
    // write the setting. Until the user clicks Save Preferences the setting is
    // null, so "if (logEnable)" is false and the driver looks completely dead
    // in the log. Treat null as the documented default instead.
    return (logEnable == null) ? true : (logEnable as Boolean)
}

private Boolean textLoggingOn() {
    return (txtEnable == null) ? true : (txtEnable as Boolean)
}

private void logDebug(String msg) {
    if (debugLoggingOn()) {
        log.debug "${device.displayName}: ${msg}"
    }
}

private void logInfo(String msg) {
    if (textLoggingOn()) {
        log.info "${device.displayName}: ${msg}"
    }
}
