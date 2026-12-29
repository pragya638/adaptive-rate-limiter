package com.example.ratelimiter.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveProperties;

class EwmaCalculatorTest {

    @Test
    void firstSampleInitializes() {
        EwmaCalculator ewma = new EwmaCalculator(0.3);
        ewma.update(10.0);
        assertEquals(10.0, ewma.getSmoothed(), 1e-9);
    }

    @Test
    void knownSequence() {
        EwmaCalculator ewma = new EwmaCalculator(0.5);
        ewma.update(10.0);
        ewma.update(20.0);
        assertEquals(15.0, ewma.getSmoothed(), 1e-9);
    }

    @Test
    void zeroRequestIntervalsTreatedAsZero() {
        EwmaCalculator ewma = new EwmaCalculator(0.3);
        ewma.update(5.0);
        ewma.update(0.0);
        assertEquals(3.5, ewma.getSmoothed(), 1e-9);
    }

    @Test
    void alphaValidation() {
        assertThrows(IllegalArgumentException.class, () -> new EwmaCalculator(0.0));
        assertThrows(IllegalArgumentException.class, () -> new EwmaCalculator(1.5));
    }

    @Test
    void alphaBoundaryValidation() {
        assertThrows(IllegalArgumentException.class, () -> new EwmaCalculator(-0.1));
        assertThrows(IllegalArgumentException.class, () -> new EwmaCalculator(0.0));
        assertThrows(IllegalArgumentException.class, () -> new EwmaCalculator(2.0));
        EwmaCalculator ewma = new EwmaCalculator(1.0);
        ewma.update(5.0);
        ewma.update(7.0);
        assertEquals(7.0, ewma.getSmoothed(), 1e-9);
    }

    @Test
    void phase3KnownRateSequenceMatchesHandCalculation() {
        double alpha = 0.3;
        assertEquals(alpha, new MonitoringProperties().getEwmaAlpha(), 1e-12);
        assertEquals(alpha, new GatewayAdaptiveProperties().getEwmaAlpha(), 1e-12);

        double[] rates = {1.0, 1.0, 1.0, 4.0, 4.0, 4.0, 40.0, 1.0, 1.0};
        double[] hand = new double[rates.length];
        hand[0] = rates[0];
        hand[1] = alpha * rates[1] + (1.0 - alpha) * hand[0];
        hand[2] = alpha * rates[2] + (1.0 - alpha) * hand[1];
        hand[3] = alpha * rates[3] + (1.0 - alpha) * hand[2];
        hand[4] = alpha * rates[4] + (1.0 - alpha) * hand[3];
        hand[5] = alpha * rates[5] + (1.0 - alpha) * hand[4];
        hand[6] = alpha * rates[6] + (1.0 - alpha) * hand[5];
        hand[7] = alpha * rates[7] + (1.0 - alpha) * hand[6];
        hand[8] = alpha * rates[8] + (1.0 - alpha) * hand[7];

        EwmaCalculator ewma = new EwmaCalculator(alpha);
        assertEquals(alpha, ewma.getAlpha(), 1e-12);
        System.out.printf("ALPHA=%.1f FORMULA=s_new=%.1f*x+%.1f*s_prev%n",
                alpha, alpha, (1.0 - alpha));
        for (int i = 0; i < rates.length; i++) {
            ewma.update(rates[i]);
            assertEquals(hand[i], ewma.getSmoothed(), 1e-9);
            System.out.printf("STEP=%d RATE=%.1f EWMA=%.9f HAND=%.9f%n",
                    i + 1, rates[i], ewma.getSmoothed(), hand[i]);
        }
    }
}