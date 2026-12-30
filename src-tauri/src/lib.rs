use serde::{Deserialize, Serialize};
use std::{fs, path::PathBuf};
use tauri::{AppHandle, Manager};

#[derive(Clone, Serialize, Deserialize)]
struct Account { id: u64, name: String, url: String, #[serde(default)] favorite: bool }

/// Handle plugin Kotlin BrowserPlugin (Android). Membuka akun di
/// BrowserActivity dengan profil WebView "slot_<id>" yang sama dengan
/// AccountNest v1.7, jadi sesi login hasil restore terpakai.
struct BrowserState<R: tauri::Runtime>(tauri::plugin::PluginHandle<R>);

fn browser_plugin<R: tauri::Runtime>() -> tauri::plugin::TauriPlugin<R> {
    tauri::plugin::Builder::new("browser")
        .setup(|app, api| {
            #[cfg(target_os = "android")]
            {
                let handle =
                    api.register_android_plugin("id.tuah.accountnest.rust", "BrowserPlugin")?;
                app.manage(BrowserState(handle));
            }
            #[cfg(not(target_os = "android"))]
            {
                let _ = (app, api);
            }
            Ok(())
        })
        .build()
}

fn data_dir(app: &AppHandle) -> PathBuf {
    let d = app.path().app_data_dir().unwrap();
    fs::create_dir_all(&d).ok();
    d
}
/// Folder data aplikasi Android (<dataDir>); app_data_dir adalah
/// <dataDir>/id.tuah.accountnest.rust, sedangkan data WebView Android
/// ada di <dataDir>/app_webview.
fn android_data_root(app: &AppHandle) -> PathBuf {
    data_dir(app)
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| data_dir(app))
}
fn webview_dir(app: &AppHandle) -> PathBuf { android_data_root(app).join("app_webview") }
fn pending_webview_dir(app: &AppHandle) -> PathBuf {
    android_data_root(app).join("pending-webview")
}
fn pending_flag(app: &AppHandle) -> PathBuf {
    android_data_root(app).join("pending-webview.flag")
}
fn accounts_file(app: &AppHandle) -> PathBuf { data_dir(app).join("accounts.json") }
fn load(app: &AppHandle) -> Vec<Account> {
    fs::read_to_string(accounts_file(app))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}
fn save(app: &AppHandle, list: &[Account]) {
    fs::write(accounts_file(app), serde_json::to_string_pretty(list).unwrap()).ok();
}

#[tauri::command]
fn list_accounts(app: AppHandle) -> Vec<Account> { load(&app) }

#[tauri::command]
fn save_account(app: AppHandle, id: Option<u64>, name: String, url: String) {
    let mut list = load(&app);
    match id {
        Some(i) => { if let Some(a) = list.iter_mut().find(|a| a.id == i) { a.name = name; a.url = url; } }
        None => {
            // Id baru jangan memakai ulang id lama: profil slot_<id> lama
            // masih menyimpan sesi akun sebelumnya.
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0);
            let next = (list.iter().map(|a| a.id).max().unwrap_or(0) + 1).max(now);
            list.push(Account { id: next, name, url, favorite: false });
        }
    }
    save(&app, &list);
}

#[tauri::command]
fn delete_account(app: AppHandle, id: u64) {
    let mut list = load(&app);
    list.retain(|a| a.id != id);
    save(&app, &list);
}

#[tauri::command]
fn toggle_favorite(app: AppHandle, id: u64) {
    let mut list = load(&app);
    if let Some(a) = list.iter_mut().find(|a| a.id == id) { a.favorite = !a.favorite; }
    save(&app, &list);
}

#[tauri::command]
fn open_account(app: AppHandle, id: u64) -> Result<(), String> {
    let list = load(&app);
    let acc = list.iter().find(|a| a.id == id).ok_or("akun tidak ditemukan")?.clone();
    #[cfg(target_os = "android")]
    {
        // Buka di BrowserActivity Kotlin dengan profil slot_<id>,
        // BUKAN WebView utama (profil Default, sesi tercampur/hilang).
        let state = app.state::<BrowserState<tauri::Wry>>();
        state
            .0
            .run_mobile_plugin::<serde_json::Value>(
                "openAccount",
                serde_json::json!({ "id": acc.id, "name": acc.name, "url": acc.url }),
            )
            .map_err(|e| format!("{e}"))?;
        Ok(())
    }
    #[cfg(not(target_os = "android"))]
    {
        let url: tauri::Url = acc.url.parse().map_err(|e| format!("{e}"))?;
        let w = app.get_webview_window("main").ok_or("jendela utama tidak ditemukan")?;
        w.navigate(url).map_err(|e| format!("{e}"))?;
        Ok(())
    }
}

#[tauri::command]
fn restart_app(app: AppHandle) -> Result<(), String> {
    #[cfg(target_os = "android")]
    {
        let state = app.state::<BrowserState<tauri::Wry>>();
        state
            .0
            .run_mobile_plugin::<serde_json::Value>("restartApp", serde_json::json!({}))
            .map_err(|e| format!("{e}"))?;
        Ok(())
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = app;
        Ok(())
    }
}

fn flush_cookies(app: &AppHandle) {
    #[cfg(target_os = "android")]
    {
        if let Some(state) = app.try_state::<BrowserState<tauri::Wry>>() {
            let _ = state
                .0
                .run_mobile_plugin::<serde_json::Value>("flushCookies", serde_json::json!({}));
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = app;
    }
}

#[tauri::command]
fn backup(app: AppHandle, path: String) -> String {
    // Backup format v1.7: slots.json + accounts.json + webview/
    // (salinan app_webview: cookie + profil slot_<id> tiap akun).
    // File backup berisi sesi login aktif — simpan di tempat aman.
    flush_cookies(&app);
    let out_path = PathBuf::from(&path);
    let file = match fs::File::create(&out_path) {
        Ok(f) => f,
        Err(e) => return format!("Gagal backup: {e}"),
    };
    let mut zip = zip::ZipWriter::new(file);
    let opts = zip::write::SimpleFileOptions::default();
    use std::io::Write;

    let accounts = load(&app);
    if let Ok(text) = serde_json::to_string_pretty(&accounts) {
        zip.start_file("accounts.json", opts).ok();
        zip.write_all(text.as_bytes()).ok();
    }
    let slots: Vec<serde_json::Value> = accounts
        .iter()
        .map(|a| {
            serde_json::json!({
                "id": a.id, "service": a.name, "label": "", "category": "AI",
                "url": a.url, "colorIndex": 0, "favorite": a.favorite,
                "lastOpenedAt": 0, "openCount": 0, "blockTrackers": true
            })
        })
        .collect();
    if let Ok(text) = serde_json::to_string_pretty(&slots) {
        zip.start_file("slots.json", opts).ok();
        zip.write_all(text.as_bytes()).ok();
    }

    fn walk(
        zip: &mut zip::ZipWriter<fs::File>,
        base: &PathBuf,
        cur: &PathBuf,
        opts: zip::write::SimpleFileOptions,
    ) {
        const SKIP_DIRS: [&str; 7] = [
            "Cache", "GPUCache", "Code Cache", "Crashpad",
            "Service Worker", "DawnCache", "GraphiteDawnCache",
        ];
        if let Ok(entries) = fs::read_dir(cur) {
            for e in entries.flatten() {
                let p = e.path();
                let name = e.file_name().to_string_lossy().to_string();
                if p.is_dir() {
                    if !SKIP_DIRS.contains(&name.as_str()) {
                        walk(zip, base, &p, opts);
                    }
                } else if !name.ends_with(".lock")
                    && !name.ends_with(".tmp")
                    && !name.ends_with(".log")
                {
                    if let Ok(mut f) = fs::File::open(&p) {
                        let rel = p
                            .strip_prefix(base)
                            .unwrap()
                            .to_string_lossy()
                            .replace('\\', "/");
                        if zip.start_file(format!("webview/{rel}"), opts).is_ok() {
                            std::io::copy(&mut f, zip).ok();
                        }
                    }
                }
            }
        }
    }
    let web = webview_dir(&app);
    walk(&mut zip, &web, &web, opts);
    zip.finish().ok();
    format!(
        "Backup tersimpan: {} ({} akun + sesi login). Simpan di tempat aman, jangan dibagikan.",
        out_path.display(),
        accounts.len()
    )
}

#[tauri::command]
fn restore(app: AppHandle, path: String) -> String {
    let dir = data_dir(&app);
    let zip_path = PathBuf::from(&path);
    let file = match fs::File::open(&zip_path) {
        Ok(f) => f,
        Err(_) => return "File backup tidak ditemukan.".into(),
    };
    let mut archive = match zip::ZipArchive::new(file) {
        Ok(a) => a,
        Err(e) => return format!("Backup rusak: {e}"),
    };

    // Sesi WebView TIDAK langsung menimpa app_webview: WebView utama
    // sedang jalan dan Chromium bisa menimpa pref_store (peta profil
    // slot_<id>). Ekstrak ke pending-webview; MainActivity menerapkannya
    // ke app_webview pada start berikutnya, sebelum WebView dibuat,
    // lalu aplikasi restart (lihat restart_app / UI).
    let pending = pending_webview_dir(&app);
    fs::remove_dir_all(&pending).ok();
    fs::remove_file(pending_flag(&app)).ok();
    let mut has_webview = false;
    let mut slots_text: Option<String> = None;
    let mut accounts_text: Option<String> = None;

    for i in 0..archive.len() {
        let mut entry = match archive.by_index(i) {
            Ok(e) => e,
            Err(_) => continue,
        };
        let name = entry.name().replace('\\', "/");
        // Tolak path keluar folder (zip-slip).
        if name.contains("..") || name.starts_with('/') {
            continue;
        }
        if entry.is_dir() {
            continue;
        }
        if name == "slots.json" || name == "accounts.json" {
            use std::io::Read;
            let mut text = String::new();
            if entry.read_to_string(&mut text).is_ok() {
                if name == "slots.json" {
                    slots_text = Some(text);
                } else {
                    accounts_text = Some(text);
                }
            }
            continue;
        }
        if let Some(rel) = name.strip_prefix("webview/") {
            if rel.is_empty() {
                continue;
            }
            let target = pending.join(rel);
            if let Some(parent) = target.parent() {
                fs::create_dir_all(parent).ok();
            }
            if let Ok(mut out) = fs::File::create(&target) {
                if std::io::copy(&mut entry, &mut out).is_ok() {
                    has_webview = true;
                }
            }
            continue;
        }
        // Entri lain (settings.json, MANIFEST.txt, profiles/ lama):
        // simpan apa adanya di folder data, tidak dipakai sesi.
        let target = dir.join(&name);
        if let Some(parent) = target.parent() {
            fs::create_dir_all(parent).ok();
        }
        if let Ok(mut out) = fs::File::create(&target) {
            std::io::copy(&mut entry, &mut out).ok();
        }
    }

    // Daftar akun: format v1.7 slots.json diutamakan, id + nama
    // dipertahankan persis supaya nyambung ke profil slot_<id>.
    let mut count: Option<usize> = None;
    if let Some(text) = &slots_text {
        if let Ok(slots) = serde_json::from_str::<Vec<serde_json::Value>>(text) {
            let accounts: Vec<serde_json::Value> = slots
                .iter()
                .map(|s| {
                    serde_json::json!({
                        "id": s["id"], "name": s["service"],
                        "url": s["url"], "favorite": s["favorite"]
                    })
                })
                .collect();
            count = Some(accounts.len());
            fs::write(
                accounts_file(&app),
                serde_json::to_string(&accounts).unwrap_or_default(),
            )
            .ok();
        }
    }
    if count.is_none() {
        if let Some(text) = &accounts_text {
            if let Ok(accounts) = serde_json::from_str::<Vec<Account>>(text) {
                count = Some(accounts.len());
                save(&app, &accounts);
            }
        }
    }

    if has_webview {
        // Flag ditulis terakhir: hanya staging lengkap yang diterapkan.
        fs::write(pending_flag(&app), b"1").ok();
        return format!(
            "Restore selesai. {} akun kembali persis seperti backup, sesi login tiap akun ikut. Aplikasi akan restart untuk menerapkan sesi. [RESTART]",
            count.unwrap_or(0)
        );
    }
    format!(
        "Restore selesai. {} akun kembali, tetapi backup ini tidak berisi sesi login (webview/).",
        count.unwrap_or(0)
    )
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(browser_plugin())
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_fs::init())
        .invoke_handler(tauri::generate_handler![
            list_accounts, save_account, delete_account, toggle_favorite,
            open_account, restart_app, backup, restore,
            backup_bytes, restore_bytes, restore_path
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}

#[tauri::command]
fn backup_bytes(app: AppHandle) -> Vec<u8> {
    let dir = data_dir(&app);
    let tmp = dir.join("tmp-backup.zip");
    let _ = backup(app.clone(), tmp.to_string_lossy().to_string());
    fs::read(&tmp).unwrap_or_default()
}
#[tauri::command]
fn restore_bytes(app: AppHandle, data: Vec<u8>) -> String {
    let dir = data_dir(&app);
    let tmp = dir.join("tmp-restore.zip");
    if fs::write(&tmp, &data).is_err() { return "Gagal menulis file restore.".into(); }
    restore(app, tmp.to_string_lossy().to_string())
}

#[tauri::command]
fn restore_path(app: AppHandle, path: String) -> String {
    // Android file picker memberi content URI; plugin fs membacanya di sisi Rust.
    use tauri_plugin_fs::FsExt;
    let parsed: tauri_plugin_fs::FilePath = match path.parse() { Ok(p) => p, Err(_) => return "Alamat file tidak valid.".into() };
    let bytes = match app.fs().read(parsed) { Ok(b) => b, Err(e) => return format!("Gagal membaca file backup: {e}") };
    restore_bytes(app, bytes)
}
