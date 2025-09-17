package com.example;

import com.example.crpt.CrptApi;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Детерминированный тест лимитера без сети и без сна.
 * Проверяем, что при лимите 3 четвёртая попытка немедленно отвергается.
 */
class CrptApiRateLimitTest {

    @Test
    void tryAcquire_denies_when_full() {
        CrptApi api = new CrptApi(
                TimeUnit.SECONDS, 3, "token", "shoes",
                URI.create("https://ismp.crpt.ru/api/v3"),
                Duration.ofSeconds(1), Duration.ofSeconds(1)
        );

        assertTrue(api.tryAcquireForTest(), "1st should pass");
        assertTrue(api.tryAcquireForTest(), "2nd should pass");
        assertTrue(api.tryAcquireForTest(), "3rd should pass");
        assertFalse(api.tryAcquireForTest(), "4th should be denied within same window");
    }
}

