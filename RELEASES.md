## 1.36.36 — 2026-12-29 (current)

A maintenance and hardening release over 1.36.35. In the Live Flow view, tapping a node now opens a node inspector instead of the tooltip, and the view keeps its zoom and position when the Observability sheet refreshes. A security hardening pass covers the local HTTP interface, camera address validation, file-transfer finalization, the BLE watchdog and the panic flow. The relay setup sheet no longer shows a duplicate E2E key field.

**Download:** [bifrost-1.36.36.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.36/bifrost-1.36.36.apk)
**SHA-256:** 77196f4161f50552a6bc595818117ac19fef9c41f955aa3a34a6c07928e95728
**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 174
versionName: 1.36.36
commit: 294822e

## 1.36.35 — 2026-12-26

A visual revamp of the whole app. Cards, the navigation bar and the quick-action tiles are now translucent glass panels with lit gradient edges over a slowly drifting aurora backdrop; controls sink and spring back when pressed, tabs cascade in when entered, and primary buttons carry a gradient fill with a ripple. Dialogs frost the app's own interface behind them (an in-tree blur, so it also works on devices that block cross-window blur) while the sheet panel itself stays at 95% opacity. Dialogs now stack everywhere: a sheet opened from another sheet opens on top, closing it returns to the one beneath, and the Forget confirmations close their parent sheet only after confirming. The Observability sheet is live: it refreshes itself whenever the command records change, and the manual refresh button is gone. In the live flow view, tapping a node now shows its full detail in a tooltip, with the usual haptic tick.

**Download:** [bifrost-1.36.35.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.35/bifrost-1.36.35.apk)
**SHA-256:** c631c65e1cc78cfe91f4af7d1eb57a02f4b7b82d63aac012221966f4769fc361
**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 173
versionName: 1.36.35
commit: f1ca0c8

## 1.36.34 — 2026-12-26

The Relay tab gains an on-device command log. Every command the bridge runs, whether it arrives over the relay or the local HTTP interface, is recorded on the phone with sanitized, size-capped snapshots of its payload and result. The log opens from the Command log entry in the Relay tab: a flow view of the pipeline (Source, Intake, Lanes, Commands), per-command detail with timing segments and the decrypted payload and result masked until tapped to reveal (decrypted data never leaves the phone; the relay still carries metadata only), and a Clear history action that also wipes the legacy audit file. A panic now wipes the command records too. Records reconcile themselves: a command left in a non-terminal state past its lane budget is marked Expired instead of showing Running forever, and a budget-exceeded record is now saved even when posting its result to the relay fails.

**Download:** [bifrost-1.36.34.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.34/bifrost-1.36.34.apk)
**SHA-256:** c52f61227461a836650cc779f924b828fab0ae856af09194f3b86c9b13293f6c
**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 172
versionName: 1.36.34
commit: 405f00b

## 1.36.33 — 2026-12-24

Version-only release: the code is exactly 1.36.32, including the serial Cast-doorbell-first TV wake. The version code moves to 171, past the pr-88 test build (170), so devices that installed that test build can return to the stable channel by installing this release over it, with no uninstall and no loss of pairings or settings.

**Download:** [bifrost-1.36.33.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.33/bifrost-1.36.33.apk)
**SHA-256:** fb93417ffd760b6c6303cede149f7eaf89e5adf8955e2a293776a96fc28656de
**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 171
versionName: 1.36.33
commit: c697c13

# Releases

Releases before 1.9.2 were published from the project's former private
repository and are not mirrored here.

## 1.36.32 — 2026-12-24

The TV volume sheet becomes a full remote sheet. A circular D-pad (with Back and Home beside it), mute and volume keys with repeat-on-hold, and the same power action as the quick tile now live in one sheet, and the remote protocol's native text channel joins them: the TV announces the field it is editing, the sheet opens its keyboard area on its own when the TV asks for text, prefilled with the text the TV already holds, and sending replaces the TV's field content instead of appending to it; until the user edits locally, the field keeps mirroring what the TV announces. The debug link's input text remains the fallback when the native channel is not offered. With the phone keyboard up, the sheet collapses to its header and text row so the input is never covered. The wake gains two field fixes from the same day's testing: pressing Turn On logs the attempt immediately instead of staying silent until a verdict exists, and when the Cast host itself is silent the wake no longer waits on the endpoint heal (the heal keeps running in the background for the next attempt), so a wake against a fully silent TV returns its verdict instead of overrunning its callers.

**Download:** [bifrost-1.36.32.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.32/bifrost-1.36.32.apk)

**SHA-256:** da76bf4ea73f06f359df38b3d7e484f3314db8d73e0e9ecbb66fcd7c0dba626f

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 169

versionName: 1.36.32

commit: 100a5a5

## 1.36.31 — 2026-12-24

The relay channel grows a push lane. The app now holds one WebSocket to the relay (GET /api/socket) and commands arrive the moment they are enqueued, pushed and claimed in one step; results keep travelling over HTTPS exactly as before, and the executor behind the channel (intake guard, lanes, budgets) is unchanged. The socket client is hand-rolled over TLS in the same style as the Cast and TV remote transports: the bridge token rides the upgrade request header, liveness is a text ping after 60 seconds of silence with the socket declared dead at 150, and reconnects back off from 1 to 60 seconds, with an immediate reconnect when the network changes or the relay URL is edited. While the socket is up there are no claim polls at all; while it is down, the claim poll covers at a slow 60-second cadence, except that a relay which has never accepted a socket keeps the legacy 3-second cadence, so pointing the app back at a poll-only relay behaves exactly as the previous release did. The relay URL default is now the Cloudflare relay; a URL already saved in the app is untouched, and switching relays (or rolling back) stays a one-field edit in the Relay tab. Field-verified before merge on home Wi-Fi and on mobile data, with command pickup at 0.0 s on both.

**Download:** [bifrost-1.36.31.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.31/bifrost-1.36.31.apk)

**SHA-256:** 8ea8e6cc4351989641f6a4590dd16de9e4a9bf60dd9dbf97a8f3301740a1485c

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 168

versionName: 1.36.31

commit: 9c00770

## 1.36.30 — 2026-12-23

The wake now rings the Cast doorbell first. Field failure of the previous arrangement: with the doorbell placed behind the remote step, the endpoint validation and the shell reads, a wake against a TV in deep sleep never returned a verdict at all, because each of those steps can hang for minutes against a shell that accepts connections and never answers, and the doorbell, the one step proven to work in that state, never rang. wakeTv now checks a fresh remote report for an already-on TV, then rings the doorbell and verifies the wake through the receiver's own status (standby flips off as the set powers up), leaving the debug-link heal and the HOME that exits the launched app as best effort; the previous path (remote key, endpoint heal wait, shell polls) remains as fallback for a receiver that is unreachable but a TV only lightly asleep. One 150-second deadline bounds the whole wake. The power tile is ungated to match: it was enabled only while the debug link was up, which disabled it exactly in deep sleep; it now needs only a configured TV (a saved endpoint or a remote pairing), while the volume tile keeps its link gate.

**Download:** [bifrost-1.36.30.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.30/bifrost-1.36.30.apk)

**SHA-256:** 6e3ccd53550e42a219eb7bfc17fcd054782f242c6cd18d8077fa8d0adf491273

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 165

versionName: 1.36.30

commit: 9557200

## 1.36.28 — 2026-12-23

Fixes the TV showing as Awake, with a Turn off tile, long after it fell into deep sleep; only force-closing and reopening the app refreshed the button. Root cause: with the ADB connection lingering (the socket accepts while the sleeping TV's shell never answers), the activity snapshot took the ADB branch, its power read timed out, and the remote tier's power reading was already too old to trust, so the screen came back unknown and the last known Awake value was republished forever. Screen readings are now timestamped, and when the TV's power read dies by timeout and the last known screen is older than three minutes, the snapshot reports the TV asleep and skips the remaining shell reads, which ride the same dead shell. A single slow answer cannot trigger this: the sampler ticks every 45 seconds, so the bound means several dead reads in a row.

**Download:** [bifrost-1.36.28.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.28/bifrost-1.36.28.apk)

**SHA-256:** 636dd034fa96b4633f1aa65337e39ac30603dab6409fbcde7f5d40066018a677

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 163

versionName: 1.36.28

commit: b63b2c5

## 1.36.27 — 2026-12-23

The Relay page's Executor card gains a verdict line above its poll, claim and result times: a state word (Connected, Stalled, Error, Off) in the shared palette colors, the age of the last successful poll, and the number of commands in flight (or idle). Until now the card showed three clock times and left the math to the reader, so a stalled or silently stopped executor looked the same as a healthy one; the verdict derives from the same health fact the stall watchdog uses, plus the poll loop's own status for the error and off cases. No behavior changes.

**Download:** [bifrost-1.36.27.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.27/bifrost-1.36.27.apk)

**SHA-256:** aeaf501d6b90ff8fc7959b5bee98b5fc4179d0ebee584bb560f0cb2c68021472

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 162

versionName: 1.36.27

commit: 9bc4497

## 1.36.26 — 2026-12-23

The device sheets now read the same link state as every other surface: their headers were built from the raw wireless-debugging state, so the TV sheet could report Failed while the Status page showed the TV connected over its remote session. The pairing sheet gains an address field, prefilled from the saved endpoint, so pairing aims at the address the TV actually shows; after a forget, the endpoint falls back to a factory default and pairing previously ran against that nonexistent host and hung. A successful TV pairing adopts the entered address into the saved endpoint, so the connect and the port heal aim at the right machine. The remote session's power reading is now timestamped and only presented while fresh (10 minutes), and the session keeper recycles the session past that window: the TV does not re-report its power state when it changes mid-session, and a stale reading could keep the TV shown as awake after it had slept.

**Download:** [bifrost-1.36.26.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.26/bifrost-1.36.26.apk)

**SHA-256:** 45d18b66c7e2f131830548cad9558add43fb92cbd8854aadb2a791e86c487892

**Signing:** bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e

versionCode: 161

versionName: 1.36.26

commit: f9f326c

## 1.36.25 — 2026-12-22

Removes the divider that 1.36.24 left behind. Hiding the Instruction inbox row removed the access card's last row, but the divider that had separated it from the E2E key row stayed, so the card ended in a dangling separator. The E2E key row now closes the card, matching the linked-devices card, which only places dividers between rows (PR #65).

**Download:** [bifrost-1.36.25.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.25/bifrost-1.36.25.apk) (GitHub Releases)
**SHA-256:** `31c1446366364b665cb771fc954d5d62890178616d1168c64148efd937104862`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 160

versionName: 1.36.25

commit: e2cefd6

## 1.36.24 — 2026-12-22

The Relay tab no longer shows the Instruction inbox row. The inbox channel is fully plumbed (relay endpoints, end-to-end encrypted bodies, an agent-side client) but nothing uses it yet: no flow originates instructions and the inbox sits empty, so the row only advertised a dormant feature. This removes the row, its info sheet and its state updater. The channel code in the relay client is untouched, and the inbox can resurface when there is a second agent to write to it (PR #63).

**Download:** [bifrost-1.36.24.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.24/bifrost-1.36.24.apk) (GitHub Releases)
**SHA-256:** `9a335b480c0189c8c46aba5a06c264a3c3fc2681e905edd96e567def5d627227`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 159

versionName: 1.36.24

commit: a81e26d

## 1.36.23 — 2026-12-21

Priority-1 fixes from a full external code audit (PR #61).

Every finding in the audit was verified against the source before it was fixed. The state sampler and the widget now use the same hybrid link fact as the rest of the app, so a remote-only link no longer wipes the TV state every 45 seconds; boot respects the bridge being left off; a failed Cast load returns its error; relay results fail closed instead of falling back to plaintext when encryption fails; the updater refuses downloads without a SHA-256 checksum or an https URL and validates the asset name, the HTTP status and the final rename; profile ids are restricted to a safe pattern; the update provider checks the canonical parent of the file itself; a panic now also drops the remote session and wipes the TV pairing stores; stored secrets never fall back to a plaintext write and the bridge token never rotates silently; and backups are disabled.

**Download:** [bifrost-1.36.23.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.23/bifrost-1.36.23.apk) (GitHub Releases)
**SHA-256:** `0a703b0de63650791e6793d11525991b163f4e9fbfac7b279f7636bb1eada53c`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 158

versionName: 1.36.23

commit: ca28ed7

## 1.36.22 — 2026-12-21

One link state for every surface (PR #59).

The hybrid transport reported the TV's state from two different sources, and they disagreed in the field: Status showed the TV asleep with a connected dot while Devices showed it failed. The hybrid rule (the link is connected when at least one tier is live) existed only inside the activity snapshot, while the device-state model behind the Devices rows, the widget and the hero still derived from the debug link alone; and the remote tier's power report was never cleared when its session died, so a dead session could keep reporting a stale power state. The device-state model and the snapshot now compute the connected flag from the same hybrid fact, a remote-only snapshot never touches the hanging debug shell, and the remote power state dies with its session.

**Download:** [bifrost-1.36.22.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.22/bifrost-1.36.22.apk) (GitHub Releases)
**SHA-256:** `02c10c6780f9d2a2ea10d54fd772ae5d9346cb5b356ddbbf04428614a60a4103`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 157

versionName: 1.36.22

commit: 826d6de

## 1.36.21 — 2026-12-21

Hybrid transport, second round: a maintained remote session and a wake that cannot be held hostage (PR #57).

Two field findings on 1.36.19 drove this release. First, the TV screen state came only from the debug link, whose shell hangs on a sleeping TV while its connection lingers, so after a remote power-off the app kept showing the TV as awake with a live Turn off tile. The TV snapshot now falls back to the remote session's own power report, and reports the link connected with that coarse state when the debug link is down but the remote tier is live. Second, a fresh remote session cannot be opened to a TV in deep standby, while a session opened while the TV was awake keeps delivering keys inside standby; the remote session is therefore maintained by a keeper that reconnects with backoff, instead of being opened on demand. The wake routine also stops verifying against an unanswered shell after two silent polls instead of grinding through ten long hangs.

**Download:** [bifrost-1.36.21.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.21/bifrost-1.36.21.apk) (GitHub Releases)
**SHA-256:** `1e1f0528023e8145d0cd531ee92f246ea92fe276ae61de5524c638df2382fcfa`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 156

versionName: 1.36.21

commit: 6ed16e5

## 1.36.19 — 2026-12-21

Hybrid TV transport: a remote control tier beside the debug link (PR #55).

Basic TV control no longer depends on the debug link. The app now also speaks the Android TV Remote Service protocol (pairing on port 6467, session on port 6466) as a second transport under the same TV link: power, volume, navigation, media keys and the wake routine route to the remote session when it is live and fall back to the debug link otherwise, while shell, screenshots and diagnostics stay on the debug link exactly as before. Pairing is a one-time code exchange from the TV sheet (Remote control row); afterwards the session connects on demand, and a pairing the TV no longer trusts is reported as lost instead of failing silently. This is the failure class behind the link dropping when the TV changes Wi-Fi band or reboots: the remote ports are fixed and need no debugging switch, so control survives events that take the debug link down.

**Download:** [bifrost-1.36.19.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.19/bifrost-1.36.19.apk) (GitHub Releases)
**SHA-256:** `f8eccda5638818b77450e2e2c40fa6d6b2692d40d6b927297c832afe0ac48c9e`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 154

versionName: 1.36.19

commit: 653702d

## 1.36.18 — 2026-12-20

On TV: Cast receiver and mirrored-casting media (PR #53).

The On TV card used to read only the TV's own media sessions,
which left it blind to anything played from another device: the
built-in Cast receiver never publishes a session there, and a
mirrored screen holds no media data on the TV at all. The TV
snapshot now falls back to two more sources when its own
sessions are empty: the Cast receiver's live media status, and,
when the TV is mirroring a phone, the phone's own casting
session. A related fix in the media sampler: the audio-focus
guard no longer discards sessions labelled as remote playback
("Casting to"), whose apps never hold local focus by design;
ghost-session filtering for local mirrors is unchanged.
Content played by the TV's own apps is reported exactly as
before.

**Download:** [bifrost-1.36.18.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.18/bifrost-1.36.18.apk) (GitHub Releases)
**SHA-256:** `74d84f440611a170ed1b3b0777aa24d057dea0b4be4c6d85056e99db4a788d15`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 153

versionName: 1.36.18

commit: 25794c5

## 1.36.17 — 2026-12-20

Executor lanes and budgets (PR #51).

Claimed commands used to execute one at a time on a single
thread, so a slow command starved everything behind it: in the
field, a wake grinding against a healing TV link held up pings
and a lamp toggle for minutes. The executor is now a dispatcher
plus two lanes. Commands are classified by kind into a fast lane
(ping, describe, audit, ble, cast, ui, act, camera, panic, and
raw exec with a short declared timeout) and a slow lane (wake,
stream, batch, files, automation, long raw exec, and any
unknown kind, so unclassified work can never starve the fast
lane). Each lane runs command bodies with a time budget (30 s
fast, 180 s slow, 300 s wake); a body that outlives its budget
is abandoned with a timeout result and can never overwrite it
afterwards. Command spans now record their lane. Also, wakeTv
waits up to 60 s for a running TV port heal to land the link
before sending the wake key, instead of failing before the heal
arrives.

**Download:** [bifrost-1.36.17.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.17/bifrost-1.36.17.apk) (GitHub Releases)
**SHA-256:** `4a9473bbb83f6dc9e18c2ccfe473b210c3bc2fe099ad10610e3fe4b755d0aee0`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 152

versionName: 1.36.17

commit: 1a3fd85

## 1.36.16 — 2026-12-19

Link restore: triggers and telemetry (PR #49).

The watchdog restore pulse of 1.36.15 could fail silently: with
the app alive, links stayed down for hours and nothing recorded
why. The pulse now lives in a dedicated component (LinkRestore)
with more triggers and a memory. Besides service start and the
watchdog cadence, a restore is attempted when network
connectivity returns (the moment a debugging port rotates) and
when the relay poll loop recovers from a stall, and an
exact-alarm backstop stays armed while a link is on but down, so
a frozen or killed process still gets its attempts. Every
attempt records its outcome per link (already_up, cached,
discovered, no_port, refused) in the on-device audit, and a
link.restore event reports recoveries, and failures at most once
per link per 10 minutes, to the relay. Manual paths are
unchanged, and nothing that was never turned on connects itself.

**Download:** [bifrost-1.36.16.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.16/bifrost-1.36.16.apk) (GitHub Releases)
**SHA-256:** `cf772a898182483cf9cb84077910835f65b4530696d84d968b076ee1472e47ed`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 151

versionName: 1.36.16

commit: 41cb962

## 1.36.15 — 2026-12-18

Links left on restore themselves: watchdog restore pulse (PR #46).

A link the user left on never reconnected on its own: the phone's
wireless debugging restarts and rotates its port by itself, the live
connection dies, and the link sat at Paired until a command or a
manual tap revived it. The reconnect machinery existed
(Connections.restoreLinks, reconnecting the links that were left on)
but nothing called it. The bridge service's watchdog now pulses it:
a cheap check fires only for a link that is on but down, attempts
are throttled with a 30-second gap doubling to at most 5 minutes
while the link stays down, and the restore runs single-flight on a
background thread. The watchdog posts immediately at service start,
so the first pulse is also the on-start restore. Nothing that was
never turned on connects itself.

**Download:** [bifrost-1.36.15.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.15/bifrost-1.36.15.apk) (GitHub Releases)
**SHA-256:** `e53c522cae0476cd24811731f22477dc51192fee30374ea34dc811ed2f392263`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 150

versionName: 1.36.15

commit: 61de1dc

## 1.36.14 — 2026-12-18

On TV: stale media no longer paints on a sleeping TV (PR #45).

The On TV card could show a session that was not playing: with the TV
asleep it rendered the framework session's placeholder ("Android /
Android"), state Playing, with the position clock still advancing,
because a sleeping TV's media session dump keeps the last session
frozen at PLAYING and the card extrapolated from it. The activity
sampler now reports no media for the TV while its screen is asleep,
and media selection requires a real title and never picks the
framework session.

**Download:** [bifrost-1.36.14.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.14/bifrost-1.36.14.apk) (GitHub Releases)
**SHA-256:** `7d7c6cca0f4134877bae296754e79fa12ae31af580e06304011c289251435e83`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 149

versionName: 1.36.14

commit: d9bae62

## 1.36.13 — 2026-12-17

Presence: home is a set of networks (PR #43).

Presence derived home or away from a single marked Wi-Fi network. A
router that answers on two bands gives the same home two identities
(a different SSID and BSSID per band), so being home on the other
band read as away. The mark is now a set: the previously marked
network carries over, Mark as home adds the current network instead
of replacing the mark, and any marked identity counts as home.
Marking the same house once on its 2.4 GHz band makes both bands
read as home.

**Download:** [bifrost-1.36.13.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.13/bifrost-1.36.13.apk) (GitHub Releases)
**SHA-256:** `d4c7213914ad2036dc7c39102834e44865ae65d415e381c314d01ab6f926802d`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 148

versionName: 1.36.13

commit: b12e441

## 1.36.12 — 2026-12-17

Observability phase 3: executor heartbeat and per-command spans (PR #39).

The phone used to be a black box between the relay claiming a command
and its result landing. The executor now stamps every claimed command
and measures where its time goes inside the phone: queue wait,
decrypt, execution and result posting. The spans travel with the
result, outside the encrypted payload, so the relay stores them and
they show up next to the relay's own timeline in agent traces. The
Relay tab gains an Executor card with the poll loop's heartbeat (last
poll, last claim, last result) and the newest command's breakdown,
and each command also leaves its spans in the target device's log.

**Download:** [bifrost-1.36.12.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.12/bifrost-1.36.12.apk) (GitHub Releases)
**SHA-256:** `e08945f03cb3fbb25ba419602050e8590b701283da64fa4fdca972cb44cb2dd2`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 147

versionName: 1.36.12

commit: 91cf665

## 1.36.11 — 2026-12-17

One device-state model for Status, Devices and the widget (PR #38).

Every surface now reads a single device-state model, so the status dot
and the label beside it always agree. Status, the Devices list, the
device sheets and the home-screen widget used to each keep their own
copy of the state and could show different answers at the same moment.
The label vocabulary is one short set everywhere (Connected, Paired,
Failed, Not linked, with the screen state such as Awake or Dozing
shown while a device is connected), and the widget now refreshes from
the live snapshot instead of only when something changes. The Status
header also paints its stats row immediately from the last known
state when the app reopens, instead of staying blank while a slow
refresh is still running.

**Download:** [bifrost-1.36.11.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.11/bifrost-1.36.11.apk) (GitHub Releases)
**SHA-256:** `f49be59466658201ff8ba33aba3d72933fb55fbc3259cd000a14b5962b55acb6`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 146

versionName: 1.36.11

commit: 55218cd

## 1.36.10 — 2026-12-17

License change: Bifröst is now source-available for personal use (PR #35).

The project license changed from Apache-2.0 to the Bifröst Personal Use
License: the software may be installed and used on your own devices for
personal, non-commercial purposes; copying, redistribution, derivative
works and commercial use are not permitted. This is the first release
under the new terms. Releases up to 1.36.9 remain available under the
Apache-2.0 terms they were published with. The software itself is
unchanged from 1.36.9 apart from the version number.

**Download:** [bifrost-1.36.10.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.10/bifrost-1.36.10.apk) (GitHub Releases)
**SHA-256:** `767a0d81fb3b62554e6c4c8fb025bd21fcada9cebdf1b7748109a967e24072b9`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 145

versionName: 1.36.10

commit: 8bac853

## 1.36.9 — 2026-12-17

BLE connections negotiate the ATT MTU and writes gain a type override (PR #33).

After service discovery, a connection now requests the largest ATT MTU (517) and reports the negotiated value with the connection result. A peripheral that answers with a smaller MTU simply uses it, and a failed exchange leaves the default in place. Writes on the BLE surface accept an optional write type, default or no response, overriding the property-based choice, and a no-response write larger than the negotiated MTU allows is rejected instead of being silently truncated. Peripherals whose firmware accepts only one write style, and payloads that need more than the 20-byte default MTU, both work through the same generic surface.

**Download:** [bifrost-1.36.9.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.9/bifrost-1.36.9.apk) (GitHub Releases)
**SHA-256:** `de067ca4a3ce310d93e4f526af9070c40a94b85705ef6021e3825f2f5d382a3c`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 144

versionName: 1.36.9

commit: 41f59b1

## 1.36.8 — 2026-12-17

BLE connections force the LE transport (PR #31).

Connecting to a dual-mode peripheral failed with "could not
connect or discover" whenever the phone held an active classic
Bluetooth link to the same device: with the default transport,
Android may route the GATT connection over BR/EDR, where such
peripherals do not serve their LE attribute tables, so service
discovery never completed. The BLE surface is LE only, so the
connection now requests the LE transport explicitly. LE-only
peripherals are unaffected.

**Download:** [bifrost-1.36.8.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.8/bifrost-1.36.8.apk) (GitHub Releases)
**SHA-256:** `1c4162591d30e42d5c46f8b97e22c654f88df9a15c28c859f3ffeb83edca671e`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 143

versionName: 1.36.8

commit: 1040f6c

## 1.36.7 — 2026-12-16

Tab swipe navigation (PR #29).

Tabs now switch by horizontal drag: the page follows the
finger and the neighbor slides in beside it, completing past a
quarter of the width or on a shorter drag released with fling
speed, and settling back below that. The switch is a pure
horizontal slide with no vertical motion: every page carries
its own header at the top of its content, so no page changes
height when the switch lands. The Bifröst header (title and
status pill) is the Status page's own first element now, like
every other tab's title, instead of a separate row above the
pages; on Status it scrolls with the page, as the other tabs'
titles already did.

A gesture that declares as a swipe also cancels the touch
stream for the control under the finger, so a card the swipe
started on cannot fire its tap when the finger lifts over
another tab.

**Download:** [bifrost-1.36.7.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.36.7/bifrost-1.36.7.apk) (GitHub Releases)
**SHA-256:** `66db32f5601b543932efef0e4425a5c517d8fab1b8a78df64e0fa8d98cc7f84d`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 142

versionName: 1.36.7

commit: 1844a4e

## 1.35.26 — 2026-12-16

The visual revamp (PR #26).

Every tab is rebuilt on one design system: opaque surfaces on a
deep background, a docked navigation bar, one homologated header
per tab, and a shared library of components (cards, pill buttons,
option rows, form fields, sheets) so the same element looks and
behaves the same everywhere. Sheets open over a dim scrim with a
swipe-to-dismiss handle and stack, so closing a child sheet
returns to its parent.

Relay links are now plain rows that open their setup sheets. The
On TV card gains media controls with elapsed time and a
persistent "No media is playing" state, and a home-screen status
widget mirrors the bridge state. A media session that is only a
remote mirror (for example a Connect session whose sound comes
out of another device) is no longer reported as playing on this
device: a session counts only when its app holds audio focus
locally.

**Download:** [bifrost-1.35.26.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.35.26/bifrost-1.35.26.apk) (GitHub Releases)
**SHA-256:** `213c48182e57e161c9387fbae6ae206218c4a015ab65371c4564a679b85a6c50`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

versionCode: 134

versionName: 1.35.26

commit: 372e926

## 1.34.1 — 2026-12-15

Diagnostic profiles are data now, and the app bundles none
(PR #25).

The app is a general tool, so the one device-specific artifact
it shipped, a bundled ELM327 diagnostic profile, is removed.
Profiles are JSON data files the user installs from the
Diagnostic dialog or an agent delivers through the stream
profile_store action; they live on the device, outside the
app package. The dialog for a paired serial link is now the
profile manager: a selector field in the style of the pairing
sheet shows the link's profile, tapping it opens the list to
choose another, stored profiles can be deleted (with a
confirmation), and Install profile imports a file with schema
validation. There is no automatic profile selection: each
link stores the profile its user chose on its own record,
and the diagnostic runs exactly that one. Run stays disabled
until an assigned profile is installed.

versionCode: 107

versionName: 1.34.1

commit: 61acd56

## 1.33.1 — 2026-12-15

Relay commands run on a dedicated executor thread (PR #24).

Until now the relay poll loop also executed each command
inline, so a slow command stopped polling for its entire
duration and the stall watchdog read the silence as a dead
loop, restarting it mid-command. A wake against a sleeping
TV (reconnect plus its confirm loop) takes minutes: on
2026-12-15 a wake claimed at 18:59 was still executing when
the loop was restarted at 19:00 and only answered at 19:03,
after the caller had already timed out. The poll thread now
only polls and enqueues; one executor thread runs claimed
commands in order, so polling and the health signal it feeds
stay truthful while a command runs, and an in-flight guard
keeps a re-offered command from ever executing twice.

**Download:** [bifrost-1.33.1.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.33.1/bifrost-1.33.1.apk) (GitHub Releases)
**SHA-256:** `2de5b7e1499b35bfe544aeb28dbe3cdac75e87a56cff12e582c78d4e67ab87a1`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.33.0 — 2026-12-15

The in-app agent surface is retired (PR #22).

Removed: the Agent tab and its instruction history, the
in-app composer, the floating voice bubble, the speech
recognition chain, read-aloud replies, the speech
language and agent label settings, and the microphone
and overlay permissions. As a way to talk to an agent
the surface duplicated the agent's own chat and voice
apps, and its history only ever mirrored what the app
itself had sent. The relay-side instruction inbox stays
as infrastructure at the API level; the app no longer
posts, syncs or displays instructions. The tabs are now
Status, Devices, Relay and More.

**Download:** [bifrost-1.33.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.33.0/bifrost-1.33.0.apk) (GitHub Releases)
**SHA-256:** `d0db92f9eaeceaae5f4b3402338f517ac30c97e3145ee8551830b2786a3c002b`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.32.0 — 2026-12-15

Watchers can match on event data (PR #20).

watch_add accepts an optional match object of key/value
pairs; the watcher fires only when the event's data
carries every pair with an equal value, compared by
string form so strings, numbers and booleans behave as
written in JSON. Until now a watcher matched only the
event type and device, so one event type could not drive
different commands per state: a presence.changed watcher
can now run one command when the state becomes home and
another when it becomes away.

**Download:** [bifrost-1.32.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.32.0/bifrost-1.32.0.apk) (GitHub Releases)
**SHA-256:** `c8272f82dec396aba6993222208302a7479b5987aeb16f14d63dfa70a1709380`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.31.1 — 2026-12-15

Agent-first layer 10: activity state and presence (PR #19).

describe now reports what each managed Android device is
doing: screen state, foreground app and the current media
session (app, playback state, title and artist), read live
from the device itself. The bridge also samples activity
in the background and emits activity.screen and
activity.media events on transitions, so an agent learns
that playback started, paused or changed track without
polling or scraping raw system dumps.

Presence is derived on-device from the Wi-Fi network the
owner marks as home (More, Permissions, Home network; the
location permission is requested at that moment, since the
system requires it to read the network identity). describe
reports home, away or unknown and since when; leaving is
debounced by two minutes and presence.changed events carry
only the state, never the network's identity. The home
match accepts the network name or its address, so roaming
between bands of the same network stays home. No GPS is
used.

**Download:** [bifrost-1.31.1.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.31.1/bifrost-1.31.1.apk) (GitHub Releases)
**SHA-256:** `fdb54a681a60b4f45c8260d319924265056177f63ef709b8a87109cd0ef4d2d4`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.30.1 — 2026-12-15

Exact alarms for schedules and a self-healing relay poll
(PR #18).

Schedules now arm an exact alarm for their minute
(setExactAndAllowWhileIdle, with a plain alarm as fallback),
so a scheduled command fires on time even while the phone
sleeps; the periodic check remains as a backstop. The
exact-alarm permission is offered in More, Permissions, and
the alarm re-arms itself after every firing and whenever
the schedule set changes.

The relay poll heals itself: when connectivity returns it
polls immediately instead of waiting out its sleep, and a
watchdog restarts the loop when no poll has succeeded for
over 90 seconds (the restart is written to the audit log).

Fixed: commands addressed by id over the relay (cancelling
a schedule or a watcher, for example) were silently
ignored, because the relay client overwrote the payload's
id field with its own row id. The row id is now only
exposed when the payload carries no id of its own.

**Download:** [bifrost-1.30.1.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.30.1/bifrost-1.30.1.apk) (GitHub Releases)
**SHA-256:** `c2111855b71814115d20c533d89b8d49d8d83147e121461e5d297c107c0369f1`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.29.5 — 2026-12-15

Layer 9: serial links (PR #17). Bifröst can hold byte-stream
sessions with devices the user paired, over two transports:
Wi-Fi TCP (optionally bound to the device's own network with
a Wi-Fi network specifier, so the phone keeps its normal
route) and classic Bluetooth SPP. Sessions open only against
paired targets, never arbitrary endpoints. Agent surface:
stream open/send/close over the local bridge and the relay,
paired targets in the device registry, and a link.paired
event. Pairing: Wi-Fi targets from the serial-link sheet
(the sheet pre-fills the common OBD adapter address),
classic Bluetooth targets from the Bluetooth sheet, next to
BLE.

On-device diagnostics: a generic engine runs diagnostic
profiles kept as data (bundled under assets/profiles,
schema version 1); profiles delivered at runtime are stored
on the device and override bundled ones with the same id,
so new scripts need no app update. The first bundled
profile targets ELM327 OBD-II adapters (adapter id,
supported PID map, VIN, stored fault codes) and runs over
either transport. The run opens from the link's own sheet,
streams a terminal-style colored log, ends with a results
card, and emits the structured report to the agent through
the event outbox as a link.diagnostic event.

Fixes: the Nearby Wi-Fi permission is requested by the app
(a Permissions row, and in place when a Wi-Fi link is saved
with a network name); ELM replies with CR line endings
parse correctly, including the multiline VIN answer.

**Download:** [bifrost-1.29.5.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.29.5/bifrost-1.29.5.apk) (GitHub Releases)
**SHA-256:** `c8d0852396f535de8034643c9c4a9d6aa947a0462d5b59c1a13bb19bab4d1320`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.28.10 — 2026-12-14

Second UX pass (PR #16), iterated live, plus the TV-off
freeze fix. Devices: link state is carried by the status dot
alone (green connected, amber paired, red when the last
attempt failed, gray when there is no link), the log is
colored like a terminal (successes green, failures red,
warnings amber), and tapping a device header opens a glass
tooltip with that device's own recent log lines and its
state in words; the blur is drawn by the app and clipped to
the card. Camera: the Change camera button is gone
(replacing a camera goes through pairing), and motion
alerts are a persisted intent that restores on service
start and retries with backoff instead of giving up after
repeated faults; the status line says when a camera is not
delivering events. Updates: the Stable channel lists only
the latest stable release, with a See all toggle.

Stability: connecting to a powered-off TV could freeze the
app into an ANR, because the ADB library guards
isConnected() and connect() with the same internal monitor
and every status poll queued behind an in-flight connect.
Link state is now cached by the code paths that own the
connections, no reader touches the library lock, a connect
attempt fails fast (one direct attempt, ~6 s), and the
rotated-port self-heal scan runs on its own background
thread. Also fixed: a service crash when the bridge
started before the first unlock, where the event queue
read credential-encrypted storage; it now reads as empty
while locked.

**Download:** [bifrost-1.28.10.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.28.10/bifrost-1.28.10.apk) (GitHub Releases)
**SHA-256:** `414df74a641e8a3ba34732735f1c8e6703cd615df35c2621afd1094a242e7d56`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.27.0 — 2026-12-14

The Direct Boot feature (added in 1.4.0) is removed end to
end (PR #15). Its live test failed: with the option enabled
and the phone left locked after a reboot, the restricted
mode never came up (no relay answer, no queued start event),
so rather than debug a pre-unlock start chain, the feature
goes away. Removed: the device-protected secret store and
token migration, the restricted modes in the service and the
relay client (the ping command returns the full status
again, always), the locked-boot receiver branch, the
manifest's directBootAware flags, and the settings row.
After a reboot the bridge stays down until the first
unlock, exactly as before 1.4.0; the server still restores
itself after app updates. The upgrade is lossless: enabling
the option only ever copied the bridge token, so the
existing token and relay configuration take effect from
their original store again.

**Download:** [bifrost-1.27.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.27.0/bifrost-1.27.0.apk) (GitHub Releases)
**SHA-256:** `3e504fd76e163b73b1097fe46b82c0c4a198fb47e0032e77c2829b2c24e764a1`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.26.12 — 2026-12-14

The UX pass (PR #14), iterated live with the owner. All eight
audit findings: the camera pairing sheet probes before it saves
(and keeps the label), camera discovery runs when the sheet
opens, BLE pairing asks for its permission in place, one relay
setup sheet (URL and key together, validated, enabled in one
action), device Test buttons replaced by header taps, the
camera viewer remembers its target, permission round trips
confirm themselves on return, and the server restores itself
after an app update (MY_PACKAGE_REPLACED), so an update no
longer leaves the bridge down. On top of the audit: crowded
camera buttons fixed (two per row, then one Show button that
opens the target list, as before), the standalone camera Test
removed, motion alerts became a toggle, iconography adopted
throughout (an icon-only power button starts and stops the
server and connects and disconnects each device, eye and copy
icons ride the token and key rows, a pencil toggles the
encryption key between read-only and editable), the Relay tab
shows the address as text instead of a second editor, the
setup form lost its redundant bridge token display and its
paste-a-configuration field, the Updates card lists every
stable release (the installed one marked, older ones labelled
as not installable over a newer build), every tappable element
answers with a light haptic, the update status text sits next
to its button, and a spacing pass gives the cards and rows
room to breathe. Freeze fix: the ADB library's connect waits
forever by default (Long.MAX_VALUE); connections now carry a
6-second library timeout and every connect runs under a
deadline that force-closes on expiry, and device links are
manual only (no auto-probe on resume, no auto-restore on
start), so a powered-off TV can no longer wedge the app.

**Download:** [bifrost-1.26.12.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.26.12/bifrost-1.26.12.apk) (GitHub Releases)
**SHA-256:** `8f0f2df9273056bee4b3fa34e794e610313015532e30f63726707e84e2fb563d`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.25.0 — 2026-12-14

Paired-device events (PR #12). Pairing a Bluetooth device
emits ble.paired and pairing a camera emits camera.paired
through the Layer 2 event surface, so the agent learns about
new hardware the moment it is paired and can research what
it is and what it exposes. Android and TV pairing emit
nothing: that class is fully self-describing over ADB.

**Download:** [bifrost-1.25.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.25.0/bifrost-1.25.0.apk) (GitHub Releases)
**SHA-256:** `2b9cf268bc4696b0387e609692065a645ea3a72652bd249528bc16065dc59c49`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.24.0 — 2026-12-14

Agent-first layers 4 to 8, the updater ordering fix, and BLE
device pairing (see AGENT-FIRST-SPEC.md). Senses: the bridge
emits phone.battery, phone.battery_low and phone.network events
from its watchdog, and phone.notification events from a
notification listener gated by both the system access grant and
an in-app toggle (default off); `describe` publishes a senses
block. Data plane: a `files` command moves files between the
agent and an app transfers folder in chunks, verified by size
and SHA-256, with no shell tricks. Automation: one-shot
schedules, event watchers, and a queue that holds commands for
sleeping or disconnected devices and flushes them on return
(30-minute expiry), all on-device. Audit and approvals: every
executed command is appended to an on-device audit log, and
destructive actions (app_stop, camera.device_reboot, file
delete) wait for an on-device Approve or Deny (90-second
timeout; panic is never gated). Transports: a generic BLE GATT
surface (scan, connect, services, read, write, subscribe;
values arrive as ble.value events) and TV CEC actions
(cec.info, cec.on, cec.off). A BLE peripheral can be paired
from the Devices tab: its name and address are stored on the
phone, it appears in Linked devices and in the registry as a
ble_device, commands take it by name, index or address, and
the bridge releases the connection after 90 idle seconds.
Updater: the build list is sorted on the client (versionCode
descending, versionName as fallback), because the releases API
does not answer in publication order. README corrections ride
along (the TV port can change on reboot; the bridge
re-discovers it).

**Download:** [bifrost-1.24.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.24.0/bifrost-1.24.0.apk) (GitHub Releases)
**SHA-256:** `e264ccdc50c0a01e14d6684b44beeb2da5b18c9fe619580ddc5141d1f781d20b`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.23.0 — 2026-12-14

Agent-first layer 3: typed actions and the UI surface (see
AGENT-FIRST-SPEC.md). Above the raw shell, the bridge now
exposes a typed action registry: `describe` (registry api 2)
publishes, per device, every action with its parameter
declarations (type, required, allowed values for enums), and
the new `act` command (POST /act locally, relay kind `act`)
validates each call before anything runs. Failures answer as
structured errors with stable codes (unknown_device,
unknown_action, missing_param, invalid_param,
device_unavailable, not_found, ui_unavailable, exec_failed,
internal) instead of free text; successes answer with the
action's result. The action set covers the Android input
primitives (key by name or raw code, tap, swipe, text, launch,
app_stop, screenshot) and wraps every Cast action as `cast.*`
and every camera action as `camera.*`, translated one to one
into the existing clients so the typed and raw surfaces cannot
drift. The camera's configure action stays untyped on purpose:
pairing carries a password and remains a UI flow. The new `ui`
command reads the target device's UI hierarchy: by default the
flat list of actionable elements with bounds and tap centers,
or the compact nested tree; the `ui_tap` action taps the first
element whose text, description or id contains a fragment, so
an agent acts on what it read instead of guessing coordinates
from a screenshot. Tested end to end before release: registry
api 2, all three validation errors, key input, Cast volume
through `act`, a full UI read of the TV launcher, a `ui_tap`
tab switch, camera PTZ through `act`, and a UI read of the
host phone.

**Download:** [bifrost-1.23.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.23.0/bifrost-1.23.0.apk) (GitHub Releases)
**SHA-256:** `d6fb3950b835b221fa14bda9e77cbbe6aa820f6202feb0d340e2ad96169afed8`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.22.0 — 2026-12-14

Agent-first layer 2: the bridge learns to speak first (see
AGENT-FIRST-SPEC.md). Events the bridge detects are queued on
the device, encrypted with the same end-to-end envelope as
instructions, and posted to the relay on its normal poll cycle;
the relay stores only ciphertext and keeps events pending until
the agent acknowledges them (at-least-once delivery, reading
does not consume). The first event set: `bridge.service_started`
and `bridge.service_stopped`, `device.connected` and
`device.disconnected` for the paired device, phone and relay
links (announced only after a sustained 60-second loss, and
recovery only when the loss was announced), `camera.motion`
(where the camera's firmware delivers ONVIF events; 60-second
debounce), and `camera.live_started` / `camera.live_stopped`
with the viewing target when known. No event is ever sent in
plaintext: without an end-to-end key configured, events stay
queued on the device. The `describe` registry now also reports
the event surface: how many events are pending on the device
and which types exist. Tested end to end before release:
service start, live start/stop and a full disconnect/reconnect
cycle all arrived decrypted and drained on acknowledgement.

**Download:** [bifrost-1.22.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.22.0/bifrost-1.22.0.apk) (GitHub Releases)
**SHA-256:** `a2b0471d465fb74ca1e8eaa636415daff631b1766b61890638f9ef554f7ddd52`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.21.0 — 2026-12-13

The bridge learns to describe itself: agent-first layer 1 (see
AGENT-FIRST-SPEC.md). A new `describe` command (POST /describe
locally, relay kind `describe`) answers with the bridge's live
registry as structured JSON: its own version and transports,
plus one entry per managed device. The host phone reports its
model, Android version, connection state, endpoint and battery
level; the paired Android device or TV reports its learned
model, connection state and endpoint; the paired ONVIF camera,
listed only while paired, reports its live-stream and
motion-monitor state. Every entry lists the exact action names
its command accepts, so an agent connecting for the first time
learns the whole surface from the bridge itself instead of
out-of-band knowledge. The registry never includes secrets: no
passwords, tokens or keys. In Direct Boot restricted mode the
command is refused like every non-ping/panic command.

**Download:** [bifrost-1.21.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.21.0/bifrost-1.21.0.apk) (GitHub Releases)
**SHA-256:** `d80e9675f58dbd7e1056d4959e0f68004da41e745a300878184e4a048b60bff2`
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.20.1 — 2026-12-13

ONVIF camera support, developed and tested end to end across
1.15.0 to 1.20.1. Bifröst now pairs with one ONVIF camera on
the local network. Once paired, the camera appears in the
same Linked devices list as the phone and the TV; while no
camera is paired it stays out of the list. Pairing is a
single flow: Pair a device asks what kind of device it is,
then shows that kind's form. The camera form offers a WS-Discovery scan (when
exactly one camera answers, its address fills in by itself)
and a live connection test. Show on device puts the live
camera view on the paired TV, in the in-app viewer on this
phone, or at a stream address a PC on the same network can
open. Live video runs through a built-in RTSP to HLS remuxer
that serves the camera's smallest profile with the microphone
track transcoded from G.711 to AAC, so ordinary TV hardware
can decode it. Agent-side, the new camera command covers
camera info, media profiles, snapshots (ONVIF first, RTSP
keyframe grab as a fallback), stream addresses, PTZ move and
stop, image settings (brightness, saturation, contrast,
sharpness), device time and reboot, and a motion-event
monitor that posts a phone notification where the camera
firmware implements ONVIF pull-point delivery. PTZ moves end
with an explicit stop, because some firmwares ignore the move
timeout and run to the mechanical end stop. The camera
password is stored only in the app's encrypted secret storage.

**Download:** [bifrost-1.20.1.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.20.1/bifrost-1.20.1.apk) (GitHub Releases)
**SHA-256:** `1411e930f5b3d2f409d2341a4c3b336d10be0e6f6e7a2f6300745fdbc011103d`
**Size:** 12,623,384 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.14.0 — 2026-12-13

Share-sheet casting: Bifröst now appears in Android's share
sheet as "Cast to TV". Share a YouTube link and it plays on the
paired TV through the lounge flow by video id; share a direct
media URL and it loads on the Default Media Receiver; share a
video or audio file and the new built-in MediaServer serves it
to the receiver over the LAN (one file behind an unguessable
token path, ranged requests so the receiver can seek, and an
idle shutdown) and loads it the same way. All three routes run
through the CastClient shipped in 1.12.0 and 1.13.0.

**Download:** [bifrost-1.14.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.14.0/bifrost-1.14.0.apk) (GitHub Releases)
**SHA-256:** `c09cc73d5e3446214f65ec477dff054b5363e42db2949287d7c35ee7bf187c06`
**Size:** 12,590,012 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.13.0 — 2026-12-13

Cast media transport and YouTube: the cast action set grows with
media_status, play, pause, stop, seek, load and youtube.
media_status reports the live media session (player state,
position, duration, content and title). The transport commands
drive whichever receiver app holds the session. youtube takes a
video id, launches the TV's YouTube app and queues the video
through its MDX lounge protocol (the handshake mirrors the
casttube reference implementation). load plays a direct media
URL on the Default Media Receiver: it always launches that
receiver first (loading into another app's session can wedge
it), waits until the session reports PLAYING, and keeps a short
observation window before answering, so a reported load is one
that actually started. Two receiver behaviors shaped this: the
first status after a change can be a stale or transient entry,
and this receiver answers some unreachable media hosts with a
bare LOAD_FAILED, which the client now surfaces verbatim.

**Download:** [bifrost-1.13.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.13.0/bifrost-1.13.0.apk) (GitHub Releases)
**SHA-256:** `15f74286d2ef77edccbeb60fc70e64c4ff6afae38a5c3d75a693556cdb2db92c`
**Size:** 12,573,424 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.12.0 — 2026-12-13

Cast core: the bridge now speaks the Cast V2 protocol to the
paired TV's built-in receiver, over POST /cast (direct), kind
"cast" (relay), and a cast step inside batches. Actions:
volume_set with an absolute level and a confirmed readback (the
client re-reads the receiver status until it reports the applied
level, because this receiver's first status after a change still
shows the previous one), volume_get, status (level, mute,
control type, foreground app, input and standby state) and
launch by app id. The destination is locked to the paired TV's
LAN address on the standard Cast port; the client adds no new
dependency (the CastMessage wire format is encoded by hand).
This release also fixes the UPDATES card claiming "You are on
the latest stable" when a Tests build is installed ahead of the
stable line: it now says so, naming the actual latest stable.

**Download:** [bifrost-1.12.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.12.0/bifrost-1.12.0.apk) (GitHub Releases)
**SHA-256:** `cf2cfa9616a801a9e2148a9c443020a921624ac645730826bd4480878574b90d`
**Size:** 12,573,424 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.11.0 — 2026-12-13

Batch commands: a whole sequence of steps in one call, on both
transports. The new POST /batch (direct) and kind "batch" (relay)
run a shared executor with step types key, keys, shell, wait, wake
and shot, a 200-step cap, a configurable total budget,
stop-on-error, and one structured result per step. Sequences that
used to take dozens of relay round trips (setting an absolute TV
volume, waking and navigating) now take one call. The README's
agent protocol section documents the step format.

**Download:** [bifrost-1.11.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.11.0/bifrost-1.11.0.apk) (GitHub Releases)
**SHA-256:** `ccab8c0b508349944f434ff5d566fa15729577c465abf7096d332434f1fbcac4`
**Size:** 12,573,424 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.10.0 — 2026-12-13

The app updates itself. The new UPDATES card in More reads the
releases of this repo: the Stable channel offers the latest full
release, and the Tests channel offers prereleases, including the
per-PR test builds (pr-<number>). Downloads are verified against
the SHA-256 digest GitHub reports for the asset before the system
installer opens, and builds older than the installed version are
marked as such instead of failing silently. An "Update available"
notification can announce new builds. This release also adds the
CI path that produces those per-PR builds.

**Download:** [bifrost-1.10.0.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.10.0/bifrost-1.10.0.apk) (GitHub Releases)
**SHA-256:** `2ed432e51b18f36e079edbbeb9f9a68e5822ca9d1afa67a0bafba3e1dd60063e`
**Size:** 13,076,713 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.10 — 2026-12-13

Reverts the 1.9.9 lava orb. The floating voice bubble returns to
the 1.9.8 design; the orb read as inconsistent with the rest of
the interface. No other changes.

**Download:** [bifrost-1.9.10.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.10/bifrost-1.9.10.apk) (GitHub Releases)
**SHA-256:** `01f8dfab3a5ef1e0b28b11a4de811796968a622bb9a8ffa2483ec27e81138908`
**Size:** 13,076,581 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.9 — 2026-12-13

The bubble's listening state is now a lava orb, inspired by the
Uiverse "AI loader" by andrew-manzyk. The pulse ring is gone:
while listening, the button becomes a glass sphere filled with
liquid in the app's cyan-to-violet palette. Soft blobs drift,
rise and merge inside it using the classic gooey trick (blurred
alpha, contrast-thresholded, masking a gradient), drawn natively
on a small offscreen bitmap, so it costs nothing while idle: the
animation runs only while the microphone is live. The screen-edge
aura is unchanged.

**Download:** [bifrost-1.9.9.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.9/bifrost-1.9.9.apk) (GitHub Releases)
**SHA-256:** `504dfd4114bb9e025588128001958873d4e8211abd60e4408f441d72fa95cd9b`
**Size:** 13,076,577 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.8 — 2026-12-13

Notifications and permissions. The app finally asks for the
notification permission (it never did, which is why the
foreground-service notification was invisible) and uses
notifications properly, under two rules: short and clear, and no
data that belongs in the app (no IPs, no ports). The persistent
notification reads just "Bifröst / Active" with Open and Stop
actions. A Connections channel announces TV, phone and relay loss
only after 60 seconds down, and recovery only if the loss was
announced. A Security channel announces panic, token rotation,
completed pairings and Direct Boot locked mode. A one-time health
warning fires if Android restricts the app's battery use. The new
Permissions section (More tab) lists Notifications, Display over
other apps, Battery unrestricted and Microphone with their state
and a fix button, and the bubble switch no longer shows on while
its overlay permission is missing.

**Download:** [bifrost-1.9.8.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.8/bifrost-1.9.8.apk) (GitHub Releases)
**SHA-256:** `1a832ffe9e9be90d46e3b91a9542a52b461354ddcda7936f27a7f565200c12f8`
**Size:** 13,076,581 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.7 — 2026-12-13

Language fallback chain for speech recognition. 1.9.6 switched to a
steadier recognition service, but a service can also reject the
requested language outright (error 12, language not supported),
which left the mic dead on every tap for that configuration. Now a
language rejection walks down a chain automatically: retry the same
service without the explicit language, then the next service (with
the language again), and so on, in both the composer and the
floating bubble. The service in use is also written to the app log
for diagnosis.

**Download:** [bifrost-1.9.7.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.7/bifrost-1.9.7.apk) (GitHub Releases)
**SHA-256:** `b65ab4b33e41b9a6e3344b7b1aefc6e8931305747fcbc35e375f45ab146b6e52`
**Size:** 13,060,197 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.6 — 2026-12-13

Microphone consistency fix. Root cause: sessions ran on the
platform-default recognition service (on Samsung phones, Samsung's
own, which fails sessions at random with instant no-match and
too-many-requests errors), and the composer destroyed and recreated
the recognizer on every tap, which made it worse. A new
RecognizerFactory picks the most reliable service on the device
(Google's recognition service first, then the on-device recognizer,
then the default), the composer now reuses a single recognizer
instance across sessions, and transient errors (no-match, busy,
too-many-requests) auto-retry in both the composer and the floating
bubble instead of killing the tap.

**Download:** [bifrost-1.9.6.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.6/bifrost-1.9.6.apk) (GitHub Releases)
**SHA-256:** `c9e76cd3f2b06b56e311c4dbcabd1f8ededb85e6921479fbe037da933c51fd38`
**Size:** 13,060,193 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.5 — 2026-12-12

TV self-healing: a TV reboot rotates its wireless-debugging port and
the firmware never announces the new one, which used to strand the
bridge on the stale saved endpoint until a human read the port off
the screen. Now, when the saved endpoint stops answering, the app
scans the TV's last known IP for the new ADB port, verifies the
device is the TV (only devices paired with this identity can
complete the connection, and the model must match the one on
record), saves the healed endpoint and reconnects on its own. At
most one scan per minute.

**Download:** [bifrost-1.9.5.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.5/bifrost-1.9.5.apk) (GitHub Releases)
**SHA-256:** `360d95dea6602e6e4994de0dfeb1c7f051e02a5ae4258b41b2630e7d2d760a74`
**Size:** 13,060,193 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.4 — 2026-12-12

Log scrolling fix: the log lives inside the scrollable Status page,
and the page was swallowing every vertical drag, so the log window
could not be scrolled at all and its content looked cut off. The log
now owns the gesture while the finger is on it, its window is a bit
taller, and new lines only auto-scroll when you are already at the
bottom (reading history is never interrupted).

**Download:** [bifrost-1.9.4.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.4/bifrost-1.9.4.apk) (GitHub Releases)
**SHA-256:** `03d54779192534f7884135f97bc03cf19e6fed09e8412c522526febdc32a91db`
**Size:** 13,060,197 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.3 — 2026-12-12

Pairing feedback: the pair dialog no longer leaves the user guessing.
It stays open while pairing, shows the result inside itself (accent
check + "Connected" on success, then closes itself after a short
pause; a plain-language error on failure, with the dialog left open
to retry), and the device list flips to CONNECTED as the connection
lands. The log remains as a secondary record only. Invalid input
(missing port or code) is also reported inside the dialog now.

**Download:** [bifrost-1.9.3.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.3/bifrost-1.9.3.apk) (GitHub Releases)
**SHA-256:** `eb5bf6fe55c67ed82410ae72a152c433e72fd48eba5aa8d25ab718b1ef6aa69f`
**Size:** 13,060,197 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

## 1.9.2 — 2026-12-12

First release from the public repository: Bifröst is now open source
under the Apache License 2.0. Development lives in this public repo;
the former private repo continues as `bifrost-legacy`, an internal
archive with the working documents. Content change: the built-in
default TV endpoint is now a neutral example address
(`192.168.1.100:5555`) instead of one specific network's address;
existing installs keep their saved endpoint untouched. Includes
everything from 1.9.1 (the bubble pulse-ring fix) and 1.9.0.

**Download:** [bifrost-1.9.2.apk](https://github.com/LuisAnaya/bifrost/releases/download/v1.9.2/bifrost-1.9.2.apk) (GitHub Releases)
**SHA-256:** `b02acd431d036fc783a4997b088f261bb192b8b162a9e1a5c792ce1bdf84b99a`
**Size:** 13,060,193 bytes
**Signing:** `bb57012af6379bcbcf6e4c31a2b44b780f72a9272314871d81d05befbe010c6e` (dedicated Bifröst key)

