package com.solv.wefin.domain.trading.market.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.solv.wefin.domain.trading.market.dto.OrderbookResponse;
import com.solv.wefin.domain.trading.market.dto.PriceResponse;
import com.solv.wefin.domain.trading.market.dto.TradeResponse;
import com.solv.wefin.domain.trading.market.dto.WebSocketMessageType;
import com.solv.wefin.domain.trading.market.service.CandleGenerator;
import com.solv.wefin.domain.trading.market.service.MarketService;
import com.solv.wefin.domain.trading.matching.service.LimitOrderMatchingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 한투 WebSocket 연결/재연결 클라이언트
 */
@RequiredArgsConstructor
@Slf4j
@Component
public class HantuWebSocketClient extends TextWebSocketHandler {

    @Value("${hantu.ws.url}")
    private String wsUrl;

    /**
     * 시작할 때 한투 WS에 연결할지 정한다.
     * 한투 실시간 시세는 앱키 하나에 연결 하나만 쓰는 것이 안전하므로, 서버를 여러 대 띄울 때는 한 대만 true로 둔다.
     * 생성자로 직접 만들 때(테스트)도 기존 동작과 같도록 기본값은 true다.
     */
    @Value("${hantu.ws.enabled:true}")
    private boolean enabled = true;

    private final WebSocketClient hantuWsClient;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final HantuWebSocketKeyManager hantuWebSocketKeyManager;
    private volatile WebSocketSession session;
    private final ObjectMapper objectMapper;
    private final SimpMessagingTemplate messagingTemplate;
    private final MarketService marketService;
    private final Set<String> subscribedStocks = ConcurrentHashMap.newKeySet();
    private final CandleGenerator candleGenerator;
    private final LimitOrderMatchingService limitOrderMatchingService;

    /** 재연결 대기 시간(초). 연결에 실패할 때마다 두 배로 늘리고(최대 60초), 연결되면 처음 값으로 되돌린다 */
    static final long INITIAL_RECONNECT_DELAY_SECONDS = 5;
    static final long MAX_RECONNECT_DELAY_SECONDS = 60;
    private volatile long reconnectDelaySeconds = INITIAL_RECONNECT_DELAY_SECONDS;

    // 한투 WS에 연결
    @EventListener(ApplicationReadyEvent.class)
    public void connect() {
        if (!enabled) {
            log.info("한투 웹소켓 연결 비활성화 (hantu.ws.enabled=false). 이 서버는 실시간 시세를 받지 않습니다.");
            return;
        }

        CompletableFuture<WebSocketSession> future;
        try {
            future = hantuWsClient.execute(this, wsUrl);
        } catch (Exception e) {
            onConnectFailure(e);
            return;
        }

        // execute()는 연결을 비동기로 시도한다. 핸드셰이크 실패는 예외로 던져지지 않고 future로만 전달되므로
        // 여기서 잡지 않으면 재연결이 멈춘다 (afterConnectionClosed는 연결된 적이 있을 때만 불린다)
        if (future != null) {
            future.whenComplete((connected, error) -> {
                if (error != null) {
                    onConnectFailure(error);
                }
            });
        }
    }

    private void onConnectFailure(Throwable error) {
        long delay = reconnectDelaySeconds;
        log.error("한투 웹소켓 연결 실패. {}초 후 재시도: {}", delay, error.getMessage());
        reconnectDelaySeconds = Math.min(delay * 2, MAX_RECONNECT_DELAY_SECONDS);
        scheduleReconnect(delay);
    }

    /** 재연결 예약. 테스트에서 실제로 기다리지 않도록 메서드로 분리 */
    void scheduleReconnect(long delaySeconds) {
        scheduler.schedule(this::connect, delaySeconds, TimeUnit.SECONDS);
    }

    // 연결 성공 시
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        this.session = session;
        this.reconnectDelaySeconds = INITIAL_RECONNECT_DELAY_SECONDS;
        log.info("한투 웹소켓 연결에 성공했습니다.");

        // sendSubscribe() 호출x (subscribedStocks.add() 중복 실행 방지)
        subscribedStocks.forEach(stockCode -> {
            sendMessage("H0STCNT0", stockCode, "1");
            sendMessage("H0STASP0", stockCode, "1");
            log.info("종목 재구독: {}", stockCode);
        });
    }

    // 메시지 수신 시
    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) {
        String payload = message.getPayload();

        if (payload.startsWith("{")) {
            // 한투는 연결이 살아 있는지 주기적으로 PINGPONG을 보낸다. 받은 그대로 돌려보내지 않으면 한투가 연결을 끊는다
            if (payload.contains("\"PINGPONG\"")) {
                replyPingPong(session, payload);
                return;
            }
            // 그 밖의 JSON 응답 (구독 확인) → 로그만
            log.info("한투 WS 응답: {}", payload);
            return;
        }

        // 실시간 데이터: 0|tr_id|004|데이터
        String[] parts = payload.split("\\|");
        if (parts.length < 4) {
            log.warn("비정상 payload 수신: {}", payload);
            return;
        }

        String trId = parts[1];
        String data = parts[3];

        try {
            if ("H0STCNT0".equals(trId)) {
                parseAndSendTrade(data, Integer.parseInt(parts[2]));
            } else if ("H0STASP0".equals(trId)) {
                parseAndSendOrderbook(data);
            }
        } catch (Exception e) {
            log.error("한투 실시간 데이터 파싱 실패 [trId={}, data={}]", trId, data, e);
        }
    }

    private void replyPingPong(WebSocketSession session, String payload) {
        try {
            session.sendMessage(new TextMessage(payload));
            log.debug("한투 PINGPONG 응답");
        } catch (Exception e) {
            log.warn("한투 PINGPONG 응답 실패: {}", e.getMessage());
        }
    }

    // 연결 끊겼을 때 → 재연결
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.warn("한투 웹소켓 연결 끊김 ({}). {}초 후 재연결 시도...", status, reconnectDelaySeconds);
        scheduleReconnect(reconnectDelaySeconds);
    }

    // 종목 구독 요청
    public void sendSubscribe(String trId, String stockCode) {
        subscribedStocks.add(stockCode);
        sendMessage(trId, stockCode, "1");
    }

    // 종목 구독 해제 요청
    public void sendUnsubscribe(String trId, String stockCode) {
        subscribedStocks.remove(stockCode);
        sendMessage(trId, stockCode, "2");
    }

    private void sendMessage(String trId, String stockCode, String trType) {
        WebSocketSession s = this.session;
        if (s == null || !s.isOpen()) {
            log.warn("한투 웹소켓 미연결 상태. 메시지 전송 스킵: {}", stockCode);
            return;
        }

        try {
            Map<String, Object> message = Map.of(
                    "header", Map.of(
                            "approval_key", hantuWebSocketKeyManager.getApprovalKey(),
                            "custtype", "P",
                            "tr_type", trType,
                            "content-type", "utf-8"
                    ),
                    "body", Map.of(
                            "input", Map.of(
                                    "tr_id", trId,
                                    "tr_key", stockCode
                            )
                    )
            );

            s.sendMessage(new TextMessage(objectMapper.writeValueAsString(message)));
        } catch (Exception e) {
            log.error("한투 웹소켓 메시지 전송 실패: {}", stockCode, e);
        }
    }

    private void parseAndSendTrade(String data, int recordCount) {
        String[] fields = data.split("\\^");
        int fieldCount = 46;

        if (fields.length < recordCount * fieldCount) {
            log.warn("체결 데이터 필드 수 부족: expected={}, actual={}", recordCount * fieldCount, fields.length);
            return;
        }

        for (int i = 0; i < recordCount; i++) {
            int offset = i * fieldCount;

            try {
                TradeResponse response = new TradeResponse(
                        WebSocketMessageType.TRADE,
                        fields[offset],                           // stockCode
                        new BigDecimal(fields[offset + 2]),       // currentPrice
                        new BigDecimal(fields[offset + 4]),       // changePrice
                        new BigDecimal(fields[offset + 5]),       // changeRate
                        new BigDecimal(fields[offset + 7]),       // openPrice
                        new BigDecimal(fields[offset + 8]),       // highPrice
                        new BigDecimal(fields[offset + 9]),       // lowPrice
                        Long.parseLong(fields[offset + 12]),      // tradeVolume
                        Long.parseLong(fields[offset + 13]),      // totalVolume
                        fields[offset + 1],                       // tradeTime
                        fields[offset + 21]                       // tradeSide
                );
                messagingTemplate.convertAndSend("/topic/stocks/" + response.stockCode(), response);

                candleGenerator.onTrade(
                        response.stockCode(),
                        response.currentPrice(),
                        response.tradeVolume(),
                        response.tradeTime()
                );

                PriceResponse priceResponse = new PriceResponse(
                        fields[offset],
                        new BigDecimal(fields[offset + 2]),
                        new BigDecimal(fields[offset + 4]),
                        Float.parseFloat(fields[offset + 5]),
                        Long.parseLong(fields[offset + 13]),
                        new BigDecimal(fields[offset + 7]),
                        new BigDecimal(fields[offset + 8]),
                        new BigDecimal(fields[offset + 9])
                );
                marketService.updatePriceCache(fields[offset], priceResponse);

                // 지정가 주문 매칭
                try {
                    limitOrderMatchingService.matchLimitOrders(response.stockCode(), response.currentPrice());
                } catch (Exception e) {
                    log.error("지정가 매칭 실패: stockCode={}", response.stockCode(), e);
                }
            } catch (Exception e) {
                log.warn("체결 레코드 파싱 스킵: index={}, offset={}", i, offset, e);
            }
        }
    }

    private void parseAndSendOrderbook(String data) {
        String[] fields = data.split("\\^");

        if (fields.length < 45) {
            log.warn("호가 데이터 필드 수 부족: expected=45, actual={}", fields.length);
            return;
        }

        String stockCode = fields[0];

        List<OrderbookResponse.OrderbookEntry> asks = new ArrayList<>();
        List<OrderbookResponse.OrderbookEntry> bids = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            asks.add(new OrderbookResponse.OrderbookEntry(
                    Integer.parseInt(fields[3 + i]),      // ASKP1~10
                    Long.parseLong(fields[23 + i])         // ASKP_RSQN1~10
            ));
            bids.add(new OrderbookResponse.OrderbookEntry(
                    Integer.parseInt(fields[13 + i]),      // BIDP1~10
                    Long.parseLong(fields[33 + i])         // BIDP_RSQN1~10
            ));
        }

        OrderbookResponse response = new OrderbookResponse(
                WebSocketMessageType.ORDERBOOK,
                asks, bids,
                Long.parseLong(fields[43]),                // TOTAL_ASKP_RSQN
                Long.parseLong(fields[44])                 // TOTAL_BIDP_RSQN
        );

        messagingTemplate.convertAndSend("/topic/stocks/" + stockCode + "/orderbook",
                response);
    }
}
