package com.solv.wefin.domain.news.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.util.List;

/**
 * 기사 본문 크롤링의 요청 간격 설정
 *
 * 크롤링은 언론사 사이트에 직접 HTTP 요청을 보내므로, 짧은 시간에 같은 사이트로 요청이 몰리면
 * 봇으로 판정되어 403/429 응답을 받거나 서버 공인 IP가 차단될 수 있다.
 * 가져오는 기사 수는 그대로 두고, 요청을 시간에 걸쳐 나눠 보내 상대 서버 부담을 줄이기 위해 도입했다.
 *
 * 모든 값의 기본값은 "제한 없음"이며, 기본값에서는 기존 크롤링 동작(목록 순서대로 대기 없이 처리)과 같다.
 *
 * @param requestDelayMs     모든 요청 사이의 최소 간격 (ms). 0이면 대기하지 않는다
 * @param hostDelayMs        같은 사이트(호스트) 요청 사이의 최소 간격 (ms). 0이면 대기하지 않는다
 * @param maxDurationMinutes 1회 실행의 최대 시간 (분). 넘으면 남은 기사는 다음 실행으로 넘긴다. 0이면 제한 없음
 * @param skipHosts          크롤링하지 않을 호스트 목록. 하위 도메인까지 포함한다 (예: hankyung.com → magazine.hankyung.com)
 */
@Validated
@ConfigurationProperties(prefix = "batch.news.crawl-pacing")
public record NewsCrawlPacingProperties(
        @DefaultValue("0") @Min(0) @Max(600_000) long requestDelayMs,
        @DefaultValue("0") @Min(0) @Max(3_600_000) long hostDelayMs,
        @DefaultValue("0") @Min(0) @Max(720) int maxDurationMinutes,
        @DefaultValue List<String> skipHosts
) {

    public NewsCrawlPacingProperties {
        skipHosts = skipHosts == null ? List.of() : skipHosts.stream()
                .map(String::trim)
                .filter(host -> !host.isEmpty())
                .map(String::toLowerCase)
                .toList();
    }

    /**
     * 간격이나 시간 제한 중 하나라도 켜져 있는지 확인한다.
     * 꺼져 있으면 크롤링은 기존과 같이 목록 순서대로 대기 없이 처리한다.
     */
    public boolean pacingEnabled() {
        return requestDelayMs > 0 || hostDelayMs > 0 || maxDurationMinutes > 0;
    }

    /**
     * 주어진 호스트가 제외 목록에 해당하는지 확인한다.
     */
    public boolean isSkippedHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        return skipHosts.stream()
                .anyMatch(skip -> host.equals(skip) || host.endsWith("." + skip));
    }
}
