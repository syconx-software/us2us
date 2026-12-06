//! Interoperability with us2us Drive: values sealed by Drive core (`share.rs` and its users: a shared key, a shared
//! root's key, a drop's secret with aad, notices of 300 and 0 bytes with aad) open in pqkit, and refuse to open once
//! changed. The vectors (tests/vectors/drive-interop.txt) hold throwaway test keys only.
//!
//! The other direction (Drive opens what pqkit seals) was checked against Drive's own `open_*` functions when these
//! vectors were made; the format is the same both ways.

use pqkit::{open, public_key, validate_public_key, Error};

const VECTORS: &str = include_str!("vectors/drive-interop.txt");

struct Vector {
    name: String,
    seed: Vec<u8>,
    info: Vec<u8>,
    aad: Vec<u8>,
    enc: Vec<u8>,
    ciphertext: Vec<u8>,
    plaintext: Vec<u8>,
}

fn unhex(text: &str) -> Vec<u8> {
    assert!(text.len().is_multiple_of(2), "odd hex length");
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).expect("hex"))
        .collect()
}

fn vectors() -> Vec<Vector> {
    let mut out = Vec::new();
    for block in VECTORS.split("\n\n") {
        let fields: Vec<(&str, &str)> = block
            .lines()
            .filter(|line| !line.starts_with('#') && !line.is_empty())
            .map(|line| line.split_once(':').expect("field: value"))
            .map(|(key, value)| (key, value.trim()))
            .collect();
        if fields.is_empty() {
            continue;
        }
        let field = |name: &str| fields.iter().find(|(key, _)| *key == name).expect(name).1;
        out.push(Vector {
            name: field("name").to_owned(),
            seed: unhex(field("seed")),
            info: unhex(field("info")),
            aad: unhex(field("aad")),
            enc: unhex(field("enc")),
            ciphertext: unhex(field("ciphertext")),
            plaintext: unhex(field("plaintext")),
        });
    }
    out
}

#[test]
fn all_vectors_are_read() {
    let names: Vec<String> = vectors().into_iter().map(|v| v.name).collect();
    assert_eq!(
        names,
        [
            "drive-seal-key",
            "drive-share-key",
            "drive-drop-secret",
            "drive-notice-300",
            "drive-notice-empty"
        ]
    );
}

#[test]
fn pqkit_opens_what_drive_sealed() {
    for v in vectors() {
        validate_public_key(&public_key(&v.seed).unwrap()).unwrap();
        let opened = open(&v.seed, &v.enc, &v.info, &v.aad, &v.ciphertext)
            .unwrap_or_else(|e| panic!("{}: {e}", v.name));
        assert_eq!(opened.as_slice(), v.plaintext.as_slice(), "{}", v.name);
    }
}

#[test]
fn drive_values_refuse_to_open_when_changed() {
    for v in vectors() {
        let refused = |enc: &[u8], info: &[u8], aad: &[u8], ciphertext: &[u8]| {
            assert_eq!(
                open(&v.seed, enc, info, aad, ciphertext).map(|p| p.to_vec()),
                Err(Error::Decrypt),
                "{}",
                v.name
            );
        };
        let flip = |bytes: &[u8], at: usize| {
            let mut changed = bytes.to_vec();
            changed[at] ^= 1;
            changed
        };
        refused(&flip(&v.enc, 0), &v.info, &v.aad, &v.ciphertext);
        refused(
            &v.enc,
            &flip(&v.info, v.info.len() - 1),
            &v.aad,
            &v.ciphertext,
        );
        refused(
            &v.enc,
            &v.info,
            &[v.aad.as_slice(), b"!"].concat(),
            &v.ciphertext,
        );
        refused(
            &v.enc,
            &v.info,
            &v.aad,
            &flip(&v.ciphertext, v.ciphertext.len() - 1),
        );
        let mut other_seed = v.seed.clone();
        other_seed[0] ^= 1;
        assert_eq!(
            open(&other_seed, &v.enc, &v.info, &v.aad, &v.ciphertext).map(|p| p.to_vec()),
            Err(Error::Decrypt),
            "{}",
            v.name
        );
    }
}
