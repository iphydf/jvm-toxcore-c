package chat.tox.sync

/**
 * A link for adding a device to an account. The home device shows the link. The
 * new device puts the one-time code from the link in its friend request.
 *
 * The link is `tox:<address>?pair=<code>`, both in hex.
 */
data class PairingLink(
    val address: String,
    val code: String,
) {
    val requestMessage: String get() = "pair:$code"

    companion object {
        /**
         * Parse a link, or return null if it isn't valid. The address must be
         * 38 bytes with a valid checksum, and the code must be 16 bytes.
         */
        fun parse(link: String): PairingLink? {
            val rest = link.trim().removePrefix("tox:").takeIf { it.length < link.trim().length } ?: return null
            val at = rest.indexOf("?pair=")
            if (at < 0) return null
            val address = rest.substring(0, at)
            val code = rest.substring(at + "?pair=".length)
            return if (hex(76, address) && hex(32, code) && checksummed(address)) {
                PairingLink(address.uppercase(), code.lowercase())
            } else {
                null
            }
        }

        private fun hex(
            n: Int,
            t: String,
        ): Boolean = t.length == n && t.all { Character.digit(it, 16) >= 0 && it.code < 128 }

        /** Check the address checksum. The last 2 bytes are the XOR of every 2-byte pair before them. */
        private fun checksummed(address: String): Boolean {
            val bytes = Bytes.fromHex(address) ?: return false
            if (bytes.size != 38) return false
            var a = 0
            var b = 0
            for (i in 0 until 36 step 2) {
                a = a xor bytes[i].toInt()
                b = b xor bytes[i + 1].toInt()
            }
            return (a and 0xff) == (bytes[36].toInt() and 0xff) && (b and 0xff) == (bytes[37].toInt() and 0xff)
        }
    }
}
