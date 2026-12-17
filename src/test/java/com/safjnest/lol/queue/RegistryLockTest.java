package com.safjnest.lol.queue;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Clock;
import java.util.UUID;

import org.junit.Test;

import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.scheduler.SyncScheduler;

public class RegistryLockTest {

    @Test
    public void unavailableRedisRunsTheJob() {
        assumeTrue("Redis is reachable", !reachable());
        Registry registry = new Registry(Clock.systemUTC());

        assertTrue(registry.claim(job(registry, "unavailable")));
    }

    @Test
    public void onlyOneInstanceOwnsAKeyUntilItCompletes() throws InterruptedException {
        assumeTrue("Redis is not reachable", reachable());
        String key = "lock-test:" + UUID.randomUUID();
        Registry first = new Registry(Clock.systemUTC());
        Registry second = new Registry(Clock.systemUTC());

        Job<String> owner = job(first, key);
        Job<String> other = job(second, key);

        assertTrue(first.claim(owner));
        assertFalse(second.claim(other));

        first.started(owner);
        first.execute(owner);

        boolean claimed = false;
        for (int attempt = 0; attempt < 50 && !claimed; attempt++) {
            Thread.sleep(20);
            claimed = second.claim(other);
        }
        assertTrue(claimed);
    }

    // ============================================================================

    private static Job<String> job(Registry registry, String key) {
        return registry.create(SyncScheduler.class, null, key, "lock test", JobPriority.NORMAL, job -> "done");
    }

    private static boolean reachable() {
        URI endpoint = RedisClient.endpoint();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 200);
            return true;
        } catch (IOException unreachable) {
            return false;
        }
    }
}
