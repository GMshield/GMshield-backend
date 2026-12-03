package io.github.gmshield.limits.service;

import io.github.gmshield.jobs.service.CallUsage;
import io.github.gmshield.limits.data.PriceRow;

/** What a model call costs (Story 9.2), in whole nano-dollars. */
final class ModelCost {

    private ModelCost() {
    }

    /**
     * The call's cost. Its input already includes the cache reads and writes, which have rates of their own, and its
     * output includes the reasoning. Throws {@link ArithmeticException} on counts too large to price: a wrapped sum would
     * be a wrong price.
     */
    static long of(CallUsage call, PriceRow price) {
        long cached = Math.addExact(call.cacheRead(), call.cacheWrite());
        long uncached = Math.max(0, call.input() - cached);
        long input = Math.multiplyExact(uncached, price.input());
        long cacheRead = Math.multiplyExact(call.cacheRead(), price.cacheRead());
        long cacheWrite = Math.multiplyExact(call.cacheWrite(), price.cacheWrite());
        long output = Math.multiplyExact(call.output(), price.output());
        return Math.addExact(Math.addExact(input, cacheRead), Math.addExact(cacheWrite, output));
    }
}
