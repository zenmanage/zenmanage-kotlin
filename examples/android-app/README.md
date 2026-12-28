# Android Integration Example

This sample app shows how to integrate Zenmanage Kotlin SDK in an Android project with SharedPreferences caching.

## What it demonstrates

- SDK initialization with ConfigBuilder
- SharedPreferencesCache wiring
- Context-based flag evaluation
- Reading flags on `Dispatchers.IO`, because the SDK never loads the rules on the main thread

## Prerequisites

- Android Studio Ladybug or newer
- Android SDK platform 35 installed
- JDK 17+

## Configure token

Provide a mobile or server token using one of these options:

1. Environment variable:

   export ZENMANAGE_ENVIRONMENT_TOKEN=mob_your_mobile_key_here

2. Gradle property:

   Add this to your local gradle.properties file:
   zenmanageToken=mob_your_mobile_key_here

## Run in Android Studio

1. Open the folder examples/android-app in Android Studio.
2. Sync Gradle.
3. Run app on an emulator or device.

## Run from command line

./gradlew :app:assembleDebug

## Device tests

`app/src/androidTest` runs the SDK on a device against a fake API on the device itself, so it needs no key or network. With an emulator or device connected, from the repository root:

./gradlew -p examples/android-app :app:connectedDebugAndroidTest

## Notes

- The sample uses includeBuild("../..") so the app depends on your local SDK source without publishing.
- By default it evaluates the new-mobile-experience flag for a fixed demo user context.
