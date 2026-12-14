# Shizuku support

This fork adds an optional Shizuku mode on top of Klick'r / Smart AutoClicker. Everything is off by default; turn
things on in the app **Settings** (bottom of the list).

| Setting | What it does |
|---|---|
| Click with Shizuku | Clicks/gestures are sent as touches through commands run as the shell user (Shizuku), instead of the accessibility service. They are not cancelled when you touch the screen, so you can use a joystick while the auto clicker clicks. |
| Use system input events | Fallback backend. Default is writing raw multitouch events to the touchscreen node (the `sendevent` way), which many phones forbid. This one injects Android input events instead, as coming from the touchscreen, and follows your own fingers (by reading the touchscreen node, which is allowed) to send them along with its own: Android sees one touch with an extra finger instead of a second device. |
| Take over the touchscreen (experimental) | While gestures are played, a helper process (run as the shell user, started with app_process) grabs the touchscreen so Android no longer sees it, reads your touches and sends them to Android together with the auto clicker ones, as a single device. Your drag survives the clicks. The helper gives the touchscreen back by itself: when the clicking stops, or when the app stops answering. |
| Capture the screen with Shizuku | The image detection gets its frames from the `screencap` command, run through Shizuku: no "start recording" prompt. Slower than the normal recording (a few images per second). |
| Keep the accessibility service enabled | A small shell script (it survives the app being killed) checks every 5 s that the accessibility service is enabled, and enables it again if the system disabled it. |

The "Volume down backup stop" option (experimental, off by default) also reads the volume down key from the input nodes.

The accessibility service is still needed: it hosts the overlay and the whole app lifecycle. Shizuku only replaces
how touches are sent, how the screen is captured, and keeps the service enabled.

## Setup
1. Install and start Shizuku (https://shizuku.rikka.app), keep it running.
2. Open Settings in this app, tap the **Shizuku** row, grant the permission.
3. Enable the options you want.

## Building without a PC
Run the **Build Shizuku APK** workflow from the *Actions* tab of your fork, then download the APK from the run's
artifacts (debug signed, installable as is).
