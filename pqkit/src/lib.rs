//! pqkit: post-quantum public-key encryption shared by the us2us apps.
//!
//! One suite, the one us2us Drive ships: HPKE (RFC 9180) base mode with the X-Wing hybrid KEM (X25519 + ML-KEM-768,
//! HPKE KEM ID 0x647a), HKDF-SHA256 and ChaCha20-Poly1305. A value sealed by either opens in the other.
//!
//! - [`generate_seed`]: a 32-byte seed, the only secret an app stores.
//! - [`public_key`]: the 1216-byte public key the seed determines; [`validate_public_key`] checks one received.
//! - [`seal`]: plaintext to a public key, bound to the caller's `info` and `aad`; gives a 1120-byte encapsulated key
//!   and the ciphertext.
//! - [`open`]: the plaintext back, with the seed and the same `info` and `aad`.
//!
//! Every input is checked; a bad one is an [`Error`], never a panic. Secrets held here (seeds, private keys,
//! opened plaintext) are wiped when dropped. Modules: `keys` (seeds and key pairs) and `seal` (HPKE); hybrid
//! signatures are planned as a separate `sign` module with its own seed, beside these.

#![forbid(unsafe_code)]
#![warn(clippy::pedantic)]

mod error;
mod keys;
mod seal;

pub use error::Error;
pub use keys::{generate_seed, public_key, validate_public_key};
pub use seal::{open, seal, Sealed};

/// Length of a seed.
pub const SEED_LEN: usize = 32;
/// Length of an X-Wing public key.
pub const PUBLIC_KEY_LEN: usize = 1216;
/// Length of an X-Wing encapsulated key.
pub const ENCAPSULATED_KEY_LEN: usize = 1120;
/// Length of the ChaCha20-Poly1305 tag at the end of every ciphertext.
pub const TAG_LEN: usize = 16;
