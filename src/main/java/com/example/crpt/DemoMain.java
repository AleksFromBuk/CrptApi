package com.example.crpt;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

public class DemoMain {
    public static void main(String[] args) throws Exception {
        Config cfg = Config.load();

        // обязательные
        String token = cfg.require("crpt.bearer", "CRPT_BEARER");
        String pg    = cfg.require("crpt.pg",     "CRPT_PG");

        // необязательные (с дефолтом)
        String baseStr = cfg.get("crpt.base", "CRPT_BASE",
                "https://markirovka.demo.crpt.tech/api/v3");
        URI base = URI.create(baseStr);

        CrptApi api = new CrptApi(
                TimeUnit.MINUTES, 5, // не более 5 запросов в минуту
                token, pg, base,
                Duration.ofSeconds(10),
                Duration.ofSeconds(30)
        );

        // Пример документа (условные значения)
        CrptApi.Document doc = new CrptApi.Document();
        doc.doc_type = "LP_INTRODUCE_GOODS";
        doc.participant_inn = "1234567890";
        doc.owner_inn = "1234567890";
        doc.producer_inn = "1234567890";
        doc.production_date = "2024-01-01";
        doc.production_type = "OWN_PRODUCTION";
        CrptApi.Description d = new CrptApi.Description();
        d.participantInn = "1234567890";
        doc.description = d;
        CrptApi.Product p = new CrptApi.Product();
        p.production_date = "2024-01-01";
        p.tnved_code = "1234567890";
        p.uit_code = "0000000000000000000";
        doc.products = new CrptApi.Product[]{ p };

        String signatureBase64 = cfg.require("crpt.signature", "CRPT_SIGNATURE"); // подпись тоже можно читать из конфигов

        try {
            String value = api.createDocument(doc, signatureBase64);
            System.out.println("Created document value = " + value);
        } catch (CrptApi.ApiException e) {
            System.err.println("API failed: " + e.getStatusCode());
            System.err.println(e.getResponseBody());
        }
    }
}