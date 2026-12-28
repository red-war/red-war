//! Gives the program its icon and tells Windows what it is.

fn main() {
    println!("cargo::rerun-if-changed=build.rs");
    println!("cargo::rerun-if-changed=icon.ico");
    #[cfg(windows)]
    if std::env::var_os("CARGO_CFG_WINDOWS").is_some() {
        winresource::WindowsResource::new()
            .set_icon("icon.ico")
            .set("FileDescription", "红警多开 游戏窗口")
            .set("ProductName", "红警多开")
            .set("OriginalFilename", "游戏窗口.exe")
            .compile()
            .expect("the resources can be compiled");
    }
}
