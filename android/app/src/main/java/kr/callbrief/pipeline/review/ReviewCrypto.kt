package kr.callbrief.pipeline.review

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 확인 요청(review) clips are sealed to the reviewer's public key, so the mailbox (and anyone holding its token) only ever
 * holds ciphertext. One-shot ECIES: a fresh P-256 key per clip, ECDH with the reviewer's key, HKDF-SHA256, AES-256-GCM.
 * The same format is opened by docs/review/index.html (WebCrypto) and tools/review/review_crypto.py (the test reference):
 *
 *   "IEUMR1" | u16 big-endian length of the ephemeral key | ephemeral public key (X.509 SubjectPublicKeyInfo DER)
 *            | 12-byte nonce | AES-GCM ciphertext with its 16-byte tag
 *
 * HKDF: salt = the ephemeral key's SPKI bytes, info = "ieum-review-v1", 32 bytes. The AAD is the 6-byte magic. */
internal object ReviewCrypto {
    val MAGIC="IEUMR1".toByteArray(Charsets.US_ASCII)
    private val INFO="ieum-review-v1".toByteArray(Charsets.US_ASCII)

    /** The reviewer's key from its base64 SPKI (as the review page shows it); null when empty or not a P-256 key. */
    fun publicKey(spkiB64:String):PublicKey? = runCatching {
        val k=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64.trim())))
        (k as ECPublicKey).takeIf { it.params.curve.field.fieldSize==256 }
    }.getOrNull()

    fun seal(to:PublicKey,plain:ByteArray,random:SecureRandom=SecureRandom()):ByteArray {
        val gen=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"),random) }
        val eph=gen.generateKeyPair()
        val shared=KeyAgreement.getInstance("ECDH").run { init(eph.private);doPhase(to,true);generateSecret() }
        val spki=eph.public.encoded
        val key=hkdf(shared,spki,INFO,32)
        val nonce=ByteArray(12).also(random::nextBytes)
        val ct=Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(MAGIC);doFinal(plain) }
        return MAGIC+byteArrayOf((spki.size shr 8).toByte(),spki.size.toByte())+spki+nonce+ct
    }

    /** RFC 5869 with SHA-256. */
    fun hkdf(ikm:ByteArray,salt:ByteArray,info:ByteArray,length:Int):ByteArray {
        val prk=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt,"HmacSHA256"));doFinal(ikm) }
        val out=java.io.ByteArrayOutputStream();var t=ByteArray(0);var i=1
        while(out.size()<length) {
            t=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(prk,"HmacSHA256"));update(t);update(info);update(i.toByte());doFinal() }
            out.write(t);i++
        }
        return out.toByteArray().copyOf(length)
    }

    /** The clip file's plaintext: u32 big-endian JSON length | UTF-8 JSON | WAV bytes. */
    fun pack(json:String,wav:ByteArray):ByteArray {
        val j=json.toByteArray(Charsets.UTF_8)
        return java.nio.ByteBuffer.allocate(4+j.size+wav.size).putInt(j.size).put(j).put(wav).array()
    }
}
