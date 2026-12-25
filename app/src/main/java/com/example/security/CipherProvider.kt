package com.example.security

/**
 * Abstraction over authenticated encryption so credential storage can be unit-tested
 * without a hardware-backed Android Keystore on the local JVM.
 */
interface CipherProvider {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
    val backendDescription: String
}
