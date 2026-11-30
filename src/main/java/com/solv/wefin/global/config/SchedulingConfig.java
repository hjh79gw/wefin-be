package com.solv.wefin.global.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * @Scheduled 배치 실행 여부와 배치 전용 스레드 설정
 *
 * 배치(뉴스 수집·임베딩·요약, 시장 지표, 장 마감 처리 등)는 결과를 공유 DB에 저장하므로
 * 서버가 여러 대여도 한 대에서만 실행하면 된다. 모든 서버에서 실행하면 같은 작업이 중복되어
 * 외부 API 비용이 늘고 데이터가 겹칠 수 있다.
 *
 * app.scheduling.enabled=false인 서버에서는 스케줄러 자체를 켜지 않는다.
 * 기본값(true)에서는 기존과 같이 모든 @Scheduled 메서드가 실행된다.
 *
 * KIS 토큰은 getAccessToken()이 만료 시 직접 다시 발급하므로, 배치를 끈 서버에서도 시세 조회는 동작한다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {

    /**
     * 배치 전용 스케줄러.
     *
     * 이 빈이 없으면 Spring Boot가 기본 스케줄러를 만들지 않고(voteScheduler 빈이 있어서),
     * @Scheduled 작업이 WebSocket 브로커 스레드(MessageBroker-*)를 빌려 쓴다.
     * 크롤링처럼 오래 걸리는 배치가 그 스레드를 붙잡으면 STOMP 하트비트와 다른 배치가 밀리므로 분리한다.
     * @Scheduled 처리기는 "taskScheduler"라는 이름의 빈을 우선해서 쓴다.
     */
    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler(@Value("${app.scheduling.pool-size:4}") int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("batch-");
        // 종료할 때 오래 걸리는 배치(크롤링 대기 등)를 끝까지 기다리지 않는다. 남은 기사는 다음 실행에서 처리된다
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
