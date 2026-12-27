#![deny(unsafe_code)]

#[forbid(unsafe_code)]
pub mod analysis;
#[forbid(unsafe_code)]
pub mod decode;
#[forbid(unsafe_code)]
pub mod dsp;
#[forbid(unsafe_code)]
pub mod engine;

#[cfg(target_os = "android")]
mod jni;
