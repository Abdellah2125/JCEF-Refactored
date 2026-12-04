package com.dac.threatdetector.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Serves the extracted front-end over a stable loopback origin, so WebView
 * keeps one durable localStorage origin across restarts.
 */
public final class WebHost implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WebHost.class.getName());
    private static final int PREFERRED_PORT = 47821;
    private static final byte[] NOT_FOUND = "Not found".getBytes(StandardCharsets.UTF_8);

    private final HttpServer server;
    private final ExecutorService requestExecutor;
    private final Path root;
    private final int port;

    private WebHost(HttpServer server, ExecutorService requestExecutor, Path root, int port) {
        this.server = server;
        this.requestExecutor = requestExecutor;
        this.root = root;
        this.port = port;
    }

    public static WebHost start() throws Exception {
        Path root = Path.of(System.getenv("APPDATA"), "ThreatDetector", "web");
        extractWeb(root);

        HttpServer server;
        int port;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", PREFERRED_PORT), 0);
            port = PREFERRED_PORT;
        } catch (IOException bindFailure) {
            LOG.warning("Port " + PREFERRED_PORT + " busy, using an ephemeral port: "
                    + bindFailure.getMessage());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            port = server.getAddress().getPort();
        }
        ExecutorService requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        WebHost host = new WebHost(server, requestExecutor, root, port);
        try {
            server.createContext("/", host::handle);
            server.setExecutor(requestExecutor);
            server.start();
        } catch (RuntimeException | Error startupFailure) {
            requestExecutor.shutdownNow();
            throw startupFailure;
        }
        LOG.info("Web host ready at " + host.baseUrl());
        return host;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port + "/";
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String decoded = URLDecoder.decode(
                    exchange.getRequestURI().getPath(), StandardCharsets.UTF_8);
            if (decoded.isEmpty() || decoded.equals("/")) {
                decoded = "/index.html";
            } else if (decoded.endsWith("/")) {
                decoded += "index.html";
            }
            Path file = root.resolve(
                    decoded.startsWith("/") ? decoded.substring(1) : decoded).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                send(exchange, 404, "text/plain; charset=utf-8", NOT_FOUND);
                return;
            }
            exchange.getResponseHeaders().add("Cache-Control", "no-store");
            send(exchange, 200, mimeType(file.getFileName().toString()),
                    Files.readAllBytes(file));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Request failed", e);
        }
    }

    private static void send(
            HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String mimeType(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        return "application/octet-stream";
    }

    private static void extractWeb(Path target) throws Exception {
        URL index = WebHost.class.getResource("/web/index.html");
        if (index == null) {
            throw new IllegalStateException("Front-end resource /web/index.html is missing");
        }
        if (Files.exists(target)) {
            deleteTree(target);
        }
        Files.createDirectories(target);
        if ("file".equals(index.getProtocol())) {
            copyTree(Path.of(index.toURI()).getParent(), target);
        } else {
            copyJarTree((JarURLConnection) index.openConnection(), target);
        }
        LOG.info("Extracted front-end to " + target);
    }

    private static void deleteTree(Path target) throws IOException {
        try (var walk = Files.walk(target)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            walk.forEach(path -> {
                try {
                    Path destination = target.resolve(source.relativize(path).toString());
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(destination);
                    } else {
                        Files.createDirectories(destination.getParent());
                        Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static void copyJarTree(JarURLConnection connection, Path target) throws IOException {
        try (JarFile jar = connection.getJarFile()) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (!entry.getName().startsWith("web/") || entry.isDirectory()) {
                    continue;
                }
                Path destination = target.resolve(entry.getName().substring("web/".length()));
                Files.createDirectories(destination.getParent());
                try (InputStream in = jar.getInputStream(entry)) {
                    Files.copy(in, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    @Override
    public void close() {
        try {
            server.stop(0);
        } finally {
            requestExecutor.shutdownNow();
        }
    }
}
