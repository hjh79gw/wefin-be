package com.solv.wefin.domain.news.config;

import com.solv.wefin.domain.news.ingestion.crawler.CrawlPacer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

@Configuration
@EnableConfigurationProperties({NewsBatchProperties.class, NewsHotProperties.class, NewsCrawlPacingProperties.class})
public class NewsConfig {

    @Bean
    public RestTemplate newsRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        return new RestTemplate(factory);
    }

    /**
     * 크롤링 요청 간격 계산에 쓰는 실제 시계. 테스트에서는 가짜 시계로 바꾼다.
     */
    @Bean
    public CrawlPacer.TimeSource crawlTimeSource() {
        return CrawlPacer.SYSTEM_TIME;
    }
}
