//! UniFFI's generator, pinned to the library's UniFFI version (scripts/build.sh calls it).

fn main() {
    uniffi::uniffi_bindgen_main();
}
