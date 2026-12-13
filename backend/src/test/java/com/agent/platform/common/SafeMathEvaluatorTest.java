package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class SafeMathEvaluatorTest {

    @Test
    void shouldEvaluateStandardArithmeticExpressions() {
        assertEquals(0, new BigDecimal("20").compareTo(SafeMathEvaluator.evaluate("(3.5*8+12)/2")));
        assertEquals(0, new BigDecimal("14").compareTo(SafeMathEvaluator.evaluate("2 + 3 * 4")));
        assertEquals(0, new BigDecimal("-5").compareTo(SafeMathEvaluator.evaluate("-2 - 3")));
        assertEquals(0, new BigDecimal("8").compareTo(SafeMathEvaluator.evaluate("2^3")));
        assertEquals(0, new BigDecimal("1").compareTo(SafeMathEvaluator.evaluate("10 % 3")));
    }

    @Test
    void shouldRejectSpelAndCodeInjectionPayloads() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeMathEvaluator.evaluate("T(java.lang.Runtime).getRuntime().exec('id')"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeMathEvaluator.evaluate("new java.lang.ProcessBuilder('ls').start()"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeMathEvaluator.evaluate("1+1; System.exit(0)"));
    }

    @Test
    void shouldRejectDivisionByZeroAndUnbalancedParentheses() {
        assertThrows(IllegalArgumentException.class, () -> SafeMathEvaluator.evaluate("10 / (5 - 5)"));
        assertThrows(IllegalArgumentException.class, () -> SafeMathEvaluator.evaluate("(1 + 2"));
        assertThrows(IllegalArgumentException.class, () -> SafeMathEvaluator.evaluate(""));
    }
}
