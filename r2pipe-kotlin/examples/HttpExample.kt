package org.radare.r2pipe.kotlin.examples.http

import org.radare.r2pipe.kotlin.R2PipeHttp

fun main(args: Array<String>) {
    val target = args.firstOrNull() ?: "malloc://512"

    R2PipeHttp.spawn(target, flags = listOf("-N")).use { r2 ->
        println("Connected to: ${r2.serverUrl}")
        val info = r2.cmdj("ij").asObject()
        println("Format: ${info["core"]?.asObject()?.get("format")?.asString()}")
        println(r2.cmd("px 32"))
    }
}
