package framework

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

object Encryption {
  private val PREFIX = "v1:"
  private val IV_LENGTH = 12
  private val TAG_LENGTH_BITS = 128

  def encrypt(plainText: String, key: String): String = {
    val iv = new Array[Byte](IV_LENGTH)
    new SecureRandom().nextBytes(iv)
    val cipher = makeCipher(Cipher.ENCRYPT_MODE, key, iv)
    PREFIX + Base64.getEncoder.encodeToString(iv ++ cipher.doFinal(plainText.getBytes(UTF_8)))
  }

  def decrypt(encrypted: String, key: String): String = {
    require(encrypted.startsWith(PREFIX), "The value is not encrypted.")
    val (iv, cipherText) = Base64.getDecoder.decode(encrypted.stripPrefix(PREFIX)).splitAt(IV_LENGTH)
    new String(makeCipher(Cipher.DECRYPT_MODE, key, iv).doFinal(cipherText), UTF_8)
  }

  private def makeCipher(mode: Int, key: String, iv: Array[Byte]): Cipher = {
    val keyBytes = MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF_8))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(mode, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, iv))
    cipher
  }
}
