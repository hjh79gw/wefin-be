package com.solv.wefin.domain.game.batch.service;

import com.solv.wefin.domain.game.kis.KisStockClient;
import com.solv.wefin.domain.game.batch.repository.BatchProgressRepository;
import com.solv.wefin.domain.game.batch.entity.BatchStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockCollectServiceRecoverTest {

    @Mock
    private KisStockClient kisStockClient;
    @Mock
    private BatchProgressRepository batchProgressRepository;
    @Mock
    private StockCollectTxService txService;

    @Test
    void 배치_서버는_기동할_때_IN_PROGRESS를_조회해_복구한다() {
        StockCollectService service = new StockCollectService(kisStockClient, batchProgressRepository, txService);
        when(batchProgressRepository.findByStatus(BatchStatus.IN_PROGRESS)).thenReturn(List.of());

        service.recoverInProgressOnStartup();

        verify(batchProgressRepository).findByStatus(BatchStatus.IN_PROGRESS);
    }

    @Test
    void 배치를_맡지_않은_서버는_기동할_때_복구하지_않는다() {
        StockCollectService service = new StockCollectService(kisStockClient, batchProgressRepository, txService);
        ReflectionTestUtils.setField(service, "batchServer", false);

        service.recoverInProgressOnStartup();

        verifyNoInteractions(batchProgressRepository);
    }
}
