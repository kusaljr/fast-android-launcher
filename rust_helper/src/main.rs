//! Turns mobile data on and off, which Android leaves to the system and to ADB. after-restart.sh
//! starts it as the shell user and it lives until the phone's next restart.
//!
//! The app and the shell may only meet over Binder, which takes Java. So this becomes the app's Meet
//! class for a moment, which hands the app one end of a pipe and turns back into this with the other
//! end as its input. Then it sleeps in a read, in under a megabyte. A '1' or a '0' is all it
//! understands. When the app's process ends so does the pipe, and they meet anew.
//!
//!   iosshell_helper <uid of the app> [serve]

use std::io::Read;
use std::os::unix::process::CommandExt;
use std::process::{Command, Stdio};
use std::thread::sleep;
use std::time::Duration;

const APP: &str = "com.f22.iosshell";

/// The wish last sent: of several at once only that one counts.
fn wish(bytes: &[u8]) -> Option<bool> {
    bytes.iter().rev().find_map(|b| match b {
        b'1' => Some(true),
        b'0' => Some(false),
        _ => None,
    })
}

fn data(on: bool) {
    let _ = Command::new("/system/bin/cmd")
        .args(["phone", "data", if on { "enable" } else { "disable" }])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
}

/// "package:/data/app/.../base.apk", the first line of `cmd package path`.
fn apk(out: &str) -> Option<&str> {
    out.lines().next()?.trim().strip_prefix("package:").filter(|p| p.starts_with('/'))
}

/// Becomes Meet; only returns if that cannot be. The path is asked for each time: updates move it.
fn meet(uid: u32) {
    let Ok(out) = Command::new("/system/bin/cmd").args(["package", "path", APP]).stdin(Stdio::null()).output() else {
        return;
    };
    let text = String::from_utf8_lossy(&out.stdout);
    let (Some(apk), Ok(me)) = (apk(&text), std::env::current_exe()) else {
        return; // removed
    };
    let e = Command::new("/system/bin/app_process")
        .env("CLASSPATH", apk)
        .args(["/system/bin", "--nice-name=iosshell_helper", "com.f22.iosshell.Meet"])
        .arg(me)
        .arg(uid.to_string())
        .stdin(Stdio::null())
        .exec();
    eprintln!("{e}");
}

fn main() {
    let mut args = std::env::args().skip(1);
    let Some(uid) = args.next().and_then(|a| a.trim().parse::<u32>().ok()) else {
        eprintln!("usage: iosshell_helper <app uid>");
        std::process::exit(2);
    };
    if args.next().as_deref() == Some("serve") {
        let mut b = [0u8; 16];
        let mut pipe = std::io::stdin().lock();
        while let Ok(n @ 1..) = pipe.read(&mut b) {
            if let Some(on) = wish(&b[..n]) {
                data(on);
            }
        }
        sleep(Duration::from_secs(3)); // the app is being updated, or started again
    }
    meet(uid);
    std::process::exit(1);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_last_wish_counts() {
        assert_eq!(wish(b"1"), Some(true));
        assert_eq!(wish(b"10"), Some(false));
        assert_eq!(wish(b"01x"), Some(true));
        assert_eq!(wish(b"rm"), None);
        assert_eq!(wish(b""), None);
    }

    #[test]
    fn finds_the_apk() {
        assert_eq!(apk("package:/data/app/~~a==/b/base.apk\npackage:/x\n"), Some("/data/app/~~a==/b/base.apk"));
        assert_eq!(apk(""), None);
        assert_eq!(apk("Error: no such package"), None);
    }
}
