package org.radare.r2pipe.kotlin.examples.pipe

import org.radare.r2pipe.kotlin.R2PipeSession

/**
 * Run from inside radare2 via `#!pipe java -cp ... org.radare.r2pipe.kotlin.examples.pipe.InheritedPipeExampleKt`.
 */
fun main() {
    R2PipeSession.open().use { r2 ->
        println(r2.cmd("?V").trim())
        val info = r2.cmdj("ij").asObject()
        println("Target: ${info["core"]?.asObject()?.get("file")?.asString()}")
    }
}
