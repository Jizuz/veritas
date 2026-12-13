package com.veritas.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.veritas.scrape.ScrapeScheduler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 优雅停机协调器（任务 19 红阶段）：
 * 序列顺序 / 步骤异常隔离 / 超时越步不无限阻塞 / stop 幂等 / SmartLifecycle 契约。
 */
class GracefulShutdownCoordinatorTest {

    private final List<String> order = Collections.synchronizedList(new ArrayList<>());

    private ScrapeScheduler scheduler() {
        ScrapeScheduler scheduler = mock(ScrapeScheduler.class);
        doAnswer(invocation -> {
            order.add("scheduler-stopped");
            return null;
        }).when(scheduler).stop();
        return scheduler;
    }

    private ShutdownStep step(String name) {
        return new ShutdownStep(name, () -> order.add(name), Duration.ofSeconds(1));
    }

    @Test
    @DisplayName("stop 先停抓取调度再依序执行停机步骤")
    void stopsSchedulerFirstThenRunsStepsInOrder() {
        GracefulShutdownCoordinator coordinator = new GracefulShutdownCoordinator(
                scheduler(), List.of(step("s1"), step("s2"), step("s3")));

        coordinator.start();
        coordinator.stop();

        assertThat(order).containsExactly("scheduler-stopped", "s1", "s2", "s3");
    }

    @Test
    @DisplayName("步骤抛异常不阻断后续步骤且 stop 不外抛")
    void stepFailureDoesNotBlockRemainingSteps() {
        ShutdownStep failing = new ShutdownStep("failing", () -> {
            order.add("failing");
            throw new IllegalStateException("boom");
        }, Duration.ofSeconds(1));
        GracefulShutdownCoordinator coordinator = new GracefulShutdownCoordinator(
                scheduler(), List.of(step("s1"), failing, step("s3")));

        coordinator.start();
        assertThatCode(coordinator::stop).doesNotThrowAnyException();

        assertThat(order).containsExactly("scheduler-stopped", "s1", "failing", "s3");
    }

    @Test
    @DisplayName("步骤超预算时越步继续，stop 不无限阻塞")
    void stepExceedingTimeoutIsSkippedWithoutBlockingForever() {
        ShutdownStep slow = new ShutdownStep("slow", () -> {
            order.add("slow-started");
            sleepQuiet(Duration.ofSeconds(4));
            order.add("slow-done");
        }, Duration.ofMillis(150));
        GracefulShutdownCoordinator coordinator = new GracefulShutdownCoordinator(
                scheduler(), List.of(slow, step("after")));
        long start = System.nanoTime();

        coordinator.start();
        coordinator.stop();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(elapsed).isLessThan(Duration.ofSeconds(3));
        assertThat(order).contains("after");
    }

    @Test
    @DisplayName("stop 幂等：重复调用不重复执行停机序列")
    void stopIsIdempotent() {
        GracefulShutdownCoordinator coordinator = new GracefulShutdownCoordinator(
                scheduler(), List.of(step("s1"), step("s2")));

        coordinator.start();
        coordinator.stop();
        coordinator.stop();

        assertThat(order).containsExactly("scheduler-stopped", "s1", "s2");
    }

    @Test
    @DisplayName("SmartLifecycle 契约：start 后 running、stop 后停、phase 最高自动启动")
    void smartLifecycleContract() {
        GracefulShutdownCoordinator coordinator = new GracefulShutdownCoordinator(
                scheduler(), List.of(step("s1")));

        assertThat(coordinator.isAutoStartup()).isTrue();
        assertThat(coordinator.getPhase()).isEqualTo(Integer.MAX_VALUE);
        assertThat(coordinator.isRunning()).isFalse();

        coordinator.start();
        assertThat(coordinator.isRunning()).isTrue();

        coordinator.stop();
        assertThat(coordinator.isRunning()).isFalse();
    }

    private static void sleepQuiet(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}