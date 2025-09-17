package com.example.crpt;

// CrptApi.java  — single-file submission
// Java 11+, без внешних зависимостей. Все вспомогательные типы — внутренние классы.
// Публичный интерфейс по ТЗ: конструктор (TimeUnit, int) и один метод createDocument(Document, String).

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public class CrptApi {

    // ---- Rate limiting (скользящее окно) ----
    private final int requestLimit;
    private final long windowMillis;
    private final Deque<Long> timestamps = new ArrayDeque<>();
    private final Object lock = new Object();

    // ---- HTTP ----
    private final HttpClient http;

    // ---- Конструктор строго по ТЗ ----
    public CrptApi(TimeUnit timeUnit, int requestLimit) {
        if (timeUnit == null) throw new NullPointerException("timeUnit");
        if (requestLimit <= 0) throw new IllegalArgumentException("requestLimit must be > 0");
        this.windowMillis = timeUnit.toMillis(1);
        this.requestLimit = requestLimit;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Единственный публичный метод: создать документ "Ввод в оборот (производство РФ)".
     * @param document     объект документа (будет сериализован в JSON и закодирован в Base64)
     * @param signatureB64 откреплённая подпись PKCS#7 в Base64
     * @return value (UUID) из успешного ответа
     */
    public String createDocument(Document document, String signatureB64)
            throws InterruptedException, ApiException, IOException {
        Objects.requireNonNull(document, "document");
        if (isBlank(signatureB64)) throw new IllegalArgumentException("signatureB64 is blank");

        final String baseStr = pick("crpt.base", "CRPT_BASE", "https://ismp.crpt.ru/api/v3");
        final String token   = require("crpt.bearer", "CRPT_BEARER");
        final String pg      = require("crpt.pg", "CRPT_PG");

        acquirePermit();

        final String docJson  = document.toJson();
        final String docB64   = Base64.getEncoder().encodeToString(docJson.getBytes(StandardCharsets.UTF_8));
        final String body = new StringBuilder(256)
                .append('{')
                .append("\"document_format\":\"MANUAL\",")
                .append("\"type\":\"LP_INTRODUCE_GOODS\",")
                .append("\"product_document\":\"").append(escapeJson(docB64)).append("\",")
                .append("\"signature\":\"").append(escapeJson(signatureB64)).append('"')
                .append('}')
                .toString();


        final String base = ensureEndsWithSlash(baseStr.trim());
        final String qp   = "pg=" + URLEncoder.encode(pg.trim(), StandardCharsets.UTF_8);
        final URI uri     = URI.create(base + "lk/documents/create?" + qp);

        final HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "*/*")
                .header("Authorization", "Bearer " + token.trim())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        final HttpResponse<String> rsp;
        try {
            rsp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) throw (InterruptedException) e;
            throw e;
        }

        final int code = rsp.statusCode();
        final String rspBody = rsp.body();
        final String ctype = rsp.headers().firstValue("Content-Type").orElse("");

        if (code >= 200 && code < 300) {
            final String value = parseJsonStringField(rspBody, "value");
            if (isBlank(value)) throw new ApiException(code, "No 'value' in success response", rspBody);
            return value;
        } else {
            String msg = "HTTP " + code;
            if (ctype.contains("json")) {
                String em = parseJsonStringField(rspBody, "error_message");
                String desc = parseJsonStringField(rspBody, "description");
                if (!isBlank(em)) msg = em; else if (!isBlank(desc)) msg = desc;
            }
            throw new ApiException(code, msg, rspBody);
        }
    }

    private void acquirePermit() throws InterruptedException {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            for (;;) {
                while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= windowMillis) {
                    timestamps.pollFirst();
                }
                if (timestamps.size() < requestLimit) {
                    timestamps.addLast(now);
                    return;
                }
                long oldest = timestamps.peekFirst();
                long waitMs = oldest + windowMillis - now;
                if (waitMs <= 0) { now = System.currentTimeMillis(); continue; }
                lock.wait(waitMs);
                now = System.currentTimeMillis();
            }
        }
    }

    private static String pick(String prop, String env, String def) {
        String v = System.getProperty(prop);
        if (!isBlank(v)) return v.trim();
        v = System.getenv(env);
        if (!isBlank(v)) return v.trim();
        return def;
    }
    private static String require(String prop, String env) {
        String v = System.getProperty(prop);
        if (!isBlank(v)) return v.trim();
        v = System.getenv(env);
        if (!isBlank(v)) return v.trim();
        throw new IllegalStateException("Required config missing: -D" + prop + " or $" + env);
    }

    private static boolean isBlank(String s){ return s==null || s.trim().isEmpty(); }
    private static String ensureEndsWithSlash(String s){ return s.endsWith("/") ? s : s + "/"; }

    private static String parseJsonStringField(String json, String field) {
        if (json == null) return null;
        final String needle = "\"" + field + "\"";
        int i = indexOfTopLevel(json, needle);
        if (i < 0) return null;
        i += needle.length();
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != ':') return null;
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '"') return null;
        i++;
        StringBuilder sb = new StringBuilder();
        boolean esc = false;
        for (; i < json.length(); i++) {
            char c = json.charAt(i);
            if (esc) {
                switch (c) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            try { sb.append((char) Integer.parseInt(hex, 16)); } catch (NumberFormatException ignore) {}
                            i += 4;
                        }
                        break;
                    default: sb.append(c);
                }
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }
    private static int indexOfTopLevel(String json, String needle) {
        boolean inStr = false, esc = false;
        for (int i = 0; i + needle.length() <= json.length(); i++) {
            char c = json.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                if (!inStr && json.regionMatches(i, needle, 0, needle.length())) return i;
            }
        }
        return -1;
    }
    private static String escapeJson(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b");  break;
                case '\f': sb.append("\\f");  break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (ch <= 0x1F || ch == '\u2028' || ch == '\u2029') sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.toString();
    }

    public static class ApiException extends Exception {
        private final int statusCode;
        private final String responseBody;
        public ApiException(int statusCode, String message, String responseBody) {
            super(message);
            this.statusCode = statusCode;
            this.responseBody = responseBody;
        }
        public int getStatusCode() { return statusCode; }
        public String getResponseBody() { return responseBody; }
    }

    public static class Document {
        public Description description;
        public String doc_id;
        public String doc_status;
        public String doc_type;
        public boolean importRequest;
        public String owner_inn;
        public String participant_inn;
        public String producer_inn;
        public String production_date;
        public String production_type;
        public Product[] products;
        public String reg_date;
        public String reg_number;

        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append('{');
            append(sb, "description", description, true);
            append(sb, "doc_id", doc_id, true);
            append(sb, "doc_status", doc_status, true);
            append(sb, "doc_type", doc_type, true);
            sb.append("\"importRequest\":").append(importRequest).append(',');
            append(sb, "owner_inn", owner_inn, true);
            append(sb, "participant_inn", participant_inn, true);
            append(sb, "producer_inn", producer_inn, true);
            append(sb, "production_date", production_date, true);
            append(sb, "production_type", production_type, true);

            sb.append("\"products\":[");
            if (products != null) {
                for (int i = 0; i < products.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(products[i].toJson());
                }
            }
            sb.append("],");

            append(sb, "reg_date", reg_date, true);
            append(sb, "reg_number", reg_number, false);
            sb.append('}');
            return sb.toString();
        }

        private static void append(StringBuilder sb, String name, Object value, boolean comma) {
            sb.append('"').append(name).append("\":");
            if (value == null) sb.append("null");
            else if (value instanceof String) sb.append('"').append(escapeJson((String) value)).append('"');
            else if (value instanceof Description) sb.append(((Description) value).toJson());
            else sb.append(value.toString());
            if (comma) sb.append(',');
        }
    }
    public static class Description {
        public String participantInn;
        public String toJson() {
            return "{\"participantInn\":\"" + (participantInn == null ? "" : escapeJson(participantInn)) + "\"}";
        }
    }
    public static class Product {
        public String certificate_document;
        public String certificate_document_date;
        public String certificate_document_number;
        public String owner_inn;
        public String producer_inn;
        public String production_date;
        public String tnved_code;
        public String uit_code;
        public String uitu_code;

        public String toJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append('{');
            append(sb, "certificate_document", certificate_document, true);
            append(sb, "certificate_document_date", certificate_document_date, true);
            append(sb, "certificate_document_number", certificate_document_number, true);
            append(sb, "owner_inn", owner_inn, true);
            append(sb, "producer_inn", producer_inn, true);
            append(sb, "production_date", production_date, true);
            append(sb, "tnved_code", tnved_code, true);
            append(sb, "uit_code", uit_code, true);
            append(sb, "uitu_code", uitu_code, false);
            sb.append('}');
            return sb.toString();
        }
        private static void append(StringBuilder sb, String name, String value, boolean comma) {
            sb.append('"').append(name).append("\":");
            if (value == null) sb.append("null");
            else sb.append('"').append(escapeJson(value)).append('"');
            if (comma) sb.append(',');
        }
    }
}
