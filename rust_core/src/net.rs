//! The network chooser: which of the access points in range are one network, the order they are
//! listed in, and how each is secured.

use crate::home::{has, Str};
use crate::sys::*;

const MAX: usize = 64;
const CONNECTED: i32 = 1;
const SAVED: i32 = 2;

const OPEN: i32 = 0;
const WEP: i32 = 1;
const PSK: i32 = 2;
const SAE: i32 = 3;
/// Company networks and the like: more than a password, left to the system's settings.
const OTHER: i32 = 4;

/// Signal in dBm to the waves lit, 1 to 3.
fn waves(dbm: i32) -> i32 {
    if dbm >= -62 {
        3
    } else if dbm >= -75 {
        2
    } else {
        1
    }
}

/// Lists each name once, by its strongest access point: the connected one, then those that are
/// saved, then the rest, each from strong to weak. Signals are compared by the waves they light, so
/// that rows do not trade places over a decibel. `flags` of the entries kept gather those of the
/// ones they stand for. Returns how many are listed.
fn rank(name: &[i32], dbm: &[i32], flags: &mut [i32], order: &mut [i32]) -> usize {
    let len = name.len().min(dbm.len()).min(flags.len()).min(order.len());
    let mut n = 0;
    for i in 0..len {
        match (0..n).find(|&k| name[order[k] as usize] == name[i]) {
            Some(k) => {
                let was = order[k] as usize;
                let all = flags[was] | flags[i];
                if dbm[i] > dbm[was] {
                    order[k] = i as i32;
                }
                flags[order[k] as usize] = all;
            }
            None => {
                order[n] = i as i32;
                n += 1;
            }
        }
    }
    let key = |i: i32| {
        let i = i as usize;
        let group = if flags[i] & CONNECTED != 0 {
            0
        } else if flags[i] & SAVED != 0 {
            1
        } else {
            2
        };
        (group, -waves(dbm[i]), name[i])
    };
    for i in 1..n {
        let v = order[i];
        let mut j = i;
        while j > 0 && key(v) < key(order[j - 1]) {
            order[j] = order[j - 1];
            j -= 1;
        }
        order[j] = v;
    }
    n
}

/// `caps`: ScanResult.capabilities in lower case, such as "[wpa2-psk-ccmp][ess]".
fn security(caps: &[u16]) -> i32 {
    if has(caps, b"eap") || has(caps, b"owe") {
        OTHER
    } else if has(caps, b"psk") {
        PSK
    } else if has(caps, b"sae") {
        SAE
    } else if has(caps, b"wep") {
        WEP
    } else {
        OPEN
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeNetRank(
    env: Env,
    _c: Obj,
    n: i32,
    name: Obj,
    dbm: Obj,
    flags: Obj,
    order: Obj,
) -> i32 {
    let (mut a, mut b, mut f, mut o) = ([0i32; MAX], [0i32; MAX], [0i32; MAX], [0i32; MAX]);
    let n = (if n < 0 { 0 } else { n as usize })
        .min(get_region(env, name, GET_INT_ARRAY_REGION, &mut a))
        .min(get_region(env, dbm, GET_INT_ARRAY_REGION, &mut b))
        .min(get_region(env, flags, GET_INT_ARRAY_REGION, &mut f));
    let k = rank(&a[..n], &b[..n], &mut f[..n], &mut o[..n]);
    set_region(env, flags, SET_INT_ARRAY_REGION, &f[..n]);
    set_region(env, order, SET_INT_ARRAY_REGION, &o[..k]);
    k as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeNetWaves(_env: Env, _c: Obj, dbm: i32) -> i32 {
    waves(dbm)
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeNetSecurity(env: Env, _c: Obj, caps: Obj) -> i32 {
    security(Str::from(env, caps).s())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sec(s: &str) -> i32 {
        let mut b = [0u16; 128];
        for (d, c) in b.iter_mut().zip(s.bytes()) {
            *d = c.to_ascii_lowercase() as u16;
        }
        security(&b[..s.len()])
    }

    #[test]
    fn lists_connected_then_saved_then_strongest() {
        let name = [10, 20, 30, 40];
        let dbm = [-50, -80, -70, -40];
        let mut flags = [0, CONNECTED | SAVED, SAVED, 0];
        let mut order = [0; 4];
        assert_eq!(rank(&name, &dbm, &mut flags, &mut order), 4);
        assert_eq!(order, [1, 2, 0, 3]); // both light three waves: by name, not by decibels
    }

    #[test]
    fn one_row_per_name_with_its_strongest_signal() {
        let name = [7, 7, 9, 7];
        let dbm = [-80, -45, -60, -70];
        let mut flags = [SAVED, 0, 0, CONNECTED];
        let mut order = [0; 4];
        assert_eq!(rank(&name, &dbm, &mut flags, &mut order), 2);
        assert_eq!(&order[..2], &[1, 2]);
        assert_eq!(flags[1], SAVED | CONNECTED);
        assert_eq!(rank(&[], &[], &mut [], &mut []), 0);
    }

    #[test]
    fn reads_how_a_network_is_secured() {
        assert_eq!(sec("[ESS]"), OPEN);
        assert_eq!(sec("[WEP][ESS]"), WEP);
        assert_eq!(sec("[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][WPS]"), PSK);
        assert_eq!(sec("[RSN-PSK+SAE-CCMP][ESS]"), PSK); // both: the one every router takes
        assert_eq!(sec("[RSN-SAE-CCMP][ESS]"), SAE);
        assert_eq!(sec("[WPA2-EAP/SHA1-CCMP][ESS]"), OTHER);
    }
}
