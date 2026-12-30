#!/usr/bin/env python3
"""Suntikkan jembatan Kotlin AccountNest ke proyek Android hasil
`cargo tauri android init` (gen/android tidak disimpan di repo).

- Salin MainActivity.kt (mengganti bawaan), BrowserActivity.kt,
  BrowserPlugin.kt ke paket aplikasi.
- Daftarkan BrowserActivity di AndroidManifest.xml.
Gagal keras bila pola yang diharapkan tidak ditemukan, supaya CI
tidak diam-diam menghasilkan APK tanpa jembatan profil.
"""
import pathlib
import shutil
import sys

root = pathlib.Path(__file__).resolve().parent.parent
src = root / "android-src"
pkg_dir = (
    root
    / "src-tauri/gen/android/app/src/main/java/id/tuah/accountnest/rust"
)
if not pkg_dir.is_dir():
    sys.exit(f"folder paket Android tidak ditemukan: {pkg_dir}")

for name in ("MainActivity.kt", "BrowserActivity.kt", "BrowserPlugin.kt"):
    shutil.copyfile(src / name, pkg_dir / name)
    print("copied", name)

manifest = root / "src-tauri/gen/android/app/src/main/AndroidManifest.xml"
text = manifest.read_text()
if ".BrowserActivity" not in text:
    activity = """        <activity
            android:configChanges="orientation|keyboardHidden|keyboard|screenSize|locale|smallestScreenSize|screenLayout|uiMode"
            android:label="@string/app_name"
            android:name=".BrowserActivity"
            android:exported="false" />
"""
    marker = "        <provider"
    if marker not in text:
        sys.exit("penanda <provider tidak ditemukan di AndroidManifest.xml")
    text = text.replace(marker, activity + "\n" + marker, 1)
    manifest.write_text(text)
    print("manifest: BrowserActivity didaftarkan")
else:
    print("manifest: BrowserActivity sudah ada")

# androidx.webkit wajib ada untuk ProfileStore/WebViewCompat.
gradle = root / "src-tauri/gen/android/app/build.gradle.kts"
gtext = gradle.read_text()
if "androidx.webkit" not in gtext:
    sys.exit("androidx.webkit tidak ada di app/build.gradle.kts — periksa template Tauri")
print("gradle: androidx.webkit ada")
print("patch_android selesai")
