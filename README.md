# NodeMax

Turns an Android phone into a node: traffic from your own NodeMax server goes out through the phone's connection.

## Download

Latest APK: https://github.com/amitverma7403-sketch/proxyyyyyyyyyyy/releases/latest

Install `NodeMax.apk`, enter your name and mobile number, tap Connect and answer "Allow" when Android asks about running in the background.
Later versions install from inside the app, so there is no need to uninstall anything.

## What the app does

While connected, internet traffic sent by the NodeMax server passes through this phone and leaves from its IP address.
It uses mobile data or Wi-Fi: every byte comes in and goes out again, so data use is about twice the traffic carried.
You choose when to connect and can disconnect at any time.

## How it works

- `Link.java`: one HTTPS connection to the server carries everything. It has no timers, so the phone sleeps when idle.
- `NodeService.java`: the background service. The app contains no other programs and asks for no location, SMS, contacts or accessibility access.
- `KeepAlive.java`: brings the service back after a swipe from recents, a crash or a reboot.
- `Updater.java`: checks GitHub Releases through the server, verifies the file and installs it.
- `App.java`: `COMMERCIAL = false` hides balance and payouts. The screens are still in the code.

## Tests

Push to a branch called `test/anything` to run the app on Android 11, 14 and 15 emulators (`ci/drive.py`).

## Security

- HTTPS only; user-installed certificates are not trusted by the app.
- The phone never connects to private or local addresses, so nobody can reach your home network through it.
- Release builds are signed with one fixed key. Check with `apksigner verify --print-certs NodeMax.apk`.
