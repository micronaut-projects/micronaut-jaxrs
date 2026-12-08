package io.micronaut.jaxrs.client;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client keeps the configuration of a target to itself, reports no entity type without an
 * entity, and runs the callbacks of an event source after one failed with an error.
 */
class JaxRsClientReviewTest {

    @Test
    void resolvingNoTemplatesReturnsATargetWithACopyOfTheConfiguration() {
        try (Client client = ClientBuilder.newClient()) {
            WebTarget target = client.target("http://localhost/{a}");
            WebTarget resolved = target.resolveTemplates(Map.of());
            assertNotSame(target, resolved);
            resolved.property("p", "v");
            assertNull(target.getConfiguration().getProperty("p"));
            assertNotSame(target, target.resolveTemplates(Map.of(), true));
            assertNotSame(target, target.resolveTemplatesFromEncoded(Map.of()));
        }
    }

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
