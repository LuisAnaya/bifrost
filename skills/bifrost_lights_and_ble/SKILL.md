# Control Lights, BLE and Serial Devices Through Bifröst

Read the Bifröst core skill first. This skill covers the smaller paired devices: a BLE RGB LED panel, a generic-BLE smartwatch, a Wi-Fi camera, and serial links including an OBD-II adapter. Each has quirks that look like bridge failures until you know them.

## BLE RGB LED panel (the lamp)

- The panel is BLE-only and is controlled directly over GATT by the bridge once paired: power, correlated colour temperature (CCT) with brightness, and HSI colour are all verified controllable, as is a status query that reports on or off.
- It pairs through its lighting vendor's studio-style app, not through smart-home ecosystems; there is no native smart-home platform route, and a voice-assistant detour is superseded by direct BLE control. Do not go looking for one.
- The panel may show as offline in its vendor app until its control screen is opened once; that is an app quirk, not a pairing failure.
- Identical repeated frames can be swallowed (possible deduplication on the relay or device path). If a command seems ignored, run the status query and verify the actual state instead of resending the same frame blindly; resending can also double-apply on other device types.
- "Warm" light means the warm end of the CCT range: use about 2700 to 3000 K (or the lowest CCT the panel offers if its range starts higher), at the brightness the task asks for. The status query confirms power state only; it does not report the colour back. Confirm colour by the owner's visual check or the panel's control screen, and say plainly that colour confirmation is visual, not read back from the device.
- A smart-plug power-cycle test (does the panel resume its prior state after power loss) is a physical test only the owner can run; do not claim the behaviour either way until it has been run.

## Generic-BLE smartwatch

- A closed-firmware watch can be served by a generic BLE protocol implementation: queries, time sync, find-device, and notifications are the verified set, all gated on completing the vendor bind handshake first (its opener packet). Nothing works before the bind; a silent watch usually means the bind, not the command, failed.
- Notification rendering is limited on this class of device: ordinary notification bodies may render as a canned placeholder text, while call-style alerts can show full short text. Do not promise the wearer will read a message body on the watch.
- Health decoding can be partial: some streams (for example blood oxygen, pressure, heart rate on a newer protocol version) decode, while activity and sleep streams may come back empty even when the watch tracks them. Report an empty stream as "not exposed by the protocol", never as "the owner did not move or sleep".
- Keep vendor and third-party watch apps off the watch while the bridge owns it; two managers fighting over one BLE connection cause most flapping.
- There is no microphone or audio route on this class of watch. Do not design voice features around it.

## Wi-Fi camera

- Camera access needs the owner's permission per session, without exception.
- The viewer works on phone and TV. Pan/tilt requires an explicit Stop: this class of firmware ignores move timeouts and drives to the mechanical limit if not stopped. Always pair every move with its Stop.
- Motion events are not guaranteed: some firmware delivers no motion events at all over its open interfaces (event subscriptions error or return empty topic lists), even with monitoring enabled. Motion alerts, when they exist, may be phone-local only and never reach the relay. Verify event delivery live before building anything on it, and report "the camera is not delivering events" as a device fact, not a bridge bug.
- Expect other firmware gaps on this class: presets may be unimplemented, the announced snapshot address may be wrong, infrared may be automatic with no manual override, and flash or speaker may have no working open route at all.
- Never expose the camera's streaming or device-service ports to the internet; this class of camera uses weak LAN-grade protection. LAN-only, always.

## Serial links and an OBD-II adapter

- Serial links are a unified open, send, close over Wi-Fi TCP and Bluetooth Classic, to paired destinations only. Classic Bluetooth pairing lives in the Bluetooth pairing flow; the serial link sheet itself is Wi-Fi TCP only.
- BLE scanning for pairing is short and unfiltered, deduplicated by address, with no classic discovery in the BLE path. A connected or non-advertising device will not appear; absence from a scan is not absence from the home.
- A Wi-Fi OBD-II adapter creates its own access point. Joining it can drop the phone's home Wi-Fi (see the phone skill), so the reliable pattern is the on-device diagnostic: run the profile on the phone, read the results afterwards. Prefer a Bluetooth adapter when remote reading matters.
- Diagnostic profiles are owner-assigned data (see the core skill). A profile captures raw responses for the steps the built-in decoders do not cover; interpret those raw captures yourself instead of treating them as failures.
- Never clear diagnostic trouble codes, and never run an active test, without the owner's explicit confirmation for that action. Reading is safe; clearing destroys evidence the owner may need.

## Stop and ask the owner when

- Before any camera session, any code clearing, any pairing or unpairing, and any physical test (unplug, replug, move) that only the owner can perform.
- When a device's silence could be a bind, a vendor-app conflict, or a firmware gap: report the possibilities instead of retrying until something breaks.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.
- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.
