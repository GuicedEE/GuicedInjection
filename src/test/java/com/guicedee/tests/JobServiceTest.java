package com.guicedee.tests;

import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.IGuiceContext;
import com.guicedee.guicedinjection.GuiceContext;
import com.guicedee.guicedinjection.JobService;
import io.vertx.core.Future;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class JobServiceTest {
    private final JobService jobs = new JobService();

    @BeforeAll
    static void startVertx() throws Exception {
        var context = GuiceContext.instance();
        IGuiceContext.registerModule(JobServiceTest.class);
        context.inject();
        await(context.getLoadingFinished());
    }

    @AfterEach
    void clearPools() {
        jobs.destroy();
    }

    @AfterAll
    static void closeVertx() {
        GuiceContext.instance().destroy();
    }

    @Test
    void tracksRunningTasksAndReleasesQueueSlotAfterSuccessAndFailure() throws Exception {
        var running = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        jobs.registerJob("work", 1);
        Future<String> task = jobs.addTask("work", () -> {
            running.complete(null);
            release.get(10, SECONDS);
            return "complete";
        });

        try {
            running.get(10, SECONDS);
            assertEquals(1, jobs.getActiveTaskCount("work"));
            assertEquals(1, jobs.getMaxQueueCount("work"));
            var bug = new IllegalArgumentException("task failed");
            Future<Void> failed = jobs.addJob("work", () -> { throw bug; });
            release.complete(null);
            assertEquals("complete", await(task));
            assertSame(bug, assertThrows(ExecutionException.class, () -> await(failed)).getCause());
            assertEquals(0, jobs.getActiveTaskCount("work"));
        } finally {
            release.complete(null);
        }

        var ran = new CompletableFuture<Void>();
        await(jobs.addJob("implicit", () -> ran.complete(null)));
        assertTrue(ran.isDone());
        assertTrue(jobs.isRegistered("implicit"));
        assertEquals(20, jobs.getMaxQueueCount("implicit"));
    }

    @Test
    void firesDelayedAndPeriodicJobsAndRemovesTheirPools() throws Exception {
        var delayed = new CompletableFuture<String>();
        jobs.addDelayedJob("delayed", () -> delayed.complete("once"), 1, MILLISECONDS);
        assertEquals("once", delayed.get(10, SECONDS));
        jobs.removeJobNoWait("delayed");
        assertFalse(jobs.isRegistered("delayed"));

        jobs.registerJob("periodic");
        var periodic = new CompletableFuture<String>();
        jobs.registerPollingJob("periodic", () -> periodic.complete("first tick"), 1, HOURS.toMillis(1), MILLISECONDS);
        assertEquals("first tick", periodic.get(10, SECONDS));
        assertEquals(Set.of("periodic"), jobs.getPollingPools());
        jobs.removePollingJob("periodic");
        assertTrue(jobs.getPollingPools().isEmpty());
    }

    @Test
    void exposesPoolStateAcrossReregistrationAndShutdown() {
        assertEquals(0, jobs.getActiveTaskCount("missing"));
        jobs.removeJob("missing");
        jobs.registerJob("pool", 3);
        jobs.setMaxQueueCount("pool", 4);
        assertEquals(4, jobs.getMaxQueueCount("pool"));
        jobs.registerJob("pool", 5);
        assertEquals(5, jobs.getMaxQueueCount("pool"));
        assertEquals(Set.of("pool"), jobs.getJobPools());
        assertThrows(UnsupportedOperationException.class, () -> jobs.getJobPools().add("other"));

        assertThrows(IllegalArgumentException.class, () -> jobs.addCronJob("invalid", "invalid", () -> {}));
        assertTrue(jobs.getCronExpression("invalid").isEmpty());
        jobs.removeJob("invalid");
        jobs.addCronJob("impossible", "0 0 31 FEB *", () -> fail("February 31st cannot fire"));
        assertEquals("0 0 31 FEB *", jobs.getCronExpression("impossible").orElseThrow().toString());
        jobs.addCronJob("annual", "0 0 1 JAN *", () -> {});
        assertEquals(Set.of("impossible", "annual"), jobs.getCronPools());

        jobs.onDestroy();
        assertTrue(jobs.getJobPools().isEmpty());
        assertTrue(jobs.getCronPools().isEmpty());
        assertEquals(20, jobs.getMaxQueueCount("pool"));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, SECONDS);
    }
}
