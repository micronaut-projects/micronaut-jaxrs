package io.micronaut.jaxrs.container;

import io.micronaut.context.annotation.Property;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

@MicronautTest
@Property(name = "spec.name", value = "HeadTest")
class HeadTest {

    @Inject
    @Client("/")
    HttpClient client;

    @Test
    void jaxRsHead() {
        HttpResponse<?> response = client.toBlocking().exchange(HttpRequest.HEAD("/api/head-test/sub").accept("text/html"));
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        Assertions.assertEquals("sub-text-html", response.header("CTS-HEAD"));
    }


    @Requires(property = "spec.name", value = "HeadTest")
    @Path("/head-test")
    static class HeadResource {

        @HEAD
        @Path("/sub")
        @Produces("text/html")
        public Response headSub() {
            return Response.ok().header("CTS-HEAD", "sub-text-html").build();
        }
    }
}
