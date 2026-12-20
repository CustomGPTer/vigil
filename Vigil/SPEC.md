# Vigil — build specification

Package `uk.jj.vigil` · minSdk 29 (Android 10) · one APK, role chosen on first run.
Original app. Not a copy of any other camera app.

## Locked decisions (15 Nov 2026)

| # | Topic | Decision |
|---|-------|----------|
| 1 | Name | Vigil |
| 2 | Audience | Friends and family; each signs in with own Google account, clips to own Drive; 100-user unverified cap |
| 3 | Uses | Inside home, outside home, baby or pets, site cabin or compound |
| 4 | Oldest camera phone | Android 10 |
| 5 | Single-phone mode | Clips to Drive + live view and alerts in a web browser |
| 6 | Live link | Direct phone-to-phone (WebRTC) |
| 7 | Fallback | Near-live snapshots through Drive when the direct link fails |
| 8 | Google setup | Default = Drive + sign-in only. Connection mode changeable in Settings; user may add own Firebase key (instant alerts, faster connect). Billing is the user's own Firebase plan |
| 9 | Recording | Event clips to Drive + rolling non-stop recording on the camera phone |
| 10 | Clean-up | Delete after 30 days (changeable); starred clips kept |
| 11 | Quality | 1080p clips; live adapts to the connection |
| 12 | Clip length | 5 s pre-roll, runs until movement stops, 2 min cap |
| 13 | Detection | Motion + person, pet, vehicle (on device) |
| 14 | Sound | Specific sounds: smoke/CO alarm, glass break, baby cry, dog bark, shouting |
| 15 | Zones | Zones, direction tripwires, linger / absent / motion-stopped |
| 16 | Arming | Manual + weekly schedule + optional location auto-arm |
| 17 | Alert speed (default mode) | Always-on checker, 10–15 s |
| 18 | Alert style | Snapshot alerts; chosen types break through silent; bundling within a minute |
| 19 | Deterrents | Siren, torch flash, spoken warnings (built-in + own recording); optional automatic rule, off by default |
| 20 | Talk | Hold-to-talk + open two-way call + quick phrases |
| 21 | Night | Auto low-light boost, optional torch on detection, slow-shutter night mode |
| 22 | Cameras | Up to 4, 2×2 grid |
| 23 | Sharing | Invite Google accounts per camera: view only / full control |
| 24 | Playback | 24 h timeline with type marks and filters + daily time-lapse |
| 25 | Camera screen | Black after 30 s, tap to wake |
| 26 | Phone health | Warn (unplugged, low battery, hot, low storage, offline) + self-protect when hot |
| 27 | Staying on | Auto-restart after reboot/crash/update + PIN to stop or change settings |
| 28 | Tamper | Moved, lens covered, offline; last frame saved |
| 29 | Modes | Baby monitor, Pet cam, Vehicle and parking guard |
| 30 | Shortcuts | Home-screen widget + quick-settings tile |
| 31 | AI helper | User's own key, off by default |
| 32 | Links out | RTSP on local Wi-Fi + webhooks, both off by default, password protected |
| 33 | App lock | Fingerprint / phone PIN, optional, off by default |
| 34 | Clip format | Plain MP4 in a "Vigil" Drive folder; per-camera optional encryption |
| 35 | Privacy | Masks, pause-when-home, printable CCTV sign — all built, all optional (off until switched on) |
| 36 | Audio in clips | Per camera; default on indoors/baby/pet, off outdoors/site |
| 37 | Look | Dark by default, accent colours from wallpaper, light theme in Settings |
| 38 | Packaging | One app, role picker |
| 39 | Release | Public repo + site + GitHub Releases APK + in-app update check |
| 40 | Build | Built in internal stages, delivered as one complete APK. Must be professional, polished and error free |

## Connection modes (decision 8)

1. **Drive only (default).** Signalling for the direct link is exchanged through small files in the
   Vigil Drive folder; camera polls every few seconds. Alerts reach the viewer through the always-on checker.
2. **Firebase (user's own key).** Signalling through Realtime Database, alerts through push.
3. **Same Wi-Fi.** Local discovery, no cloud needed for live.

In every mode, if the direct link cannot be established the viewer falls back to Drive snapshots.

## Internal stages

1. Camera engine, detection, clips, rolling local recording, Drive upload and clean-up
2. Live view, talk, snapshot fallback, 4-camera grid
3. Alerts, arming, zones, deterrents, tamper, phone health, auto-restart and PIN
4. Timeline, time-lapse, web viewer, sharing, modes, privacy
5. Widget, tile, AI helper, RTSP, webhooks, app lock, encryption, update check, site and release

## Release rules

- Signed with `vigil-release.jks` (alias `vigil`); updates only install over the top with this key.
- Every delivery: unit tests, release build, version and certificate check, metadata scan.
- Parts that have not run on a real phone are listed plainly with each delivery.

## Build log

### Stage 1 — built 15 Nov 2026 (versionCode 1, not released)

Written, compiled, lint clean, 33 unit tests passing, signed release build produced. **Nothing in this
stage has run on a real phone yet.**

- App shell: dark theme with wallpaper accents, role picker, camera permission set-up, camera screen
  (live preview, status pills, arm switch, lens switch, last event, Drive status, 30 s blackout).
- Camera engine: one camera stream fanned out by an OpenGL pipeline to the encoder and preview;
  privacy masks, low-light boost, zoom and date stamp applied in the shader on every output.
- Picture stands upright however the phone is propped (encoder rebuilt when the phone is turned).
- Detection on the phone: movement grid (ignores brightness shifts, lights switching, single-frame
  flicker, masked areas), person / pet / vehicle recogniser limited to where movement is, sound
  recogniser for smoke/CO alarm, glass break, baby cry, dog bark, shouting.
- Recording: 5 s pre-roll ring, event clips until quiet for 6 s or 2 min cap, rolling one-minute
  files with storage cap and free-space guard.
- Drive: sign-in with the narrow "files Vigil creates" permission, `Vigil/<camera>/<date>/` folders,
  resumable upload with retry and back-off, 30-day clean-up that never touches starred clips,
  local copies trimmed once safely uploaded.

### Google and site set-up — done 15 Nov 2026

- Google Cloud project `vigil-514810` ("Vigil"), Google Drive API enabled, no billing, no API keys,
  no service accounts, no test users.
- Sign-in screen: app name Vigil, audience External, published **In production**. Only scope is
  `drive.file` (non-sensitive), so Google's Verification Center reports verification is not required.
  Brand verification has not been done (it needs a domain the owner controls; github.io does not count).
- Android OAuth client "Vigil Android": package `uk.jj.vigil`, release SHA-1
  `3D:57:E9:DE:DF:1D:C0:46:C2:7A:55:B2:32:74:E6:0D:EF:9C:5C:0C`. The app needs no client id in its
  code; Google matches it by package name and signing certificate.
- Public repo `CustomGPTer/vigil`, GitHub Pages from `main` / root:
  https://customgpter.github.io/vigil/ (home, privacy.html, terms.html, 404). Plain HTML and CSS.
  Commits authored "Jonathan Jackson" with the GitHub no-reply address. Contact is the issues link only.
- The site says the app is in development and has no download button yet. Add the button, release
  notes and licences pages at first release. The privacy policy describes the planned first release
  (Drive, direct live link, optional Firebase / AI key / webhooks, update check) and must be re-read
  against the app before release.

Sign-in has not been tried on a phone yet.

Toolchain: Gradle 8.14.3, Android Gradle plugin 8.9.2, Kotlin 2.1.20, compileSdk 35, JDK 17 target.

### Stage 2 — built 15 Nov 2026 (versionCode 1, not released)

Written, compiled, lint clean, 59 unit tests passing, signed release build produced (66 MB with the
live-view library, both phone chip types). **Nothing in this stage has run on a real phone yet.**

- One Google sign-in shared by the whole app (`DriveAccount`), refreshed before it expires.
- Camera "I am here" note in Drive (`Vigil / Vigil system (do not delete)`), rewritten each minute:
  name, armed, recording, battery, picture size, still-picture file, same-Wi-Fi key.
- Direct live link (WebRTC, encrypted end to end, Google STUN for address discovery only). The whole
  description is sent in one message each way, so a link needs two small messages in total.
  - Route 1, same Wi-Fi: viewer finds the camera on the local network and hands the request straight
    to it, signed with a key only the user's phones hold. About a second; works with no internet.
  - Route 2, Drive: request left as a small file; camera looks every 4 s; viewer collects the reply.
- Live picture is the recording picture (masks, date stamp), up to 1280 on the long side, 15 fps.
- Talk: hold-to-talk, open two-way call, mute, and quick phrases spoken by the camera phone.
- Viewer controls over the link: torch, switch lens (arm/disarm message is handled camera-side; the
  button comes with Stage 3).
- Snapshot fallback: when no direct link can be made the viewer asks for stills; camera sends one
  every 3 s through Drive; viewer keeps retrying for live every minute.
- Viewer home: up to 4 cameras, 2 × 2 grid, latest still, online / recording / disarmed / offline,
  battery, "last seen". Remembered between launches.
- Timing never depends on either phone's clock: ages are worked out from Google's clock, requests
  are timed from when the camera first sees them.

Not built yet from the Stage 2 list: the connection-mode setting (Automatic / Same Wi-Fi only /
own Firebase key) and the own-Firebase-key route. They need the Settings screen, which comes with
Stage 3.

Needs a two-phone test before it can be trusted: live picture orientation and smoothness, sound both
ways, the microphone being shared between live view and sound detection, loudspeaker volume on the
camera phone, link set-up on mobile data, and the same-Wi-Fi shortcut on a home router.

### Stage 3 — built 15 Nov 2026 (versionCode 1, not released)

Written, compiled, lint clean (0 errors, 0 warnings), 100 unit tests passing, signed release build
produced. **Nothing in this stage has run on a real phone yet.**

- Arming: manual switch, weekly timetable (periods may run past midnight), arm-when-away. With a
  timetable or arm-when-away on, the manual switch wins only until the automatic answer next changes.
- Arm-when-away: the viewer phone marks home once; Android watches for leaving and arriving
  (geofence, 100 to 500 m). Cameras are told only "home" or "away" through a small note in Drive.
  Anyone at home counts as home. The location itself never leaves the phone.
- Zones: watch areas, ignore areas, privacy masks and tripwires drawn on the camera's picture
  (up to 8 of each). Tripwires count either way or one way; the arrow shows which.
- Behaviour alerts: person lingering, nobody seen for N hours, steady movement stopped.
- Alerts: the camera leaves a small alert note and picture in Drive; the viewer's always-on checker
  looks every 12 s and shows a picture notification. Alerts from one camera within a minute are
  bundled. Per camera, each type can be on, off, or critical (own channel, alarm sound). Viewer also
  raises "camera offline" itself when a watching camera has been silent for 5 minutes.
- Deterrents: siren (30 s), torch flash, spoken phrase, by hand from live view; optional automatic
  reaction (off by default) per type, night-only option, at most once every two minutes.
- Tamper: camera moved (accelerometer), lens covered (off by default indoors). Phone health:
  unplugged, low battery, overheating, storage nearly full. When hot the camera lowers frame rate,
  picture size and detection rate by itself.
- Restart: after a reboot or app update the camera carries on. Android 14 and later need "display
  over other apps" to do that unattended; otherwise a "tap to resume" notification is shown. A phone
  with a screen lock restarts once it is first unlocked.
- PIN (4 to 8 digits, stored only as a salted hash): needed on the camera phone to stop, disarm,
  switch lens or open settings.
- Settings screens: camera settings (same screen on the camera phone and, remotely, from a viewer),
  camera-phone settings with a set-up checklist, viewer settings (alerts, home, connection mode,
  theme). Live view gained arm/disarm, siren and flash, which also work with no direct link.
- Connection mode setting: Automatic, or Same Wi-Fi only (live video only on the camera's Wi-Fi).

Not built: the own-Firebase-key route (decision 8, third mode), the "own recorded voice" deterrent
(spoken phrases use the phone's built-in voice), slow-shutter night mode, sign-out button.

Needs a two-phone test before it can be trusted: alert delay with the viewer phone asleep (Android
may hold the checker back unless battery saving is off for Vigil), critical alerts through Do Not
Disturb, geofence arming on arrival and departure, siren and spoken warning volume, restart after
reboot on Android 14 and later, lens-covered alerts when lights are switched off, drawing zones on
small screens.

### Stage 4 — built 15 Nov 2026 (versionCode 1, not released)

Written, compiled, lint clean (0 errors, 0 warnings), 122 unit tests passing, signed release build
produced. The web viewer passes 21 checks in a headless browser against a stand-in for Google Drive.
**Nothing in this stage has run on a real phone or against a real Google account yet.**

- Recordings (viewer): one day at a time, back as far as clips are kept. A 24-hour strip marks every
  event, coloured by kind; tap a mark or a row to play. Filters: people, vehicles, animals, sounds,
  starred. Clips are fetched once, then kept on the phone (up to 400 MB) so replay is instant.
  Player: scrub, star (never auto-deleted), share to another app, delete.
- Clips in Drive now carry the camera's calendar day, so a day is one request. The label holding
  event types is capped to fit Drive's 124-byte limit (most important types kept).
- Daily time-lapse: one 1280-pixel picture a minute while watching, kept on the camera phone; after
  midnight they become a one-minute film (24 fps) in that day's Drive folder and the pictures are
  cleared. Survives restarts. Nothing is kept while "pause when home" is in force. Can be turned off.
- What a camera is for: Inside, Outside, Baby monitor, Pet cam, Vehicle guard, Site. Each sets its
  own detection, sounds, alerts and critical alerts, and has its own ready-made phrases.
  Baby monitor adds Listen: screen dark and dim, sound carries on, tap to see the picture.
- Pause when home (off by default): with a phone at home nothing is detected or recorded, the
  rolling recording stops, and stills are only sent when a viewer asks. Live view still works.
- Privacy masks have their own entry under Privacy (same drawing screen as zones).
- CCTV sign: A4 "CCTV in operation" sign with operator, contact and purpose; preview, print, share
  as PDF. In the main settings of both camera and viewer phones.
- Web viewer (site page `view/`, not published yet): Google sign-in in the browser, camera grid,
  live video with sound through the same link the app uses (stills when a link cannot be made), arm
  and disarm, siren, torch flash, type-to-speak, recordings by day with time-lapse, star, save,
  delete, and alerts while the page is open (optionally as browser notifications). Needs a Web
  sign-in identity in the Google project before it can be switched on; that is a release step.

Sharing with roles (decision 23) could not work as first specified. Google's narrow Drive permission
(`drive.file`) is per person: one person's copy of Vigil can only see files that same Google
account's copy of Vigil created, so a folder shared to someone else's Google account stays invisible
to their Vigil. The user chose "roles per phone" instead (15 Nov 2026), now built:

- The household signs Vigil in to one Google account. Each viewer phone joins a list kept in Drive
  (one small file per phone). The first phone has full control; later ones start as view only.
- View only: watch, listen, play and share recordings. No arming, talking, siren, torch, lens,
  settings, starring or deleting. The viewer hides those controls and never offers its microphone;
  the camera also ignores instructions and settings changes from a view-only or unknown phone.
- Roles are changed, phones renamed or removed, from any full-control phone or from a camera
  phone's settings (behind its PIN). At least one phone must keep full control.
- Limits, stated in the app: roles are guard rails kept by the app, not a lock against someone who
  knows the account password; the web viewer always has full control.

Also not built: playing the camera phone's rolling recording from a viewer (it stays on the camera
phone), talk-back in the web viewer (listen only).

Needs a two-phone test before it can be trusted: the still capture used for the time-lapse, the
time-lapse film on different phones' encoders, clip playback of the phone's own recordings, printing
the sign, pause when home with the geofence, and the web viewer against a real camera.

### Stage 5 — built 15 Nov 2026 (version 1.0, versionCode 1)

Written, compiled, lint clean (0 errors, 0 warnings), 154 unit tests passing, signed release build
produced. The web viewer passes 28 checks in a headless browser against a stand-in for Google Drive.
**Nothing in this stage has run on a real phone or against a real Google account yet.**

- Fix carried back to earlier stages: privacy masks are now blacked out on still pictures too
  (alert pictures, clip thumbnails, the stills viewers see). Before, only video was masked.
- Widget and quick-settings tile: armed state and one-tap arm/disarm. A view-only phone gets no
  button; a camera phone with a PIN cannot be disarmed from outside the app.
- App lock (viewer): fingerprint, face or the phone's own PIN before anything is shown; locks again
  after a minute in the background; hidden from the recent-apps picture. Uses Android's own prompt.
- Clip encryption (per camera, set on the camera phone): clips, thumbnails and time-lapses sealed
  with AES-256-GCM in 1 MB pieces; key from a passphrase (PBKDF2-HMAC-SHA256, 150,000 rounds) that
  is typed on each phone and never stored in Drive. Viewer and web viewer open them once the
  passphrase is entered. Alert pictures are not sent while encryption is on. The home-screen still is
  not encrypted. Format checked against an independent implementation (app, web viewer and a third).
- Local video stream (RTSP, port 8554, user `vigil`): H.264 video only, RTSP over TCP, Digest
  password, answered on the home network only, up to 4 players, stops during "pause when home".
  Tested with a real player (ffmpeg): log-in, 30 frames decoded, wrong password refused.
- Webhooks: on each new alert a short JSON notice (no picture) is POSTed to the user's address,
  signed with HMAC-SHA256 when a secret is set; three tries; never delays the alert itself.
- AI helper (own key, off by default): one still per alertable event, at most one every 15 s, to
  OpenAI, Google Gemini, Anthropic or any OpenAI-compatible address; the model is chosen from the
  service's own list (no model names are built in). The one-line description joins the alert and
  the recording.
- Slow-shutter night mode: after 5 s of darkness the camera is allowed its longest exposures; it
  comes off only when the scene is properly bright again. Effect depends on the phone.
- Own recorded warning: recorded on a viewer (or the camera phone), sent to the camera, played at
  alarm volume by the automatic deterrent and from live view.
- Sign out, daily update check against GitHub Releases (version number only; opens the download
  page, never installs), open-source licences screen with licence texts.
- Site: wording brought in line with the app, privacy policy rewritten where the app changed
  (roles, home/away, time-lapse, extras, web viewer), download section ready behind one switch.
- Google project: Web client "Vigil Web viewer" added (origin https://customgpter.github.io).

Not built (decision 8, third mode): the own-Firebase-key route for faster alerts and link set-up.

Needs a two-phone test before it can be trusted: everything listed under Stages 1 to 4, plus the
widget and tile, the app lock prompt, encrypted upload and playback, the stream in a real recorder,
night mode, the recorded warning, and the web viewer against a real Google account and camera.

## Version 1.1 (15 November 2026)

Changes asked for after the first run on a real phone:

- Uploads on Wi-Fi only: a switch in the camera's Recording settings, off by default. Clips and the
  daily time-lapse wait on the camera phone until it is on Wi-Fi; alerts and their pictures still go
  straight away. The camera screen shows "N waiting for Wi-Fi", and uploading starts the moment
  Wi-Fi returns.
- Signed-out wording: "Not signed in. Clips can't be watched until you sign in", now in a coloured
  box with the Sign in button so it cannot be missed. The same misleading phrase in Settings and in
  the sign-out warning was changed too.
- Clip size: one file is at most about 200 MB (190 MB of picture and sound, then cut on the next
  key frame). Replaces the two-minute limit. A clip still ends six seconds after things go quiet.
  When an event outlasts a file, recording carries on in a new file from the very next frame: no
  gap and no overlap, no second alert, and the finished file uploads while recording continues. A
  ten-minute limit sits beside the size limit so low-quality footage is not held back for long.
- Rolling recording: an Off choice. Switching it off deletes what was kept and frees the space.
  Event clips do not depend on it (their lead-in comes from a five-second buffer in memory).

Found and fixed while checking the 1.0 code:

- A camera left signed out kept every clip for ever and would in time have filled the phone. Clips
  that cannot reach Drive are now limited to 8 GB, oldest dropped first.
- Uploads were sent in one go and started again from nothing if the connection dropped. They now
  go in 8 MB pieces and pick up where they left off.
- If a clip file could not be closed, the camera screen stayed on "recording".
- The viewer's store of downloaded clips was 400 MB, room for only two full-length clips. Now 800 MB.

Still open: the rolling recording cannot be played anywhere in the app; the camera phone has no
list of its own clips; a 200 MB clip has to download in full before the viewer can play it.

Tests: 166 unit tests pass, lint 0 errors 0 warnings. Not yet run on a phone.

## Version 1.2 (15 November 2026)

Version 1.1 was built and handed over as a file but never published; 1.2 carries everything in it.

Reported from the phone: signing in worked, the screen said "Uploading to Drive", nothing arrived.
The clip had been recorded before signing in. Drive held two empty "Vigil" folders made a fifth of
a second apart and nothing else, so the phone reached Drive, made the top folder (twice) and got
no further. The exact reason it stopped there was not established from the code alone. What was
wrong and is now changed:

- The uploader only ran while the camera was watching, inside the camera service. It now runs for
  the life of the app (`VigilApp`), off the main thread, and is woken by sign-in, a new clip and the
  network coming back.
- An upload pass that was cut short left the screen saying "Uploading". The status is now cleared
  whatever happens, and shows the percentage of the clip being sent.
- Several parts of the app asked for the Vigil folder at the same moment after sign-in and each
  made one. They now take turns. Every phone uses the oldest folder of a name; an empty spare
  top folder is deleted.
- No call can wait for ever: every Drive request has an overall time limit, Google sign-in calls
  have a 30 second limit, and an upload that makes no progress gives up and is tried again.
- A failure says what was being done and gives Google's own reason, on the camera screen and in a
  new Upload log (camera phone settings). The log is in memory only and holds no account names.
- One clip that Drive refuses outright no longer holds up the rest.
- A Vigil folder deleted in Drive is made again rather than failing for ever.

Added:

- Largest clip size: 50, 100 or 200 MB (default 200), in the camera's Recording settings. A file is
  cut five per cent short of the chosen size so it always finishes under it.
- Sign in to Google as the last step of camera set-up, shown once, with "Not now".
- "On this phone": a button on the camera screen (and a tap on the last event) lists the clips
  still on the phone and the rolling recording by day and hour, and plays them from the phone.
  The rolling recording plays as one, a minute file at a time, with jumps of 1 and 10 minutes.
  Behind the PIN if one is set.

Tests: 190 unit tests pass, including the real Drive code run against a pretend Drive (folders
found or made once, upload in pieces, resume after a failed piece, no endless loop). Lint 0 errors
0 warnings. Not run on a phone.
