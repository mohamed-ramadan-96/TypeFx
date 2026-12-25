# TypeFx

An LSPosed module that adds typing animations, a ghost trail, deletion particles and a smooth caret to text fields.

## Features
- Typing animation with adjustable duration, size, drop, opacity and bounce
- Arabic and other RTL text: letters keep their joined form and animate in place, including ligatures such as lam-alef
- Ghost trail
- Deletion particles: dots, squares or sparks, in text, accent or rainbow colors
- Smooth caret
- One-tap styles (Subtle, Default, Bouncy, Chaos) and a Strength slider that makes every effect calmer or stronger
- Live preview, built-in presets, and save/load preset files
- Per-app switches, including a separate switch for the Compose overlay (Instagram, Threads and similar apps)
- Diagnostics page with a one-tap bug report
- Fail-safe: if the hooks keep failing in an app, TypeFx switches itself off there until the app restarts
- Optional update check against GitHub releases
- Master on/off switch

## Screenshots

<p align="center"><img src="screenshots/banner.jpg" width="100%" alt="TypeFx"></p>

<p align="center">
  <img src="screenshots/home.jpg" width="30%">
  <img src="screenshots/typing.jpg" width="30%">
  <img src="screenshots/trail.jpg" width="30%">
  <img src="screenshots/particles.jpg" width="30%">
  <img src="screenshots/caret.jpg" width="30%">
  <img src="screenshots/apps.jpg" width="30%">
  <img src="screenshots/per-app.jpg" width="30%">
  <img src="screenshots/diagnostics.jpg" width="30%">
  <img src="screenshots/presets.jpg" width="30%">
</p>

## Requirements
- Android 9 or newer
- Root with LSPosed (a version that supports the modern libxposed API)

## Setup
1. Install the APK from the Releases page.
2. In LSPosed › Modules › TypeFx, enable it and tick your apps.
3. Force-stop those apps once. After that, settings apply live.

## Upgrading
- From 1.0 or 2.x: 3.0 and newer use a new package name (`io.github.urboiijeyem.typefx`). Uninstall the old TypeFx first, then install the new one and tick your apps again.
- From 3.0: install 4.0 over it. Your settings stay.

## Telegram Channel
Join my Telegram channel to get notified as soon as a new release is available:
https://t.me/TypeFxOfficial

## Feedback
Open an issue with your device, Android version, the app affected and what happened. The Report a bug button in the app copies most of this for you.

Made by: Jeyemz
