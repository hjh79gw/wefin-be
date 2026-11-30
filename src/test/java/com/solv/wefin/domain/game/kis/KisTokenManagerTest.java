package com.solv.wefin.domain.game.kis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestClient;

import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class KisTokenManagerTest {

    @Mock
    private RestClient kisRestClient;
    @Mock
    private KisProperties kisProperties;

    @Test
    void 토큰을_한_번도_발급받지_않았으면_정기_갱신에서_발급하지_않는다() {
        // 게임 과거 주가 수집을 하지 않을 때는 서버가 켜져도 KIS에 토큰을 요청하지 않아야 한다
        // (같은 앱키를 쓰는 거래용 토큰과 동시에 발급하면 1분당 1회 제한에 걸린다)
        KisTokenManager manager = new KisTokenManager(kisRestClient, kisProperties);

        manager.refreshToken();

        verifyNoInteractions(kisRestClient, kisProperties);
    }
}
