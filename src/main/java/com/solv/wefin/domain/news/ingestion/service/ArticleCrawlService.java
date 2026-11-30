package com.solv.wefin.domain.news.ingestion.service;

import com.solv.wefin.domain.news.ingestion.crawler.ArticleContentExtractor;
import com.solv.wefin.domain.news.ingestion.crawler.CrawlPacer;
import com.solv.wefin.domain.news.article.entity.NewsArticle;
import com.solv.wefin.domain.news.article.entity.NewsArticle.CrawlStatus;
import com.solv.wefin.domain.news.article.repository.NewsArticleRepository;
import com.solv.wefin.domain.news.config.NewsBatchProperties;
import com.solv.wefin.domain.news.config.NewsCrawlPacingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import org.springframework.data.domain.PageRequest;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ArticleCrawlService {

    private static final String USER_AGENT = "Mozilla/5.0 (compatible; WefinBot/1.0)";
    private static final int ERROR_MESSAGE_MAX_LENGTH = 500;
    private static final int MAX_RETRY = 3;
    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

    private final NewsArticleRepository newsArticleRepository;
    private final ArticleCrawlPersistenceService persistenceService;
    private final List<ArticleContentExtractor> extractors;
    private final RestTemplate newsRestTemplate;
    private final NewsBatchProperties batchProperties;
    private final NewsCrawlPacingProperties pacingProperties;
    private final CrawlPacer.TimeSource crawlTimeSource;

    /**
     * 차단으로 보는 응답 코드(403, 429). 받으면 그 사이트는 이번 실행에서 더 요청하지 않는다.
     * HttpStatus enum에 없는 코드(499 등)도 올 수 있으므로 enum이 아니라 숫자로 비교한다.
     */
    private static final Set<Integer> BLOCKING_STATUS_CODES = Set.of(
            HttpStatus.FORBIDDEN.value(), HttpStatus.TOO_MANY_REQUESTS.value());

    private enum CrawlResult { SUCCESS, FAILED, BLOCKED }

    /**
     * PENDING/FAILED 상태의 기사를 조회하여 원문 HTML을 크롤링하고 본문/썸네일을 저장한다.
     * 요청 간격 설정(NewsCrawlPacingProperties)이 켜져 있으면 사이트를 번갈아 가며 간격을 두고 요청한다.
     */
    public void crawlPendingArticles() {
        List<NewsArticle> targets = excludeSkippedHosts(findCrawlTargets());
        log.info("크롤링 대상 기사 수: {}", targets.size());

        CrawlPacer<NewsArticle> pacer = new CrawlPacer<>(
                pacingProperties, crawlTimeSource, targets, article -> CrawlPacer.hostOf(article.getOriginalUrl()));

        int successCount = 0;
        int failCount = 0;

        for (var next = pacer.next(); next.isPresent(); next = pacer.next()) {
            NewsArticle article = next.get();
            switch (crawlSingleArticle(article)) {
                case SUCCESS -> successCount++;
                case FAILED -> failCount++;
                case BLOCKED -> {
                    failCount++;
                    String host = CrawlPacer.hostOf(article.getOriginalUrl());
                    pacer.blockHost(host);
                    if (pacingProperties.pacingEnabled()) {
                        log.warn("차단 응답을 받아 이번 실행에서 사이트를 건너뜀 - host: {}", host);
                    }
                }
            }
        }

        log.info("크롤링 완료 - 성공: {}, 실패: {}, 다음 실행으로 넘김: {}, 시간 제한 도달: {}, 차단 사이트: {}",
                successCount, failCount, pacer.deferredCount(), pacer.deadlineReached(), pacer.blockedHosts());
    }

    /**
     * 제외 목록(skipHosts)에 있는 사이트의 기사를 SKIPPED로 바꾸고 대상에서 뺀다.
     * SKIPPED는 다시 크롤링 대상으로 조회되지 않으므로, 봇을 막는 사이트에 반복 요청하지 않는다.
     * SKIPPED 기사는 태깅·임베딩 대상(크롤링 SUCCESS)에서도 빠진다. 나중에 제외 목록에서 사이트를 빼도
     * 이미 SKIPPED가 된 기사는 자동으로 돌아오지 않으므로, 다시 수집하려면 DB에서 PENDING으로 바꿔야 한다.
     */
    private List<NewsArticle> excludeSkippedHosts(List<NewsArticle> targets) {
        if (pacingProperties.skipHosts().isEmpty()) {
            return targets;
        }
        List<NewsArticle> remaining = new ArrayList<>(targets.size());
        for (NewsArticle article : targets) {
            String host = CrawlPacer.hostOf(article.getOriginalUrl());
            if (pacingProperties.isSkippedHost(host)) {
                try {
                    persistenceService.saveCrawlSkipped(article.getId());
                    log.info("크롤링 제외 사이트 - id: {}, host: {}", article.getId(), host);
                } catch (Exception e) {
                    // 저장에 실패해도 다른 기사 크롤링은 계속한다. 이 기사는 다음 실행에서 다시 제외를 시도한다
                    log.warn("크롤링 제외 저장 실패 - id: {}, error: {}", article.getId(), e.getMessage());
                }
            } else {
                remaining.add(article);
            }
        }
        return remaining;
    }

    private List<NewsArticle> findCrawlTargets() {
        return newsArticleRepository
                .findByCrawlStatusInAndCrawlRetryCountLessThanOrderByCollectedAtDesc(
                        List.of(CrawlStatus.PENDING, CrawlStatus.FAILED),
                        MAX_RETRY,
                        PageRequest.of(0, batchProperties.crawlSize()));
    }

    private CrawlResult crawlSingleArticle(NewsArticle article) {
        try {
            String html = fetchHtml(article.getOriginalUrl());
            if (html == null || html.isBlank()) {
                persistenceService.saveCrawlFailure(article.getId(), "Empty HTML response");
                return CrawlResult.FAILED;
            }

            Document doc = Jsoup.parse(html, article.getOriginalUrl());
            return extractAndSave(article, doc) ? CrawlResult.SUCCESS : CrawlResult.FAILED;

        } catch (HttpClientErrorException e) {
            handleCrawlException(article, e);
            return BLOCKING_STATUS_CODES.contains(e.getStatusCode().value())
                    ? CrawlResult.BLOCKED : CrawlResult.FAILED;
        } catch (Exception e) {
            handleCrawlException(article, e);
            return CrawlResult.FAILED;
        }
    }

    private boolean extractAndSave(NewsArticle article, Document doc) {
        Optional<String> content = extractContent(article.getOriginalUrl(), doc);
        if (content.isEmpty()) {
            persistenceService.saveCrawlFailure(article.getId(), "Content extraction returned empty");
            return false;
        }

        String thumbnailUrl = extractOgImage(doc).orElse(null);
        persistenceService.saveCrawlSuccess(article.getId(), content.get(), thumbnailUrl);
        log.debug("크롤링 성공 - id: {}, contentLength: {}", article.getId(), content.get().length());
        return true;
    }

    private void handleCrawlException(NewsArticle article, Exception e) {
        String errorMessage = truncateErrorMessage(e);
        persistenceService.saveCrawlFailure(article.getId(), errorMessage);
        log.warn("크롤링 실패 - id: {}, url: {}, error: {}",
                article.getId(), article.getOriginalUrl(), e.getMessage());
    }

    private String truncateErrorMessage(Exception e) {
        if (e.getMessage() == null) {
            return "Unknown error";
        }
        return e.getMessage().substring(0, Math.min(e.getMessage().length(), ERROR_MESSAGE_MAX_LENGTH));
    }

    private String fetchHtml(String url) {
        validateUrl(url);
        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", USER_AGENT);
        ResponseEntity<String> response = newsRestTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        return response.getBody();
    }

    /**
     * SSRF 방지를 위해 URL 스킴과 호스트를 검증한다.
     * http/https만 허용하고, 내부망/루프백/링크로컬 대역은 차단한다.
     */
    private void validateUrl(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SCHEMES.contains(scheme) || uri.getHost() == null) {
            throw new IllegalArgumentException("Unsupported crawl URL scheme: " + url);
        }

        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            for (InetAddress addr : addresses) {
                if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()
                        || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) {
                    throw new IllegalArgumentException("Blocked internal network URL: " + url);
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to resolve crawl URL: " + url, e);
        }
    }

    private Optional<String> extractOgImage(Document doc) {
        Element ogImage = doc.selectFirst("meta[property=og:image]");
        if (ogImage == null) {
            return Optional.empty();
        }
        String content = ogImage.attr("content");
        return content.isBlank() ? Optional.empty() : Optional.of(content);
    }

    private Optional<String> extractContent(String url, Document doc) {
        for (ArticleContentExtractor extractor : extractors) {
            if (extractor.supports(url)) {
                String content = extractor.extract(doc);
                if (content != null && !content.isBlank()) {
                    return Optional.of(content);
                }
            }
        }
        return Optional.empty();
    }
}
