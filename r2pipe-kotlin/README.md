# r2pipe for Kotlin

Kotlin/JVM implementation of the `r2pipe` protocol for [radare2](https://github.com/radareorg/radare2).

## Features

- **Stdio spawn (`R2Pipe.open`)**: spawns `radare2 -q0` and communicates over NUL-delimited pipes
- **Inherited `#!pipe` (`R2Pipe.openInherited` / `R2PipeSession.open()`)**: attaches to a host radare2 session via `R2PIPE_IN`/`R2PIPE_OUT` (POSIX) or `R2PIPE_PATH` (Windows named pipe)
- **HTTP (`R2PipeHttp.connect` / `R2PipeHttp.spawn`)**: talks to a remote or spawned `radare2 -qc=H` HTTP(S) server
- **Built-in JSON (`cmdj` / `R2Json`)**: zero-dependency RFC 8259 parser that preserves exact 64-bit unsigned integer text, plus `cmdj(command) { ... }` to plug in any JSON library (`kotlinx.serialization`, Jackson, Gson, `org.json`, etc.)
- **Streaming responses (`cmdStream`)**: incremental `InputStream` access for large outputs
- **Scripts (`cmdScript`)**: run a temporary `.r2` file when the host shares the local filesystem
- **JVM & Android compatible**: pure JVM library (JDK 17 toolchain) with no Android SDK dependency, using OkHttp internally so HTTP cancellation and TLS work uniformly on desktop JVM and Android (API 24+)
- **Java interoperability**: annotated with `@JvmStatic`, `@JvmOverloads`, `@JvmField`, and `@Throws`
- **Pluggable hooks**: `LaunchSpec`, `ProcessKiller`, `R2PipeLogger`, and `R2PipeHttpOptions`

Not included yet:

- async / coroutine API (blocking calls can be wrapped on `Dispatchers.IO`)
- JNI / in-process `r_core_cmd_str()` backend
- RAP / TCP backends

## Quick start

```kotlin
import org.radare.r2pipe.kotlin.R2PipeSession

fun main() {
    R2PipeSession.open("malloc://512", flags = listOf("-N")).use { r2 ->
        r2.cmd("wx 41424344")
        println(r2.cmd("p8 4 @ 0").trim())

        val info = r2.cmdj("ij").asObject()
        val size = info["core"]?.asObject()?.get("size")?.asULong()
        println("Size: $size")
    }
}
```

### Target auto-detection (`R2PipeSession.open`)

| Target | Transport |
| --- | --- |
| `""` or `"#!pipe"` | Attach to the current `#!pipe` host via `R2PIPE_IN`/`R2PIPE_OUT` (or `R2PIPE_PATH` on Windows) |
| `http://host:port` or `https://host:port` | Connect to an existing radare2 HTTP(S) server (`/cmd` and `/cmd/` suffixes accepted) |
| Any file path, IO URI (e.g. `malloc://512`), or `"-"` | Spawn `radare2 -q0` |

## Build and test

With JDK 17 available:

```sh
./gradlew check          # builds JAR, compiles examples, runs unit tests (no radare2 required)
```

Or using `make`:

```sh
make build               # build library JAR and compile examples
make test                # run full Gradle check
make integration         # run integration tests against a real local radare2 binary
make clean
```

To point integration tests at a custom radare2 binary:

```sh
R2=/path/to/radare2 make integration
```

## Core types

- `R2PipeSession` — common `AutoCloseable` interface (`cmd`, `cmdj`, `cmdStream`, `interrupt`, `isRunning`, `quit`, `close`, `forceClose`) and `open(...)` auto-detect factory
- `R2Pipe` — stdio (`-q0`) and inherited `#!pipe` transport
- `R2PipeHttp` — HTTP(S) client and spawned `-qc=H` server manager
- `R2PipeHttpOptions` — HTTP connect/read timeouts and custom request headers
- `R2Json` / `R2JsonValue` — RFC 8259 JSON AST returned by `cmdj(command)`
- `R2PipeException` / `R2PipeJsonException` — unchecked transport and JSON decoding exceptions
- `LaunchSpec` — explicit command vector, working directory, and environment overrides (useful for wrappers such as `proot`, `ssh`, or custom launchers)
- `ProcessKiller` — pluggable interrupt and termination strategy
- `R2PipeLogger` — pluggable diagnostic logger

Import from `org.radare.r2pipe.kotlin` (distinct from the Java binding's `org.radare.r2pipe.R2Pipe`, so both can coexist on the same classpath).

## JSON support

`cmdj(command)` executes the complete JSON-producing command unchanged (include the `j` suffix, e.g. `cmdj("pdj 10 @ 0x1000")`) and parses the result into an `R2JsonValue`:

```kotlin
val instructions = r2.cmdj("pdj 4 @ 0").asArray()
val firstAddr: ULong = instructions[0].asObject()["offset"]!!.asULong()
```

To use another JSON library (such as `kotlinx.serialization`, Jackson, Gson, or `org.json`), pass a parser lambda:

```kotlin
val rawObject = r2.cmdj("ij") { text -> Json.decodeFromString<BinInfo>(text) }
```

## Stdio & `#!pipe` lifecycle

- After spawning `radare2 -q0`, `R2Pipe.open(...)` waits up to 30 seconds by default (`startupTimeoutMs`) for the initial NUL ready marker. Startup failures terminate the child and include exit code, stderr, and pre-ready stdout diagnostics.
- Spawned subprocesses strip inherited `R2PIPE_IN`, `R2PIPE_OUT`, and `R2PIPE_PATH` variables unless explicitly passed in `environment`.
- `R2Pipe` serializes blocking commands. A `cmdStream()` response owns the session until its NUL terminator is consumed; concurrent `cmd()` / `cmdStream()` calls are rejected until then.
- Read each response stream to EOF before closing it. Closing a stream before its NUL terminator invalidates the session and forcibly terminates a spawned process.
- `close()` / `quit()` gracefully sends `q\n` and closes `stdin`, waits briefly for clean exit, and falls back to `ProcessKiller.terminate(process, force = false)` if the process is still alive. `forceClose()` terminates immediately and can escalate after a graceful `close()`.
- Closing an inherited `#!pipe` session releases only the local stream handles and does not stop the host radare2 process.
- LF, CRLF, and CR inside commands are normalized to `;` so each call sends one frame. Embedded NUL bytes are rejected before dispatch without invalidating the session.
- Inherited requests are limited to 4096 UTF-8 bytes on Linux/Android, 512 on other POSIX platforms, or 8191 on Windows named pipes. `cmd` and `cmdStream` reject oversized requests before writing, leaving the session usable. Use `cmdScript` for longer input.
- Because `r2 -q0` uses NUL as the frame terminator, **output must not contain NUL bytes**. Use `p8` (hex text) rather than raw `pr` when reading arbitrary binary data.

### Long commands and scripts

```kotlin
r2.cmdScript(scriptText) // or cmdScript(scriptText, sharedTempDirectory)
```

This runs `. <path>` in the same session and returns the script output. The radare2 host must be able to read the temporary UTF-8 file at the same absolute path as the JVM. On POSIX the file is owner-only. The client attempts to delete it after execution; line handling follows radare2's script syntax.

## HTTP lifecycle

```kotlin
import org.radare.r2pipe.kotlin.R2PipeHttp
import org.radare.r2pipe.kotlin.R2PipeHttpOptions

R2PipeHttp.connect(
    baseUrl = "http://127.0.0.1:9090",
    options = R2PipeHttpOptions(
        connectTimeoutMs = 5_000,
        readTimeoutMs = 60_000,
        headers = mapOf("Authorization" to "Bearer token")
    )
).use { r2 ->
    println(r2.cmd("?V"))
}
```

- `connect(url)` accepts an HTTP(S) URL with an optional path prefix and optional `/cmd` or `/cmd/` suffix; query strings and fragments (even empty `?` or `#`) are rejected with `IllegalArgumentException`. Closing a connected client does not send `q` or stop the remote server.
- `spawn(target, port = 0, ...)` starts `radare2 -qc=H` on the requested port (or an available loopback port when `port == 0`, readable via `serverUrl`). Startup checks that the port is free, the process stays alive, and `/cmd/?V` responds with a radare2 version. Closing a spawned client sends `q`, waits briefly for clean exit, and terminates the process if still running.
- `close()` and `forceClose()` cancel in-flight requests and close active `cmdStream()` responses immediately. Closing a single `cmdStream()` early cancels only that request, leaving the HTTP session usable.
- Each command sends at most one request: redirects and non-200 responses (including `503` with `Retry-After: 0`) fail immediately without retrying or replaying side-effecting commands.
- Commands are UTF-8 percent-encoded as a single URL path segment. The exact commands `.` and `..` are sent via `POST /cmd/` to avoid HTTP URL dot-segment normalization. Embedded NUL bytes are rejected before dispatch.

## Process control & logging

```kotlin
val logger = R2PipeLogger { level, message ->
    println("[$level] $message")
}

val processKiller = object : ProcessKiller {
    override fun interrupt(process: Process) {
        process.destroy()
    }
}
```

The default `ProcessKiller` terminates only the direct process started by `LaunchSpec`. Start `radare2` directly or `exec` it from any POSIX wrapper script; if a wrapper must remain alive, provide a custom `ProcessKiller` that terminates owned descendant processes as well.

## Examples

- [examples/StdioExample.kt](examples/StdioExample.kt)
- [examples/HttpExample.kt](examples/HttpExample.kt)
- [examples/InheritedPipeExample.kt](examples/InheritedPipeExample.kt)
