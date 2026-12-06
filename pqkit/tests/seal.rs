//! Sealing and opening: round trips, and every way a value must refuse to open.

use pqkit::{
    generate_seed, open, public_key, seal, validate_public_key, Error, Sealed,
    ENCAPSULATED_KEY_LEN, PUBLIC_KEY_LEN, SEED_LEN, TAG_LEN,
};

const INFO: &[u8] = b"pqkit/test/v1";
const AAD: &[u8] = b"header";

struct Party {
    seed: Vec<u8>,
    public: Vec<u8>,
}

fn party() -> Party {
    let seed = generate_seed().unwrap().to_vec();
    let public = public_key(&seed).unwrap();
    Party { seed, public }
}

fn sealed(to: &Party, plaintext: &[u8]) -> Sealed {
    seal(&to.public, INFO, AAD, plaintext).unwrap()
}

fn open_as(by: &Party, sealed: &Sealed) -> Result<Vec<u8>, Error> {
    open(&by.seed, &sealed.enc, INFO, AAD, &sealed.ciphertext).map(|p| p.to_vec())
}

#[test]
fn round_trip() {
    let bob = party();
    let sealed = sealed(&bob, b"hello, post-quantum world");
    assert_eq!(sealed.enc.len(), ENCAPSULATED_KEY_LEN);
    assert_eq!(sealed.ciphertext.len(), 25 + TAG_LEN);
    assert_eq!(
        open_as(&bob, &sealed).unwrap(),
        b"hello, post-quantum world"
    );
}

#[test]
fn empty_plaintext() {
    let bob = party();
    let sealed = sealed(&bob, b"");
    assert_eq!(sealed.ciphertext.len(), TAG_LEN);
    assert_eq!(open_as(&bob, &sealed).unwrap(), b"");
}

#[test]
fn one_mebibyte_plaintext() {
    let bob = party();
    let plaintext: Vec<u8> = (0..1 << 20).map(|i: u32| (i % 251) as u8).collect();
    let sealed = sealed(&bob, &plaintext);
    assert_eq!(sealed.ciphertext.len(), plaintext.len() + TAG_LEN);
    assert_eq!(open_as(&bob, &sealed).unwrap(), plaintext);
}

#[test]
fn empty_aad_is_allowed_and_distinct() {
    let bob = party();
    let sealed = seal(&bob.public, INFO, &[], b"x").unwrap();
    assert_eq!(
        &*open(&bob.seed, &sealed.enc, INFO, &[], &sealed.ciphertext).unwrap(),
        b"x"
    );
    assert_eq!(open_as(&bob, &sealed), Err(Error::Decrypt));
}

#[test]
fn keys_and_seeds() {
    let seed = generate_seed().unwrap();
    assert_eq!(seed.len(), SEED_LEN);
    assert_ne!(*seed, *generate_seed().unwrap(), "fresh seeds differ");
    let public = public_key(seed.as_slice()).unwrap();
    assert_eq!(public.len(), PUBLIC_KEY_LEN);
    assert_eq!(
        public,
        public_key(seed.as_slice()).unwrap(),
        "the seed determines the key"
    );
    validate_public_key(&public).unwrap();
}

#[test]
fn sealing_is_randomized() {
    let bob = party();
    let (a, b) = (sealed(&bob, b"same"), sealed(&bob, b"same"));
    assert_ne!(a.enc, b.enc);
    assert_ne!(a.ciphertext, b.ciphertext);
}

#[test]
fn wrong_key_fails() {
    let (bob, eve) = (party(), party());
    assert_eq!(
        open_as(&eve, &sealed(&bob, b"for bob")),
        Err(Error::Decrypt)
    );
}

#[test]
fn tampered_enc_fails() {
    let bob = party();
    let sealed = sealed(&bob, b"secret");
    for at in [0, ENCAPSULATED_KEY_LEN / 2, 1087, ENCAPSULATED_KEY_LEN - 1] {
        let mut changed = sealed.clone();
        changed.enc[at] ^= 0x01;
        assert_eq!(
            open_as(&bob, &changed),
            Err(Error::Decrypt),
            "enc byte {at}"
        );
    }
}

#[test]
fn tampered_ciphertext_fails() {
    let bob = party();
    let sealed = sealed(&bob, b"secret message");
    for at in 0..sealed.ciphertext.len() {
        let mut changed = sealed.clone();
        changed.ciphertext[at] ^= 0x80;
        assert_eq!(
            open_as(&bob, &changed),
            Err(Error::Decrypt),
            "ciphertext byte {at}"
        );
    }
    let mut longer = sealed.clone();
    longer.ciphertext.push(0);
    assert_eq!(open_as(&bob, &longer), Err(Error::Decrypt));
    let mut shorter = sealed;
    shorter.ciphertext.pop();
    assert_eq!(open_as(&bob, &shorter), Err(Error::Decrypt));
}

#[test]
fn tampered_aad_fails() {
    let bob = party();
    let sealed = sealed(&bob, b"secret");
    for aad in [&b"headex"[..], b"header ", b"heade", b""] {
        assert_eq!(
            open(&bob.seed, &sealed.enc, INFO, aad, &sealed.ciphertext).map(|p| p.to_vec()),
            Err(Error::Decrypt)
        );
    }
}

#[test]
fn tampered_info_fails() {
    let bob = party();
    let sealed = sealed(&bob, b"secret");
    for info in [&b"pqkit/test/v2"[..], b"pqkit/test/v1\0", b"pqkit/test/v"] {
        assert_eq!(
            open(&bob.seed, &sealed.enc, info, AAD, &sealed.ciphertext).map(|p| p.to_vec()),
            Err(Error::Decrypt)
        );
    }
}

#[test]
fn bad_public_key_is_rejected() {
    let good = party().public;
    let mut bad_encoding = good.clone();
    // The ML-KEM-768 part must hold 12-bit coefficients below q = 3329: all ones is out of range.
    bad_encoding[..1184].fill(0xff);
    let candidates: [&[u8]; 5] = [
        &[],
        &good[..PUBLIC_KEY_LEN - 1],
        &[good.as_slice(), &[0]].concat(),
        &bad_encoding,
        &[0u8; 32],
    ];
    for candidate in candidates {
        assert_eq!(
            validate_public_key(candidate),
            Err(Error::InvalidPublicKey),
            "{} bytes",
            candidate.len()
        );
        assert_eq!(
            seal(candidate, INFO, AAD, b"x"),
            Err(Error::InvalidPublicKey)
        );
    }
}

#[test]
fn bad_seed_is_rejected() {
    let bob = party();
    let sealed = sealed(&bob, b"x");
    for seed in [&[][..], &[1u8; 31], &[1u8; 33], &[1u8; 64]] {
        assert_eq!(public_key(seed), Err(Error::InvalidSeed));
        assert_eq!(
            open(seed, &sealed.enc, INFO, AAD, &sealed.ciphertext).map(|p| p.to_vec()),
            Err(Error::InvalidSeed)
        );
    }
}

#[test]
fn empty_info_is_rejected() {
    let bob = party();
    assert_eq!(seal(&bob.public, b"", AAD, b"x"), Err(Error::InvalidInfo));
    let sealed = sealed(&bob, b"x");
    assert_eq!(
        open(&bob.seed, &sealed.enc, b"", AAD, &sealed.ciphertext).map(|p| p.to_vec()),
        Err(Error::InvalidInfo)
    );
}

#[test]
fn bad_lengths_are_rejected() {
    let bob = party();
    let sealed = sealed(&bob, b"x");
    let open_with = |enc: &[u8], ciphertext: &[u8]| {
        open(&bob.seed, enc, INFO, AAD, ciphertext).map(|p| p.to_vec())
    };
    assert_eq!(
        open_with(&sealed.enc[1..], &sealed.ciphertext),
        Err(Error::InvalidLength)
    );
    assert_eq!(
        open_with(&[sealed.enc.as_slice(), &[0]].concat(), &sealed.ciphertext),
        Err(Error::InvalidLength)
    );
    assert_eq!(
        open_with(&[], &sealed.ciphertext),
        Err(Error::InvalidLength)
    );
    assert_eq!(
        open_with(&sealed.enc, &sealed.ciphertext[..TAG_LEN - 1]),
        Err(Error::InvalidLength)
    );
    assert_eq!(open_with(&sealed.enc, &[]), Err(Error::InvalidLength));
    // A tag's worth of anything is the right shape, and still does not open.
    assert_eq!(open_with(&sealed.enc, &[0u8; TAG_LEN]), Err(Error::Decrypt));
    assert_eq!(
        open_with(&[0u8; ENCAPSULATED_KEY_LEN], &sealed.ciphertext),
        Err(Error::Decrypt)
    );
}

#[test]
fn errors_have_stable_names() {
    let all = [
        (Error::InvalidSeed, "InvalidSeed"),
        (Error::InvalidPublicKey, "InvalidPublicKey"),
        (Error::InvalidInfo, "InvalidInfo"),
        (Error::InvalidLength, "InvalidLength"),
        (Error::Decrypt, "Decrypt"),
        (Error::Random, "Random"),
    ];
    for (error, name) in all {
        assert_eq!(error.name(), name);
        assert!(!error.to_string().is_empty());
    }
}
