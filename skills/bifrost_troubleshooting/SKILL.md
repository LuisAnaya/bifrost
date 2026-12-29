# Troubleshoot Bifröst Links and Commands

Read the Bifröst core skill first. Most Bifröst "failures" are misread states, not broken code. Work this skill in order before you retry, restart, or report.

## The six false conclusions

1. "It timed out, so it did not run." False. A timeout means no result inside the window. Check the Command log or relay history before any retry (see the core skill).
2. "The app is open, so it is working." False. The app can run without claiming relay commands. Claiming is the test, not running. A force-close and reopen by the owner is the known remedy; only the owner does it.
3. "The owner reconnected it, so it healed." False. A manual reconnect is an action, not a diagnosis. The link may drop again for the original reason.
4. "The link restored, so wake will work." False. Restore succeeds while a device is awake or in light doze, when its deep transport still answers. It proves nothing about waking from a commanded-off state, when that transport may be gone.
5. "The event list is empty, so nothing happened." Not proven. Event fetches have returned empty while unread events existed. Cross-check with the command history and device state before concluding, and do not acknowledge events you did not actually read.
6. "The state said Connected, so the command should have worked." Not necessarily. The displayed state can lag the real link. A command result that says not connected outranks a green dot; re-read the state once and work the link-down order below.

## Link down: decision order

1. Read the device state fresh (dot plus word) for both the phone and the target device. Note which leg is down: relay-to-phone, phone link, or phone-to-device.
2. Phone not claiming: check whether the app is running but not claiming (conclusion 2). The safe claiming test is a single read-only status or describe query for the phone itself: if it returns, the phone is claiming and the returned state (including battery, when exposed) is your health evidence. If it does not return within its window, stop; do not probe with control commands, and do not send more commands into an unclaiming queue, because they will land all at once later or expire. Ask the owner to force-close and reopen.
3. Device link down, phone claiming: try the app's link restore once. If restore reports a missing port or a pending heal, the device side is not answering; one restore attempt is diagnostic, five are noise.
4. TV deep link down but remote session alive: suspect sleep, a band change, or debugging toggled off (see the TV skill). Use remote-transport actions, which may still work, and do not declare the TV unreachable.
5. Both links down together: suspect the phone's network (Wi-Fi drop, band hop) before suspecting two devices at once.
6. Wait. Links flap and self-restore on their own timescale. Re-check after a real interval instead of polling continuously; scheduled work gets a patience window of minutes, not seconds.

## Command went wrong: decision order

1. Find the command in the audit trail and read its terminal state: done, failed with a reason, or Expired past its lane budget.
2. Expired while the device was asleep or the link was down is a timing fact, not a device fault. Re-issue once, after the pre-flight check passes, if the task still stands.
3. Done but the world looks unchanged: verify with an independent read (status query, screenshot, state re-read). The verification method can be the broken part; a media session, for example, can report a ghost instead of the real playback. This includes launches and deep links: a delivered intent proves the app received it, not that the requested content loaded, so confirm the title on screen before reporting success. Media metadata can also belong to a different app than the foreground one, and its position and duration fields can contradict each other; when they do, report the playback state as unknown instead of computing a progress figure.
4. Failed with an explicit reason: fix that reason. Do not retry the identical command against the identical state.
5. No record at all: the command never reached an executor. Check the claiming leg (above) rather than the device.

## Wake-specific traps

- Wake checks cap at a couple of polls; the deep shell can hang against a sleeping device. A hung check is evidence of sleep, not a reason to keep the check running.
- Do not blame the session keeper, a standby setting, or any single component for a wake failure without a test that isolates it. Several plausible causes in this system are explicitly unproven; say "unproven" when it is.
- A partial success (TV on, audio playing, but a later volume or mute request garbled) is a partial success: report exactly which steps verified and which did not, with the verified end state.

## Noise you should ignore

- Repeated identical media notifications while the owner is watching something are expected noise, not events to report.
- A single disconnect event is weather, not news. A pattern (repeated flapping, both links down, a failure during a scheduled task) is news.

## When to stop and report

- After one verified retry, report: what state you read, what the audit trail says, what you tried once, and what remains unproven. Offer the owner the physical options (reconnect tap, force-close and reopen, power button) instead of simulating them with more commands.
- Never escalate to panic, re-pairing, factory settings, or credential rotation as troubleshooting. Those are owner decisions with re-pairing costs.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.
- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.
