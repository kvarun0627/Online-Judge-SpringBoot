package com.onlinejudge.problemservice.repository;

import com.onlinejudge.problemservice.entity.Submission;
import com.onlinejudge.problemservice.entity.VerdictStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;

public interface SubmissionRepository extends JpaRepository<Submission, Long> {

    /**
     * Compare-and-set verdict write: updates the row only if its current status is
     * one of {@code overwritable}. The check and the write are a single UPDATE, so
     * the database settles races between concurrent deliveries of the same verdict
     * (a read-then-save in Java could let both pass the check).
     *
     * Bulk JPQL updates skip @PreUpdate, hence updatedAt is set explicitly.
     *
     * @return rows updated: 1 = applied, 0 = row missing or status not overwritable
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Submission s
               SET s.status = :status,
                   s.runtimeMs = :runtimeMs,
                   s.memoryKb = :memoryKb,
                   s.failedTestCaseInfo = :failedTestCaseInfo,
                   s.updatedAt = :updatedAt
             WHERE s.id = :id
               AND s.status IN :overwritable
            """)
    int updateVerdictIfStatusIn(@Param("id") Long id,
                                @Param("status") VerdictStatus status,
                                @Param("runtimeMs") Integer runtimeMs,
                                @Param("memoryKb") Integer memoryKb,
                                @Param("failedTestCaseInfo") String failedTestCaseInfo,
                                @Param("updatedAt") Instant updatedAt,
                                @Param("overwritable") Collection<VerdictStatus> overwritable);
}
