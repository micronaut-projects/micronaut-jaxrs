package io.micronaut.jaxrs.client;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client reports no entity type without an
 * entity, and runs the callbacks of an event source after one failed with an error.
 */
class JaxRsClientReviewTest {

    @Test
    void theEntityTypeOfARequestWithoutEntityIsNull() {
        AtomicReference<Object[]> types = new AtomicReference<>();
        ClientRequestFilter filter = context -> {
            types.set(new Object[]{context.getEntityClass(), context.getEntityType()});
            context.abortWith(Response.ok().build());
        };
        try (Client client = ClientBuilder.newClient()) {
            client.target("http://localhost/x").register(filter).request().get().close();
        }
        assertNull(types.get()[0]);
        assertNull(types.get()[1]);
    }

    @Test
    void theCallbacksRunAfterOneFailedWithAnError() throws Exception {
        JaxRsSseCallbacks callbacks = new JaxRsSseCallbacks(task -> Thread.ofVirtual().start(task));
        CompletableFuture<Boolean> ran = new CompletableFuture<>();
        callbacks.dispatch(() -> {
            throw new AssertionError("a failing callback");
        });
        callbacks.dispatch(() -> ran.complete(true));
        assertTrue(ran.get(10, TimeUnit.SECONDS));
        // and a callback dispatched later still runs
        CompletableFuture<Boolean> later = new CompletableFuture<>();
        callbacks.dispatch(() -> later.complete(true));
        assertTrue(later.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aCallbackAfterAnErrorStillKnowsItRunsOnTheCallbackThread() throws Exception {
        // the drains are run by the test: both callbacks are queued before the first one runs
        BlockingQueue<Runnable> drains = new LinkedBlockingQueue<>();
        CountDownLatch replacementRunning = new CountDownLatch(1);
        AtomicInteger handovers = new AtomicInteger();
        JaxRsSseCallbacks callbacks = new JaxRsSseCallbacks(task -> {
            drains.add(task);
            if (handovers.getAndIncrement() > 0) {
                // the failing drain hands over and waits until the replacement runs the next
                // callback: a marker it clears afterwards would be the replacement's
                try {
                    replacementRunning.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        CompletableFuture<Long> waited = new CompletableFuture<>();
        AtomicReference<Thread> failingDrain = new AtomicReference<>();
        callbacks.dispatch(() -> {
            throw new AssertionError("a failing callback");
        });
        callbacks.dispatch(() -> {
            replacementRunning.countDown();
            try {
                // the failing drain has exited, and cleaned up, before this callback closes its source
                failingDrain.get().join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            long start = System.nanoTime();
            callbacks.awaitProcessed(5, TimeUnit.SECONDS);
            waited.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        });
        Thread first = new Thread(drains.take());
        failingDrain.set(first);
        first.setUncaughtExceptionHandler((t, e) -> { });
        first.start();
        // the replacement drain the failing one handed over to
        Runnable replacement = drains.poll(10, TimeUnit.SECONDS);
        assertNotNull(replacement);
        new Thread(replacement).start();
        assertTrue(waited.get(10, TimeUnit.SECONDS) < 4000);
    }

    @Test
    void aCopyDuringTheConfigurationOfAFeatureHasAllOfItOrNone() throws Exception {
        JaxRsConfiguration configuration = new JaxRsConfiguration();
        CountDownLatch configuring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ClientRequestFilter filter = context -> { };
        Feature feature = context -> {
            context.property("feature", "on");
            configuring.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            context.register(filter);
            return true;
        };
        Thread registering = new Thread(() -> configuration.register(feature));
        registering.start();
        assertTrue(configuring.await(10, TimeUnit.SECONDS));
        AtomicReference<JaxRsConfiguration> copied = new AtomicReference<>();
        Thread copying = new Thread(() -> copied.set(configuration.copy()));
        copying.start();
        // the copy is blocked on the configuration, or done, before the feature completes
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (copying.getState() != Thread.State.BLOCKED && copying.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        release.countDown();
        registering.join();
        copying.join(10_000);
        JaxRsConfiguration copy = copied.get();
        assertTrue(copy.isEnabled(feature));
        assertTrue(copy.isRegistered(filter));
        assertEquals("on", copy.getProperty("feature"));
    }

    @Test
    void aClosedClientRejectsAnInvocationWithIllegalStateException() {
        Client client = ClientBuilder.newClient();
        var builder = client.target("http://localhost/x").request();
        var invocation = builder.buildGet();
        client.close();
        assertThrows(IllegalStateException.class, invocation::invoke);
        assertThrows(IllegalStateException.class, builder::get);
        assertFalse(((JaxRsClient) client).hasOpenEventSources());
    }
}
