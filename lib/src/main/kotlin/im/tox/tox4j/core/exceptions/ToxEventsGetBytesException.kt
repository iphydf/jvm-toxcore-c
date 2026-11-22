package im.tox.tox4j.core.exceptions

import im.tox.tox4j.exceptions.ToxException

class ToxEventsGetBytesException(
    override val code: Code,
) : ToxException(code) {
    enum class Code {
        /** The buffer is too small for the events. */
        TOO_SMALL,
    }
}
