package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class TrafficProfileSchedulerTest {

    @Test
    void normalProducesSteadyRate() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.NORMAL, 6, 500, 100, 5000, 1L);
        assertThat(scheduler.delaysMs()).containsExactly(0, 500, 500, 500, 500, 500);
    }

    @Test
    void suddenSpikeStartsNormalThenAbruptlyIncreasesRate() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.SUDDEN_SPIKE, 9, 400, 100, 5000, 1L);
        List<Integer> delays = scheduler.delaysMs();
        assertThat(delays.get(0)).isEqualTo(0);
        assertThat(delays.subList(1, 3)).containsOnly(400); // initial normal period (first third)
        assertThat(delays.subList(3, 9)).containsOnly(100); // abrupt increase (quarter interval, clamped to min)
        assertThat(delays.get(3)).isLessThan(delays.get(2));
    }

    @Test
    void burstProducesRepeatedShortBurstsWithQuieterIntervals() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.BURST, 12, 600, 100, 5000, 1L);
        List<Integer> delays = scheduler.delaysMs();
        assertThat(delays.get(0)).isEqualTo(0);
        // cycle size 6 (max(6,12/4)), burstSize 2 => fast,fast,slow,slow,slow,slow repeating
        assertThat(delays.get(1)).isEqualTo(120); // burst
        assertThat(delays.get(2)).isEqualTo(600); // quiet
        assertThat(delays.get(5)).isEqualTo(600); // quiet
        assertThat(delays.get(6)).isEqualTo(120); // next burst start
        assertThat(delays.get(7)).isEqualTo(120); // burst continues
        assertThat(delays.get(8)).isEqualTo(600); // quiet
    }

    @Test
    void erraticIsRandomizedButBoundedAndReproducibleWithSameSeed() {
        TrafficProfileScheduler a = new TrafficProfileScheduler(TrafficPattern.ERRATIC, 20, 400, 100, 2000, 12345L);
        TrafficProfileScheduler b = new TrafficProfileScheduler(TrafficPattern.ERRATIC, 20, 400, 100, 2000, 12345L);
        TrafficProfileScheduler c = new TrafficProfileScheduler(TrafficPattern.ERRATIC, 20, 400, 100, 2000, 999L);

        assertThat(a.delaysMs()).isEqualTo(b.delaysMs());
        assertThat(a.delaysMs()).isNotEqualTo(c.delaysMs());
        assertThat(a.delaysMs().get(0)).isEqualTo(0);
        assertThat(a.delaysMs()).allMatch(d -> d >= 0 && d <= 2000);
        // bounded around base interval: min=max(100,80)=100, max=min(2000,800)=800
        assertThat(a.delaysMs().subList(1, 20)).allMatch(d -> d >= 100 && d <= 800);
        assertThat(a.delaysMs().stream().distinct().count()).isGreaterThan(5); // randomized, not constant
    }

    @Test
    void abnormalProducesSustainedElevatedRate() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.ABNORMAL, 8, 600, 100, 5000, 7L);
        assertThat(scheduler.delaysMs()).containsExactly(0, 200, 200, 200, 200, 200, 200, 200);
    }

    @Test
    void recoveryGraduallyReducesFromElevatedTowardNormal() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.RECOVERY, 6, 600, 100, 5000, 7L);
        List<Integer> delays = scheduler.delaysMs();
        assertThat(delays.get(0)).isEqualTo(0);
        assertThat(delays.get(1)).isLessThan(delays.get(5));
        // monotonic non-decreasing after first
        for (int i = 2; i < delays.size(); i++) {
            assertThat(delays.get(i)).isGreaterThanOrEqualTo(delays.get(i - 1));
        }
        assertThat(delays.get(1)).isEqualTo(280); // elevated start (moving from fast toward normal)
        assertThat(delays.get(5)).isEqualTo(600); // back toward normal
        assertThat(delays.get(2)).isEqualTo(360); // gradual step
    }

    @Test
    void allProfilesRespectSafetyBounds() {
        for (TrafficPattern pattern : List.of(TrafficPattern.NORMAL, TrafficPattern.SUDDEN_SPIKE,
                TrafficPattern.BURST, TrafficPattern.ERRATIC, TrafficPattern.ABNORMAL, TrafficPattern.RECOVERY)) {
            TrafficProfileScheduler scheduler = new TrafficProfileScheduler(pattern, 50, 500, 100, 2000, 42L);
            List<Integer> delays = scheduler.delaysMs();
            assertThat(delays).hasSize(50);
            assertThat(delays.get(0)).isEqualTo(0);
            assertThat(delays).allMatch(d -> d >= 0 && d <= 2000);
            assertThat(delays.subList(1, delays.size())).allMatch(d -> d >= 0);
        }
    }

    @Test
    void unknownLegacyPatternsRemainBounded() {
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(TrafficPattern.GRADUAL_INCREASE, 5, 300, 100, 1000, 1L);
        assertThat(scheduler.delaysMs()).containsExactly(0, 300, 300, 300, 300);
    }
}
