package com.solv.wefin.domain.news.ingestion.crawler;

import com.solv.wefin.domain.news.config.NewsCrawlPacingProperties;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 크롤링 1회 실행 안에서 다음에 요청할 기사와 그 전에 기다릴 시간을 정한다.
 *
 * - 같은 사이트 요청 사이에는 hostDelayMs, 모든 요청 사이에는 requestDelayMs 이상 간격을 둔다.
 * - 기다려야 하는 사이트가 있으면 그동안 다른 사이트 기사를 먼저 처리한다 (사이트를 번갈아 가며 처리).
 * - 403/429를 받은 사이트는 blockHost로 이번 실행에서 제외한다.
 * - maxDurationMinutes를 넘기면 남은 기사는 처리하지 않고 다음 실행으로 넘긴다.
 *
 * 실행마다 상태(마지막 요청 시각 등)를 새로 가져야 하므로 Spring Bean이 아니라 실행마다 생성한다.
 *
 * @param <T> 처리 대상 (기사)
 */
public class CrawlPacer<T> {

    /**
     * 현재 시각과 대기를 추상화한다. 테스트에서는 가짜 시계로 바꿔 실제로 기다리지 않는다.
     */
    public interface TimeSource {
        long nowMillis();

        void sleep(long millis) throws InterruptedException;
    }

    public static final TimeSource SYSTEM_TIME = new TimeSource() {
        @Override
        public long nowMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    };

    private static final long NEVER = Long.MIN_VALUE;

    private final NewsCrawlPacingProperties properties;
    private final TimeSource time;
    private final Function<T, String> hostResolver;

    /** 기존 동작용: 간격이 꺼져 있으면 목록 순서 그대로 처리한다 */
    private final Deque<T> sequential;
    /** 간격이 켜져 있으면 사이트별 대기열로 나눠 처리한다. 삽입 순서를 유지해 동점일 때 먼저 들어온 사이트부터 처리한다 */
    private final Map<String, Deque<T>> queuesByHost = new LinkedHashMap<>();
    private final Map<String, Long> lastRequestByHost = new HashMap<>();
    private final Set<String> blockedHosts = new HashSet<>();

    private final long deadline;
    private long lastRequestAt = NEVER;
    private int deferredCount = 0;
    private boolean deadlineReached = false;

    public CrawlPacer(NewsCrawlPacingProperties properties, TimeSource time,
                      List<T> items, Function<T, String> hostResolver) {
        this.properties = properties;
        this.time = time;
        this.hostResolver = hostResolver;

        if (properties.pacingEnabled()) {
            this.sequential = null;
            for (T item : items) {
                queuesByHost.computeIfAbsent(hostResolver.apply(item), key -> new ArrayDeque<>()).addLast(item);
            }
        } else {
            this.sequential = new ArrayDeque<>(items);
        }

        this.deadline = properties.maxDurationMinutes() > 0
                ? time.nowMillis() + properties.maxDurationMinutes() * 60_000L
                : Long.MAX_VALUE;
    }

    /**
     * 다음에 요청할 기사를 꺼낸다. 필요하면 간격만큼 기다린 뒤 반환한다.
     *
     * @return 다음 기사. 모두 처리했거나, 시간 제한에 걸렸거나, 대기 중 인터럽트되면 empty
     */
    public Optional<T> next() {
        if (sequential != null) {
            return Optional.ofNullable(sequential.pollFirst());
        }

        Optional<String> host = pickNextHost();
        if (host.isEmpty()) {
            return Optional.empty();
        }

        long now = time.nowMillis();
        long readyAt = readyAt(host.get());
        if (readyAt >= deadline || now >= deadline) {
            stopByDeadline();
            return Optional.empty();
        }

        if (readyAt > now) {
            try {
                time.sleep(readyAt - now);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                deferRemaining();
                return Optional.empty();
            }
        }

        long requestAt = time.nowMillis();
        lastRequestAt = requestAt;
        lastRequestByHost.put(host.get(), requestAt);
        return Optional.of(queuesByHost.get(host.get()).pollFirst());
    }

    /**
     * 차단 응답(403/429)을 받은 사이트의 남은 기사를 이번 실행에서 제외한다.
     */
    public void blockHost(String host) {
        if (sequential != null || !blockedHosts.add(host)) {
            return;
        }
        Deque<T> remaining = queuesByHost.get(host);
        if (remaining != null) {
            deferredCount += remaining.size();
            remaining.clear();
        }
    }

    /** 시간 제한, 차단, 인터럽트로 이번 실행에서 처리하지 않고 넘긴 기사 수 */
    public int deferredCount() {
        return deferredCount;
    }

    public boolean deadlineReached() {
        return deadlineReached;
    }

    public Set<String> blockedHosts() {
        return Set.copyOf(blockedHosts);
    }

    /**
     * URL에서 호스트를 소문자로 추출한다. 추출할 수 없으면 빈 문자열을 반환한다.
     */
    public static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /**
     * 처리할 기사가 남은 사이트 중 가장 먼저 요청할 수 있는 사이트를 고른다.
     * 동점이면 가장 오래전에 요청한(또는 아직 요청하지 않은) 사이트를 골라 사이트를 번갈아 처리한다.
     */
    private Optional<String> pickNextHost() {
        String best = null;
        long bestReadyAt = Long.MAX_VALUE;
        long bestLastRequest = Long.MAX_VALUE;

        for (Map.Entry<String, Deque<T>> entry : queuesByHost.entrySet()) {
            String host = entry.getKey();
            if (entry.getValue().isEmpty() || blockedHosts.contains(host)) {
                continue;
            }
            long readyAt = readyAt(host);
            long lastRequest = lastRequestByHost.getOrDefault(host, NEVER);
            if (readyAt < bestReadyAt || (readyAt == bestReadyAt && lastRequest < bestLastRequest)) {
                best = host;
                bestReadyAt = readyAt;
                bestLastRequest = lastRequest;
            }
        }
        return Optional.ofNullable(best);
    }

    private long readyAt(String host) {
        long byAll = lastRequestAt == NEVER ? NEVER : lastRequestAt + properties.requestDelayMs();
        Long lastForHost = lastRequestByHost.get(host);
        long byHost = lastForHost == null ? NEVER : lastForHost + properties.hostDelayMs();
        return Math.max(byAll, byHost);
    }

    private void stopByDeadline() {
        deadlineReached = true;
        deferRemaining();
    }

    private void deferRemaining() {
        for (Map.Entry<String, Deque<T>> entry : queuesByHost.entrySet()) {
            if (!blockedHosts.contains(entry.getKey())) {
                deferredCount += entry.getValue().size();
            }
            entry.getValue().clear();
        }
    }
}
