package impl;

import impl.IrFunction.*;
import java.math.BigInteger;
import java.util.*;

import static impl.IrFunction.Op.*;

/** Integer rules shared by local simplification and sparse constant propagation. */
final class Arithmetic {
    static boolean literal(String s) {
        return s.charAt(0) == '-' || Character.isDigit(s.charAt(0));
    }

    private static int pow(int base, int exponent) {
        if (exponent < 0) return 0;
        int result = 1;
        while (exponent != 0) {
            if ((exponent & 1) != 0) result *= base;
            base *= base;
            exponent >>= 1;
        }
        return result;
    }

    // Called before i64 lowering. A null result means no safe replacement.
    static String fold(Op op, List<String> args) {
        if (op == ZEXT && literal(args.get(0))) return args.get(0);
        if (args.size() != 2) return null;
        String a = args.get(0), b = args.get(1);
        if (literal(a) && literal(b)) {
            int x = Integer.parseInt(a), y = Integer.parseInt(b);
            if ((op == SDIV || op == SREM) && (y == 0 || (x == Integer.MIN_VALUE && y == -1))) {
                return null;
            }
            Integer result = switch (op) {
                case ADD -> x + y;
                case SUB -> x - y;
                case MUL -> x * y;
                case SDIV -> x / y;
                case SREM -> x % y;
                case POW -> pow(x, y);
                case EQ -> x == y ? 1 : 0;
                case NE -> x != y ? 1 : 0;
                case SLT -> x < y ? 1 : 0;
                case SLE -> x <= y ? 1 : 0;
                case SGT -> x > y ? 1 : 0;
                case SGE -> x >= y ? 1 : 0;
                default -> null;
            };
            return result == null ? null : result.toString();
        }
        if (a.equals(b)) {
            return switch (op) {
                case SUB, SLT, SGT, NE -> "0";
                case EQ, SLE, SGE -> "1";
                default -> null;
            };
        }
        // Both operands have already been evaluated. Calls and stores survive independently.
        return switch (op) {
            case ADD -> a.equals("0") ? b : b.equals("0") ? a : null;
            case SUB -> b.equals("0") ? a : null;
            case MUL -> a.equals("0") || b.equals("0") ? "0" :
                    a.equals("1") ? b : b.equals("1") ? a : null;
            case SDIV -> b.equals("1") ? a : null;
            case SREM -> b.equals("1") ? "0" : null;
            case POW -> b.equals("0") ? "1" : b.equals("1") ? a : b.startsWith("-") ? "0" : null;
            default -> null;
        };
    }

    static boolean simplify(IrFunction ir) {
        Map<String, String> aliases = new HashMap<>();
        Map<String, Inst> sums = new HashMap<>();
        for (Block block : ir.blocks) {
            for (Inst i : block.body) {
                if (i.op == CALL || i.op == STORE || i.op == GEP) continue;
                i.args.replaceAll(v -> IrFunction.resolve(aliases, v));
                String value = fold(i.op, i.args);
                if (value == null && (i.op == ADD || i.op == SUB)) {
                    // Addition and subtraction wrap modulo 2^32, so cancellation is exact.
                    String a = i.args.get(0), b = i.args.get(1);
                    Inst left = sums.get(a);
                    if (i.op == SUB && left != null && left.op == ADD) {
                        if (left.args.get(0).equals(b)) value = left.args.get(1);
                        if (left.args.get(1).equals(b)) value = left.args.get(0);
                    } else if (i.op == ADD) {
                        Inst right = sums.get(b);
                        if (left != null && left.op == SUB && left.args.get(1).equals(b)) value = left.args.get(0);
                        if (right != null && right.op == SUB && right.args.get(1).equals(a)) value = right.args.get(0);
                    }
                    if (value == null) sums.put(i.result, i);
                }
                if (value != null) aliases.put(i.result, value);
            }
        }
        return ir.substitute(aliases);
    }

    private final IrFunction ir;
    private final List<Inst> output = new ArrayList<>();
    private int rowProducts;

    private Arithmetic(IrFunction ir) {
        this.ir = ir;
    }

    static void lower(IrFunction ir) {
        Arithmetic lowering = new Arithmetic(ir);
        Map<String, String> aliases = new HashMap<>();
        for (Block block : ir.blocks) {
            lowering.output.clear();
            lowering.rowProducts = 0;
            for (Inst i : block.body) {
                if (i.row != null && lowering.lowerRow(i)) continue;
                String value = lowering.reduce(i);
                if (value == null) lowering.output.add(i);
                else aliases.put(i.result, value);
            }
            block.body.clear();
            block.body.addAll(lowering.output);
        }
        ir.substitute(aliases);
    }

    // Factor a row width into 2^s * (2^k +/- 1). GEP supplies the 2^s
    // scaling through its element type. Sign-extend before scaling just as
    // the original GEP does, so large offsets do not wrap at 32 bits.
    private boolean lowerRow(Inst i) {
        if (i.row.element() != IrType.Int.INT || literal(i.args.get(1))) return false;
        BigInteger length = new BigInteger(i.row.length());
        // Keep the original GEP if the row size in bytes would overflow a signed i64.
        if (length.shiftLeft(2).bitLength() >= Long.SIZE || length.bitCount() <= 1) return false;
        long width = length.longValue();
        // Balance multiplies and shifts. Expanding every product adds too many
        // instructions at -O0, especially for isolated array accesses.
        rowProducts++;
        if (rowProducts % 2 != 0) return false;
        long scale = Long.lowestOneBit(width);
        long odd = width / scale;
        boolean add = Long.bitCount(odd - 1) == 1;
        long power = add ? odd - 1 : odd + 1;
        if (Long.bitCount(power) != 1) return false;
        String index = emit(SEXT, "i32", i.args.get(1));
        String shifted = emit(SHL, "i64", index, Integer.toString(Long.numberOfTrailingZeros(power)));
        String units = emit(add ? ADD : SUB, "i64", shifted, index);
        String chunk = new IrType.Array(Long.toString(scale), i.row.element()).llvm();
        output.add(new Inst(i.result, OFFSET, chunk, i.args.get(0), units));
        return true;
    }

    private String emit(Op op, String type, String... args) {
        String result = ir.temp();
        output.add(new Inst(result, op, type, args));
        return result;
    }

    private String binary(Op op, String a, int b) {
        return emit(op, "i32", a, Integer.toString(b));
    }

    private String reduce(Inst i) {
        if (i.op != MUL && i.op != SDIV && i.op != SREM && i.op != POW) return null;
        String x = i.args.get(0), y = i.args.get(1);
        if (i.op == MUL && literal(x)) {
            x = y;
            y = i.args.get(0);
        }
        if (!literal(y)) return null;
        int c = Integer.parseInt(y);
        if (i.op == POW) {
            if (c < 2 || c > 8) return null;
            String result = null;
            for (int n = c; n > 0; n >>= 1) {
                if ((n & 1) != 0) result = result == null ? x : emit(MUL, "i32", result, x);
                if (n > 1) x = emit(MUL, "i32", x, x);
            }
            return result;
        }
        if (i.op == MUL) {
            if (c == -1) return emit(SUB, "i32", "0", x);
            return c > 1 && Integer.bitCount(c) == 1 ? binary(SHL, x, Integer.numberOfTrailingZeros(c)) : null;
        }
        int d = Math.abs(c);
        if (d <= 1) return null; // Also excludes MIN_VALUE and the MIN_VALUE / -1 overflow.
        int log = 31 - Integer.numberOfLeadingZeros(d);
        String q;
        if (Integer.bitCount(d) == 1) {
            // Bias negative dividends before arithmetic shift to round toward zero.
            String bias = binary(LSHR, binary(ASHR, x, 31), 32 - log);
            String biased = emit(ADD, "i32", x, bias);
            if (i.op == SREM) return emit(SUB, "i32", x, binary(AND, biased, -d));
            q = binary(ASHR, biased, log);
        } else {
            // ceil(2^k/d) fits 32 unsigned bits. For |x| <= 2^31 the error
            // is strictly less than 1/d. Floor the product, then correct negative x
            // (including exact multiples, since d is not a power of two).
            // Choose the smallest k such that 2^31 * (d - 2^k % d) < 2^k.
            // k <= 32 + log. Small multipliers can be encoded as signed immediates.
            int k = 32;
            while (d - (1L << k) % d >= (1L << (k - 31))) k++;
            long multiplier = ((1L << k) + d - 1) / d;
            String wide = emit(SEXT, "i32", x);
            String product = emit(MUL, "i64", wide, Long.toString(multiplier));
            String high = emit(ASHR, "i64", product, Integer.toString(k));
            q = emit(ADD, "i32", emit(TRUNC, "i64", high), binary(LSHR, x, 31));
            if (i.op == SREM) return emit(SUB, "i32", x, binary(MUL, q, d));
        }
        return c < 0 ? emit(SUB, "i32", "0", q) : q;
    }
}
