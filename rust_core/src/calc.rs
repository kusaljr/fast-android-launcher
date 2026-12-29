//! Calculator: a recursive-descent expression evaluator and the display formatter.
//!
//! Numbers are IEEE doubles parsed and printed by bionic's correctly rounded `strtod` /
//! `snprintf`, and results are shown rounded to at most 15 significant digits, so the classic
//! binary artefacts (0.1 + 0.2) never reach the display.
//!
//! Grammar (ASCII; the keypad maps its glyphs onto it):
//!   expr    = term (('+' | '-') term)*            a trailing-% term means "percent of the left side"
//!   term    = unary (('*' | '/') unary | factor)*  juxtaposition multiplies: 2pi, 3(4), (1)(2)
//!   unary   = ('-' | '+') unary | power
//!   power   = postfix ('^' unary)?                 right associative, binds tighter than unary minus
//!   postfix = primary ('!' | '%')*
//!   primary = number | '(' expr ')' | name | name '(' expr ')'
//! A missing ')' at the very end is closed implicitly, so a live preview works while typing.

use crate::sys::{vt, Env, Obj, GET_STRING_LENGTH, GET_STRING_REGION, NEW_STRING_UTF, SET_DOUBLE_ARRAY_REGION, set_region};

#[cfg_attr(target_os = "android", link(name = "m"))]
extern "C" {
    fn sin(x: f64) -> f64;
    fn cos(x: f64) -> f64;
    fn tan(x: f64) -> f64;
    fn asin(x: f64) -> f64;
    fn acos(x: f64) -> f64;
    fn atan(x: f64) -> f64;
    fn sinh(x: f64) -> f64;
    fn cosh(x: f64) -> f64;
    fn tanh(x: f64) -> f64;
    fn asinh(x: f64) -> f64;
    fn acosh(x: f64) -> f64;
    fn atanh(x: f64) -> f64;
    fn log(x: f64) -> f64;
    fn log10(x: f64) -> f64;
    fn log2(x: f64) -> f64;
    fn exp(x: f64) -> f64;
    fn pow(x: f64, y: f64) -> f64;
    fn sqrt(x: f64) -> f64;
    fn cbrt(x: f64) -> f64;
    fn tgamma(x: f64) -> f64;
    fn floor(x: f64) -> f64;
    fn fmod(x: f64, y: f64) -> f64;
}

#[cfg_attr(target_os = "android", link(name = "c"))]
extern "C" {
    fn strtod(s: *const u8, end: *mut *mut u8) -> f64;
    fn snprintf(buf: *mut u8, n: usize, fmt: *const u8, ...) -> i32;
}

pub(crate) const ERR_SYNTAX: i32 = 1;
pub(crate) const ERR_MATH: i32 = 2;

const PI: f64 = core::f64::consts::PI;
const MAX_DEPTH: u32 = 48;

/// Longest names first, so "sinh" is never read as "sin" followed by "h".
const NAMES: &[(&[u8], u8)] = &[
    (b"asinh", 9),
    (b"acosh", 10),
    (b"atanh", 11),
    (b"asin", 3),
    (b"acos", 4),
    (b"atan", 5),
    (b"sinh", 6),
    (b"cosh", 7),
    (b"tanh", 8),
    (b"sqrt", 15),
    (b"cbrt", 16),
    (b"sin", 0),
    (b"cos", 1),
    (b"tan", 2),
    (b"log", 13),
    (b"abs", 17),
    (b"exp", 18),
    (b"ln", 12),
    (b"lb", 14),
    (b"pi", 20),
    (b"e", 21),
];

struct P<'a> {
    s: &'a [u8],
    i: usize,
    deg: bool,
    err: i32,
    depth: u32,
}

impl<'a> P<'a> {
    #[inline]
    fn peek(&self) -> u8 {
        if self.i < self.s.len() { self.s[self.i] } else { 0 }
    }

    fn ws(&mut self) -> u8 {
        while self.peek() == b' ' {
            self.i += 1;
        }
        self.peek()
    }

    fn fail(&mut self, e: i32) -> f64 {
        if self.err == 0 {
            self.err = e;
        }
        0.0
    }

    fn check(&mut self, v: f64) -> f64 {
        if v.is_nan() || v.is_infinite() {
            return self.fail(ERR_MATH);
        }
        v
    }

    fn expr(&mut self) -> f64 {
        let (mut v, _) = self.term();
        loop {
            let op = self.ws();
            if op != b'+' && op != b'-' {
                return v;
            }
            self.i += 1;
            let (r, pct) = self.term();
            // "200 + 10%" adds ten percent of 200, as every pocket calculator does.
            let r = if pct { v * r } else { r };
            v = if op == b'+' { v + r } else { v - r };
        }
    }

    /// Returns the value and whether the whole term was one bare percentage ("10%").
    fn term(&mut self) -> (f64, bool) {
        let (mut v, mut pct) = self.unary();
        loop {
            let op = self.ws();
            if op == b'*' || op == b'/' {
                self.i += 1;
                let (r, _) = self.unary();
                if op == b'*' {
                    v *= r;
                } else if r == 0.0 {
                    self.fail(ERR_MATH);
                } else {
                    v /= r;
                }
            } else if op == b'(' || op == b'.' || op.is_ascii_digit() || op.is_ascii_lowercase() {
                if self.err != 0 {
                    return (v, false);
                }
                let (r, _) = self.power();
                v *= r;
            } else {
                return (v, pct);
            }
            pct = false;
        }
    }

    fn unary(&mut self) -> (f64, bool) {
        let c = self.ws();
        if c == b'-' || c == b'+' {
            self.depth += 1;
            if self.depth > MAX_DEPTH {
                return (self.fail(ERR_SYNTAX), false);
            }
            self.i += 1;
            let (v, p) = self.unary();
            self.depth -= 1;
            return (if c == b'-' { -v } else { v }, p);
        }
        self.power()
    }

    fn power(&mut self) -> (f64, bool) {
        let (b, pct) = self.postfix();
        if self.ws() == b'^' {
            self.i += 1;
            let (e, _) = self.unary();
            let v = unsafe { pow(b, e) };
            return (self.check(v), false);
        }
        (b, pct)
    }

    fn postfix(&mut self) -> (f64, bool) {
        let mut v = self.primary();
        let mut pct = false;
        loop {
            match self.ws() {
                b'!' => {
                    v = self.factorial(v);
                    pct = false;
                }
                b'%' => {
                    v /= 100.0;
                    pct = true;
                }
                _ => return (v, pct),
            }
            self.i += 1;
        }
    }

    /// The inside of a pair of parentheses, entered just after the '('.
    fn group(&mut self) -> f64 {
        self.depth += 1;
        if self.depth > MAX_DEPTH {
            return self.fail(ERR_SYNTAX);
        }
        let v = self.expr();
        self.depth -= 1;
        if self.ws() == b')' {
            self.i += 1;
        } else if self.i < self.s.len() {
            return self.fail(ERR_SYNTAX);
        }
        v
    }

    fn primary(&mut self) -> f64 {
        let c = self.ws();
        if c == b'(' {
            self.i += 1;
            return self.group();
        }
        if c.is_ascii_digit() || c == b'.' {
            return self.number();
        }
        for (name, id) in NAMES {
            if self.s[self.i..].starts_with(name) {
                self.i += name.len();
                return match *id {
                    20 => PI,
                    21 => core::f64::consts::E,
                    f => {
                        let x = if self.ws() == b'(' {
                            self.i += 1;
                            self.group()
                        } else {
                            // "sin 30" / "√2": the function takes the next factor.
                            self.depth += 1;
                            if self.depth > MAX_DEPTH {
                                return self.fail(ERR_SYNTAX);
                            }
                            let (x, _) = self.unary();
                            self.depth -= 1;
                            x
                        };
                        if self.err != 0 {
                            return 0.0;
                        }
                        self.call(f, x)
                    }
                };
            }
        }
        self.fail(ERR_SYNTAX)
    }

    fn number(&mut self) -> f64 {
        let start = self.i;
        while self.peek().is_ascii_digit() || self.peek() == b'.' {
            self.i += 1;
        }
        let mut end = self.i;
        // "EE" exponent: an upper-case E, an optional sign, digits. A dangling E is ignored.
        if self.peek() == b'E' {
            let mut j = self.i + 1;
            if j < self.s.len() && (self.s[j] == b'-' || self.s[j] == b'+') {
                j += 1;
            }
            let digits = j;
            while j < self.s.len() && self.s[j].is_ascii_digit() {
                j += 1;
            }
            if j > digits {
                end = j;
            }
            self.i = j;
        }
        let mut buf = [0u8; 64];
        let n = end - start;
        if n == 0 || n >= buf.len() {
            return self.fail(ERR_SYNTAX);
        }
        buf[..n].copy_from_slice(&self.s[start..end]);
        let mut stop: *mut u8 = core::ptr::null_mut();
        let v = unsafe { strtod(buf.as_ptr(), &mut stop) };
        if stop as usize != buf.as_ptr() as usize + n {
            return self.fail(ERR_SYNTAX); // "." or "1.2.3"
        }
        self.check(v)
    }

    fn factorial(&mut self, x: f64) -> f64 {
        if x < 0.0 || x > 170.0 {
            return self.fail(ERR_MATH);
        }
        if unsafe { floor(x) } == x {
            let mut r = 1.0;
            let mut k = 2.0;
            while k <= x {
                r *= k;
                k += 1.0;
            }
            return r;
        }
        let v = unsafe { tgamma(x + 1.0) };
        self.check(v)
    }

    fn call(&mut self, f: u8, x: f64) -> f64 {
        let v = unsafe {
            match f {
                0..=2 => return self.trig(f, x),
                3 | 4 if x < -1.0 || x > 1.0 => return self.fail(ERR_MATH),
                3 => self.from_rad(asin(x)),
                4 => self.from_rad(acos(x)),
                5 => self.from_rad(atan(x)),
                6 => sinh(x),
                7 => cosh(x),
                8 => tanh(x),
                9 => asinh(x),
                10 => acosh(x),
                11 => atanh(x),
                12 => log(x),
                13 => log10(x),
                14 => log2(x),
                15 => sqrt(x),
                16 => cbrt(x),
                17 => {
                    if x < 0.0 {
                        -x
                    } else {
                        x
                    }
                }
                _ => exp(x),
            }
        };
        self.check(v)
    }

    fn from_rad(&self, r: f64) -> f64 {
        if self.deg { r * 180.0 / PI } else { r }
    }

    /// sin / cos / tan. In degree mode the quadrant angles are exact (sin 180° is 0, tan 90° is
    /// undefined); in radians a result within rounding noise of zero is zero.
    fn trig(&mut self, f: u8, x: f64) -> f64 {
        let mut a = x;
        if self.deg {
            let m = unsafe { fmod(x, 360.0) };
            if unsafe { fmod(m, 90.0) } == 0.0 {
                let q = (((m / 90.0) as i32) % 4 + 4) % 4;
                const S: [f64; 4] = [0.0, 1.0, 0.0, -1.0];
                return match f {
                    0 => S[q as usize],
                    1 => S[((q + 1) % 4) as usize],
                    _ if q % 2 == 1 => self.fail(ERR_MATH),
                    _ => 0.0,
                };
            }
            a = m * PI / 180.0;
        }
        let v = unsafe {
            match f {
                0 => sin(a),
                1 => cos(a),
                _ => tan(a),
            }
        };
        if v > -1e-15 && v < 1e-15 {
            return 0.0;
        }
        if f == 2 && (v > 1e15 || v < -1e15) {
            return self.fail(ERR_MATH);
        }
        self.check(v)
    }
}

/// Evaluates `s`. `deg` selects degrees for the trigonometric functions.
pub(crate) fn eval(s: &[u8], deg: bool) -> Result<f64, i32> {
    let mut p = P { s, i: 0, deg, err: 0, depth: 0 };
    if p.ws() == 0 {
        return Err(ERR_SYNTAX);
    }
    let v = p.expr();
    if p.err == 0 && p.ws() != 0 {
        p.err = ERR_SYNTAX; // a stray ')' or an unknown character
    }
    if p.err != 0 {
        return Err(p.err);
    }
    if v.is_nan() || v.is_infinite() {
        return Err(ERR_MATH);
    }
    Ok(if v == 0.0 { 0.0 } else { v }) // no "-0"
}

/// `v` as its sign, up to `sig` decimal digits (trailing zeros removed) and decimal exponent.
fn digits(v: f64, sig: usize, out: &mut [u8; 20]) -> (bool, usize, i32) {
    let mut buf = [0u8; 48];
    unsafe { snprintf(buf.as_mut_ptr(), buf.len(), b"%.*e\0".as_ptr(), (sig - 1) as i32, v) };
    let (mut n, mut i) = (0usize, 0usize);
    let neg = buf[0] == b'-';
    if neg {
        i = 1;
    }
    while buf[i] != b'e' && buf[i] != 0 {
        if buf[i].is_ascii_digit() && n < out.len() {
            out[n] = buf[i];
            n += 1;
        }
        i += 1;
    }
    let mut e = 0i32;
    let mut eneg = false;
    while buf[i] != 0 {
        if buf[i] == b'-' {
            eneg = true;
        } else if buf[i].is_ascii_digit() {
            e = e * 10 + (buf[i] - b'0') as i32;
        }
        i += 1;
    }
    while n > 1 && out[n - 1] == b'0' {
        n -= 1;
    }
    (neg, n, if eneg { -e } else { e })
}

/// Display form of `v` with at most `sig` (1..=15) significant digits: plain notation with
/// optional thousands separators while it fits, otherwise `d.dddE±x`. Returns the length.
pub(crate) fn fmt_num(v: f64, sig: usize, group: bool, out: &mut [u8]) -> usize {
    let mut n = 0usize;
    let mut put = |c: u8| {
        if n < out.len() {
            out[n] = c;
            n += 1;
        }
    };
    if v.is_nan() || v.is_infinite() {
        for c in b"Error" {
            put(*c);
        }
        return n;
    }
    if v == 0.0 {
        put(b'0');
        return n;
    }
    let sig = sig.clamp(1, 15);
    let mut d = [0u8; 20];
    let (neg, mut nd, mut e) = digits(v, sig, &mut d);
    let mut fixed = e >= 0 && (e as usize) < sig;
    if e < 0 && e >= -9 {
        // A small number spends its leading zeros out of the same digit budget.
        let keep = sig as i32 + e + 1;
        if keep >= 4 || nd as i32 <= keep {
            if (nd as i32) > keep {
                let r = digits(v, keep as usize, &mut d);
                nd = r.1;
                e = r.2;
            }
            fixed = true;
        }
    }
    if neg {
        put(b'-');
    }
    if !fixed {
        put(d[0]);
        if nd > 1 {
            put(b'.');
            for c in &d[1..nd] {
                put(*c);
            }
        }
        put(b'E');
        if e < 0 {
            put(b'-');
        }
        let mut a = if e < 0 { -e } else { e } as u32;
        let mut t = [0u8; 4];
        let mut k = 0;
        loop {
            t[k] = b'0' + (a % 10) as u8;
            k += 1;
            a /= 10;
            if a == 0 {
                break;
            }
        }
        while k > 0 {
            k -= 1;
            put(t[k]);
        }
        return n;
    }
    if e < 0 {
        put(b'0');
        put(b'.');
        for _ in 0..(-e - 1) {
            put(b'0');
        }
        for c in &d[..nd] {
            put(*c);
        }
        return n;
    }
    let int = e as usize + 1;
    for k in 0..int {
        if group && k > 0 && (int - k) % 3 == 0 {
            put(b',');
        }
        put(if k < nd { d[k] } else { b'0' });
    }
    if nd > int {
        put(b'.');
        for c in &d[int..nd] {
            put(*c);
        }
    }
    n
}

// ───────────────────────────── JNI ─────────────────────────────

/// `int nativeCalc(String expr, int deg, double[] out)`: 0 and out[0] = value, or an error code
/// (1 syntax, 2 undefined / overflow).
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCalc(env: Env, _c: Obj, expr: Obj, deg: i32, out: Obj) -> i32 {
    if expr.is_null() {
        return ERR_SYNTAX;
    }
    let get_len: unsafe extern "C" fn(Env, Obj) -> i32 = vt(env, GET_STRING_LENGTH);
    let get_reg: unsafe extern "C" fn(Env, Obj, i32, i32, *mut u16) = vt(env, GET_STRING_REGION);
    let n = get_len(env, expr);
    let mut w = [0u16; 512];
    let mut b = [0u8; 512];
    if n <= 0 || n as usize > w.len() {
        return ERR_SYNTAX;
    }
    let n = n as usize;
    get_reg(env, expr, 0, n as i32, w.as_mut_ptr());
    for i in 0..n {
        if w[i] > 126 {
            return ERR_SYNTAX;
        }
        b[i] = w[i] as u8;
    }
    match eval(&b[..n], deg != 0) {
        Ok(v) => {
            set_region(env, out, SET_DOUBLE_ARRAY_REGION, &[v]);
            0
        }
        Err(e) => e,
    }
}

/// `String nativeCalcFmt(double v, int sig, int group)`
#[no_mangle]
pub unsafe extern "C" fn Java_com_f22_iosshell_Core_nativeCalcFmt(env: Env, _c: Obj, v: f64, sig: i32, group: i32) -> Obj {
    let mut buf = [0u8; 64];
    let n = fmt_num(v, sig.clamp(1, 15) as usize, group != 0, &mut buf[..63]);
    buf[n] = 0;
    let mk: unsafe extern "C" fn(Env, *const u8) -> Obj = vt(env, NEW_STRING_UTF);
    mk(env, buf.as_ptr())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ev(s: &str) -> f64 {
        eval(s.as_bytes(), true).unwrap_or_else(|e| panic!("{s}: error {e}"))
    }

    fn rad(s: &str) -> f64 {
        eval(s.as_bytes(), false).unwrap()
    }

    fn show(v: f64, sig: usize) -> String {
        let mut b = [0u8; 64];
        let n = fmt_num(v, sig, true, &mut b);
        String::from_utf8(b[..n].to_vec()).unwrap()
    }

    fn calc(s: &str) -> String {
        show(ev(s), 12)
    }

    #[test]
    fn precedence_and_associativity() {
        assert_eq!(ev("1+2*3"), 7.0);
        assert_eq!(ev("(1+2)*3"), 9.0);
        assert_eq!(ev("10-4-3"), 3.0);
        assert_eq!(ev("100/10/5"), 2.0);
        assert_eq!(ev("2^3^2"), 512.0);
        assert_eq!(ev("-2^2"), -4.0);
        assert_eq!(ev("(-2)^2"), 4.0);
        assert_eq!(ev("2^-2"), 0.25);
        assert_eq!(ev("5*-3"), -15.0);
        assert_eq!(ev("--4"), 4.0);
        assert_eq!(ev(" 7 * ( 2 + 1 ) "), 21.0);
    }

    #[test]
    fn implicit_multiplication_and_open_parens() {
        assert_eq!(ev("2(3+4)"), 14.0);
        assert_eq!(ev("(1+1)(2+2)"), 8.0);
        assert_eq!(calc("2pi"), "6.28318530718");
        assert_eq!(ev("3sqrt(16)"), 12.0);
        assert_eq!(ev("2(3+4"), 14.0);
        assert_eq!(ev("sqrt(sqrt(16"), 2.0);
        assert_eq!(ev("3^2(4)"), 36.0);
    }

    #[test]
    fn percent_follows_the_pocket_calculator_rule() {
        assert_eq!(ev("200+10%"), 220.0);
        assert_eq!(ev("200-10%"), 180.0);
        assert_eq!(ev("200*10%"), 20.0);
        assert_eq!(ev("50%"), 0.5);
        assert_eq!(ev("50%*8"), 4.0);
        assert_eq!(ev("100+(10+5)%"), 115.0);
        assert_eq!(ev("100+10%*2"), 100.2);
    }

    #[test]
    fn decimal_artefacts_never_show() {
        assert_eq!(calc("0.1+0.2"), "0.3");
        assert_eq!(calc("1.1*3"), "3.3");
        assert_eq!(calc("1/3"), "0.333333333333");
        assert_eq!(calc("2/3"), "0.666666666667");
        assert_eq!(calc("1-0.9"), "0.1");
        assert_eq!(calc("4.35*100"), "435");
    }

    #[test]
    fn scientific_functions() {
        assert!((ev("sin(30)") - 0.5).abs() < 1e-15);
        assert_eq!(calc("sin(30)"), "0.5");
        assert_eq!(ev("sin(180)"), 0.0);
        assert_eq!(ev("cos(90)"), 0.0);
        assert_eq!(ev("cos(-180)"), -1.0);
        assert_eq!(ev("tan(45)").round(), 1.0);
        assert_eq!(calc("tan(45)"), "1");
        assert_eq!(calc("asin(1)"), "90");
        assert_eq!(calc("atan(1)"), "45");
        assert_eq!(rad("sin(pi)"), 0.0);
        assert_eq!(rad("cos(pi)"), -1.0);
        assert_eq!(show(rad("asin(1)"), 10), "1.570796327");
        assert_eq!(ev("ln(e)"), 1.0);
        assert_eq!(ev("log(1000)").round(), 3.0);
        assert_eq!(ev("lb(1024)"), 10.0);
        assert_eq!(ev("sqrt(2)^2").round(), 2.0);
        assert_eq!(calc("sqrt(2)^2"), "2");
        assert_eq!(ev("cbrt(27)"), 3.0);
        assert_eq!(ev("cbrt(-8)"), -2.0);
        assert_eq!(calc("sinh(1)"), "1.17520119364");
        assert_eq!(calc("atanh(tanh(0.5))"), "0.5");
        assert_eq!(ev("abs(-3)"), 3.0);
        assert_eq!(calc("exp(1)"), "2.71828182846");
        assert_eq!(ev("sin 30 + 1").round(), 2.0);
    }

    #[test]
    fn factorial_and_exponent_entry() {
        assert_eq!(ev("5!"), 120.0);
        assert_eq!(ev("0!"), 1.0);
        assert_eq!(ev("3!!"), 720.0);
        assert_eq!(ev("2^3!"), 64.0);
        assert_eq!(calc("0.5!"), "0.886226925453");
        assert_eq!(calc("170!"), "7.25741561531E306");
        assert_eq!(ev("1.5E3"), 1500.0);
        assert_eq!(ev("2E-2*100"), 2.0);
        assert_eq!(ev("5E"), 5.0);
        assert_eq!(ev("2e"), 2.0 * core::f64::consts::E);
    }

    #[test]
    fn errors() {
        let e = |s: &str| eval(s.as_bytes(), true);
        assert_eq!(e(""), Err(ERR_SYNTAX));
        assert_eq!(e("2+"), Err(ERR_SYNTAX));
        assert_eq!(e("()"), Err(ERR_SYNTAX));
        assert_eq!(e("2+*3"), Err(ERR_SYNTAX));
        assert_eq!(e("1.2.3"), Err(ERR_SYNTAX));
        assert_eq!(e("2)"), Err(ERR_SYNTAX));
        assert_eq!(e("foo(2)"), Err(ERR_SYNTAX));
        assert_eq!(e("1/0"), Err(ERR_MATH));
        assert_eq!(e("sqrt(-1)"), Err(ERR_MATH));
        assert_eq!(e("ln(0)"), Err(ERR_MATH));
        assert_eq!(e("tan(90)"), Err(ERR_MATH));
        assert_eq!(e("asin(2)"), Err(ERR_MATH));
        assert_eq!(e("171!"), Err(ERR_MATH));
        assert_eq!(e("(-1)!"), Err(ERR_MATH));
        assert_eq!(e("10^400"), Err(ERR_MATH));
        let deep = "(".repeat(200);
        assert_eq!(e(&deep), Err(ERR_SYNTAX));
        assert_eq!(e(&"-".repeat(400)), Err(ERR_SYNTAX));
    }

    #[test]
    fn formatting() {
        assert_eq!(show(0.0, 12), "0");
        assert_eq!(show(-0.5, 12), "-0.5");
        assert_eq!(show(1234567.0, 12), "1,234,567");
        assert_eq!(show(1234.5678, 12), "1,234.5678");
        assert_eq!(show(999999999999.0, 12), "999,999,999,999");
        assert_eq!(show(1e12, 12), "1E12");
        assert_eq!(show(1.5e-7, 12), "0.00000015");
        assert_eq!(show(1.0 / 3e6, 12), "0.000000333333");
        assert_eq!(show(1.23456789e-12, 12), "1.23456789E-12");
        assert_eq!(show(-2.5e20, 12), "-2.5E20");
        assert_eq!(show(123456789.123456789, 9), "123,456,789");
        assert_eq!(show(0.999999999999999, 12), "1");
        assert_eq!(show(f64::NAN, 12), "Error");
        let mut b = [0u8; 64];
        let n = fmt_num(1234567.25, 15, false, &mut b);
        assert_eq!(&b[..n], b"1234567.25");
    }

    #[test]
    fn a_formatted_result_evaluates_back_to_itself() {
        for s in ["1/7", "2^0.5", "123456.789*3", "1E20/3", "5E-9/7"] {
            let v = ev(s);
            let mut b = [0u8; 64];
            let n = fmt_num(v, 15, false, &mut b);
            let back = eval(&b[..n], true).unwrap();
            assert!(((back - v) / v).abs() < 1e-14, "{s}");
        }
    }
}
