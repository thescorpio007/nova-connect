# Nova Connect

Watches the saved Wi-Fi networks of an Android device (TV box, phone, tablet) or a Windows PC (32 and 64 bit) and moves
to the best one when the current one fails. Independent app: it does not talk to Nova IPTV or any other app.

## Install
Open the latest release in **Chrome**: https://github.com/thescorpio007/nova-connect/releases/latest

* Android 5 and later: the `.apk`. Then open the app and allow each line in Permissions.
* Windows 10 and 11: the `-setup.exe`. Windows 11 needs Location on and "Let desktop apps access your location".

The app only uses networks already saved on the device. It never reads or stores Wi-Fi passwords.
It never connects to a network without a password; if the device lands on one, Nova leaves it and asks.
Android needs Location on to see network names. On Android phones, when no saved Wi-Fi works, Nova lets go of Wi-Fi so
mobile data is used (it asks first when roaming).
Windows only, off by default: "Combine connections" spreads separate connections over two or more links (Wi-Fi
adapters, cable, tethered phone) through a proxy on this computer. One single download still uses one link.
Nova restarts by itself (Windows: companion process and scheduled task; Android: alarm), and a pause ends after 1 hour.
Android: with Shizuku running, Nova reads the saved list and joins networks whose password you typed once (kept encrypted on the phone).
Android: tutorial PDF inside the app (8.2); a notification asks you to choose by hand when the phone hides the saved list; TEST with Shizuku.
Android test: with Location off it tries the saved networks noted while Location was on (until the phone restarts).
It stays closed after "Exit" on Windows, and cannot restart after "Force stop" on Android.

## History
Android: `Download/NovaConnect`. Windows: `Documents\NovaConnect`. Plain CSV and text files; the app never deletes them.

## Claude connector
Off by default, switches off after 24 hours, every request needs Allow (Allow all when several wait). Answers are removed after 7 days. Private repository only.
Requests: `connect/android/requests/<id>.json` or `connect/windows/requests/<id>.json`, content
`{"tool":"status","args":{}}`. Answers appear in the matching `responses/<id>.md`.
Tools: status, errors, history, performance, report, self_test, speed_test.

Designed by A.HAMROUNI

Android: when no saved Wi-Fi has internet, Nova stays on mobile data (no flip back every 18 s) until Wi-Fi passes 3 checks in a row; an internet answer of 3 s or more counts as a failed check.

Backup: Settings, 06 History and share. One password-locked .ncbackup file (settings, Wi-Fi names and typed passwords, history, reports), same format on Android and Windows. Lock: PBKDF2-HMAC-SHA256 (300000 rounds), AES-256-CBC, HMAC-SHA256.

Android: the floating lamp has no background (outlined text) and shows live download and upload speed (average of the last 3 seconds) (Settings 5.5 switches the speed off).
