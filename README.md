# Auto Language Converter

An offline text-to-speech engine for Android phones (arm64). It runs ReadSpeaker's
Windows voice engine inside a small Wine runtime on the phone, so nothing is sent
anywhere and nothing needs a connection once a voice pack is downloaded.

114 voices in 50 languages, including two Arabic voices.

## Install

1. Open [Releases](../../releases) and download `AutoLanguageConverter-0.47-arm64.apk`.
2. Tap it. Android asks once to allow installing apps from this source.
3. Settings, Text-to-speech output, choose **Auto Language Converter**.
4. Open the app and download the voices you want; nothing downloads by itself.

Package `com.rs.port`, version 0.47, minSdk 23 (Android 6 and newer), arm64 only.
The only permission is internet, and it is used only to fetch voice packs.

If an older build of this app is installed, uninstall it first: this build is signed
with a new key, so Android refuses to install over the old one. Uninstalling removes
already-downloaded voice packs; download them again afterwards.

## What is in this repository

    source/                              the Android project as built for 0.47
    source/app/                          Java UI, TTS service, manifest, resources
    source/app/src/main/cpp/native_tts.c the JNI bridge that drives the voice worker
    source/app/src/main/assets/port_catalog.json   the voice catalogue
    source/sidecar/                      scripts used to build the Wine runtime and hosts
    source/BUILD-NOTES.txt               how to rebuild, and what was changed
    ReadSpeakerPort-src-original.zip     the project exactly as handed over, with the
                                         246 MB of prebuilt native libraries and the
                                         runtime archive that the APK needs
    AutoLanguageConverter-0.47-arm64.apk  the signed build (also attached to Releases)

The prebuilt binaries are kept out of the browsable tree because they are build
output, not source: `app/src/main/jniLibs/arm64-v8a/*.so` and
`app/src/main/assets/standalone-runtime.zip`. Both are inside the original zip.

## State of this build

Verified on the build: signature (v1, v2, v3), package name, version, minSdk, the
arm64 libraries, and the permission list. Not yet run on a physical phone.
