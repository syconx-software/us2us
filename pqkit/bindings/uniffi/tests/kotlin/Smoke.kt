// Kotlin calls pqkit through the generated bindings and JNA, on the JVM as on Android (scripts/build.sh test-kotlin):
// a round trip, the exceptions Kotlin sees, and the values us2us Drive sealed.
//
// Usage: java -Djna.library.path=<dir of libpqkit_uniffi> -cp smoke.jar:jna.jar SmokeKt <drive-interop.txt>

import com.syconx.pqkit.PqKitException
import com.syconx.pqkit.generateSeed
import com.syconx.pqkit.open
import com.syconx.pqkit.publicKeyFromSeed
import com.syconx.pqkit.seal
import com.syconx.pqkit.validatePublicKey
import java.io.File
import kotlin.system.exitProcess

private var checks = 0
private var failures = 0

private fun check(condition: Boolean, what: String) {
    checks += 1
    if (!condition) {
        failures += 1
        println("FAIL: $what")
    }
}

private inline fun <reified E : PqKitException> expect(what: String, body: () -> Unit) {
    try {
        body()
        check(false, "$what: no exception, expected ${E::class.simpleName}")
    } catch (e: PqKitException) {
        check(e is E, "$what: ${e::class.simpleName}, expected ${E::class.simpleName}")
    }
}

private fun unhex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private fun ByteArray.flipped(at: Int): ByteArray = copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }

fun main(args: Array<String>) {
    val info = "pqkit/test/v1".toByteArray()
    val aad = "header".toByteArray()

    val seed = generateSeed()
    check(seed.size == 32, "seed is 32 bytes")
    check(!seed.contentEquals(generateSeed()), "fresh seeds differ")
    val publicKey = publicKeyFromSeed(seed)
    check(publicKey.size == 1216, "public key is 1216 bytes")
    check(publicKey.contentEquals(publicKeyFromSeed(seed)), "the seed determines the key")
    validatePublicKey(publicKey)

    val sealed = seal(publicKey, info, aad, "hello from kotlin".toByteArray())
    check(sealed.enc.size == 1120, "enc is 1120 bytes")
    check(sealed.ciphertext.size == 17 + 16, "ciphertext is plaintext + 16")
    check(String(open(seed, sealed.enc, info, aad, sealed.ciphertext)) == "hello from kotlin", "round trip")
    val empty = seal(publicKey, info, ByteArray(0), ByteArray(0))
    check(open(seed, empty.enc, info, ByteArray(0), empty.ciphertext).isEmpty(), "empty plaintext and aad")
    val big = ByteArray(1 shl 20) { (it % 251).toByte() }
    val bigSealed = seal(publicKey, info, aad, big)
    check(open(seed, bigSealed.enc, info, aad, bigSealed.ciphertext).contentEquals(big), "1 MiB round trip")

    val (enc, ciphertext) = sealed.enc to sealed.ciphertext
    val otherSeed = generateSeed()
    expect<PqKitException.Decrypt>("wrong key") { open(otherSeed, enc, info, aad, ciphertext) }
    expect<PqKitException.Decrypt>("changed enc") { open(seed, enc.flipped(5), info, aad, ciphertext) }
    expect<PqKitException.Decrypt>("changed ciphertext") { open(seed, enc, info, aad, ciphertext.flipped(0)) }
    expect<PqKitException.Decrypt>("changed aad") { open(seed, enc, info, "headex".toByteArray(), ciphertext) }
    expect<PqKitException.Decrypt>("changed info") { open(seed, enc, "pqkit/test/v2".toByteArray(), aad, ciphertext) }
    expect<PqKitException.InvalidSeed>("short seed") { publicKeyFromSeed(ByteArray(31)) }
    expect<PqKitException.InvalidPublicKey>("short public key") { validatePublicKey(publicKey.copyOf(1215)) }
    expect<PqKitException.InvalidPublicKey>("bad encoding") { seal(ByteArray(1216) { -1 }, info, aad, ByteArray(1)) }
    expect<PqKitException.InvalidInfo>("empty info") { seal(publicKey, ByteArray(0), aad, ByteArray(1)) }
    expect<PqKitException.InvalidLength>("short enc") { open(seed, enc.copyOf(1119), info, aad, ciphertext) }
    expect<PqKitException.InvalidLength>("short ciphertext") { open(seed, enc, info, aad, ByteArray(15)) }

    val vectors = File(args[0]).readText().split("\n\n").map { block ->
        block.lines().filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { it.substringBefore(':') to it.substringAfter(':').trim() }
    }.filter { it.containsKey("name") }
    check(vectors.size == 5, "five Drive vectors")
    for (v in vectors) {
        val field = { key: String -> unhex(v.getValue(key)) }
        val opened = open(field("seed"), field("enc"), field("info"), field("aad"), field("ciphertext"))
        check(opened.contentEquals(field("plaintext")), "Drive vector ${v["name"]}")
    }

    if (failures > 0) {
        println("$failures of $checks checks failed")
        exitProcess(1)
    }
    println("kotlin smoke test: all $checks checks passed")
}
