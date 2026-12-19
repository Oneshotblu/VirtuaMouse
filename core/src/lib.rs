//! VirtuaMouse core: protocol, PC connection flow and persistent storage.
//!
//! Pure Rust, no platform APIs. Used by the Windows app (and its tests) and as
//! the reference implementation for the Android side.

pub mod apk_share;
pub mod connection;
pub mod protocol;
pub mod store;

#[cfg(any(test, feature = "testphone"))]
pub mod testphone;

#[cfg(test)]
mod tests;
