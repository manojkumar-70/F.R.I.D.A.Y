package com.friday.assistant;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight HTTP client for the OpenJarvis (`friday serve`) OpenAI-compatible
 * REST API at http://localhost:8000/v1/chat/completions.
 *
 * Uses JDK's built-in java.net.http.HttpClient with zero external dependencies.
 */
public final class OpenJarvisClient {

    private static final String DEFAULT_BASE_URL = "http://localhost:8000";

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String model;

    public OpenJarvisClient() {
        this(DEFAULT_BASE_URL, "qwen3.5:2b");
    }

    public OpenJarvisClient(String baseUrl, String model) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * Checks whether the OpenJarvis API server is reachable.
     */
    public CompletableFuture<Boolean> isServerAvailable() {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/models"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                .thenApply(res -> res.statusCode() >= 200 && res.statusCode() < 500)
                .exceptionally(ex -> false);
    }

    /**
     * Sends a single-turn user prompt to OpenJarvis `/v1/chat/completions` asynchronously.
     */
    public CompletableFuture<String> chatAsync(String prompt) {
        String escaped = escapeJson(prompt);
        String body = """
                {
                  "model": "%s",
                  "messages": [{"role": "user", "content": "%s"}],
                  "stream": false
                }
                """.formatted(escapeJson(model), escaped);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(res -> {
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        return extractContent(res.body());
                    }
                    throw new RuntimeException("OpenJarvis API error HTTP " + res.statusCode() + ": " + res.body());
                });
    }

    private static String escapeJson(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /**
     * Minimal JSON content extractor for OpenAI-compatible chat completion responses.
     */
    private static String extractContent(String json) {
        String marker = "\"content\":\"";
        int idx = json.indexOf(marker);
        if (idx < 0) {
            marker = "\"content\": \"";
            idx = json.indexOf(marker);
        }
        if (idx < 0) return json;
        int start = idx + marker.length();
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                switch (c) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(c);
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
