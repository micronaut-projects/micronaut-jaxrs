package io.micronaut.jaxrs.docs.quickstart;

import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@MicronautTest
class HelloResourceTest {

    @Inject
    @Client("/")
    HttpClient client;

    @Test
    void hello() {
        assertEquals("Hello World", client.toBlocking().retrieve("/hello"));
        assertEquals("Hello Denis", client.toBlocking().retrieve("/hello?name=Denis"));
    }
}
