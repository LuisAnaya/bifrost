# Control a Phone Through Bifröst

Read the Bifröst core skill first. The host phone is the owner's personal device, so this skill is mostly boundaries: everything here runs under permission, in the open, one verified action at a time.

## Permission gate

- Every action aimed at the phone itself needs the owner's permission before it, each time. Permission for one session, one app, or one action does not carry to the next.
- TV and other device actions that merely transit the phone do not need this gate unless the owner has said otherwise for that device.
- The camera needs its own permission, per session. A PIN or unlock code is given in the moment, used once, and never stored, written down, or repeated back later.

## Unlock and first moves

- Wake the phone, then work through its lock screen as the owner directs: biometric when offered, PIN only as above.
- Do wake, swipe, and tap as one continuous movement when driving the lock screen; pausing mid-sequence lets the screen re-lock or the gesture time out.
- A covered proximity sensor eats injected input. If taps and swipes suddenly do nothing on an awake, connected phone, suspect a covered sensor or case flap before suspecting the bridge, and ask the owner to reposition the phone uncovered.

## Screenshot-driven navigation

- Read a fresh screenshot before every decision. Take one action per screenshot cycle and never repeat a tap blindly; dialogs re-render and content scrolls under a repeated tap.
- Captures may come back at a reduced resolution. If the capture size differs from the real screen size, scale both axes by the same ratio before sending any coordinate. Sending capture coordinates as-is lands touches offset toward the top-left and makes working buttons look dead.
- For buttons in the bottom strip of the screen, use a short stationary press (a swipe from the point to itself, held briefly) instead of a plain tap; plain taps misdeliver in that strip in several apps.
- Crop and enlarge a screenshot region when text or a dialog is too small to read at full size, instead of guessing at it.

## What the bridge can and cannot see

- Depending on the permissions the owner has granted, the bridge can expose things such as notifications, calendar, contacts, call log, alarms the agent itself created, reminders, battery and network state, and location.
- It cannot read inside other apps. It sees their notifications, not their content. Do not claim you read a message, a chat, or an in-app page when all you received was a notification.
- Alarms or entries created by the owner inside apps are generally not visible; only agent-created items are. Absence in the bridge view is not proof the owner does not have one.

## Network notes

- The phone's relay leg works on mobile data; reaching the phone as a LAN bridge, and reaching LAN devices through it, needs the phone on the home Wi-Fi.
- A Wi-Fi adapter session to a device's own access point can drop the phone's home Wi-Fi entirely on phones without the relevant concurrency support, pushing the relay leg onto mobile data for the duration. Expect it, warn the owner, and prefer Bluetooth serial when it exists (see the lights and BLE skill).
- A VPN-style overlay network on the phone is a backup route only, on the owner's instruction, and goes off again once the relay is healthy. Some games and services treat such overlays as a ban risk; never leave one running by default.

## Stop and ask the owner when

- Always, before the first phone-aimed action of a session.
- Before opening the camera, entering any code, sending anything from the phone, or changing any phone setting.
- When an app shows a payment, a verification code entry, or a sign-in you were not explicitly sent to complete.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.
- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.
