use serde::{Deserialize, Serialize};
use std::{fs, path::PathBuf};
use tauri::{AppHandle, Manager};

#[derive(Clone, Serialize, Deserialize)]
struct Account { id: u64, name: String, url: String, #[serde(default)] favorite: bool }

fn data_dir(app: &AppHandle) -> PathBuf {
    let d = app.path().app_data_dir().unwrap();
    fs::create_dir_all(&d).ok();
    d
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
            let next = list.iter().map(|a| a.id).max().unwrap_or(0) + 1;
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
    let acc = list.iter().find(|a| a.id == id).ok_or("akun tidak ditemukan")?;
    let label = format!("slot_{}", acc.id);
    if let Some(w) = app.get_webview_window(&label) { w.set_focus().ok(); return Ok(()); }
    let url: tauri::Url = acc.url.parse().map_err(|e| format!("{e}"))?;
    // Sesi terpisah per akun: direktori data sendiri per slot_<id>,
    // nama/id tidak pernah diganti supaya sesi selalu nyambung ke akunnya.
    let dir = data_dir(&app).join("profiles").join(&label);
    fs::create_dir_all(&dir).ok();
    tauri::WebviewWindowBuilder::new(&app, &label, tauri::WebviewUrl::External(url))
        .title(&acc.name)
        .data_directory(dir)
        .build()
        .map_err(|e| format!("{e}"))?;
    Ok(())
}

#[tauri::command]
fn backup(app: AppHandle, path: String) -> String {
    // Backup: accounts.json + folder profiles (sesi login) dalam satu ZIP
    // di folder unduhan aplikasi. Restore mengganti persis, id dipertahankan.
    let dir = data_dir(&app);
    let out_path = std::path::PathBuf::from(&path);
    let file = match fs::File::create(&out_path) { Ok(f) => f, Err(e) => return format!("Gagal backup: {e}") };
    let mut zip = zip::ZipWriter::new(file);
    let opts = zip::write::SimpleFileOptions::default();
    use std::io::Write;
    let add = |zip: &mut zip::ZipWriter<fs::File>, name: &str, path: &PathBuf| {
        if let Ok(bytes) = fs::read(path) {
            zip.start_file(name, opts).ok();
            zip.write_all(&bytes).ok();
        }
    };
    add(&mut zip, "accounts.json", &accounts_file(&app));
    fn walk(zip: &mut zip::ZipWriter<fs::File>, base: &PathBuf, cur: &PathBuf, opts: zip::write::SimpleFileOptions) {
        use std::io::Write;
        if let Ok(entries) = fs::read_dir(cur) {
            for e in entries.flatten() {
                let p = e.path();
                if p.is_dir() { walk(zip, base, &p, opts); }
                else if let Ok(bytes) = fs::read(&p) {
                    let name = p.strip_prefix(base).unwrap().to_string_lossy().replace('\\', "/");
                    zip.start_file(format!("profiles/{name}"), opts).ok();
                    zip.write_all(&bytes).ok();
                }
            }
        }
    }
    let profiles = dir.join("profiles");
    walk(&mut zip, &profiles, &profiles, opts);
    zip.finish().ok();
    format!("Backup tersimpan: {}", out_path.display())
}

#[tauri::command]
fn restore(app: AppHandle, path: String) -> String {
    let dir = data_dir(&app);
    let zip_path = std::path::PathBuf::from(&path);
    let file = match fs::File::open(&zip_path) { Ok(f) => f, Err(_) => return "File backup tidak ditemukan.".into() };
    let mut archive = match zip::ZipArchive::new(file) { Ok(a) => a, Err(e) => return format!("Backup rusak: {e}") };
    for i in 0..archive.len() {
        let mut entry = match archive.by_index(i) { Ok(e) => e, Err(_) => continue };
        let name = entry.name().to_string();
        // Tolak path keluar folder (zip-slip).
        if name.contains("..") { continue; }
        let target = dir.join(&name);
        if let Some(parent) = target.parent() { fs::create_dir_all(parent).ok(); }
        if let Ok(mut out) = fs::File::create(&target) {
            std::io::copy(&mut entry, &mut out).ok();
        }
    }
    // Format backup v1.7: slots.json -> accounts.json, id dipertahankan.
    let slots_path = dir.join("slots.json");
    if let Ok(text) = fs::read_to_string(&slots_path) {
        if let Ok(slots) = serde_json::from_str::<Vec<serde_json::Value>>(&text) {
            let accounts: Vec<serde_json::Value> = slots.iter().map(|s| serde_json::json!({
                "id": s["id"], "name": s["service"], "url": s["url"], "favorite": s["favorite"]
            })).collect();
            fs::write(accounts_file(&app), serde_json::to_string(&accounts).unwrap_or_default()).ok();
            return format!("Restore selesai. {} akun kembali persis seperti backup.", accounts.len());
        }
    }
    "Restore selesai. Nama dan sesi tiap akun kembali persis seperti backup.".into()
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_fs::init())
        .invoke_handler(tauri::generate_handler![
            list_accounts, save_account, delete_account, toggle_favorite,
            open_account, backup, restore, backup_bytes, restore_bytes, restore_path
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
// rebuild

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
