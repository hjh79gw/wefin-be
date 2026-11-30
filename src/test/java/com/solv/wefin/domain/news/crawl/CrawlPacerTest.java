package com.solv.wefin.domain.news.crawl;

import com.solv.wefin.domain.news.config.NewsCrawlPacingProperties;
import com.solv.wefin.domain.news.ingestion.crawler.CrawlPacer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 가짜 시계로 실제 대기 없이 요청 순서와 간격을 검증한다.
 * 기사 대신 URL 문자열을 처리 대상으로 쓴다.
 */
class CrawlPacerTest {

    /** sleep을 호출하면 시간만 앞으로 옮기는 가짜 시계 */
    private static class FakeTime implements CrawlPacer.TimeSource {
        long now = 1_000_000L;
        final List<Long> sleeps = new ArrayList<>();

        @Override
        public long nowMillis() {
            return now;
        }

        @Override
        public void sleep(long millis) {
            sleeps.add(millis);
            now += millis;
        }
    }

    private record Request(String url, long at) {
    }

    private static List<Request> drain(CrawlPacer<String> pacer, FakeTime time) {
        List<Request> requests = new ArrayList<>();
        for (Optional<String> next = pacer.next(); next.isPresent(); next = pacer.next()) {
            requests.add(new Request(next.get(), time.now));
        }
        return requests;
    }

    private static CrawlPacer<String> pacer(NewsCrawlPacingProperties props, FakeTime time, List<String> urls) {
        return new CrawlPacer<>(props, time, urls, CrawlPacer::hostOf);
    }

    @Test
    void 간격_설정이_꺼져_있으면_목록_순서대로_대기_없이_처리한다() {
        FakeTime time = new FakeTime();
        List<String> urls = List.of("https://a.com/1", "https://a.com/2", "https://b.com/1");

        List<Request> requests = drain(pacer(new NewsCrawlPacingProperties(0, 0, 0, List.of()), time, urls), time);

        assertThat(requests).extracting(Request::url).containsExactlyElementsOf(urls);
        assertThat(time.sleeps).isEmpty();
    }

    @Test
    void 사이트를_번갈아_처리하고_같은_사이트는_host_간격_이상_띄운다() {
        FakeTime time = new FakeTime();
        List<String> urls = List.of("https://a.com/1", "https://a.com/2", "https://a.com/3", "https://b.com/1");

        List<Request> requests = drain(pacer(new NewsCrawlPacingProperties(1_000, 30_000, 0, List.of()), time, urls), time);

        // a를 연달아 처리하지 않고 b를 먼저 끼워 넣는다
        assertThat(requests).extracting(Request::url)
                .containsExactly("https://a.com/1", "https://b.com/1", "https://a.com/2", "https://a.com/3");

        List<Long> aTimes = requests.stream().filter(r -> r.url().startsWith("https://a.com")).map(Request::at).toList();
        for (int i = 1; i < aTimes.size(); i++) {
            assertThat(aTimes.get(i) - aTimes.get(i - 1)).isGreaterThanOrEqualTo(30_000);
        }
        for (int i = 1; i < requests.size(); i++) {
            assertThat(requests.get(i).at() - requests.get(i - 1).at()).isGreaterThanOrEqualTo(1_000);
        }
    }

    @Test
    void 차단된_사이트의_남은_기사는_꺼내지_않고_넘긴_수로_센다() {
        FakeTime time = new FakeTime();
        List<String> urls = List.of("https://a.com/1", "https://a.com/2", "https://a.com/3", "https://b.com/1");
        CrawlPacer<String> pacer = pacer(new NewsCrawlPacingProperties(0, 10_000, 0, List.of()), time, urls);

        assertThat(pacer.next()).contains("https://a.com/1");
        pacer.blockHost("a.com");
        List<Request> rest = drain(pacer, time);

        assertThat(rest).extracting(Request::url).containsExactly("https://b.com/1");
        assertThat(pacer.deferredCount()).isEqualTo(2);
        assertThat(pacer.blockedHosts()).containsExactly("a.com");
    }

    @Test
    void 시간_제한을_넘기면_멈추고_남은_기사를_다음_실행으로_넘긴다() {
        FakeTime time = new FakeTime();
        // 같은 사이트 5건, 간격 30초, 제한 1분 → 0초, 30초 처리 후 60초 요청은 제한에 걸림
        List<String> urls = List.of("https://a.com/1", "https://a.com/2", "https://a.com/3",
                "https://a.com/4", "https://a.com/5");
        CrawlPacer<String> pacer = pacer(new NewsCrawlPacingProperties(0, 30_000, 1, List.of()), time, urls);

        List<Request> requests = drain(pacer, time);

        assertThat(requests).hasSize(2);
        assertThat(pacer.deadlineReached()).isTrue();
        assertThat(pacer.deferredCount()).isEqualTo(3);
    }

    @Test
    void 제외_목록은_대소문자와_하위_도메인을_함께_처리한다() {
        NewsCrawlPacingProperties props = new NewsCrawlPacingProperties(0, 0, 0, List.of(" Hankyung.com ", ""));

        assertThat(props.isSkippedHost("magazine.hankyung.com")).isTrue();
        assertThat(props.isSkippedHost("hankyung.com")).isTrue();
        assertThat(props.isSkippedHost("nothankyung.com")).isFalse();
        assertThat(props.skipHosts()).containsExactly("hankyung.com");
    }

    @Test
    void URL에서_호스트를_소문자로_추출하고_잘못된_URL은_빈_문자열을_돌려준다() {
        assertThat(CrawlPacer.hostOf("https://WWW.Hani.co.kr/arti/1")).isEqualTo("www.hani.co.kr");
        assertThat(CrawlPacer.hostOf("not a url")).isEmpty();
    }
}
