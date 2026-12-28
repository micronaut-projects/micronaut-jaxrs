package io.micronaut.jaxrs.docs.bootstrap;

import io.micronaut.context.annotation.Requires;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SeBootstrapExampleTest {

    @Test
    void start() throws Exception {
        // the resource is a bean of this test only
        System.setProperty("spec.name", "SeBootstrapExampleTest");
        SeBootstrap.Instance instance;
        try {
            // tag::start[]
            instance = SeBootstrap.start(new MyApplication(), SeBootstrap.Configuration.builder()
                    .port(SeBootstrap.Configuration.FREE_PORT)
                    .rootPath("/api")
                    .build())
                .toCompletableFuture().get();
            // end::start[]
        } finally {
            System.clearProperty("spec.name");
        }
        try (Client client = ClientBuilder.newClient()) {
            String greeting = client.target(instance.configuration().baseUriBuilder().path("greeting").build())
                .request()
                .get(String.class);
            assertEquals("Hello", greeting);
        } finally {
            instance.stop().toCompletableFuture().get();
        }
    }

    // tag::application[]
    public static class MyApplication extends Application {
        @Override
        public Set<Object> getSingletons() {
            return Set.of(new GreetingResource());
        }
    }
    // end::application[]

    @Requires(property = "spec.name", value = "SeBootstrapExampleTest")
    @Path("greeting")
    public static class GreetingResource {
        @GET
        public String greeting() {
            return "Hello";
        }
    }
}
