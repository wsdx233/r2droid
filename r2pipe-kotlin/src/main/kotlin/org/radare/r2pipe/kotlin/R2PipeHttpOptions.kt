package org.radare.r2pipe.kotlin

/**
 * Transport options for [R2PipeHttp] sessions.
 *
 * Kept independent of internal HTTP client types so callers rely only on standard JVM/Kotlin types.
 */
data class R2PipeHttpOptions @JvmOverloads constructor(
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    val headers: Map<String, String> = emptyMap()
) {
    init {
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
        headers.forEach { (name, value) ->
            require(name.isNotBlank()) { "HTTP header name must not be blank" }
            require('\r' !in name && '\n' !in name && '\u0000' !in name) {
                "HTTP header name contains illegal characters: $name"
            }
            require('\r' !in value && '\n' !in value && '\u0000' !in value) {
                "HTTP header value for '$name' contains illegal characters"
            }
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
        const val DEFAULT_READ_TIMEOUT_MS = 600_000L

        @JvmField
        val DEFAULT = R2PipeHttpOptions()
    }
}
