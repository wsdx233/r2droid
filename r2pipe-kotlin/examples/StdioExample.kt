package org.radare.r2pipe.kotlin.examples.stdio

import org.radare.r2pipe.kotlin.R2Pipe

fun main(args: Array<String>) {
    val target = args.firstOrNull() ?: "malloc://512"

    R2Pipe.open(target, flags = listOf("-N")).use { r2 ->
        val info = r2.cmdj("ij").asObject()
        val file = info["core"]?.asObject()?.get("file")?.asString()
        println("Opened: $file")
        println(r2.cmd("pd 10"))
    }
}
