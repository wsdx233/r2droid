package org.radare.r2pipe.kotlin;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class R2PipeJavaTest {
    @Test
    void defaultOpenLetsJavaHandleStartupIOExceptions(@TempDir Path dir) {
        var missing = dir.resolve("missing-radare2").toString();
        var spec = new LaunchSpec(List.of(missing), null, Map.of());
        try (var ignored = R2Pipe.open(spec)) {
            fail("Started a nonexistent executable");
        } catch (IOException expected) {
            // Checked IOException catch must compile without explicit timeout.
        }
        try (var ignored = R2Pipe.open("malloc://16", List.of("-N"), missing)) {
            fail("Started a nonexistent executable");
        } catch (IOException expected) {
            // High-level target overload must also declare IOException for Java callers.
        }
    }

    @Test
    void javaCanUseSessionOpenHttpOptionsCmdjAndQuit() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cmd/", exchange -> {
            byte[] body = "{\"core\":{\"size\":256}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var options = new R2PipeHttpOptions(2000L, 5000L, Map.of("X-Client", "java-test"));
            try (var http = R2PipeHttp.connect(url, null, ProcessKiller.DEFAULT, options)) {
                var parsed = http.cmdj("ij").asObject();
                assertEquals(256L, parsed.get("core").asObject().get("size").asLong());
                http.quit();
            }
            try (var session = R2PipeSession.open(url)) {
                assertTrue(session.isRunning());
                assertEquals(256L, session.cmdj("ij").asObject().get("core").asObject().get("size").asLong());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void javaCanParseJsonDirectly() {
        var value = R2Json.parse("{\"addr\":18446744073709551615}").asObject();
        assertEquals("18446744073709551615", value.get("addr").asNumber().getRaw());
    }
}
