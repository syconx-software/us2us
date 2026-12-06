//! Sealing to a public key: HPKE (RFC 9180) base mode, single shot, with X-Wing, HKDF-SHA256 and ChaCha20-Poly1305.
//! The same construction as us2us Drive's `share.rs`; there the encapsulated key and the ciphertext travel as one
//! value (`enc ‖ ciphertext`), here they are returned apart and the caller decides how to frame them.

use hpke::aead::ChaCha20Poly1305;
use hpke::kdf::HkdfSha256;
use hpke::kem::XWing;
use hpke::{Deserializable, Kem, OpModeR, OpModeS, Serializable};
use zeroize::Zeroizing;

use crate::keys::{parse_public_key, ReceivingKey};
use crate::{Error, ENCAPSULATED_KEY_LEN, TAG_LEN};

/// What [`seal`] gives: both parts are needed to open, neither is secret.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Sealed {
    /// The X-Wing encapsulated key, [`ENCAPSULATED_KEY_LEN`] bytes.
    pub enc: Vec<u8>,
    /// The ChaCha20-Poly1305 ciphertext: as long as the plaintext, plus a [`TAG_LEN`]-byte tag.
    pub ciphertext: Vec<u8>,
}

/// Seals `plaintext` to the holder of `recipient_public_key`.
///
/// `info` names the context (an app, a format and its version, the parties): a value sealed under one `info` never
/// opens under another. `aad` is data the ciphertext is bound to but does not carry (a header sent beside it); it may
/// be empty. Each call draws fresh randomness, so sealing the same plaintext twice gives different values.
///
/// # Errors
/// [`Error::InvalidPublicKey`]; [`Error::InvalidInfo`] for an empty `info`; [`Error::Random`] when the random source
/// does not answer; [`Error::InvalidLength`] for a plaintext too long for the AEAD.
pub fn seal(
    recipient_public_key: &[u8],
    info: &[u8],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<Sealed, Error> {
    let recipient = parse_public_key(recipient_public_key)?;
    if info.is_empty() {
        return Err(Error::InvalidInfo);
    }
    // hpke draws the encapsulation's randomness from the same source and cannot report a failure of it: ask first,
    // so a missing source is an error here instead of a panic inside hpke.
    getrandom::fill(&mut [0u8; 1]).map_err(|_| Error::Random)?;
    let (enc, ciphertext) = hpke::single_shot_seal::<ChaCha20Poly1305, HkdfSha256, XWing>(
        &OpModeS::Base,
        &recipient,
        info,
        plaintext,
        aad,
    )
    .map_err(|_| Error::InvalidLength)?;
    Ok(Sealed {
        enc: enc.to_bytes().to_vec(),
        ciphertext,
    })
}

/// Opens what [`seal`] gave, with the recipient's seed and the same `info` and `aad`. The plaintext is wiped when
/// dropped.
///
/// # Errors
/// [`Error::InvalidSeed`]; [`Error::InvalidInfo`] for an empty `info`; [`Error::InvalidLength`] for an encapsulated
/// key of the wrong length or a ciphertext shorter than its tag; [`Error::Decrypt`] when it was sealed to another key,
/// for another `info` or `aad`, or changed.
pub fn open(
    seed: &[u8],
    enc: &[u8],
    info: &[u8],
    aad: &[u8],
    ciphertext: &[u8],
) -> Result<Zeroizing<Vec<u8>>, Error> {
    let receiver = ReceivingKey::from_seed(seed)?;
    if info.is_empty() {
        return Err(Error::InvalidInfo);
    }
    if enc.len() != ENCAPSULATED_KEY_LEN || ciphertext.len() < TAG_LEN {
        return Err(Error::InvalidLength);
    }
    let enc = <XWing as Kem>::EncappedKey::from_bytes(enc).map_err(|_| Error::InvalidLength)?;
    let plaintext = hpke::single_shot_open::<ChaCha20Poly1305, HkdfSha256, XWing>(
        &OpModeR::Base,
        &receiver.private,
        &enc,
        info,
        ciphertext,
        aad,
    )
    .map_err(|_| Error::Decrypt)?;
    Ok(Zeroizing::new(plaintext))
}
