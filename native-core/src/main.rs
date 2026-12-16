#![forbid(unsafe_code)]
use std::io::{self, Read, Write};
use hosts_core::protocol::{error, handle, MAX_REQUEST};

fn main() {
    let args: Vec<_> = std::env::args_os().collect();
    #[cfg(not(target_os = "android"))]
    let host_root = if args.len() == 4 && args[1] == "host-rpc" && args[2] == "--state-dir" {
        Some(std::path::PathBuf::from(&args[3]))
    } else { None };
    #[cfg(target_os = "android")]
    let host_root: Option<std::path::PathBuf> = None;
    let (response, code) = if host_root.is_none() && (args.len() != 2 || args[1] != "rpc") {
        (error(None, "INVALID_REQUEST"), 11)
    } else {
        let mut input = Vec::new();
        match io::stdin().take((MAX_REQUEST + 1) as u64).read_to_end(&mut input) {
            Ok(_) => match host_root {
                Some(root) => hosts_core::store::HostStore::new(&root).handle(&input),
                None => handle(&input),
            },
            Err(_) => (error(None, "IO_FAILED"), 12),
        }
    };
    let output = format!("{response}\n");
    if io::stdout().lock().write_all(output.as_bytes()).is_err() {
        std::process::exit(12);
    }
    std::process::exit(code);
}
