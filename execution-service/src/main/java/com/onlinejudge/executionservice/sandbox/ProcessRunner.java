package com.onlinejudge.executionservice.sandbox;

import com.onlinejudge.executionservice.model.RunOutcome;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/*
 * Runs a single compiled/interpreted program against one test case with a wall-clock
 * time limit, and captures stdout/stderr/exit code/elapsed time.
 *
 * I/O goes through FILES, not pipes: the test input is written to input.txt and
 * attached as the program's stdin; stdout/stderr are redirected to output.txt /
 * error.txt. A Linux pipe buffers only 64 KB, so with pipes a program with a large
 * input or output blocks on a full pipe (false TLE, or the judge hangs forever).
 * Files have no such limit, so instead the files are watched while the program
 * runs and it is killed with OUTPUT_LIMIT_EXCEEDED if they grow past the limit.
 *
 * The files live in the submission's work dir and are overwritten by each test
 * case, so after judging they hold the LAST test run (the failing one, if any).
 * WorkDirJanitor deletes the work dir a few minutes later.
 *
 * PRODUCTION NOTE (Phase 7): this ProcessBuilder approach shares the host kernel with
 * the judge itself - fine for a learning project, NOT safe for untrusted code in
 * production. Harden it by running each submission inside a locked-down Docker
 * container (--network=none, --memory, --cpus, --pids-limit, read-only rootfs,
 * non-root user) instead of a bare ProcessBuilder. The DockerSandboxRunner class
 * below sketches that swap - same interface, different implementation.
 */
@Component
public class ProcessRunner {

    static final String INPUT_FILE = "input.txt";
    static final String OUTPUT_FILE = "output.txt";
    static final String ERROR_FILE = "error.txt";

    /** How often the output files are checked against the limit while the program runs. */
    private static final long OUTPUT_CHECK_INTERVAL_MS = 20;
    /** stderr is only kept for diagnostics; only this much is read back. */
    private static final int MAX_STDERR_READ_BYTES = 64 * 1024;
    /** How long to wait for a killed process to actually exit (and release its files). */
    private static final long KILL_WAIT_MS = 2000;

    private final long outputLimitBytes;

    public ProcessRunner(@Value("${judge.output-limit-bytes:10485760}") long outputLimitBytes) {
        this.outputLimitBytes = outputLimitBytes;
    }

    public RunOutcome run(List<String> command, Path workDir, String input,
                           int timeLimitMs, int testCaseIndex) {
        long start = System.currentTimeMillis();
        try {
            Path inputFile = workDir.resolve(INPUT_FILE);
            Path outputFile = workDir.resolve(OUTPUT_FILE);
            Path errorFile = workDir.resolve(ERROR_FILE);
            Files.writeString(inputFile, input == null ? "" : input, StandardCharsets.UTF_8);

            ProcessBuilder pb = new ProcessBuilder(command)
                    .directory(workDir.toFile())
                    .redirectInput(inputFile.toFile())
                    .redirectOutput(outputFile.toFile())   // truncates the previous test's output
                    .redirectError(errorFile.toFile());

            start = System.currentTimeMillis();
            Process process = pb.start();

            // Wait for exit in small steps, checking the output files in between.
            long deadline = start + timeLimitMs;
            boolean finished = false;
            boolean outputLimitExceeded = false;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                finished = process.waitFor(Math.min(remaining, OUTPUT_CHECK_INTERVAL_MS), TimeUnit.MILLISECONDS);
                if (exceedsLimit(outputFile, errorFile)) {
                    outputLimitExceeded = true;
                    break;
                }
                if (finished) break;
            }
            long elapsed = System.currentTimeMillis() - start;

            if (!finished || outputLimitExceeded) {
                kill(process);
                return RunOutcome.builder()
                        .compiled(true)
                        .timedOut(!outputLimitExceeded)
                        .outputLimitExceeded(outputLimitExceeded)
                        .runtimeMs((int) elapsed)
                        .testCaseIndex(testCaseIndex)
                        .build();
            }

            String stdout = Files.readString(outputFile, StandardCharsets.UTF_8);
            String stderr = readHead(errorFile, MAX_STDERR_READ_BYTES);
            boolean crashed = process.exitValue() != 0;

            return RunOutcome.builder()
                    .compiled(true)
                    .timedOut(false)
                    .crashed(crashed)
                    .stdout(stdout)
                    .stderr(stderr)
                    .runtimeMs((int) elapsed)
                    .memoryKb(0) // best-effort only without cgroups/Docker stats - see Phase 7
                    .testCaseIndex(testCaseIndex)
                    .build();

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return RunOutcome.builder()
                    .compiled(true)
                    .crashed(true)
                    .stderr(e.getMessage())
                    .runtimeMs((int) (System.currentTimeMillis() - start))
                    .testCaseIndex(testCaseIndex)
                    .build();
        }
    }

    private boolean exceedsLimit(Path outputFile, Path errorFile) throws IOException {
        return Files.size(outputFile) > outputLimitBytes || Files.size(errorFile) > outputLimitBytes;
    }

    /** Kill and wait, so the program has really stopped writing (and on Windows, released the files). */
    private static void kill(Process process) throws InterruptedException {
        process.destroyForcibly();
        process.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS);
    }

    private static String readHead(Path file, int maxBytes) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(maxBytes), StandardCharsets.UTF_8);
        }
    }
}
