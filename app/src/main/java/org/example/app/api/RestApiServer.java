package org.example.app.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.example.app.services.PdfOcrService;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
@ConditionalOnProperty(prefix = "pdfocr.api", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RestApiServer implements DisposableBean, InitializingBean {
    private static final Logger logger = LoggerFactory.getLogger(RestApiServer.class);
    private static final int REQUEST_THREADS =
            Math.max(2, Math.min(Runtime.getRuntime().availableProcessors(), 4));
    private static final String HEALTH_PATH = "/api/health";
    private static final String OCR_PATH = "/api/ocr";

    private final PdfOcrService ocrService;
    private final int port;
    private final int maxUploadBytes;
    private final ExecutorService requestExecutor;
    private HttpServer server;

    public RestApiServer(PdfOcrService ocrService,
                         @Value("${pdfocr.api.port:8080}") int port,
                         @Value("${pdfocr.api.max-upload-bytes:52428800}") int maxUploadBytes) {
        if (maxUploadBytes < 1 || maxUploadBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("pdfocr.api.max-upload-bytes must be between 1 and 2147483646");
        }
        this.ocrService = ocrService;
        this.port = port;
        this.maxUploadBytes = maxUploadBytes;
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "pdfocr-http-worker");
            thread.setDaemon(false);
            return thread;
        };
        this.requestExecutor = new ThreadPoolExecutor(
                REQUEST_THREADS,
                REQUEST_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(REQUEST_THREADS * 4),
                threadFactory,
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    @Override
    public void afterPropertiesSet() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/", this::handle);
        server.setExecutor(requestExecutor);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (HEALTH_PATH.equals(path) && "GET".equals(method)) {
                sendJson(exchange, 200, "{\"status\":\"ok\"}");
                return;
            }
            if (OCR_PATH.equals(path) && "POST".equals(method)) {
                handleOcr(exchange);
                return;
            }
            if (HEALTH_PATH.equals(path) || OCR_PATH.equals(path)) {
                exchange.getResponseHeaders().set("Allow",
                        HEALTH_PATH.equals(path) ? "GET" : "POST");
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            sendJson(exchange, 404, "{\"error\":\"Not found\"}");
        }
    }

    private void handleOcr(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim();
        if (!"application/pdf".equalsIgnoreCase(mediaType)
                && !"application/octet-stream".equalsIgnoreCase(mediaType)) {
            sendJson(exchange, 415,
                    "{\"error\":\"Content-Type must be application/pdf or application/octet-stream\"}");
            return;
        }

        String parallelValue = queryParameter(exchange.getRequestURI().getRawQuery(), "parallel");
        boolean parallel = true;
        if (parallelValue != null) {
            if (!"true".equalsIgnoreCase(parallelValue) && !"false".equalsIgnoreCase(parallelValue)) {
                sendJson(exchange, 400, "{\"error\":\"parallel must be true or false\"}");
                return;
            }
            parallel = Boolean.parseBoolean(parallelValue);
        }

        byte[] pdfBytes = exchange.getRequestBody().readNBytes(maxUploadBytes + 1);
        if (pdfBytes.length > maxUploadBytes) {
            sendJson(exchange, 413, "{\"error\":\"PDF exceeds the configured upload limit\"}");
            return;
        }
        if (pdfBytes.length < 5
                || pdfBytes[0] != '%'
                || pdfBytes[1] != 'P'
                || pdfBytes[2] != 'D'
                || pdfBytes[3] != 'F'
                || pdfBytes[4] != '-') {
            sendJson(exchange, 400, "{\"error\":\"Request body is not a PDF\"}");
            return;
        }

        byte[] result;
        try {
            result = ocrService.convert(pdfBytes, parallel);
        } catch (PdfOcrService.InvalidPdfException e) {
            sendJson(exchange, 400, "{\"error\":\"Unable to read PDF input\"}");
            return;
        } catch (Exception e) {
            logger.error("PDF OCR processing failed", e);
            sendJson(exchange, 500, "{\"error\":\"PDF processing failed\"}");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/pdf");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"searchable.pdf\"");
        exchange.sendResponseHeaders(200, result.length);
        exchange.getResponseBody().write(result);
    }

    private String queryParameter(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (name.equals(parts[0])) {
                return parts.length == 2 ? parts[1] : "";
            }
        }
        return null;
    }

    private void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }

    @Override
    public void destroy() {
        if (server != null) {
            server.stop(1);
        }
        requestExecutor.shutdown();
        try {
            if (!requestExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                requestExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            requestExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
