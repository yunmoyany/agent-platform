package com.agent.platform.common;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Safe recursive-descent arithmetic expression evaluator.
 * Replaces SpelExpressionParser to eliminate SpEL Remote Code Execution (RCE) via Prompt Injection.
 *
 * Supported grammar:
 *   expr   := term (('+' | '-') term)*
 *   term   := power (('*' | '/' | '%') power)*
 *   power  := unary ('^' power)?
 *   unary  := ('+' | '-') unary | primary
 *   primary := NUMBER | '(' expr ')'
 */
public final class SafeMathEvaluator {

    private static final int MAX_EXPRESSION_LENGTH = 256;
    private static final int MAX_DEPTH = 32;
    private static final MathContext MC = new MathContext(16, RoundingMode.HALF_UP);

    private final String input;
    private int pos = 0;

    private SafeMathEvaluator(String input) {
        this.input = input;
    }

    public static BigDecimal evaluate(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("表达式不能为空");
        }
        String trimmed = expression.trim();
        if (trimmed.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException("表达式长度超过限制(" + MAX_EXPRESSION_LENGTH + ")");
        }
        // Strict character whitelist: digits, decimal point, operators, parentheses, whitespace only
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || c == '.' || c == '+' || c == '-' || c == '*' || c == '/'
                    || c == '%' || c == '^' || c == '(' || c == ')' || Character.isWhitespace(c);
            if (!allowed) {
                throw new IllegalArgumentException("包含非法字符 '" + c + "'，仅支持四则运算、取模、幂运算与括号");
            }
        }
        SafeMathEvaluator parser = new SafeMathEvaluator(trimmed);
        BigDecimal result = parser.parseExpr(0);
        parser.skipWhitespace();
        if (parser.pos < parser.input.length()) {
            throw new IllegalArgumentException("无法解析的字符位置: " + parser.pos);
        }
        return result.stripTrailingZeros();
    }

    private BigDecimal parseExpr(int depth) {
        checkDepth(depth);
        BigDecimal left = parseTerm(depth + 1);
        while (true) {
            skipWhitespace();
            if (match('+')) {
                left = left.add(parseTerm(depth + 1), MC);
            } else if (match('-')) {
                left = left.subtract(parseTerm(depth + 1), MC);
            } else {
                break;
            }
        }
        return left;
    }

    private BigDecimal parseTerm(int depth) {
        checkDepth(depth);
        BigDecimal left = parsePower(depth + 1);
        while (true) {
            skipWhitespace();
            if (match('*')) {
                left = left.multiply(parsePower(depth + 1), MC);
            } else if (match('/')) {
                BigDecimal right = parsePower(depth + 1);
                if (right.compareTo(BigDecimal.ZERO) == 0) {
                    throw new IllegalArgumentException("除数不能为 0");
                }
                left = left.divide(right, MC);
            } else if (match('%')) {
                BigDecimal right = parsePower(depth + 1);
                if (right.compareTo(BigDecimal.ZERO) == 0) {
                    throw new IllegalArgumentException("取模除数不能为 0");
                }
                left = left.remainder(right, MC);
            } else {
                break;
            }
        }
        return left;
    }

    private BigDecimal parsePower(int depth) {
        checkDepth(depth);
        BigDecimal base = parseUnary(depth + 1);
        skipWhitespace();
        if (match('^')) {
            BigDecimal exp = parsePower(depth + 1);
            double d = Math.pow(base.doubleValue(), exp.doubleValue());
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("幂运算结果溢出或无效");
            }
            return BigDecimal.valueOf(d);
        }
        return base;
    }

    private BigDecimal parseUnary(int depth) {
        checkDepth(depth);
        skipWhitespace();
        if (match('+')) {
            return parseUnary(depth + 1);
        }
        if (match('-')) {
            return parseUnary(depth + 1).negate();
        }
        return parsePrimary(depth + 1);
    }

    private BigDecimal parsePrimary(int depth) {
        checkDepth(depth);
        skipWhitespace();
        if (match('(')) {
            BigDecimal val = parseExpr(depth + 1);
            skipWhitespace();
            if (!match(')')) {
                throw new IllegalArgumentException("括号不匹配，缺少 ')'");
            }
            return val;
        }
        return parseNumber();
    }

    private BigDecimal parseNumber() {
        skipWhitespace();
        int start = pos;
        boolean hasDot = false;
        while (pos < input.length()) {
            char c = input.charAt(pos);
            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' && !hasDot) {
                hasDot = true;
                pos++;
            } else {
                break;
            }
        }
        if (start == pos || (pos - start == 1 && hasDot)) {
            throw new IllegalArgumentException("位置 " + start + " 期望数字");
        }
        return new BigDecimal(input.substring(start, pos));
    }

    private void skipWhitespace() {
        while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
            pos++;
        }
    }

    private boolean match(char expected) {
        if (pos < input.length() && input.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }

    private void checkDepth(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("表达式嵌套层级过深");
        }
    }
}
