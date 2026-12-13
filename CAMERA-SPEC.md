# Bifröst camera support: spec

Goal: control a Wi-Fi PTZ camera from Bifröst and show its
image on the user's other screens (TV, phone; a PC consumes the
stream address directly and needs nothing built).

## Device assumptions

The design targets ONVIF cameras with an RTSP stream:

- ONVIF (device, media, events, imaging and PTZ services) with
  WS-Security digest authentication, enabled on the camera.
- RTSP with an H.264 video track; stream paths are discovered
  through ONVIF GetStreamUri, never hardcoded.
- Some cameras keep their ONVIF service off until a local-access
  password is set in the vendor app; some do not gate their RTSP
  stream with that password. The client therefore treats the
  two lanes independently: ONVIF always authenticates, RTSP is
  used exactly as the camera offers it.
- Firmware support varies per action: a camera may advertise a
  snapshot address that never answers, or answer preset calls
  with ActionNotSupported. The client surfaces the camera's own
  fault text; snapshots then fall back to grabbing a frame from
  the RTSP stream (the video lane below).

## Architecture

Two lanes, both served by the phone on the local network:

- Control lane: a CameraClient inside the app speaks ONVIF
  (digest auth, hand-rolled SOAP like the CastClient's
  protobuf) to the configured camera host only. Actions:
  configure, info, profiles, snapshot (returns the JPEG),
  ptz (continuous move, stop, goto preset, list presets),
  stream_url. Exposed as POST /camera (direct) and kind
  "camera" (relay), mirroring /cast.
- Video lane: an RTSP-to-HLS remuxer inside the app. It pulls
  the camera's RTSP stream (RTP over TCP interleaved), copies
  the H.264 bitstream untouched into fMP4 HLS segments (no
  re-encode: cheap in CPU; the work is protocol code, not
  compute) and serves playlist + segments through the
  MediaServer pattern (token path, LAN only). The TV plays it
  through the existing Cast load; the phone can play the same
  HLS or show refreshed snapshots. Expected latency 4 to 8 s.
  Audio is dropped in v1; AAC transcoding via MediaCodec is a
  possible later add.

Camera configuration (host, password) lives in the app like the
TV endpoint does; the password is stored with the app's other
secrets and never leaves the phone except to the camera itself.

## PR plan

- PR D1: CameraClient (ONVIF control + snapshot), /camera +
  kind "camera", agent-side configure action (the in-app
  settings screen follows in D2 with the viewer), bridge.py
  cam commands. Live tests: info, snapshot delivered to chat,
  a PTZ move and a preset round trip.
- PR D2: RTSP-to-HLS remuxer + serving; "show on TV" loads
  the HLS on the Default Media Receiver; phone snapshot
  viewer (refreshed stills) and camera settings in the app.
  Live tests: camera live on the TV for several minutes,
  latency noted, stop leaves everything clean.

## Additions decided 2026-12-13 (same PR)

- Pairing and presence in the app: WS-Discovery scan, a
  pairing form (address, user, password, a real test read),
  and a camera card in Devices. The card's "Show on device"
  action lets the user pick the target screen: the TV (Cast),
  this phone (in-app viewer over the same HLS), or a PC (the
  stream address, which desktop players and browsers with
  HLS support open directly).
- The stills viewer was the proof, not the goal: the video
  lane ships as live HLS (above) so the picture is fluid.
- Audio: the camera's microphone track can ride the HLS after
  a G.711-to-AAC transcode on the phone. Transmitting audio
  TO the camera's speaker is gated on a live experiment: the
  ONVIF media service may not implement audio outputs at all
  (some firmwares answer ActionNotSupported), and the RTSP
  backchannel may not be advertised; if neither standard door
  opens, speaker output stays a vendor-app feature and is
  documented as such.

Out of scope: recording/NVR features, motion-event push
(the events service exists; a later PR could poll it),
two-way audio, accessing the camera from outside the LAN.
