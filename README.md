# Online Judge — Phased Build Plan

Two Spring Boot microservices:

- **problem-service** (port 8080) — owns the DB: Questions, TestCases, Submissions.
  Admin CRUD + solver-facing read APIs + submission orchestration.
- **execution-service** (port 8081) — stateless: compiles/runs submitted code
  against test cases and returns a verdict. No database.

They talk over plain REST today (`problem-service` calls `execution-service`
via `ExecutionClient`); the contract is designed so that boundary can become
async (Kafka/RabbitMQ) later without touching business logic.

## Design patterns used (and why)

| Pattern | Where | Problem it solves |
|---|---|---|
| Strategy | `execution-service/strategy/*Executor` | One compile/run recipe per language, added without touching existing code (OCP) |
| Template Method | `AbstractProcessLanguageExecutor` | Shared "spawn a process, wait, capture output" logic reused by every language |
| Factory | `LanguageExecutorFactory` | Picks the right `LanguageExecutor` strategy at runtime from the `Language` enum |
| Chain of Responsibility | `verdict/*Handler` | Verdict decision (TLE → Runtime Error → Wrong Answer → Accepted) as an ordered, independently-extensible pipeline |
| Repository | `problem-service/repository/*` | Persistence hidden behind Spring Data interfaces |
| Adapter (port/adapter) | `ExecutionClient` (interface) + `ExecutionClientImpl` (HTTP) | `SubmissionService` depends on an abstraction, not on WebClient/HTTP directly — swappable for a queue-based adapter in Phase 6 |
| Interface Segregation | `QuestionCommandService` vs `QuestionQueryService` | Admin write path and everyone's read path are separate contracts, so a read-only consumer never depends on write methods |
| DTO/Mapper (SRP) | `QuestionMapper` | Entity↔API shape conversion isolated from business logic; hidden test cases are filtered out only here |
| Dependency Inversion | Every `*ServiceImpl` | Depends on interfaces (`QuestionQueryService`, `ExecutionClient`, `VerdictHandler`) injected by Spring, not concrete classes |

## Phases

**Phase 1 — Skeleton & data model (done here)**
Two Maven projects, entities (`Question`, `TestCase`, `Submission`), H2 in-memory DB, `application.yml`.

**Phase 2 — Admin CRUD (done here)**
`AdminQuestionController`: create/update/delete questions with nested test cases.
`QuestionCommandService` / `QuestionServiceImpl`.

**Phase 3 — Solver-facing read + submission flow (done here)**
`QuestionController` (list/detail, hidden test cases stripped by `QuestionMapper`),
`SubmissionController` → `SubmissionService` → `ExecutionClient` → execution-service,
verdict persisted on `Submission`.

**Phase 4 — Execution service: compile & run per language (done here)**
Strategy classes for C++ (`g++`), Java (`javac`/`java`, class must be named `Main`),
Python (`python3`, no compile step). `ProcessRunner` executes with a wall-clock
timeout and captures stdout/stderr/exit code.

**Phase 5 — Verdict generation (done here)**
Chain of Responsibility: TLE → Runtime Error → Wrong Answer (whitespace-normalized
diff) → Accepted. First failing test case short-circuits the run.

**Phase 6 — Make submission async (done here, via Redis Streams)**
`ExecutionClient` (synchronous HTTP/Feign) is gone. `SubmissionServiceImpl` now
depends on `SubmissionEventPublisher`, which does `XADD` onto the
`oj:submissions:queued` Redis stream and returns immediately with a `PENDING`
submission. `execution-service`'s `SubmissionStreamListener` reads that stream
via a consumer group, runs the code, and does `XADD` onto `oj:verdicts:ready`
through `VerdictEventPublisher`. `problem-service`'s `VerdictStreamListener`
consumes that second stream and calls `SubmissionVerdictUpdater.applyVerdict()`
to update the `Submission` row. `SubmissionService`'s public contract (`submit`,
`getSubmission`) never changed — only what happens between "saved" and
"verdict known" did. The client now gets `PENDING` back immediately and must
poll `GET /api/submissions/{id}` (or you add a WebSocket/SSE push later).

*Why Redis Streams and not Pub/Sub*: Pub/Sub messages aren't persisted — if a
subscriber isn't connected at publish time, the message is gone. Streams
persist to Redis and, combined with a consumer group, track a durable
per-group read offset server-side. That's what lets execution-service restart
and resume exactly where it left off instead of replaying everything or
losing what arrived while it was down; crashed-mid-processing messages sit in
the Pending Entries List instead of vanishing.

**Phase 7 — Real sandboxing & resource limits**
Swap `ProcessRunner` for a Docker-based runner: `--network=none`, `--memory`,
`--cpus`, `--pids-limit`, read-only root filesystem, non-root user, one
container per run. This is the single most important phase before letting
untrusted users submit code — the current `ProcessBuilder` implementation
shares the host kernel and is not safe for production/public use.

**Phase 8 — Auth & roles**
Spring Security + JWT. `ADMIN` role required on `/api/admin/**`
(`@PreAuthorize("hasRole('ADMIN')")`), `USER` role for submissions.
Replace the free-text `userId` field in `SubmissionRequest` with the
authenticated principal.

**Phase 9 — Hardening & ops**
Rate limiting per user (submission spam), submission queue backpressure,
structured logging/metrics (Micrometer), centralized config (Spring Cloud
Config or just env vars), containerize both services, docker-compose /
Kubernetes manifests, CI pipeline (build, test, lint).

## Running Phases 1–5 locally

```bash
# needs: JDK 17, Maven, g++, python3 all on PATH
cd execution-service && mvn spring-boot:run   # port 8081
cd problem-service   && mvn spring-boot:run   # port 8080
```

Create a question (Admin):
```
POST http://localhost:8080/api/admin/questions
{
  "title": "Sum of two numbers",
  "statement": "Read two integers, print their sum.",
  "timeLimitMs": 2000,
  "memoryLimitKb": 65536,
  "difficulty": "EASY",
  "testCases": [
    {"input": "2 3\n", "expectedOutput": "5\n", "hidden": false},
    {"input": "10 20\n", "expectedOutput": "30\n", "hidden": true}
  ]
}
```

Submit a solution:
```
POST http://localhost:8080/api/questions/1/submissions
{
  "userId": "varun",
  "language": "PYTHON",
  "sourceCode": "a,b=map(int,input().split());print(a+b)"
}
```
→ returns `{"status":"ACCEPTED", ...}` or a rejected verdict with `failedTestCaseInfo`.

## What's a stub vs what actually works

- Compile/run/verdict pipeline: **fully functional** for CPP/JAVA/PYTHON via local
  toolchains (`g++`, `javac`+`java`, `python3` must be installed wherever
  execution-service runs).
- Memory limit enforcement: **not implemented** (`memoryKb` is a placeholder `0`) —
  needs Docker/cgroups (Phase 7) for real measurement and enforcement.
- Auth: **not implemented** (Phase 8) — every endpoint is currently open.
- Async queue: **not implemented** (Phase 6) — submissions block on the HTTP call
  to execution-service until a verdict comes back.

---

# Learning Notes: Redis Streams from Scratch

Hands-on notes for understanding Redis Streams independently of this project's
implementation. Every command below can be run in `redis-cli`.

## Lesson 0 — Setup

```bash
docker compose up -d redis
docker exec -it oj-redis redis-cli
```

Open **2–3 terminals** with `redis-cli` — you'll play producer and multiple consumers.

## Lesson 1 — Why streams exist

Problem: *service A wants to hand work to service B, and nothing may be lost even if B crashes.*

| Option | Analogy | What goes wrong |
|---|---|---|
| **Pub/Sub** | Radio broadcast | If B is offline at that moment, the message is **gone forever** |
| **List** (`LPUSH`/`BRPOP`) | Ticket queue — B takes a ticket out | Once popped, it's deleted. **B crashes while working → job lost** |
| **Stream** | **Append-only log** (a notebook where you only add lines at the bottom) | Messages stay. Readers keep bookmarks. Redis tracks who's working on what until they confirm |

```
Stream "orders"  (a notebook — lines are never erased just because someone read them)
┌──────────────────┬──────────────────┬──────────────────┬──────────────────┐
│ 1731300000000-0  │ 1731300000500-0  │ 1731300001200-0  │ 1731300001200-1  │ ← new entries appended here
│ item=pizza       │ item=burger      │ item=pasta       │ item=coke        │
└──────────────────┴──────────────────┴──────────────────┴──────────────────┘
       ID = <milliseconds timestamp>-<sequence within that ms>
```

## Lesson 2 — Write & read (no groups yet)

**Write (producer):**
```
XADD orders * item pizza qty 2
XADD orders * item burger qty 1
XADD orders * item pasta qty 3
```
- `orders` = stream name (auto-created)
- `*` = let Redis generate the ID
- then field/value pairs (like a small map)
- returns the ID, e.g. `"1731300000000-0"`

**Read like a log:**
```
XLEN orders                  → 3
XRANGE orders - +            → everything, from smallest (-) to largest (+) ID
XRANGE orders - + COUNT 1
```
Reading **does not remove** anything — the key difference from a List.

**Wait for new messages (blocking read):**

Terminal 1:
```
XREAD BLOCK 0 STREAMS orders $
```
`$` = "only messages that arrive **after now**", `BLOCK 0` = wait forever.

Terminal 2:
```
XADD orders * item coke qty 5
```
Terminal 1 instantly prints the coke message.

**Exercise:** run `XREAD STREAMS orders 0` in **both** terminals → both get **all** messages.
Plain `XREAD` is a broadcast — every reader sees everything. For an online judge
we want each submission executed **once**, split across workers → consumer groups.

## Lesson 3 — Consumer groups (splitting the work)

```
                         Stream "orders"
                               │
               Group "kitchen" (one shared bookmark: last-delivered-id)
               ┌───────────────┼───────────────┐
           chef-A          chef-B          chef-C      ← consumers
     each message goes to ONLY ONE chef in the group
```

Create a group:
```
XGROUP CREATE orders kitchen 0
```
- `0` = group starts from the **beginning** of the stream (`$` = only new messages)
- append `MKSTREAM` to create the stream if it doesn't exist yet

Terminal 1 (chef-A):
```
XREADGROUP GROUP kitchen chef-A COUNT 1 STREAMS orders >
```
Terminal 2 (chef-B):
```
XREADGROUP GROUP kitchen chef-B COUNT 1 STREAMS orders >
```
→ chef-A gets **pizza**, chef-B gets **burger**. Never the same one.

`>` is a special ID meaning **"give me messages never delivered to anyone in this group."**

**Two groups = two independent teams:**
```
XGROUP CREATE orders billing 0
XREADGROUP GROUP billing accountant-1 STREAMS orders >
```
→ billing gets **all** messages again from pizza. Each group has its own bookmark.

> **Within a group → work is split. Across groups → everything is copied.**

## Lesson 4 — PEL & ACK (the most important part)

When chef-A received pizza, Redis recorded:
> "pizza was delivered to chef-A at time T, **not yet confirmed**."

That record is the **PEL — Pending Entries List** (one per group).

```
XPENDING orders kitchen            → summary: 2 pending (pizza→chef-A, burger→chef-B)
XPENDING orders kitchen - + 10     → per message: ID, owner, idle time (ms), delivery count
```

chef-A finishes cooking and confirms:
```
XACK orders kitchen <pizza-id>
XPENDING orders kitchen            → only burger left
```

**Life of a message:**
```
XADD ──► [in stream, undelivered]
              │ XREADGROUP >
              ▼
         [PENDING: owned by chef-A, idle timer running]
              │                          │
         XACK │                          │ chef-A crashes, never ACKs
              ▼                          ▼
          [DONE]                 stays PENDING forever...
                                 until someone claims it (Lesson 5)
```

> **Golden rule: ACK only after the work is fully done.** ACK first and crash →
> work lost (the List problem again).

## Lesson 5 — Crash recovery

Simulate: chef-B received burger and "dies" (close Terminal 2).

**Recovery 1 — the same consumer restarts and asks "what was I doing?"**
```
XREADGROUP GROUP kitchen chef-B STREAMS orders 0
```
**`0` instead of `>`** = "give me **my own pending** messages." chef-B gets burger back.
→ Every consumer should check its own PEL first on startup, then switch to `>`.

**Recovery 2 — chef-B never returns; someone else steals the work**
```
XCLAIM orders kitchen chef-A 60000 <burger-id>
```
"If burger has been idle **≥ 60000 ms**, transfer ownership to chef-A."
- If chef-B was merely slow (idle time below the threshold), the claim does **nothing** — a safety check.
- Each claim increments the delivery count.

Newer & easier (Redis 6.2+) — scan the PEL and claim everything stale in one shot:
```
XAUTOCLAIM orders kitchen chef-A 60000 0 COUNT 10
```

**Poison messages:** if a message crashes every consumer (e.g. bad data), it gets
reclaimed forever. Check the **delivery count**: if it's above 3, `XADD` it to a
dead-letter stream (e.g. `orders:dlq`) and `XACK` the original.

## Lesson 6 — Housekeeping

```
XINFO GROUPS orders              → each group's bookmark, pending count, lag
XINFO CONSUMERS orders kitchen
XTRIM orders MAXLEN ~ 1000       → keep roughly the last 1000 entries (ACK does NOT delete!)
XDEL orders <id>
```

## Cheat sheet

| Concept | Command | Remember |
|---|---|---|
| Append | `XADD s * k v` | ID = time-seq |
| Read as log | `XRANGE s - +` | doesn't remove |
| Broadcast read | `XREAD BLOCK 0 STREAMS s $` | everyone sees all |
| Create team | `XGROUP CREATE s g 0 MKSTREAM` | one bookmark per group |
| Take new work | `XREADGROUP GROUP g c STREAMS s >` | enters PEL |
| Re-read my unfinished work | `XREADGROUP GROUP g c STREAMS s 0` | used on restart |
| Done | `XACK s g id` | only after work finished |
| Who's stuck? | `XPENDING s g - + 10` | idle time + delivery count |
| Steal dead work | `XAUTOCLAIM s g c minIdle 0` | crash recovery |
| Cleanup | `XTRIM s MAXLEN ~ N` | streams grow otherwise |

## Homework

1. Create a stream + group, run 2 consumers, confirm each gets different messages.
2. Read a message with consumer A, **don't ACK**. Check `XPENDING`.
3. `XCLAIM` it as consumer B, ACK it. Check `XPENDING` again (should be empty).
4. Create a second group and confirm it receives all the old messages.

**Next step:** build a tiny plain-Java `Producer.java` + `Worker.java` (no Spring)
that reads via a group, ACKs, recovers its own PEL on startup, and reclaims stale
messages — then see how Spring's `StreamMessageListenerContainer` wraps the same steps.
