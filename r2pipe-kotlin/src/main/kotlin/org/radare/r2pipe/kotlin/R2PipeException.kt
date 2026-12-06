package org.radare.r2pipe.kotlin

/** Base unchecked exception for r2pipe command execution and decoding errors. */
open class R2PipeException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/** Thrown when a command response cannot be decoded as valid JSON. */
class R2PipeJsonException(
    message: String,
    cause: Throwable? = null
) : R2PipeException(message, cause)
