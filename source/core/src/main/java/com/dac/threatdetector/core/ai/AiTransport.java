package com.dac.threatdetector.core.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Tiny HTTP abstraction so the AI service can be tested without a network. */
public final class AiTransport {
    private AiTransport() {}

    public enum Method { GET, POST }

    public record HttpResponse(int status, Long retryAfter, JsonNode body) {}

    public enum TransportErrorKind { TIMEOUT, NETWORK }

    public static final class TransportException extends Exception {
        private final TransportErrorKind kind;

        public TransportException(TransportErrorKind kind, Throwable cause) {
            super(kind == null ? "NETWORK" : kind.name(), cause);
            this.kind = kind == null ? TransportErrorKind.NETWORK : kind;
        }

        public TransportErrorKind kind() {
            return kind;
        }
    }

    public interface HttpTransport {
        HttpResponse request(
                Method method,
                String url,
                List<Map.Entry<String, String>> headers,
                JsonNode body,
                Duration timeout) throws TransportException;
    }

    public static final class JdkHttpTransport implements HttpTransport {
        private final HttpClient client;

        public JdkHttpTransport() {
            this.client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
        }

        @Override
        public HttpResponse request(
                Method method,
                String url,
                List<Map.Entry<String, String>> headers,
                JsonNode body,
                Duration timeout) throws TransportException {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
                builder.timeout(timeout == null ? Duration.ofSeconds(8) : timeout);
                builder.header("User-Agent", "ThreatDetector/0.1 (desktop; offline scanner)");
                boolean hasContentType = false;
                if (headers != null) {
                    for (Map.Entry<String, String> h : headers) {
                        if (h == null || h.getKey() == null) continue;
                        if ("content-type".equalsIgnoreCase(h.getKey())) hasContentType = true;
                        builder.header(h.getKey(), h.getValue() == null ? "" : h.getValue());
                    }
                }
                if (method == Method.POST) {
                    String json = body == null ? "{}" : AiConfig.JSON.writeValueAsString(body);
                    if (!hasContentType) builder.header("Content-Type", "application/json");
                    builder.POST(HttpRequest.BodyPublishers.ofString(json));
                } else {
                    builder.GET();
                }
                java.net.http.HttpResponse<String> response = client.send(builder.build(), BodyHandlers.ofString());
                int status = response.statusCode();
                Long retryAfter = parseRetryAfter(response.headers().firstValue("retry-after").orElse(null));
                JsonNode parsedBody = parseBody(response.body());
                return new HttpResponse(status, retryAfter, parsedBody);
            } catch (HttpTimeoutException e) {
                throw new TransportException(TransportErrorKind.TIMEOUT, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException(TransportErrorKind.NETWORK, e);
            } catch (Exception e) {
                Throwable cause = e.getCause();
                if (cause instanceof HttpTimeoutException) {
                    throw new TransportException(TransportErrorKind.TIMEOUT, e);
                }
                throw new TransportException(TransportErrorKind.NETWORK, e);
            }
        }

        private static Long parseRetryAfter(String value) {
            if (value == null) return null;
            String trimmed = value.trim();
            if (trimmed.isEmpty()) return null;
            try {
                long secs = Long.parseLong(trimmed);
                if (secs < 0) return null;
                return secs;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static JsonNode parseBody(String text) {
            String raw = text == null ? "" : text;
            try {
                return AiConfig.JSON.readTree(raw);
            } catch (Exception ignored) {
                String clipped = clipUnicode(raw, 2000);
                return AiConfig.JSON.getNodeFactory().textNode(clipped);
            }
        }

        private static String clipUnicode(String text, int maxChars) {
            if (text == null) return "";
            int len = text.codePointCount(0, text.length());
            if (len <= maxChars) return text;
            int end = text.offsetByCodePoints(0, maxChars);
            return text.substring(0, end);
        }
    }
}
