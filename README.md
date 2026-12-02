# DLNA Radio

A minimal Android remote control for an internet radio: the phone hands a station URL to a DLNA speaker on the LAN, and the speaker pulls the stream and plays it by itself.
The phone is only a remote, so playback continues on the speaker after the screen is off or the phone is locked, and the phone uses almost no data or battery.

## Features

- Add / long-press to delete a station URL, persisted as JSON in SharedPreferences
- Local playback (no DLNA device needed) supports both `.mp3` and `.m3u8` (HLS) URLs
- SSDP discovery of DLNA MediaRenderers (DLNA speakers) on the LAN, one-tap connect / disconnect
- Tap a station = SetAVTransportURI + Play; Resume / Pause / Stop go through AVTransport SOAP
- Foreground service plus a persistent notification, so the system does not kill it when the screen is off
- Pure Java, no third-party DLNA framework, only okhttp and the system XML parser

## Project layout

```
DLNA-Radio-App-EN/
├── .github/workflows/build.yml     Build the APK in the cloud with GitHub Actions
├── .gitignore
├── settings.gradle
├── build.gradle
├── gradle.properties
└── app/
    ├── build.gradle
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/dlnaradio/app/
        │   ├── MainActivity.java
        │   └── DlnaService.java
        └── res/
            ├── drawable/ic_radio.xml
            ├── layout/activity_main.xml
            └── values/strings.xml
```

## Build the APK with GitHub Actions (recommended, nothing installed locally)

The project does not ship the gradle wrapper binary jar, so build.yml uses
`gradle/actions/setup-gradle` to install Gradle 8.5 on the fly; no `gradlew` is needed.

```bash
cd DLNA-Radio-App-EN
git init && git add .
git commit -m "DLNA radio EN v1.1.1"
git branch -M main
git remote add origin https://github.com/your-username/dlna-radio-en.git
git push -u origin main
```

Repository page -> Actions -> latest run -> Artifacts at the bottom -> download `dlna-radio-apk`,
unzip it to get `app-debug.apk`, copy it to the phone and install.

## Local build (optional)

```bash
sudo snap install android-studio --classic    # or install Gradle 8.5 + Android SDK 34 yourself
cd DLNA-Radio-App-EN && gradle assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

## Station URL

It has to be an address the speaker can reach directly, for example the output of a transcoder server:

```
http://192.168.50.201:8080/abcnorthtas.mp3
```

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| No speaker found | AP isolation / client isolation is enabled on the router and must be turned off; the phone and the speaker must be on the same subnet |
| The speaker is not in the list | Some models only support their own casting protocol instead of standard DLNA; enable casting / DLNA receiving in the speaker app |
| Connected but silent | The speaker and the transcoder server are on different subnets, or you entered a mapped address that only the phone can reach |
| No notification on Android 13+ | Allow the "Notifications" permission on first launch; the foreground service relies on it to stay alive |
| Playback stops after the screen is off | Set this app battery policy to "Unrestricted" and disable battery optimisation |

## v1.1 changelog

- Fixed: the status line no longer drops back to "Idle" after the app is sent to
  the background and brought back to the front.
  Root cause: `onServiceConnected()` unconditionally ran
  `tvStatus.setText(svc.isConnected() ? "Device ready" : "Idle")`, and that
  callback fires again on every re-bind, so a station that was still playing got
  overwritten with "Idle".
  Fix: a single `refreshStatus()` helper now owns the status line. It reads the
  real state (local ExoPlayer name + play/pause flag, or the renderer's current
  station + play/pause flag) and is called from `onServiceConnected()`,
  `onResume()` and after every playback state change.
- Added: `DlnaService.getCurrentStation()` / `isRemotePlaying()` so the activity
  can ask the service what is actually going on.
- Note: the local player still lives in the activity, so if the system destroys
  the activity while in the background, local playback stops with it (the DLNA
  path is unaffected). The Chinese local-playback build keeps the player inside a
  foreground service and therefore survives activity destruction.

## Technical notes

- SSDP: `M-SEARCH` multicast to `239.255.255.250:1900`, ST is
  `urn:schemas-upnp-org:device:MediaRenderer:1`; take `LOCATION` from the 200 OK,
  then HTTP GET the device description XML and parse `friendlyName` together with the AVTransport `controlURL`.
- A relative controlURL is completed into an absolute address using the `host:port` of the LOCATION.
- SOAP header `SOAPACTION: "urn:schemas-upnp-org:service:AVTransport:1#Play"`;
  the whole DIDL-Lite metadata is XML-escaped once before being put into `CurrentURIMetaData`.
- The audio stream never passes through the phone, so data and battery cost while playing with the screen off is negligible.
