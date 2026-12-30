//! libiosshell: the one native core of the iOS shell (Home Screen, Liquid Glass Control
//! Center / Notification Center, Lock Screen).
//!
//! `no_std`, zero crates, no Rust allocator: the only imports are a handful of bionic
//! libc/libm/libandroid symbols. Everything two surfaces need (spring, superellipse, box blur,
//! rubber band, Bikram Sambat calendar, JNI plumbing) lives once, in `sys` or the module that
//! owns it, and is exported to Java through the single class `com.f22.iosshell.Core`.
#![cfg_attr(not(test), no_std)]
#![allow(clippy::missing_safety_doc, clippy::too_many_arguments)]

mod apps;
mod calc;
mod calcpad;
mod calls;
mod home;
mod island;
mod lock;
mod land;
mod net;
mod notes;
mod phone;
mod reveal;
mod shade;
mod sky;
mod sys;
