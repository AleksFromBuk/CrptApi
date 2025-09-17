package com.example.crpt;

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

/**
 * Потокобезопасный клиент ИС МП (Честный Знак) с блокирующим rate-limit "N запросов за интервал".
 * Всё в одном файле (по ТЗ), модели — внутренние классы, Java 11, без внешних зависимостей.
 */
public class CrptApi {

    // ---- Конфигурация HTTP / окружения ----
    private final HttpClient httpClient;
    private final URI baseUri;           // например: https://ismp.crpt.ru/api/v3  или demo-хост
    private final String authToken;      // Bearer <token> — получаете вне этого класса
    private final String productGroup;   // pg (milk, shoes, ...)

    // ---- Rate limiting (скользящее окно) ----
    private final int requestLimit;
    private final long windowMillis;
    private final Deque<Long> timestamps = new ArrayDeque<>();
    private final Object lock = new Object();
    private final Duration defaultRequestTimeout;

    // ---- Конструкторы ----

    /** Упрощённый конструктор с production baseUri и дефолт-таймаутами. */
    public CrptApi(TimeUnit timeUnit, int requestLimit, String authToken, String productGroup) {
        this(timeUnit, requestLimit, authToken, productGroup,
                URI.create("https://ismp.crpt.ru/api/v3"),
                Duration.ofSeconds(10), Duration.ofSeconds(30));
    }

    /** Полный конструктор с возможностью указать окружение и таймауты. */
    public CrptApi(TimeUnit timeUnit,
                   int requestLimit,
                   String authToken,
                   String productGroup,
                   URI baseUri,
                   Duration connectTimeout,
                   Duration requestTimeout) {
        if (requestLimit <= 0) throw new IllegalArgumentException("requestLimit must be > 0");
        Objects.requireNonNull(timeUnit, "timeUnit");
        if (isBlank(authToken)) throw new IllegalArgumentException("authToken is blank");
        if (isBlank(productGroup)) throw new IllegalArgumentException("productGroup is blank");
        Objects.requireNonNull(baseUri, "baseUri");

        this.requestLimit = requestLimit;
        this.windowMillis = timeUnit.toMillis(1);
        this.authToken = authToken;
        this.productGroup = productGroup;
        this.baseUri = baseUri;

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout)
                .build();

        this.defaultRequestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    /**
     * Единственный публичный метод по ТЗ:
     * создаёт документ "Ввод в оборот (производство РФ)" через unified endpoint.
     *
     * @param document       объект документа (будет сериализован в JSON и за base64-ен)
     * @param signatureB64   откреплённая подпись в Base64
     * @return идентификатор документа (value) из успешного ответа
     */
    public String createDocument(Document document, String signatureB64)
            throws InterruptedException, ApiException, IOException {
        Objects.requireNonNull(document, "document");
        if (isBlank(signatureB64)) throw new IllegalArgumentException("signatureB64 is blank");

        // 1) Rate limit — блокируемся, пока не наступит наша очередь
        acquirePermit();

        // 2) Подготовка тела запроса
        final String jsonDoc = document.toJson();
        final String base64Document = Base64.getEncoder().encodeToString(jsonDoc.getBytes(StandardCharsets.UTF_8));
        final String requestBody = new StringBuilder(256)
                .append('{')
                .append("\"document_format\":\"MANUAL\",")
                .append("\"type\":\"LP_INTRODUCE_GOODS\",")
                .append("\"product_document\":\"").append(escapeJson(base64Document)).append("\",")
                .append("\"signature\":\"").append(escapeJson(signatureB64)).append('"')
                .append('}')
                .toString();

        // 3) HTTP-запрос — вне критической секции (никаких synchronized вокруг сети)
        final String pg = URLEncoder.encode(productGroup, StandardCharsets.UTF_8);
        final URI uri = baseUri.resolve("lk/documents/create?pg=" + pg); // ВАЖНО: без ведущего "/"
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(defaultRequestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "*/*")
                .header("Authorization", "Bearer " + authToken)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) throw (InterruptedException) e;
            throw e;
        }

        // 4) Разбор ответа
        final int code = response.statusCode();
        final String body = response.body();
        final String ctype = response.headers().firstValue("Content-Type").orElse("");

        if (code >= 200 && code < 300) {
            String value = parseJsonStringField(body, "value");
            if (value == null || value.isEmpty()) {
                throw new ApiException(code, "No 'value' field in success response", body);
            }
            return value;
        } else {
            // Попробуем достать полезное сообщение из JSON ошибки (если это JSON)
            String msg = "HTTP " + code;
            if (ctype.contains("json")) {
                String em = parseJsonStringField(body, "error_message");
                String desc = parseJsonStringField(body, "description");
                if (!isBlank(em)) msg = em;
                else if (!isBlank(desc)) msg = desc;
            }
            throw new ApiException(code, msg, body);
        }
    }

    // ---- Sliding window limiter (точный, без фоновых потоков) ----
    private void acquirePermit() throws InterruptedException {
        long current = System.currentTimeMillis();
        synchronized (lock) {
            for (;;) {
                // вычищаем старые метки
                while (!timestamps.isEmpty() && current - timestamps.peekFirst() >= windowMillis) {
                    timestamps.pollFirst();
                }
                if (timestamps.size() < requestLimit) {
                    timestamps.addLast(current);
                    return; // выходим из synchronized — HTTP дальше вне критической секции
                }
                long oldest = timestamps.peekFirst();
                long waitMs = oldest + windowMillis - current;
                if (waitMs <= 0) {
                    current = System.currentTimeMillis();
                    continue;
                }
                lock.wait(waitMs);
                current = System.currentTimeMillis();
            }
        }
    }

    /**
     * Пакетный вспомогательный метод для детерминированных юнит-тестов лимитера.
     * Возвращает true, если "разрешение" получено сразу; false — если окно заполнено.
     */
    public boolean tryAcquireForTest() {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= windowMillis) {
                timestamps.pollFirst();
            }
            if (timestamps.size() < requestLimit) {
                timestamps.addLast(now);
                return true;
            }
            return false;
        }
    }

    // ---- Минимальный JSON helper: экстракция строкового поля верхнего уровня ----
    private static String parseJsonStringField(String json, String field) {
        if (json == null) return null;
        final String needle = "\"" + field + "\"";
        int i = indexOfTopLevel(json, needle);
        if (i < 0) return null;
        i += needle.length();
        // пропускаем пробелы и двоеточие
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != ':') return null;
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '"') return null;
        i++; // старт строки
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
                            try { sb.append((char) Integer.parseInt(hex, 16)); }
                            catch (NumberFormatException ignore) {}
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

    // Ищем needle только на верхнем уровне (вне строк). Дёшево и сердито.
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
                if (!inStr && json.regionMatches(i, needle, 0, needle.length())) {
                    return i;
                }
            }
        }
        return -1;
    }

    // ---- Экранирование для строк в JSON (включая \u2028/\u2029) ----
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
                    if (ch <= 0x1F || ch == '\u2028' || ch == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
            }
        }
        return sb.toString();
    }

    // ---- Исключение API ----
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

    // ---- Модели документа (внутренние классы) ----
    public static class Document {
        public Description description;   // { "participantInn": "..." }
        public String doc_id;
        public String doc_status;
        public String doc_type;           // обычно "LP_INTRODUCE_GOODS"
        public boolean importRequest;
        public String owner_inn;
        public String participant_inn;
        public String producer_inn;
        public String production_date;    // yyyy-MM-dd
        public String production_type;    // OWN_PRODUCTION | CONTRACT_PRODUCTION
        public Product[] products;
        public String reg_date;
        public String reg_number;

        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append('{');
            appendField(sb, "description", description, true);
            appendField(sb, "doc_id", doc_id, true);
            appendField(sb, "doc_status", doc_status, true);
            appendField(sb, "doc_type", doc_type, true);
            sb.append("\"importRequest\":").append(importRequest).append(',');
            appendField(sb, "owner_inn", owner_inn, true);
            appendField(sb, "participant_inn", participant_inn, true);
            appendField(sb, "producer_inn", producer_inn, true);
            appendField(sb, "production_date", production_date, true);
            appendField(sb, "production_type", production_type, true);

            sb.append("\"products\":[");
            if (products != null) {
                for (int i = 0; i < products.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(products[i].toJson());
                }
            }
            sb.append("],");

            appendField(sb, "reg_date", reg_date, true);
            appendField(sb, "reg_number", reg_number, false);
            sb.append('}');
            return sb.toString();
        }

        private static void appendField(StringBuilder sb, String name, Object value, boolean comma) {
            sb.append('"').append(name).append("\":");
            if (value == null) {
                sb.append("null");
            } else if (value instanceof String) {
                sb.append('"').append(escapeJson((String) value)).append('"');
            } else if (value instanceof Description) {
                sb.append(((Description) value).toJson());
            } else {
                sb.append(value.toString());
            }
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
        public String production_date; // yyyy-MM-dd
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