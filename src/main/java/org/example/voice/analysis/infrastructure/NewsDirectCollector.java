package org.example.voice.analysis.infrastructure;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.example.voice.analysis.application.NewsDirectService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Slf4j
public class NewsDirectCollector {
    // Results are always read from the production AI origin. A client cannot supply a result or a URL.
    private static final String LOOKUP = "https://ai.voice-coaching.site/direct/api/v1/analyses?clientAttemptId=";
    private static final int MAX_RESULT_BYTES = 2 * 1024 * 1024;
    private final NewsDirectService service;
    private final ObjectMapper mapper;
    private final AtomicBoolean collecting = new AtomicBoolean();

    public NewsDirectCollector(NewsDirectService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @Scheduled(fixedDelayString = "${analysis.news-direct.poll-delay:3000}")
    public void collect() {
        if (!collecting.compareAndSet(false,true)) return;
        Thread.startVirtualThread(() -> {
            try {
                poll();
            } catch (RuntimeException ex) {
                log.warn("News analysis queue unavailable ({})", ex.getClass().getSimpleName());
            } finally {
                collecting.set(false);
            }
        });
    }

    private void poll() {
        for (var attempt : service.due()) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) URI.create(LOOKUP + attempt.attemptId()).toURL().openConnection();
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(6000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Accept","application/json");
                connection.setRequestProperty("User-Agent","Voice-Coaching-Backend/1.0");
                int status = connection.getResponseCode();
                if (status == 404) {
                    if (attempt.expired()) service.settle(attempt, null);
                } else if (status == 200) {
                    try (var body = connection.getInputStream()) {
                        byte[] raw = body.readNBytes(MAX_RESULT_BYTES + 1);
                        if (raw.length > MAX_RESULT_BYTES) throw new IOException("Result too large");
                        service.settle(attempt, mapper.readTree(raw));
                    }
                } else {
                    log.warn("News analysis lookup returned HTTP {}", status);
                }
            } catch (RuntimeException | IOException ex) {
                log.warn("News analysis reconciliation deferred for {} ({})", attempt.attemptId(), ex.getClass().getSimpleName());
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
    }
}
