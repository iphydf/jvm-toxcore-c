package chat.tox.ktox

import chat.tox.sync.Bytes

/** Get the key that ends in the byte [n] and is zero before that. */
fun <K : Key> Keys<K>.numbered(n: Int): K = of(Bytes.of(ByteArray(PUBLIC_KEY_SIZE).also { it[PUBLIC_KEY_SIZE - 1] = n.toByte() }))
