package com.payguard.gateway.edge;

import com.payguard.common.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.springframework.http.HttpStatus;

/**
 * Forwards one request to an upstream and streams the answer back (JDK HttpClient, HTTP/1.1,
 * virtual threads). Request headers are an ALLOW-list: identity travels only in the internal JWT,
 * and client-supplied X-PayGuard-* or Authorization headers never reach a service. Responses are
 * copied chunk by chunk and flushed per chunk for event streams (SSE through the gateway).
 */
public class UpstreamProxy {

    private static final Set<String> FORWARDED_REQUEST_HEADERS = Set.of("content-type", "accept", "accept-language", "idempotency-key",
            "if-match", "if-none-match", "last-event-id", "user-agent");
    private static final Set<String> DROPPED_RESPONSE_HEADERS = Set.of("connection", "keep-alive", "transfer-encoding", "te", "trailer",
            "upgrade", "proxy-authenticate", "proxy-authorization", "content-length", "set-cookie", "server", ":status");
    private static final Set<String> BODILESS = Set.of("GET", "HEAD", "DELETE", "OPTIONS");

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    public void forward(String upstreamBase, HttpServletRequest request, byte[] body, Map<String, String> gatewayHeaders,
                        Duration timeout, boolean streaming, HttpServletResponse response) throws IOException {
        String query = request.getQueryString();
        URI target = URI.create(upstreamBase + request.getRequestURI() + (query == null ? "" : "?" + query));
        String method = request.getMethod();
        HttpRequest.Builder builder = HttpRequest.newBuilder(target).timeout(timeout)
                .method(method, BODILESS.contains(method) && body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        for (String name : Collections.list(request.getHeaderNames())) {
            if (FORWARDED_REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                for (String value : Collections.list(request.getHeaders(name))) builder.header(name, value);
            }
        }
        gatewayHeaders.forEach(builder::header);

        HttpResponse<InputStream> upstream;
        try {
            upstream = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "upstream_unavailable", "Bad gateway", "The service is unavailable; retry shortly.", true, 1);
        } catch (HttpTimeoutException e) {
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "upstream_timeout", "Gateway timeout",
                    "The service did not answer in time. Retrying with the same Idempotency-Key is safe.", true, 1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "shutting_down", "Service unavailable", "Retry shortly.", true, 1);
        }

        response.setStatus(upstream.statusCode());
        upstream.headers().map().forEach((name, values) -> {
            if (!DROPPED_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                for (String v : values) response.addHeader(name, v);
            }
        });
        boolean eventStream = streaming || upstream.headers().firstValue("content-type").map(t -> t.startsWith("text/event-stream")).orElse(false);
        if (eventStream) response.setHeader("X-Accel-Buffering", "no"); // keep proxies/CDNs from buffering the stream
        try (InputStream in = upstream.body()) {
            OutputStream out = response.getOutputStream();
            if (eventStream) response.flushBuffer();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
                if (eventStream) out.flush();
            }
            out.flush();
        }
        // An IOException while writing means the client went away: closing the upstream body
        // (try-with-resources) ends the upstream stream too.
    }
}
