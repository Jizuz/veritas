package com.veritas.scrape;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.veritas.config.VeritasProperties;
import com.veritas.discovery.MetricTarget;
import com.veritas.discovery.NoopAppInstanceDiscoverer;
import com.veritas.discovery.ShardSelector;
import com.veritas.discovery.TargetRegistry;
import com.veritas.discovery.VeritasClusterView;
import com.veritas.mq.MetricProducer;
import com.veritas.scrape.parser.ParseResult;
import com.veritas.scrape.parser.ParsedSample;
import com.veritas.scrape.parser.SampleKind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 双分片调度集成测试（tasks.md 任务12：双实例调度无重复抓取）：
 * 同一静态目标清单，两个 veritas 实例各自 TargetRegistry + ScrapeScheduler 独立 runOnce
 * ——抓取入参并集=全集、交集=空；扩容到三实例后重新分片仍不重复不遗漏。
 */
class ShardedScrapeDispatchTest {

    private static final int TARGET_COUNT = 10;

    private final VeritasProperties properties = new VeritasProperties();
    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final Scraper scraper = mock(Scraper.class);
    private final TargetHealth health = mock(TargetHealth.class);
    private final MetricProducer producer = mock(MetricProducer.class);

    @BeforeEach
    void setUp() {
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < TARGET_COUNT; i++) {
            targets.add("app" + i + "@127.0.0." + (i + 1) + ":90" + (90 + i));
        }
        properties.getScrape().setTargets(targets);
        properties.getScrape().setInterval(Duration.ofSeconds(30));
        lenient().when(health.shouldScrape(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        when(scraper.scrapeAll(anyList())).thenAnswer(inv -> {
            List<ScrapeOutcome> outcomes = new ArrayList<>();
            List<MetricTarget> requested = inv.getArgument(0);
            for (MetricTarget t : requested) {
                ParsedSample sample = new ParsedSample(t.app(), t.host() + ":" + t.port(), 1L,
                        t.app() + "_gauge", Map.of(), 1.0, SampleKind.GAUGE, "h");
                outcomes.add(new ScrapeOutcome(t, 1L, ScrapeOutcome.Status.SUCCESS,
                        new ParseResult(List.of(sample), 0, 0), null, Duration.ofMillis(1)));
            }
            return outcomes;
        });
    }

    @Test
    @DisplayName("双实例：两轮调度抓取目标并集=全集、交集=空；投递样本数=目标数（无重复）")
    void twoInstancesShardTargetsNoOverlap() {
        ScrapeScheduler instanceA = schedulerFor("inst-a", List.of("inst-a", "inst-b"));
        ScrapeScheduler instanceB = schedulerFor("inst-b", List.of("inst-a", "inst-b"));

        instanceA.runOnceSafely();
        instanceB.runOnceSafely();

        List<List<MetricTarget>> rounds = capturedScrapeInputs(2);
        Set<String> union = keys(rounds.get(0));
        union.addAll(keys(rounds.get(1)));
        Set<String> overlap = keys(rounds.get(0));
        overlap.retainAll(keys(rounds.get(1)));

        assertThat(union).hasSize(TARGET_COUNT);
        assertThat(overlap).isEmpty();
        org.mockito.Mockito.verify(producer, org.mockito.Mockito.times(TARGET_COUNT))
                .send(org.mockito.ArgumentMatchers.any(ParsedSample.class));
    }

    @Test
    @DisplayName("扩容三实例：重新分片后三轮调度仍并集=全集、无两两重叠")
    void scaleToThreeReassignsAll() {
        List<String> members = List.of("inst-a", "inst-b", "inst-c");
        for (String self : members) {
            schedulerFor(self, members).runOnceSafely();
        }

        List<List<MetricTarget>> rounds = capturedScrapeInputs(3);
        Set<String> union = new HashSet<>();
        for (List<MetricTarget> round : rounds) {
            union.addAll(keys(round));
        }
        assertThat(union).hasSize(TARGET_COUNT);
        for (int i = 0; i < rounds.size(); i++) {
            for (int j = i + 1; j < rounds.size(); j++) {
                Set<String> overlap = keys(rounds.get(i));
                overlap.retainAll(keys(rounds.get(j)));
                assertThat(overlap).as("实例 %s 与 %s 重复抓取", i, j).isEmpty();
            }
        }
    }

    private ScrapeScheduler schedulerFor(String selfKey, List<String> members) {
        TargetRegistry targetRegistry = new TargetRegistry(new NoopAppInstanceDiscoverer(),
                properties, new ShardSelector(), fixedView(members, selfKey));
        return new ScrapeScheduler(targetRegistry, scraper, health, provider(producer),
                properties, registry);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MetricProducer> provider(MetricProducer producer) {
        ObjectProvider<MetricProducer> provider = mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(producer);
        return provider;
    }

    private static VeritasClusterView fixedView(List<String> members, String self) {
        return new VeritasClusterView() {
            @Override
            public String selfKey() {
                return self;
            }

            @Override
            public List<String> veritasInstanceKeys() {
                return members;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private List<List<MetricTarget>> capturedScrapeInputs(int rounds) {
        ArgumentCaptor<List<MetricTarget>> captor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(scraper, atLeastOnce()).scrapeAll(captor.capture());
        List<List<MetricTarget>> captured = captor.getAllValues();
        assertThat(captured).hasSize(rounds);
        return captured;
    }

    private static Set<String> keys(List<MetricTarget> targets) {
        Set<String> keys = new HashSet<>();
        for (MetricTarget t : targets) {
            keys.add(t.instanceKey());
        }
        return keys;
    }
}
