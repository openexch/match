// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.orderbook.MatchingEngine;

/**
 * The memory of a market nobody has listed yet: its empty book, as a listing would build it.
 *
 * @param builtAtMs when it was complete, in milliseconds of JVM uptime
 */
public record PreparedMarket(MatchingEngine book, long builtAtMs) {
}
