# Vigil security

This page explains how Vigil protects your cameras and recordings, in plain terms, with pointers to the code so anyone can check it.

## How it works

Vigil turns spare phones into cameras. People, pets, vehicles and sounds are recognised on the camera phone itself with Google MediaPipe models bundled in the app (`assets/`).

## What goes where

- **Live view and talk-back** use WebRTC, a direct, encrypted link between your phones (DTLS-SRTP).
- **Clips and pairing** use a "Vigil" folder in your own Google Drive, reached with the narrowest Google permission (`drive.file`: only files Vigil made). There is no Vigil server holding your video.
- **The update check** reads torusapps.com's app list and checks its Ed25519 signature before trusting it (`TorusLinks.kt`).

## Protections

- Each phone has a role: full control or view only.
- Privacy masks black out areas so they are never recorded, and sound recording is a per-camera choice.
- An optional fingerprint or PIN lock guards the app, screens are hidden from screenshots, and Android backup is switched off.

## Permissions

Camera and microphone (watching and talk-back), location (optional arming when you leave home, using an Android geofence on the phone), internet (Drive and live view), a foreground service and notifications, drawing over other apps (to bring a camera back after the phone restarts), starting after a restart, and fingerprint (optional). No adverts, trackers or analytics.

## Check the APK matches this code

Every release is checked automatically: the **Verify release** workflow builds Vigil from this source and compares every file inside the published APK with its own build. The only files allowed to differ are the signature files, which only the original signing key can make, and Android's start-up speed hints in `assets/dexopt/`, which the build tools write slightly differently on each machine. You can run the same check yourself with `.github/verify_apk.py`.

## Reporting a problem

If you find a security problem, please email **hello@torusapps.com** with "Vigil security" in the subject, rather than opening a public issue. Reports are read by the developer, and confirmed issues are fixed and credited (with your permission) on torusapps.com.
