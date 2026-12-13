package com.veritas.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.veritas.scrape.ScrapeScheduler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * 优雅停机生命周期集成（任务 19 红阶段）：
 * SmartLifecycle 接线验证——context close（DefaultLifecycleProcessor stop phase 高→低）
 * 驱动完整停机序列；慢步骤超预算时 close 在预算内返回（配合
 * spring.lifecycle.timeout-per-shutdown-phase 不无限阻塞进程退出）。
 */
class GracefulShutdownLifecycleTest {

    private final List<String> order = Collections.synchronizedList(new ArrayList<>());

    @Test
    @DisplayName("context close 驱动停机序列：先停调度再依序执行步骤")
    void contextCloseStopsSchedulerThenRunsStepsInOrder() {
        ScrapeScheduler scheduler = mock(ScrapeScheduler.class);
        doAnswer(invocation -> {
            order.add("scheduler-stopped");
            return null;
        }).when(scheduler).stop();

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(ScrapeScheduler.class, () -> scheduler);
            ctx.registerBean(GracefulShutdownCoordinator.class, () -> new GracefulShutdownCoordinator(
                    scheduler, List.of(
                            new ShutdownStep("s1", () -> order.add("s1"), Duration.ofSeconds(1)),
                            new ShutdownStep("s2", () -> order.add("s2"), Duration.ofSeconds(1)))));
            ctx.refresh();
            assertThat(order).isEmpty();

            ctx.close();
        }

        assertThat(order).containsExactly("scheduler-stopped", "s1", "s2");
    }

    @Test
    @DisplayName("慢步骤超预算时 context close 在预算内返回且后续步骤仍执行")
    void contextCloseReturnsQuicklyWhenStepExceedsBudget() {
        ShutdownStep slow = new ShutdownStep("slow", () -> {
            order.add("slow-started");
            sleepQuiet(Duration.ofSeconds(4));
            order.add("slow-done");
        }, Duration.ofMillis(150));
        ScrapeScheduler scheduler = mock(ScrapeScheduler.class);
        long start = System.nanoTime();

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(ScrapeScheduler.class, () -> scheduler);
            ctx.registerBean(GracefulShutdownCoordinator.class, () -> new GracefulShutdownCoordinator(
                    scheduler, List.of(slow,
                            new ShutdownStep("after", () -> order.add("after"),
                                    Duration.ofSeconds(1)))));
            ctx.refresh();

            ctx.close();
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(elapsed).isLessThan(Duration.ofSeconds(3));
        assertThat(order).contains("slow-started", "after");
    }

    private static void sleepQuiet(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}