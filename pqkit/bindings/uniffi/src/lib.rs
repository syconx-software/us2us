//! pqkit for Swift and Kotlin. `UniFFI` generates the bindings (`scripts/build.sh`): Swift module `PqKit` (C module
//! `PqKitFFI`), Kotlin package `com.syconx.pqkit`. The functions are pqkit's, with byte arrays (`Data`,
//! `ByteArray`) at the border and every length checked in Rust.
//!
//! Seeds and plaintexts handed in are taken as owned buffers and wiped here when done. `UniFFI`'s own transport
//! buffers (one copy each way) are freed without wiping; what is returned lives in the app's memory, which the app
//! owns.
//!
//! The generated scaffolding uses `unsafe` for the C calls (and allows it for itself); nothing written here does,
//! which `deny(unsafe_code)` enforces.

#![deny(unsafe_code)]
#![warn(clippy::pedantic)]
// UniFFI passes arguments by value (Vec<u8>, records): taking them as such is its calling convention.
#![allow(clippy::needless_pass_by_value)]

use std::fmt;

use zeroize::Zeroizing;

uniffi::setup_scaffolding!("pqkit");

/// Why a pqkit call failed: Swift `PqKitError`, Kotlin `PqKitException`. Input checks name what was wrong; a value
/// that does not open is always `Decrypt`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum PqKitError {
    /// A seed that is not 32 bytes long.
    InvalidSeed,
    /// Not an X-Wing public key (1216 bytes, valid encoding).
    InvalidPublicKey,
    /// An empty `info`.
    InvalidInfo,
    /// An encapsulated key that is not 1120 bytes, a ciphertext shorter than its 16-byte tag, or a plaintext too long.
    InvalidLength,
    /// Sealed to another key, for another `info` or `aad`, or changed.
    Decrypt,
    /// The operating system's random source did not answer.
    Random,
}

impl From<pqkit::Error> for PqKitError {
    fn from(error: pqkit::Error) -> Self {
        match error {
            pqkit::Error::InvalidSeed => PqKitError::InvalidSeed,
            pqkit::Error::InvalidPublicKey => PqKitError::InvalidPublicKey,
            pqkit::Error::InvalidInfo => PqKitError::InvalidInfo,
            pqkit::Error::InvalidLength => PqKitError::InvalidLength,
            pqkit::Error::Decrypt => PqKitError::Decrypt,
            pqkit::Error::Random => PqKitError::Random,
        }
    }
}

impl From<PqKitError> for pqkit::Error {
    fn from(error: PqKitError) -> Self {
        match error {
            PqKitError::InvalidSeed => pqkit::Error::InvalidSeed,
            PqKitError::InvalidPublicKey => pqkit::Error::InvalidPublicKey,
            PqKitError::InvalidInfo => pqkit::Error::InvalidInfo,
            PqKitError::InvalidLength => pqkit::Error::InvalidLength,
            PqKitError::Decrypt => pqkit::Error::Decrypt,
            PqKitError::Random => pqkit::Error::Random,
        }
    }
}

impl fmt::Display for PqKitError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(&pqkit::Error::from(*self), f)
    }
}

impl std::error::Error for PqKitError {}

/// What [`seal`] gives: the encapsulated key (1120 bytes) and the ciphertext (plaintext length + 16). Neither is
/// secret; both are needed to open.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Sealed {
    pub enc: Vec<u8>,
    pub ciphertext: Vec<u8>,
}

/// A fresh 32-byte seed from the operating system's random source: the secret to store (Keychain, Android Keystore).
///
/// # Errors
/// [`PqKitError::Random`].
#[uniffi::export]
pub fn generate_seed() -> Result<Vec<u8>, PqKitError> {
    Ok(pqkit::generate_seed()?.to_vec())
}

/// The public key (1216 bytes) the seed determines, to publish.
///
/// # Errors
/// [`PqKitError::InvalidSeed`].
#[uniffi::export]
pub fn public_key_from_seed(seed: Vec<u8>) -> Result<Vec<u8>, PqKitError> {
    let seed = Zeroizing::new(seed);
    Ok(pqkit::public_key(&seed)?)
}

/// Checks a received public key before it is stored or sealed to.
///
/// # Errors
/// [`PqKitError::InvalidPublicKey`].
#[uniffi::export]
pub fn validate_public_key(public_key: Vec<u8>) -> Result<(), PqKitError> {
    Ok(pqkit::validate_public_key(&public_key)?)
}

/// Seals `plaintext` to `recipient_public_key`, bound to `info` (the context, never empty) and `aad` (may be empty).
///
/// # Errors
/// [`PqKitError::InvalidPublicKey`], [`PqKitError::InvalidInfo`], [`PqKitError::Random`],
/// [`PqKitError::InvalidLength`].
#[uniffi::export]
pub fn seal(
    recipient_public_key: Vec<u8>,
    info: Vec<u8>,
    aad: Vec<u8>,
    plaintext: Vec<u8>,
) -> Result<Sealed, PqKitError> {
    let plaintext = Zeroizing::new(plaintext);
    let sealed = pqkit::seal(&recipient_public_key, &info, &aad, &plaintext)?;
    Ok(Sealed {
        enc: sealed.enc,
        ciphertext: sealed.ciphertext,
    })
}

/// Opens what [`seal`] gave, with the recipient's seed and the same `info` and `aad`.
///
/// # Errors
/// [`PqKitError::InvalidSeed`], [`PqKitError::InvalidInfo`], [`PqKitError::InvalidLength`], [`PqKitError::Decrypt`].
#[uniffi::export]
pub fn open(
    seed: Vec<u8>,
    enc: Vec<u8>,
    info: Vec<u8>,
    aad: Vec<u8>,
    ciphertext: Vec<u8>,
) -> Result<Vec<u8>, PqKitError> {
    let seed = Zeroizing::new(seed);
    let plaintext = pqkit::open(&seed, &enc, &info, &aad, &ciphertext)?;
    Ok(plaintext.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_errors_cross_the_border() {
        let seed = generate_seed().unwrap();
        let public = public_key_from_seed(seed.clone()).unwrap();
        validate_public_key(public.clone()).unwrap();
        let sealed = seal(
            public,
            b"pqkit/test".to_vec(),
            b"aad".to_vec(),
            b"hello".to_vec(),
        )
        .unwrap();
        let opened = open(
            seed.clone(),
            sealed.enc.clone(),
            b"pqkit/test".to_vec(),
            b"aad".to_vec(),
            sealed.ciphertext.clone(),
        )
        .unwrap();
        assert_eq!(opened, b"hello");
        assert_eq!(
            open(
                seed,
                sealed.enc,
                b"pqkit/test".to_vec(),
                Vec::new(),
                sealed.ciphertext
            ),
            Err(PqKitError::Decrypt)
        );
        assert_eq!(
            public_key_from_seed(vec![0; 31]),
            Err(PqKitError::InvalidSeed)
        );
        assert_eq!(
            validate_public_key(vec![0; 10]),
            Err(PqKitError::InvalidPublicKey)
        );
    }

    #[test]
    fn every_error_maps_both_ways() {
        for error in [
            pqkit::Error::InvalidSeed,
            pqkit::Error::InvalidPublicKey,
            pqkit::Error::InvalidInfo,
            pqkit::Error::InvalidLength,
            pqkit::Error::Decrypt,
            pqkit::Error::Random,
        ] {
            assert_eq!(pqkit::Error::from(PqKitError::from(error)), error);
        }
    }
}
