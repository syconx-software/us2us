use core::fmt;

/// Why a pqkit operation failed.
///
/// Input checks name what was wrong, since they reveal nothing secret. Opening is deliberately coarse: a value that
/// does not open is [`Error::Decrypt`], whatever the cause (wrong key, changed bytes, another `info` or `aad`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Error {
    /// A seed that is not [`crate::SEED_LEN`] bytes long.
    InvalidSeed,
    /// Not an X-Wing public key: not [`crate::PUBLIC_KEY_LEN`] bytes long, or not a valid encoding.
    InvalidPublicKey,
    /// An empty `info`: every use must name its own context, so a value sealed for one purpose never opens as
    /// another.
    InvalidInfo,
    /// An encapsulated key that is not [`crate::ENCAPSULATED_KEY_LEN`] bytes long, a ciphertext shorter than
    /// [`crate::TAG_LEN`], or a plaintext too long for the AEAD.
    InvalidLength,
    /// The value did not open: sealed to another key, for another `info` or `aad`, or changed.
    Decrypt,
    /// The operating system's random source did not answer.
    Random,
}

impl Error {
    /// The variant's name, the same in every binding (Swift, Kotlin, JavaScript).
    #[must_use]
    pub fn name(self) -> &'static str {
        match self {
            Error::InvalidSeed => "InvalidSeed",
            Error::InvalidPublicKey => "InvalidPublicKey",
            Error::InvalidInfo => "InvalidInfo",
            Error::InvalidLength => "InvalidLength",
            Error::Decrypt => "Decrypt",
            Error::Random => "Random",
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Error::InvalidSeed => "the seed is not 32 bytes long",
            Error::InvalidPublicKey => "not an X-Wing public key",
            Error::InvalidInfo => "info must not be empty",
            Error::InvalidLength => {
                "the encapsulated key, ciphertext or plaintext has an invalid length"
            }
            Error::Decrypt => "the ciphertext could not be decrypted",
            Error::Random => "the random source is unavailable",
        })
    }
}

impl std::error::Error for Error {}
