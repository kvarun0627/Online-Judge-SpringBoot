package com.onlinejudge.executionservice.sandbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Owns the per-submission work directories (source, binary, input.txt, output.txt,
 * error.txt, compile-output.txt).
 *
 * They are NOT deleted right after judging: they are kept for {@code judge.work-dir-retention}
 * (default 10 minutes) so the last run can be inspected, then a scheduled sweep deletes them.
 * Because the sweep looks at the disk rather than an in-memory list, directories left behind
 * by a crash or restart are cleaned up too.
 */
@Slf4j
@Component
public class WorkDirJanitor {

    private final Path baseDir;
    private final Duration retention;

    public WorkDirJanitor(
            @Value("${judge.work-dir:${java.io.tmpdir}/oj-submissions}") String baseDir,
            @Value("${judge.work-dir-retention:10m}") Duration retention) throws IOException {
        this.baseDir = Files.createDirectories(Path.of(baseDir));
        this.retention = retention;
    }

    public Path createWorkDir(Long submissionId) throws IOException {
        return Files.createTempDirectory(baseDir, "submission-" + submissionId + "-");
    }

    @Scheduled(fixedDelayString = "${judge.work-dir-sweep-interval-ms:60000}")
    public void deleteExpiredWorkDirs() {
        Instant cutoff = Instant.now().minus(retention);
        try (Stream<Path> dirs = Files.list(baseDir)) {
            dirs.filter(Files::isDirectory)
                    .filter(dir -> lastModified(dir).isBefore(cutoff))
                    .forEach(WorkDirJanitor::deleteRecursively);
        } catch (IOException e) {
            log.warn("Could not sweep work dirs in {}", baseDir, e);
        }
    }

    private static Instant lastModified(Path dir) {
        try {
            return Files.getLastModifiedTime(dir).toInstant();
        } catch (IOException e) {
            return Instant.MAX; // can't tell -> don't delete it this round
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // e.g. file still locked on Windows - retried on the next sweep
                }
            });
        } catch (IOException ignored) {
        }
    }
}
