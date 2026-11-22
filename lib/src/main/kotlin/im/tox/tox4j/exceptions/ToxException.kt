package im.tox.tox4j.exceptions

/** Subclasses override [code] with their own `Code` enum, so that `when (e.code)` can be exhaustive. */
abstract class ToxException(
    code: Enum<*>,
) : Exception("Error code: ${code.name}") {
    abstract val code: Enum<*>
}
