package io.micronaut.jaxrs.docs.multipart;

import io.micronaut.context.annotation.Property;
import io.micronaut.context.annotation.Requires;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@MicronautTest
@Property(name = "spec.name", value = "MultipartClientTest")
class MultipartClientTest {

    @Inject
    EmbeddedServer server;

    @Test
    void send() throws IOException {
        URI uri = server.getURI().resolve("/upload");
        InputStream inputStream = new ByteArrayInputStream("the content".getBytes(StandardCharsets.UTF_8));
        try (Client client = ClientBuilder.newClient()) {
            // tag::send[]
            List<EntityPart> parts = List.of(EntityPart.withName("file")
                .content("file.txt", inputStream)
                .mediaType(MediaType.TEXT_PLAIN_TYPE)
                .build());
            String uploaded = client.target(uri).request()
                .post(Entity.entity(new GenericEntity<>(parts) { }, MediaType.MULTIPART_FORM_DATA), String.class);
            // end::send[]
            assertEquals("file.txt: the content", uploaded);
        }
    }

    @Requires(property = "spec.name", value = "MultipartClientTest")
    @Path("/upload")
    public static class UploadResource {

        // tag::receive[]
        @POST
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        public String upload(@FormParam("file") EntityPart file) throws IOException {
            return file.getFileName().orElse("") + ": " + file.getContent(String.class);
        }
        // end::receive[]
    }
}
