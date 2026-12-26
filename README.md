# 3DS Input Redirection Client for Android
Port of https://github.com/fvig2001/InputRedirectionClient3DS (MIT; packet encoding from cc3dsfs).

Build: open in Android Studio, or push to GitHub and download the APK from the "apk" Actions run.
Use: enter the target 3DS IP (and the cc3dsfs PC IP for the mirror), then Connect.
Screens: pick which 3DS screen goes on the main and on the external display (for an Ayn Thor: Main = Top,
External = Bottom; start the app on the top screen). Tick "Consolizer (bottom)", "(top)" and "(audio)" for what
cc3dsfs should send; "Audio output" picks where the sound plays. They need the cc3dsfs connection and a cc3dsfs build that supports them; cc3dsfs must not run with --no_audio.
Microphone: tick "Send microphone to consolizer" (needs the cc3dsfs connection) and set the volume. In cc3dsfs, pick
the output under Input Redirection > Mic Output, and cable that output to the console's mic input.
Joy-Cons: pair both in Android's Bluetooth settings, then use "Set up Joy-Cons" once.
Leave: Up + L + Start, or Back. HOME on target: L + R + Start, or the controller's mode button.
