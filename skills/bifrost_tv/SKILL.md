# Control a TV Through Bifröst

Read the Bifröst core skill first. This skill covers a paired Android/Google TV: how its link works, how to wake it honestly, and how to navigate on screen without getting lost.

## The hybrid link

- The TV link has two transports. A remote-control transport carries keys (power, volume, D-pad, media, wake) over a paired, encrypted session. A deep transport (ADB-style) carries shell, screenshots, UI dumps, and package actions.
- Route keys remote-first, with the deep transport as fallback. Deep actions are deep-only and fail fast when that transport is down; do not queue deep actions hoping the link returns.
- The remote session is maintained in the background on purpose: a session opened while the TV is awake keeps delivering in light standby, while a fresh session usually cannot be opened in deep standby. Do not tear the session down to "restart clean".
- The remote pairing survives network band changes and debugging toggles; the deep link does not. A Wi-Fi band change on the TV can disable its wireless debugging and move its address, dropping the deep link with nothing app-side able to revive it.

## Wake: what works and what does not

- Idle standby (the TV fell asleep by its own timers): the Cast receiver still answers. Ringing that doorbell, for example by launching a Cast-capable app at the TV, wakes it, and the deep link then heals on its own. This is the reliable wake path.
- Commanded off (power-off sent by remote, app, or agent): no wake channel is guaranteed. The Cast receiver dies seconds after a commanded off, and racing every channel at once (doorbell, remote, deep) has failed field tests in this state. Never promise a commanded-off TV will wake. Report the limit and let the owner decide.
- The power tile works while the TV is merely Paired, not only Connected, precisely so the doorbell can ring before the link is up. Do not treat "Not linked" gating on other controls as applying to power.
- Wake verification is capped: poll a couple of times, then stop. Polling a sleeping TV harder does not wake it and can hang the deep transport; report "unverified" instead of looping.

## Volume and mute

- Check mute state before touching volume, every time. Adjusting volume while muted can read as zero and overshoot badly when unmuted.
- One key press is one volume point. Read the current volume and mute state first, compute the difference to the target, then send that many presses spaced out (rapid repeats coalesce and under-deliver). Verify by re-reading the volume state afterwards and report the verified value, not the requested one.

## Navigating on screen

- Take a screenshot or UI dump before every decision and act once per observation cycle. Screens re-render, focus moves, and a repeated blind input lands on whatever is now under it.
- Prefer D-pad navigation with visible focus over coordinate taps on a TV. Confirm the focused element before pressing OK.
- When the TV asks for text, use the native on-screen keyboard flow the remote session offers; type, mirror-check the field, then submit.
- For media: a session only counts as playing when it has a real title and actual playback state. Never trust a framework placeholder session or a ghost connect session as proof something is playing; when in doubt, verify on screen.
- Playback metadata belongs to whichever app holds the media session, which may be a different app from the one in the foreground. Never report a progress figure computed from position and duration fields unless they agree with each other and with the foreground app; inconsistent fields mean the playback state is unknown, and that is the honest report.
- For seeking, prefer media transport keys (fast-forward and rewind) in steps over taps on the seek bar: a coordinate tap on a progress bar lands imprecisely and is hard to verify. Re-read the position after seeking, and report it as unverified when you cannot confirm it.
- Cast in two steps: choose the source (file, URL, or camera), then the destination. Controls that need a linked device stay disabled with a reason; read the reason instead of working around it.
- Cast controls act on an active Cast session only. They cannot pause, seek, or search inside a native app that was opened on the TV itself; use the remote and deep transports for native apps.

## Launching is not navigating

- Launching an app only lands on its home screen. Controlling what is inside the app depends on what that app exposes; a successful launch proves nothing about reaching a specific title, search field, or player inside it. A delivered deep link likewise proves the app received the intent, not that the requested content loaded: confirm the title on screen before reporting success.
- Some apps render their interface as an embedded web view. Their UI tree can come back empty, or with labels only and no actionable nodes. When that happens, stop reading the tree and work by screenshot plus D-pad cycles, using the native keyboard flow for search. If the tree stays opaque and screenshots cannot confirm progress, report the app as not reliably controllable instead of sending more blind inputs.
- A screenshot can fail, or come back black, on protected content surfaces. That is a property of the content, not a device fault and not a busy device. Fall back to the UI dump and state reads, and say plainly that the screen could not be captured.

## Hard rules for the TV

- Never disable the TV's built-in Cast receiver component. Disabling it takes the TV offline for casting and kills the wake doorbell.
- Do not change the TV's network band, debugging setting, or default launcher as a troubleshooting shortcut; each can break the link or the home screen in ways that need physical access to fix.
- Off means the real power-off key event. Sleep-style experiments presented as "off" have been field-falsified; do not substitute them.

## Stop and ask the owner when

- The TV is in commanded-off state and the task requires it on.
- A fix would need physical access, a re-pairing, or a factory setting.
- On-screen content asks for a purchase, a sign-in code, or account credentials.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.
- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.
