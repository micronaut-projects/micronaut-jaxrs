package io.micronaut.jaxrs.client;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        JaxRsSseCallbacks callbacks = new JaxRsSseCallbacks(task -> Thread.ofVirtual().start(task));
        CompletableFuture<Long> waited = new CompletableFuture<>();
        callbacks.dispatch(() -> {
            throw new AssertionError("a failing callback");
        });
        callbacks.dispatch(() -> {
            // a callback closing its source does not wait for itself
            long start = System.nanoTime();
            callbacks.awaitProcessed(5, TimeUnit.SECONDS);
            waited.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        });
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
        Thread registering = Thread.ofVirtual().start(() -> configuration.register(feature));
        assertTrue(configuring.await(10, TimeUnit.SECONDS));
        CompletableFuture<JaxRsConfiguration> copied = CompletableFuture.supplyAsync(configuration::copy);
        Thread.sleep(100);
        release.countDown();
        registering.join();
        JaxRsConfiguration copy = copied.get(10, TimeUnit.SECONDS);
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
