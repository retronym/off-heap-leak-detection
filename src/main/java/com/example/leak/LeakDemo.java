package com.example.leak;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;

import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Single-JVM demo of a native (off-heap) memory leak caused by skipping
 * ManagedChannel.shutdown() when an exception escapes the happy path.
 *
 * The server runs on a background thread; the main thread drives the leaky
 * client loop so you only need one terminal and one PID to profile.
 *
 * HOW TO FIX: move channel.shutdown() into a finally block so it always runs.
 */
public class LeakDemo {

    private static final int PORT = 50051;
    private static final float LEAK_PROBABILITY = 0.80f;
    private static final Random RANDOM = new Random();

    // -----------------------------------------------------------------------
    // Entry point
    // -----------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        System.out.printf("LeakDemo starting  (PID %d)%n",
                ProcessHandle.current().pid());
        System.out.printf("Leak probability: %.0f%%  — ^C to stop%n%n",
                LEAK_PROBABILITY * 100);

        startServer();
        runLeakyClient();
    }

    // -----------------------------------------------------------------------
    // Server — runs on a daemon thread so it exits with the main thread
    // -----------------------------------------------------------------------

    private static void startServer() throws Exception {
        Server server = ServerBuilder.forPort(PORT)
                .addService(new GreeterImpl())
                .build()
                .start();

        System.out.printf("Server listening on port %d%n%n", PORT);

        // Shut the server down gracefully when the JVM exits.
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));

        // Keep the server alive on a non-main thread.
        Thread t = new Thread(() -> {
            try { server.awaitTermination(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, "grpc-server");
        t.setDaemon(true);
        t.start();

        // Give Netty a moment to bind before the client starts connecting.
        Thread.sleep(500);
    }

    static class GreeterImpl extends GreeterGrpc.GreeterImplBase {
        @Override
        public void sayHello(HelloRequest req, StreamObserver<HelloReply> out) {
            out.onNext(HelloReply.newBuilder()
                    .setMessage("Hello, " + req.getName())
                    .build());
            out.onCompleted();
        }
    }

    // -----------------------------------------------------------------------
    // Leaky client loop
    // -----------------------------------------------------------------------

    private static void runLeakyClient() throws InterruptedException {
        for (int i = 0; ; i++) {
            createAndMaybeLeakChannel(i);
            Thread.sleep(50);

            if (i > 0 && i % 200 == 0) {
                System.out.printf("[%,d iterations] — attach profiler, then:%n" +
                        "  asprof stop <pid> && jfrconv --total --nativemem --leak leak.jfr leak.html%n", i);
            }
        }
    }

    private static void createAndMaybeLeakChannel(int iteration) {
        // Each ManagedChannel creates a Netty EventLoopGroup and allocates
        // DirectByteBuffers via malloc() for I/O buffering.
        ManagedChannel channel = ManagedChannelBuilder
                .forAddress("localhost", PORT)
                .usePlaintext()
                .build();

        try {
            GreeterGrpc.GreeterBlockingStub stub = GreeterGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(2, TimeUnit.SECONDS);

            // The blocking RPC forces Netty to establish a TCP connection and
            // allocate native DirectByteBuffers for framing and flow-control.
            stub.sayHello(HelloRequest.newBuilder()
                    .setName("user-" + iteration)
                    .build());

            // -------------------------------------------------------------------
            // BUG: a random exception bypasses channel.shutdown() below.
            //
            // In real code this would be a validation error, downstream timeout,
            // or an NPE that slipped through. The outcome is the same: Netty's
            // malloc()-backed buffers are permanently orphaned because the GC
            // cannot see off-heap memory.
            // -------------------------------------------------------------------
            if (RANDOM.nextFloat() < LEAK_PROBABILITY) {
                throw new RuntimeException(
                        "Simulated failure on iteration " + iteration);
            }

            // Happy path (~20 % of calls) — channel closed cleanly.
            channel.shutdown().awaitTermination(1, TimeUnit.SECONDS);
            System.out.printf("[%d] OK — channel closed%n", iteration);

        } catch (RuntimeException e) {
            // BUG: no channel.shutdown() here — native buffers leaked.
            System.out.printf("[%d] LEAK — %s%n", iteration, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
