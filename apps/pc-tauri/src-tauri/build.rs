fn main() {
    // Rebuild the native Windows resources when only the artwork changes.
    println!("cargo:rerun-if-changed=icons");
    tauri_build::build()
}
