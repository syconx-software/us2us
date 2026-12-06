//! Receiving keys: a 32-byte seed is the secret an app stores (in the Keychain or the Android Keystore); the X-Wing
//! key pair is derived from it whenever it is needed, exactly as us2us Drive does (`XWing::derive_keypair`).

use hpke::kem::XWing;
use hpke::{Deserializable, Kem, Serializable};
use zeroize::Zeroizing;

use crate::{Error, PUBLIC_KEY_LEN, SEED_LEN};

/// A fresh seed from the operating system's random source. Wiped when dropped.
///
/// # Errors
/// [`Error::Random`] when the random source does not answer.
pub fn generate_seed() -> Result<Zeroizing<[u8; SEED_LEN]>, Error> {
    let mut seed = Zeroizing::new([0u8; SEED_LEN]);
    getrandom::fill(seed.as_mut_slice()).map_err(|_| Error::Random)?;
    Ok(seed)
}

/// The public key (1216 bytes) others seal to, from a seed.
///
/// # Errors
/// [`Error::InvalidSeed`] for a seed that is not 32 bytes long.
pub fn public_key(seed: &[u8]) -> Result<Vec<u8>, Error> {
    Ok(ReceivingKey::from_seed(seed)?.public.to_bytes().to_vec())
}

/// Checks that `public_key` is an X-Wing public key one can seal to: the right length and a valid encoding.
///
/// # Errors
/// [`Error::InvalidPublicKey`] otherwise.
pub fn validate_public_key(public_key: &[u8]) -> Result<(), Error> {
    parse_public_key(public_key).map(|_| ())
}

pub(crate) fn parse_public_key(bytes: &[u8]) -> Result<<XWing as Kem>::PublicKey, Error> {
    if bytes.len() != PUBLIC_KEY_LEN {
        return Err(Error::InvalidPublicKey);
    }
    <XWing as Kem>::PublicKey::from_bytes(bytes).map_err(|_| Error::InvalidPublicKey)
}

/// A key pair derived from a seed. The private half (an X-Wing decapsulation key, wiped when dropped through the
/// `x-wing` crate's `zeroize` feature) lives only while this value does.
pub(crate) struct ReceivingKey {
    pub(crate) private: <XWing as Kem>::PrivateKey,
    pub(crate) public: <XWing as Kem>::PublicKey,
}

impl ReceivingKey {
    pub(crate) fn from_seed(seed: &[u8]) -> Result<Self, Error> {
        let seed: &[u8; SEED_LEN] = seed.try_into().map_err(|_| Error::InvalidSeed)?;
        let (private, public) = XWing::derive_keypair(seed);
        Ok(Self { private, public })
    }
}
