package org.matrix.TEESimulator.util

/**
 * Converts a ByteArray to its hexadecimal string representation.
 *
 * @return The lowercase hex string.
 */
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
