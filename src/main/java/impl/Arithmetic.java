package impl;

import java.util.function.Function;

// Emit straight-line arithmetic on already-evaluated operands. Rewrites here
// never suppress evaluation of a call, an assignment, or either operand.
final class Arithmetic {
    private final Function<String, String> instruction;

    Arithmetic(Function<String, String> instruction) {
        this.instruction = instruction;
    }

    private String op(String text) { return instruction.apply(text); }

    static Integer literal(String s) {
        if (s.startsWith("%")) return null;
        try {
            return (int) Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    String binary(String code, String a, String b) {
        Integer x = literal(a), y = literal(b);
        if (x != null && y != null) {
            if (y == 0 && (code.equals("sdiv") || code.equals("srem")))
                return op(code + " i32 " + a + ", " + b);
            return Integer.toString(switch (code) {
                case "add" -> x + y;
                case "sub" -> x - y;
                case "mul" -> x * y;
                case "sdiv" -> x / y;
                case "srem" -> x % y;
                default -> throw new IllegalArgumentException(code);
            });
        }
        if (code.equals("add") || code.equals("mul")) {
            if (x != null || (y == null && a.compareTo(b) > 0)) {
                String tmp = a; a = b; b = tmp;
                y = x;
            }
        }
        if (code.equals("sub") && a.equals(b)) return "0";
        if (y != null) {
            if ((code.equals("add") || code.equals("sub")) && y == 0) return a;
            if (code.equals("mul")) {
                if (y == 0) return "0";
                if (y == 1) return a;
                if (Integer.bitCount(y) == 1)
                    return op("shl i32 " + a + ", " + Integer.numberOfTrailingZeros(y));
            }
            if ((code.equals("sdiv") || code.equals("srem")) && y != 0) {
                long d = Math.abs((long) y);
                if (d == 1 && code.equals("srem")) return "0";
                if (code.equals("srem") && Long.bitCount(d) == 1) {
                    // Truncate toward zero by biasing negatives, then clear
                    // the low bits to obtain q*d without two opposite shifts.
                    String sign = op("ashr i32 " + a + ", 31");
                    String bias = op("and i32 " + sign + ", " + (d - 1));
                    String adjusted = op("add i32 " + a + ", " + bias);
                    String multiple = op("and i32 " + adjusted + ", " + (-d));
                    return binary("sub", a, multiple);
                }
                String q = quotient(a, d);
                if (code.equals("sdiv")) return y > 0 ? q : binary("sub", "0", q);
                return binary("sub", a, binary("mul", q, Long.toString(d)));
            }
        }
        return op(code + " i32 " + a + ", " + b);
    }

    // SPL signed division truncates toward zero. For d = 2^k, bias
    // negative dividends by d-1 before the arithmetic shift.
    private String quotient(String a, long d) {
        if (d == 1) return a;
        int k = 63 - Long.numberOfLeadingZeros(d);
        if (d == (1L << k)) {
            String sign = op("ashr i32 " + a + ", 31");
            String bias = op("and i32 " + sign + ", " + (d - 1));
            String adjusted = op("add i32 " + a + ", " + bias);
            return op("ashr i32 " + adjusted + ", " + k);
        }
        String floor = positiveQuotient(a,d);
        String sign = op("lshr i32 " + a + ", 31");
        return op("add i32 " + floor + ", " + sign);
    }

    // Floor for non-powers of two. The signed caller corrects negatives.
    String positiveQuotient(String a, long d) {
        int k = 63 - Long.numberOfLeadingZeros(d);
        // M = ceil(2^(32+k)/d). For |a| <= 2^31, the excess is
        // strictly below 1/d, so no positive quotient crosses an integer.
        // Negative products round down one too far (even exact multiples).
        // M < 2^32 so the signed product fits in 64 bits.
        int shift = 32 + k;
        long multiplier = ((1L << shift) + d - 1) / d;
        // Cancel common powers of two without changing the rounded quotient.
        // Smaller multipliers can be encoded as signed immediate operands.
        int common = Long.numberOfTrailingZeros(multiplier);
        multiplier >>= common;
        shift -= common;
        String wide = op("sext i32 " + a + " to i64");
        String product = op("mul i64 " + wide + ", " + multiplier);
        String high = op("ashr i64 " + product + ", " + shift);
        return op("trunc i64 " + high + " to i32");
    }
}
