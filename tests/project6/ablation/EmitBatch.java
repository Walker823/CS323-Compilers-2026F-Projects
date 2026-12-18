import java.io.PrintStream;
import java.nio.file.Path;

/** Amortize JVM startup while using the official --emit-ir entry point for every case. */
public class EmitBatch {
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        for (int i = 1; i < args.length; ++i) {
            Path source = Path.of(args[i]);
            String name = source.getFileName().toString().replaceFirst("\\.spl$", ".ll");
            try (PrintStream out = new PrintStream(directory.resolve(name).toFile())) {
                System.setOut(out);
                Main.main(new String[]{"--emit-ir", source.toString()});
                if (out.checkError()) throw new java.io.IOException(name);
            }
        }
    }
}
