package org.opendm.app

import android.content.Context
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Coffre-fort local chiffré (AES-256-GCM + dossier .nomedia invisible dans la Galerie Android).
 * Aucune donnée ni clé ne quitte l'appareil.
 */
object OpenDmVaultCrypto {
    private const val ITERATIONS = 10_000
    private const val KEY_BITS = 256
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    fun vaultDir(context: Context): File {
        val dir = File(context.filesDir, ".opendm_vault")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val nomedia = File(dir, ".nomedia")
        if (!nomedia.exists()) {
            nomedia.createNewFile()
        }
        return dir
    }

    private fun deriveKey(pin: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    fun lockFile(context: Context, sourcePath: String, pin: String): String {
        val src = File(sourcePath)
        require(src.exists()) { "Fichier introuvable: $sourcePath" }

        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(pin, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))

        val outFile = File(vaultDir(context), "${src.name}.odmvault")
        outFile.outputStream().use { fos ->
            fos.write(salt)
            fos.write(iv)
            val buf = ByteArray(64 * 1024)
            src.inputStream().use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    val enc = cipher.update(buf, 0, n)
                    if (enc != null) fos.write(enc)
                }
            }
            fos.write(cipher.doFinal())
        }
        src.delete()
        return outFile.absolutePath
    }

    fun unlockFile(vaultPath: String, destDir: File, pin: String): String {
        val src = File(vaultPath)
        require(src.exists()) { "Fichier coffre introuvable" }
        if (!destDir.exists()) destDir.mkdirs()

        val origName = src.name.removeSuffix(".odmvault")
        val outFile = File(destDir, origName)

        src.inputStream().use { fis ->
            val salt = ByteArray(SALT_LEN)
            val iv = ByteArray(IV_LEN)
            fis.read(salt)
            fis.read(iv)

            val key = deriveKey(pin, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))

            outFile.outputStream().use { fos ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    val dec = cipher.update(buf, 0, n)
                    if (dec != null) fos.write(dec)
                }
                fos.write(cipher.doFinal())
            }
        }
        src.delete()
        return outFile.absolutePath
    }
}
