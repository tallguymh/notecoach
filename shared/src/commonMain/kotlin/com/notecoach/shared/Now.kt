package com.notecoach.shared

/**
 * Wall-clock epoch milliseconds, per platform. Deliberately expect/actual
 * (not a clock library): the frame timestamps produced by each platform's
 * microphone capture use these same platform clocks, and session times are
 * computed by subtraction — the two sides must agree exactly.
 */
expect fun nowEpochMs(): Long
