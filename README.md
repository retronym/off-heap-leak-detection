# Off-Heap Native Memory Leak Detection

A self-contained Maven project that intentionally leaks native (off-heap) memory
through improper gRPC channel lifecycle management, and shows how to detect the
leak with [async-profiler](https://github.com/async-profiler/async-profiler)'s
`nativemem` event and `jfrconv --leak`.

---

## The Bug

`LeakDemo` starts an in-process gRPC server and then drives a client loop in
the same JVM.  Each iteration creates a new `ManagedChannel` (backed by Netty),
makes one RPC, and then throws a `RuntimeException` roughly 80 % of the time.
Because `channel.shutdown()` lives on the happy path only — not in a `finally`
block — each "exception" iteration silently abandons a live channel:

```java
ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", 50051)
        .usePlaintext()
        .build();
try {
    stub.sayHello(...);

    if (RANDOM.nextFloat() < 0.80f) {
        throw new RuntimeException("Simulated failure");   // ← escapes
    }

    channel.shutdown().awaitTermination(1, TimeUnit.SECONDS); // ← never reached

} catch (RuntimeException e) {
    // BUG: channel.shutdown() never called.
    // Netty's malloc()-backed DirectByteBuffers are permanently orphaned.
}
```

Netty allocates its I/O buffers with `malloc()` (via `sun.misc.Unsafe` /
`PlatformDependent`), placing them outside the JVM heap.  The GC cannot collect
them, so RSS grows without bound.

**Fix:** put `channel.shutdown()` in a `finally` block so it always runs.

---

## Prerequisites

| Tool | Version |
|------|---------|
| Java | 17 or later |
| Maven | 3.8 or later |
| async-profiler | 3.0 or later |

### Install async-profiler

```bash
# macOS (Apple Silicon)
curl -L https://github.com/async-profiler/async-profiler/releases/latest/download/async-profiler-3.0-macos.zip \
     -o ap.zip && unzip ap.zip

# Linux x64
curl -L https://github.com/async-profiler/async-profiler/releases/latest/download/async-profiler-3.0-linux-x64.tar.gz \
     | tar xz
```

Add the extracted `bin/` directory to your `PATH`, or use absolute paths in the
commands below.

---

## Build

```bash
mvn package -q
```

Produces `target/off-heap-leak-detection-1.0-SNAPSHOT.jar` (fat jar).

---

## Run

```bash
java -Dio.netty.leakDetection.level=disabled \
     -jar target/off-heap-leak-detection-1.0-SNAPSHOT.jar
```

The server starts on port 50051 and the leaky client loop begins immediately —
everything in one process, one terminal.  Note the **PID** printed on the first
line.

```
LeakDemo starting  (PID 12345)
Leak probability: 80%  — ^C to stop

Server listening on port 50051

[0] LEAK — Simulated failure on iteration 0
[1] LEAK — Simulated failure on iteration 1
[2] OK — channel closed
...
```

---

## Detect the Leak with async-profiler

### Step 1 — Attach and start recording

```bash
asprof start -e nativemem -f /tmp/leak.jfr <pid>
```

`nativemem` intercepts every `malloc`, `realloc`, `calloc`, and `free` call,
recording the native call stack at allocation time in JFR format.  Unmatched
allocations (no corresponding `free`) accumulate as leak candidates.

### Step 2 — Let it run for 2–5 minutes

Watch RSS grow while you wait:

```bash
# macOS
while true; do ps -o rss= -p <pid>; sleep 5; done

# Linux
while true; do grep VmRSS /proc/<pid>/status; sleep 5; done
```

### Step 3 — Stop recording

```bash
asprof stop <pid>
```

### Step 4 — Generate the leak flamegraph

```bash
jfrconv --total --nativemem --leak /tmp/leak.jfr /tmp/leak.html
open /tmp/leak.html   # or xdg-open on Linux
```

| Flag | Purpose |
|------|---------|
| `--total` | Aggregate bytes, not sample counts |
| `--nativemem` | Show native allocation stacks |
| `--leak` | Suppress freed allocations; show only orphaned `malloc`s |

The `--leak` algorithm ignores allocations from the **last 10 %** of the
recording window to avoid flagging objects that are merely young rather than
truly leaked.  For short recordings widen the tail:

```bash
jfrconv --total --nativemem --leak --tail 20% /tmp/leak.jfr /tmp/leak.html
```

### Expected flamegraph

The widest frames will trace through:

```
LeakDemo.createAndMaybeLeakChannel
  └─ NettyChannelBuilder / NioEventLoopGroup
       └─ PooledByteBufAllocator
            └─ PlatformDependent.allocateMemory   ← malloc()
```

### Contrast: all allocations vs. leaks only

```bash
# All malloc() sites, including properly freed memory
jfrconv --total --nativemem /tmp/leak.jfr /tmp/all-malloc.html

# Orphaned allocations only
jfrconv --total --nativemem --leak /tmp/leak.jfr /tmp/leak.html
```

`createAndMaybeLeakChannel` dominates `leak.html` but has a much smaller share
in `all-malloc.html`.

<img src="leak.html.png" alt="Flamegraph of native memory leaks" width="800>
---

## Fix

```java
ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", PORT)
        .usePlaintext()
        .build();
try {
    stub.sayHello(...);
    if (shouldFail()) throw new RuntimeException("failure");
} catch (RuntimeException e) {
    log.error("RPC failed", e);
} finally {
    // Always reached — Netty's native buffers are released.
    channel.shutdown().awaitTermination(1, TimeUnit.SECONDS);
}
```

After applying the fix the `--leak` flamegraph should show a flat, near-zero
native allocation profile.

---

## Further reading

- [async-profiler — Native Memory Leaks](https://github.com/async-profiler/async-profiler/blob/master/docs/ProfilingModes.md#native-memory-leaks)
- [grpc-java — Lifecycle management](https://grpc.io/docs/languages/java/basics/#client-setup)
- [Netty — Reference counted objects](https://netty.io/wiki/reference-counted-objects.html)
