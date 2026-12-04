#!/usr/bin/env python3
"""Integrate android-bridge/ Kotlin files, manifest, and Gradle deps into src-tauri/gen/android."""

import pathlib
import re
import shutil

ROOT = pathlib.Path(__file__).resolve().parent.parent
BRIDGE = ROOT / "android-bridge"
ANDROID = ROOT / "src-tauri" / "gen" / "android"
APP_DIR = ANDROID / "app"
JAVA_DIR = APP_DIR / "src" / "main" / "java" / "org" / "opendm" / "app"


def copy_kotlin_files() -> None:
    JAVA_DIR.mkdir(parents=True, exist_ok=True)
    for kt in BRIDGE.glob("*.kt"):
        shutil.copy2(kt, JAVA_DIR / kt.name)
        print(f"Copied {kt.name} -> {JAVA_DIR}")


def patch_main_activity() -> None:
    ma = JAVA_DIR / "MainActivity.kt"
    text = ma.read_text(encoding="utf-8")
    if "OpenDmMediaBridge" in text:
        return

    # Ensure imports
    for imp in ["import android.content.Intent", "import android.os.Bundle"]:
        if imp not in text:
            text = text.replace("package org.opendm.app\n", f"package org.opendm.app\n\n{imp}", 1)

    override_block = """
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    OpenDmMediaBridge.start(this)
    OpenDmMediaBridge.handleShareIntent(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    OpenDmMediaBridge.handleShareIntent(intent)
  }
"""
    # Insert before the last closing brace of class MainActivity
    idx = text.rfind("}")
    if idx != -1:
        text = text[:idx] + override_block + text[idx:]
    ma.write_text(text, encoding="utf-8")
    print("Patched MainActivity.kt")


def patch_manifest() -> None:
    manifest_path = APP_DIR / "src" / "main" / "AndroidManifest.xml"
    text = manifest_path.read_text(encoding="utf-8")

    if "xmlns:tools=" not in text:
        text = text.replace(
            'xmlns:android="http://schemas.android.com/apk/res/android"',
            'xmlns:android="http://schemas.android.com/apk/res/android"\n    xmlns:tools="http://schemas.android.com/tools"',
            1,
        )

    perms = """    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.USE_BIOMETRIC" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.CAMERA" tools:node="remove" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_CONTACTS" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_CALL_LOG" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_SMS" tools:node="remove" />
"""
    if "FOREGROUND_SERVICE_DATA_SYNC" not in text:
        text = text.replace("<application", perms + "\n    <application", 1)

    if 'android:usesCleartextTraffic="true"' not in text:
        text = text.replace(
            "<application",
            '<application\n        android:usesCleartextTraffic="true"\n        android:extractNativeLibs="true"',
            1,
        )

    send_filter = """            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="text/plain" />
            </intent-filter>
        </activity>"""
    if "android.intent.action.SEND" not in text:
        text = text.replace("</activity>", send_filter, 1)

    extra_components = """        <activity
            android:name=".OpenDmBrowserActivity"
            android:exported="false"
            android:theme="@style/Theme.AppCompat.NoActionBar" />
        <activity
            android:name=".OpenDmPlayerActivity"
            android:exported="false"
            android:configChanges="orientation|screenSize|keyboardHidden"
            android:theme="@style/Theme.AppCompat.NoActionBar" />
        <service
            android:name=".OpenDmForegroundService"
            android:exported="false"
            android:foregroundServiceType="dataSync" />
    </application>"""
    if "OpenDmBrowserActivity" not in text:
        text = text.replace("</application>", extra_components, 1)

    manifest_path.write_text(text, encoding="utf-8")
    print("Patched AndroidManifest.xml")


def patch_gradle() -> None:
    # Add jitpack to build.gradle.kts or settings.gradle.kts
    for gradle_file in [ANDROID / "build.gradle.kts", ANDROID / "settings.gradle.kts"]:
        if gradle_file.exists():
            content = gradle_file.read_text(encoding="utf-8")
            if "jitpack.io" not in content and "mavenCentral()" in content:
                content = content.replace(
                    "mavenCentral()",
                    'mavenCentral()\n        maven { url = uri("https://jitpack.io") }',
                )
                gradle_file.write_text(content, encoding="utf-8")
                print(f"Added JitPack to {gradle_file.name}")

    app_gradle = APP_DIR / "build.gradle.kts"
    content = app_gradle.read_text(encoding="utf-8")
    deps_block = """
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
"""
    if "youtubedl-android" not in content:
        content = re.sub(
            r"(dependencies\s*\{)",
            r"\1" + deps_block,
            content,
            count=1,
        )
        app_gradle.write_text(content, encoding="utf-8")
        print("Added Android dependencies to app/build.gradle.kts")


if __name__ == "__main__":
    copy_kotlin_files()
    patch_main_activity()
    patch_manifest()
    patch_gradle()
