package kr.callbrief.pipeline.review

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ReviewCryptoTest {
    /** The test's own opener, step for step as tools/review/review_crypto.py and docs/review/crypto.js. */
    private fun open(priv:PrivateKey,blob:ByteArray):ByteArray {
        assertArrayEquals(ReviewCrypto.MAGIC,blob.copyOfRange(0,6))
        val n=((blob[6].toInt() and 0xff) shl 8) or (blob[7].toInt() and 0xff)
        val spki=blob.copyOfRange(8,8+n);val nonce=blob.copyOfRange(8+n,20+n)
        val eph=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        val shared=KeyAgreement.getInstance("ECDH").run { init(priv);doPhase(eph,true);generateSecret() }
        val key=ReviewCrypto.hkdf(shared,spki,"ieum-review-v1".toByteArray(),32)
        return Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce))
            updateAAD(ReviewCrypto.MAGIC);doFinal(blob,20+n,blob.size-20-n) }
    }

    @Test fun sealsWhatTheReviewerCanOpen() {
        val pair=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub=ReviewCrypto.publicKey(Base64.getEncoder().encodeToString(pair.public.encoded))
        assertNotNull(pub)
        val plain=ReviewCrypto.pack("""{"id":"c_1"}""","WAV".toByteArray())
        assertArrayEquals(plain,open(pair.private,ReviewCrypto.seal(pub!!,plain)))
    }

    /** The Python reference's fixture (tools/review/test_review_crypto.py --print-fixture): same format on both sides. */
    @Test fun opensThePythonFixture() {
        val priv=KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(FIXTURE_PKCS8)))
        val plain=open(priv,Base64.getDecoder().decode(FIXTURE))
        val n=java.nio.ByteBuffer.wrap(plain,0,4).int
        assertEquals("""{"schema":"ieum.review.v1","id":"c_test0001","line":{"text":"철근 D13 2톤 월요일 반입"}}""",String(plain,4,n,Charsets.UTF_8))
        assertEquals("RIFF\u0000\u0000\u0000\u0000WAVEtest",String(plain,4+n,plain.size-4-n,Charsets.ISO_8859_1))
    }

    @Test fun rejectsKeysThatAreNotP256() {
        assertNull(ReviewCrypto.publicKey(""))
        assertNull(ReviewCrypto.publicKey("bm90IGEga2V5"))
        val p384=KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        assertNull(ReviewCrypto.publicKey(Base64.getEncoder().encodeToString(p384.public.encoded)))
    }

    companion object {
        const val FIXTURE="SUVVTVIxAFswWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAT70Opb2WuFhvCWtDwHU3SOmupJPOdeouGoa1cqFdOqOjyWNxo6P1uR3c+xj/zI6RZSy9+g7ETZZugLrGvKDOjyAAECAwQFBgcICQoLkCKY4H4uH8TCvcKFsgZCGbyP4ZGSAreLMYfSaqiHkgQVSTva5gl5mlK1CNFPYPs3aDibCcO4FjdLKl9CbT8A/vmlfwwRlQK/JHlkzwd9Let5pmOdgsfGlVPBEcLBVnxaTSpQJSFX7A+6ATDPBJN+kWdT3h0CKiMYuSW+YZJJkq/hVnWr"
        const val FIXTURE_PKCS8="MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAeDyAmEgShRANCAAQYDMTVHlQqaDT7XHPtWX6g5h4cam+HM+dePXHG+MlcwFKwnHVrV8ETSPddRwwD9i+4hLu4l6HysszAV6J8ezd1"
    }
}
