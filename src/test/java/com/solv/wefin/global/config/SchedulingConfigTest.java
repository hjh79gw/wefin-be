package com.solv.wefin.global.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SchedulingConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SchedulingConfig.class, CountingJobConfig.class);

    @Configuration
    static class CountingJobConfig {
        @Bean
        CountingJob countingJob() {
            return new CountingJob();
        }
    }

    static class CountingJob {
        final AtomicInteger runs = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<String> threadName = new java.util.concurrent.atomic.AtomicReference<>("");

        @Scheduled(fixedRate = 10)
        void run() {
            runs.incrementAndGet();
            threadName.set(Thread.currentThread().getName());
        }
    }

    @Test
    void 설정이_없으면_기존과_같이_스케줄러가_켜진다() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class);
            CountingJob job = context.getBean(CountingJob.class);
            Thread.sleep(200);
            assertThat(job.runs.get()).isPositive();
        });
    }

    @Test
    void 배치는_전용_스케줄러_스레드에서_실행된다() {
        runner.withPropertyValues("app.scheduling.pool-size=2").run(context -> {
            assertThat(context).hasBean("taskScheduler");
            CountingJob job = context.getBean(CountingJob.class);
            Thread.sleep(200);
            assertThat(job.threadName.get()).startsWith("batch-");
        });
    }

    @Test
    void false로_설정하면_스케줄러가_켜지지_않아_배치가_실행되지_않는다() {
        runner.withPropertyValues("app.scheduling.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
            CountingJob job = context.getBean(CountingJob.class);
            Thread.sleep(200);
            assertThat(job.runs.get()).isZero();
        });
    }
}
