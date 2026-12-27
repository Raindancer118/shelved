package de.raindancer118.shelved.scan;

import de.raindancer118.shelved.config.ShelvedProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Every photo Claude looks at costs real money, so each account gets a budget per hour, across all its libraries. */
@Component
public class RateLimiter {

    public static class LimitExceeded extends RuntimeException {
        public LimitExceeded() {
            super("Zu viele Fotos in der letzten Stunde, bitte kurz warten");
        }
    }

    private final int perHour;
    private final Clock clock;
    private final Map<String, Deque<Instant>> calls = new ConcurrentHashMap<>();

    @Autowired
    public RateLimiter(ShelvedProperties props) {
        this(props.scansPerHour(), Clock.systemUTC());
    }

    RateLimiter(int perHour, Clock clock) {
        this.perHour = perHour;
        this.clock = clock;
    }

    public void scan(UUID accountId) {
        acquire("scan:" + accountId, perHour);
    }

    /** Back, spine and edge of a book: one small question to Claude each, and three photos per book are normal. */
    public void face(UUID accountId) {
        acquire("face:" + accountId, 3 * perHour);
    }

    private void acquire(String key, int limit) {
        Deque<Instant> q = calls.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            Instant now = clock.instant();
            while (!q.isEmpty() && q.peekFirst().isBefore(now.minus(Duration.ofHours(1)))) {
                q.pollFirst();
            }
            if (q.size() >= limit) {
                throw new LimitExceeded();
            }
            q.addLast(now);
        }
    }
}
