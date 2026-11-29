# Shizuku support

This fork adds an optional Shizuku mode on top of Klick'r / Smart AutoClicker. Everything is off by default; turn
things on in the app **Settings** (bottom of the list).

| Setting | What it does |
|---|---|
| Click with Shizuku | Clicks/gestures are sent as touches through commands run as the shell user (Shizuku), instead of the accessibility service. They are not cancelled when you touch the screen, so you can use a joystick while the auto clicker clicks. |
| Use system input events | Fallback backend. Default is writing raw multitouch events to the touchscreen node (the `sendevent` way). This one injects Android input events (the `input` way) instead. |
| Capture the screen with Shizuku | The image detection gets its frames from a mirror display created by a helper service started by Shizuku: no "start recording" prompt. Android 11+. Needs Shizuku to be able to start user services, which some devices can't do (the status row tells). |
| Keep the accessibility service enabled | A small shell script (it survives the app being killed) checks every 5 s that the accessibility service is enabled, and enables it again if the system disabled it. |

The accessibility service is still needed: it hosts the overlay and the whole app lifecycle. Shizuku only replaces
how touches are sent, how the screen is captured, and keeps the service enabled.

## Setup
1. Install and start Shizuku (https://shizuku.rikka.app), keep it running.
2. Open Settings in this app, tap the **Shizuku** row, grant the permission.
3. Enable the options you want.

## Building without a PC
Run the **Build Shizuku APK** workflow from the *Actions* tab of your fork, then download the APK from the run's
artifacts (debug signed, installable as is).
