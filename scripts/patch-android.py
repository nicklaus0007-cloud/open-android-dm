#!/usr/bin/env python3
"""Integrate android-bridge/ Kotlin files, manifest, and Gradle deps into src-tauri/gen/android."""

import pathlib
import re
import shutil
import urllib.request
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
BRIDGE = ROOT / "android-bridge"
ANDROID = ROOT / "src-tauri" / "gen" / "android"
APP_DIR = ANDROID / "app"
JAVA_DIR = APP_DIR / "src" / "main" / "java" / "org" / "opendm" / "app"

ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"


def a_attr(name: str) -> str:
    return f"{{{ANDROID_NS}}}{name}"


def t_attr(name: str) -> str:
    return f"{{{TOOLS_NS}}}{name}"


def copy_kotlin_files() -> None:
    JAVA_DIR.mkdir(parents=True, exist_ok=True)
    for kt in BRIDGE.glob("*.kt"):
        shutil.copy2(kt, JAVA_DIR / kt.name)
        print(f"Copied {kt.name} -> {JAVA_DIR}")


def patch_main_activity() -> None:
    ma = JAVA_DIR / "MainActivity.kt"
    text = ma.read_text(encoding="utf-8")

    for imp in ["import android.content.Intent", "import android.os.Bundle"]:
        if imp not in text:
            text = text.replace("package org.opendm.app\n", f"package org.opendm.app\n\n{imp}\n", 1)

    if "OpenDmMediaBridge" not in text:
        if "fun onCreate(" in text:
            text = re.sub(
                r"(super\.onCreate\([^\)]*\))",
                r"\1\n    OpenDmInsets.apply(this)\n    OpenDmInsets.requestNotificationsIfNeeded(this)\n    OpenDmMediaBridge.start(this)\n    OpenDmMediaBridge.handleShareIntent(intent)",
                text,
                count=1,
            )
        else:
            on_create_block = """
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    OpenDmInsets.apply(this)
    OpenDmInsets.requestNotificationsIfNeeded(this)
    OpenDmMediaBridge.start(this)
    OpenDmMediaBridge.handleShareIntent(intent)
  }
"""
            idx = text.rfind("}")
            if idx != -1:
                text = text[:idx] + on_create_block + text[idx:]
    elif "OpenDmInsets.apply" not in text:
        text = re.sub(
            r"(super\.onCreate\([^\)]*\))",
            r"\1\n    OpenDmInsets.apply(this)\n    OpenDmInsets.requestNotificationsIfNeeded(this)",
            text,
            count=1,
        )

    if "fun onNewIntent(" not in text:
        on_new_intent_block = """
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    OpenDmMediaBridge.handleShareIntent(intent)
  }
"""
        idx = text.rfind("}")
        if idx != -1:
            text = text[:idx] + on_new_intent_block + text[idx:]

    if "fun onResume(" not in text:
        on_resume_block = """
  override fun onResume() {
    super.onResume()
    OpenDmInsets.apply(this)
    OpenDmMediaBridge.setCurrentActivity(this)
  }
"""
        idx = text.rfind("}")
        if idx != -1:
            text = text[:idx] + on_resume_block + text[idx:]

    ma.write_text(text, encoding="utf-8")
    print("Patched MainActivity.kt")


def patch_manifest() -> None:
    manifest_path = APP_DIR / "src" / "main" / "AndroidManifest.xml"
    ET.register_namespace("android", ANDROID_NS)
    ET.register_namespace("tools", TOOLS_NS)

    tree = ET.parse(manifest_path)
    root = tree.getroot()
    # Ensure xmlns:tools is declared on root <manifest>
    root.set(t_attr("ignore"), "MissingTranslation")

    existing_perms = {
        el.get(a_attr("name"))
        for el in root.findall("uses-permission")
    }

    needed_perms = [
        ("android.permission.INTERNET", None),
        ("android.permission.ACCESS_NETWORK_STATE", None),
        ("android.permission.FOREGROUND_SERVICE", None),
        ("android.permission.FOREGROUND_SERVICE_DATA_SYNC", None),
        ("android.permission.POST_NOTIFICATIONS", None),
        ("android.permission.USE_BIOMETRIC", None),
        ("android.permission.ACCESS_FINE_LOCATION", "remove"),
        ("android.permission.ACCESS_COARSE_LOCATION", "remove"),
        ("android.permission.ACCESS_BACKGROUND_LOCATION", "remove"),
        ("android.permission.CAMERA", "remove"),
        ("android.permission.RECORD_AUDIO", "remove"),
        ("android.permission.READ_CONTACTS", "remove"),
        ("android.permission.READ_PHONE_STATE", "remove"),
        ("android.permission.READ_CALL_LOG", "remove"),
        ("android.permission.READ_SMS", "remove"),
    ]
    for perm, node_action in needed_perms:
        if perm not in existing_perms:
            el = ET.Element("uses-permission", {a_attr("name"): perm})
            if node_action:
                el.set(t_attr("node"), node_action)
            root.insert(0, el)

    app = root.find("application")
    assert app is not None, "<application> missing in AndroidManifest.xml"
    app.set(a_attr("usesCleartextTraffic"), "true")

    # Add ACTION_SEND intent-filter & adjustResize to MainActivity
    main_act = None
    for act in app.findall("activity"):
        if act.get(a_attr("name")) in (".MainActivity", "org.opendm.app.MainActivity"):
            main_act = act
            break
    if main_act is not None:
        main_act.set(a_attr("windowSoftInputMode"), "adjustResize")
        has_send = any(
            act.get(a_attr("name")) == "android.intent.action.SEND"
            for filt in main_act.findall("intent-filter")
            for act in filt.findall("action")
        )
        if not has_send:
            filt = ET.SubElement(main_act, "intent-filter")
            ET.SubElement(filt, "action", {a_attr("name"): "android.intent.action.SEND"})
            ET.SubElement(filt, "category", {a_attr("name"): "android.intent.category.DEFAULT"})
            ET.SubElement(filt, "data", {a_attr("mimeType"): "text/plain"})

    existing_activities = {act.get(a_attr("name")) for act in app.findall("activity")}
    if ".OpenDmBrowserActivity" not in existing_activities:
        ET.SubElement(
            app,
            "activity",
            {
                a_attr("name"): ".OpenDmBrowserActivity",
                a_attr("exported"): "false",
                a_attr("launchMode"): "singleTop",
                a_attr("configChanges"): "orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|keyboard|uiMode",
                a_attr("windowSoftInputMode"): "adjustResize",
                a_attr("theme"): "@style/Theme.AppCompat.NoActionBar",
            },
        )
    if ".OpenDmPlayerActivity" not in existing_activities:
        ET.SubElement(
            app,
            "activity",
            {
                a_attr("name"): ".OpenDmPlayerActivity",
                a_attr("exported"): "false",
                a_attr("configChanges"): "orientation|screenSize|keyboardHidden",
                a_attr("theme"): "@style/Theme.AppCompat.NoActionBar",
            },
        )

    existing_services = {svc.get(a_attr("name")) for svc in app.findall("service")}
    if ".OpenDmForegroundService" not in existing_services:
        ET.SubElement(
            app,
            "service",
            {
                a_attr("name"): ".OpenDmForegroundService",
                a_attr("exported"): "false",
                a_attr("foregroundServiceType"): "dataSync",
            },
        )

    ET.indent(tree, space="    ")
    tree.write(manifest_path, encoding="utf-8", xml_declaration=True)
    # Validate re-parse
    ET.parse(manifest_path)
    print("Patched and validated AndroidManifest.xml")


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
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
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
    if "useLegacyPackaging" not in content:
        content = re.sub(
            r"(android\s*\{)",
            r"\1\n    packaging {\n        jniLibs {\n            useLegacyPackaging = true\n        }\n    }",
            content,
            count=1,
        )
    # Disable R8 minification & resource shrinking (Tauri uses `minifyEnabled = true` or `isMinifyEnabled = true`)
    content = re.sub(r"\b(?:isMinifyEnabled|minifyEnabled)\s*=\s*[^\r\n]+", "isMinifyEnabled = false", content)
    content = re.sub(r"\b(?:isShrinkResources|shrinkResources)\s*=\s*[^\r\n]+", "isShrinkResources = false", content)
    app_gradle.write_text(content, encoding="utf-8")
    print("Upgraded youtubedl-android to 0.18.1, disabled R8 minification, and enabled legacy jniLibs packaging")
    for line in content.splitlines():
        if any(k in line for k in ("Minify", "minify", "Shrink", "shrink", "getByName(\"release\")")):
            print("  gradle:", line.strip())

    proguard_file = APP_DIR / "proguard-rules.pro"
    keep_rules = """
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.opendm.app.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn java.beans.ConstructorProperties
-dontwarn java.beans.Transient
-dontwarn java.beans.**
"""
    existing_pg = proguard_file.read_text(encoding="utf-8") if proguard_file.exists() else ""
    if "com.yausername.**" not in existing_pg:
        proguard_file.write_text(existing_pg.rstrip() + "\n" + keep_rules, encoding="utf-8")
        print("Added ProGuard/R8 keep rules to app/proguard-rules.pro")


def bundle_latest_ytdlp() -> None:
    raw_dir = APP_DIR / "src" / "main" / "res" / "raw"
    target = raw_dir / "ytdlp"
    try:
        req = urllib.request.Request(
            "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp",
            headers={"User-Agent": "OpenDM-Build/1.0"},
        )
        with urllib.request.urlopen(req, timeout=45) as resp:
            data = resp.read()
        if len(data) > 1_500_000 and data.startswith(b"#!"):
            raw_dir.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            print(f"Bundled latest yt-dlp ({len(data)} bytes) -> {target}")
        else:
            print(f"Warning: unexpected yt-dlp download ({len(data)} bytes), using 0.18.1 built-in")
    except Exception as exc:
        print(f"Warning: could not fetch latest yt-dlp ({exc}), using 0.18.1 built-in")


if __name__ == "__main__":
    copy_kotlin_files()
    patch_main_activity()
    patch_manifest()
    patch_gradle()
    bundle_latest_ytdlp()
