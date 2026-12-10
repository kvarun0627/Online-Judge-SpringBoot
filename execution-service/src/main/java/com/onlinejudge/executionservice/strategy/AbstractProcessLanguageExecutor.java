package com.onlinejudge.executionservice.strategy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

// Template Method pattern: shared "compile via external process" flow;
// subclasses supply the specific compile command (or none, for interpreted languages).
public abstract class AbstractProcessLanguageExecutor implements LanguageExecutor {

    protected static final int COMPILE_TIMEOUT_SECONDS = 10;
    /** Compiler messages shown to the user are cut off after this many bytes. */
    protected static final int MAX_COMPILE_OUTPUT_BYTES = 64 * 1024;
    protected static final String COMPILE_OUTPUT_FILE = "compile-output.txt";

    protected CompilationOutcome runCompileCommand(List<String> command, Path workDir)
            throws IOException, InterruptedException {
        if (command.isEmpty()) {
            return CompilationOutcome.ok(); // interpreted language, nothing to compile
        }
        // Compiler output goes to a file, not a pipe: long error output (e.g. C++
        // template errors) would fill a 64 KB pipe and stall the compiler.
        Path outputFile = workDir.resolve(COMPILE_OUTPUT_FILE);
        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile());
        Process process = pb.start();
        boolean finished = process.waitFor(COMPILE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            return CompilationOutcome.failed("Compilation timed out");
        }
        if (process.exitValue() != 0) {
            return CompilationOutcome.failed(readHead(outputFile));
        }
        return CompilationOutcome.ok();
    }

    private static String readHead(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(MAX_COMPILE_OUTPUT_BYTES), StandardCharsets.UTF_8);
        }
    }
}
