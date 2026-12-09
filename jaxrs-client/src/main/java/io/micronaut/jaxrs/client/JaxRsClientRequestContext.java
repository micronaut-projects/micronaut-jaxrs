/*
 * Copyright 2017-2024 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.jaxrs.client;

import io.micronaut.core.annotation.AnnotationMetadata;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.type.Argument;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.jaxrs.common.JaxRsArgumentUtil;
import io.micronaut.jaxrs.common.JaxRsHttpHeaders;
import io.micronaut.jaxrs.common.JaxRsMutableHttpHeaders;
import io.micronaut.jaxrs.common.JaxRsMutableObjectHeadersMultivaluedMap;
import io.micronaut.jaxrs.common.JaxRsUtils;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * The implementation of {@link ClientRequestContext}.
 *
 * @author Denis Stepanov
 * @since 4.6
 */
@Internal
final class JaxRsClientRequestContext implements ClientRequestContext {

    private final Client client;
    private final Configuration configuration;
    private final Map<String, Object> properties;
    private final MutableHttpRequest<?> mutableHttpRequest;
    private final JaxRsHttpHeaders jaxRsHttpHeaders;
    @Nullable
    private Response response;
    // the entity, written after the filters ran (JAX-RS 6.4)
    private @Nullable Object entity;
    private Argument<?> bodyType;
    private Annotation @Nullable [] annotations;
    // the method a filter changed the request to
    private @Nullable String method;
    // the entity stream a filter replaced, which writes to the entity sink
    private @Nullable OutputStream entityStream;
    private @Nullable ByteArrayOutputStream entitySink;

    /**
     * @param client             The client
     * @param configuration      The configuration
     * @param mutableHttpRequest The request, without its entity
     * @param entity             The entity, not written yet
     * @param bodyType           The type of the entity
     * @param properties         The properties of the request
     */
    public JaxRsClientRequestContext(Client client,
                                     Configuration configuration,
                                     MutableHttpRequest<?> mutableHttpRequest,
                                     @Nullable Object entity,
                                     Argument<?> bodyType,
                                     Map<String, Object> properties) {
        this.client = client;
        this.configuration = configuration;
        this.mutableHttpRequest = mutableHttpRequest;
        this.jaxRsHttpHeaders = JaxRsMutableHttpHeaders.forRequest(mutableHttpRequest.getHeaders());
        this.entity = entity;
        this.bodyType = bodyType;
        this.properties = new LinkedHashMap<>(properties);
    }

    /**
     * @return The properties of the request, which its interceptor contexts share
     */
    Map<String, Object> properties() {
        return properties;
    }

    @Override
    public @Nullable Object getProperty(String name) {
        return properties.get(name);
    }

    @Override
    public Collection<String> getPropertyNames() {
        return Collections.unmodifiableSet(properties.keySet());
    }

    @Override
    public boolean hasProperty(String name) {
        return properties.containsKey(name);
    }

    @Override
    public void setProperty(String name, @Nullable Object object) {
        // a null value removes the property (JAX-RS, ClientRequestContext#setProperty)
        if (object == null) {
            properties.remove(name);
        } else {
            properties.put(name, object);
        }
    }

    @Override
    public void removeProperty(String name) {
        properties.remove(name);
    }

    @Override
    public URI getUri() {
        return mutableHttpRequest.getUri();
    }

    @Override
    public void setUri(URI uri) {
        mutableHttpRequest.uri(uri);
    }

    @Override
    public String getMethod() {
        return method != null ? method : mutableHttpRequest.getMethodName();
    }

    @Override
    public void setMethod(String method) {
        this.method = Objects.requireNonNull(method, "method");
    }

    /**
     * @return The method a filter changed the request to, {@code null} if unchanged
     */
    @Nullable String getChangedMethod() {
        return method;
    }

    @Override
    public MultivaluedMap<String, Object> getHeaders() {
        return new JaxRsMutableObjectHeadersMultivaluedMap(mutableHttpRequest.getHeaders());
    }

    @Override
    public MultivaluedMap<String, String> getStringHeaders() {
        return jaxRsHttpHeaders.getRequestHeaders();
    }

    @Override
    public @Nullable String getHeaderString(String name) {
        return jaxRsHttpHeaders.getHeaderString(name);
    }

    @Override
    public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate) {
        return JaxRsHttpHeaders.forRequest(mutableHttpRequest.getHeaders()).containsHeaderString(name, valueSeparatorRegex, valuePredicate);
    }

    @Override
    public boolean containsHeaderString(String name, Predicate<String> valuePredicate) {
        return JaxRsHttpHeaders.forRequest(mutableHttpRequest.getHeaders()).containsHeaderString(name, valuePredicate);
    }

    @Override
    public @Nullable Date getDate() {
        return jaxRsHttpHeaders.getDate();
    }

    @Override
    public @Nullable Locale getLanguage() {
        return jaxRsHttpHeaders.getLanguage();
    }

    @Override
    public @Nullable MediaType getMediaType() {
        return jaxRsHttpHeaders.getMediaType();
    }

    @Override
    public List<MediaType> getAcceptableMediaTypes() {
        return jaxRsHttpHeaders.getAcceptableMediaTypes();
    }

    @Override
    public List<Locale> getAcceptableLanguages() {
        return jaxRsHttpHeaders.getAcceptableLanguages();
    }

    @Override
    public Map<String, Cookie> getCookies() {
        return jaxRsHttpHeaders.getCookies();
    }

    @Override
    public boolean hasEntity() {
        return entity != null;
    }

    @Override
    public @Nullable Object getEntity() {
        return entity;
    }

    /**
     * @return The type of the entity, as the filters left it
     */
    @SuppressWarnings("unchecked")
    Argument<Object> getEntityArgument() {
        return (Argument<Object>) bodyType;
    }

    @Override
    public void setEntity(@Nullable Object entity) {
        // the annotations are kept, a null entity removes it
        replaceEntity(entity, bodyType.getAnnotationMetadata());
    }

    private void replaceEntity(@Nullable Object entity, AnnotationMetadata annotationMetadata) {
        if (entity instanceof GenericEntity<?> genericEntity) {
            this.entity = genericEntity.getEntity();
            this.bodyType = JaxRsClientEntityIO.argument(genericEntity, annotationMetadata);
        } else if (entity == null) {
            this.entity = null;
            this.bodyType = Argument.of(Object.class, annotationMetadata);
        } else {
            this.entity = entity;
            this.bodyType = Argument.of(entity.getClass(), annotationMetadata);
        }
    }

    @Override
    public @Nullable Class<?> getEntityClass() {
        // no entity, no entity type, like the other implementations
        return entity == null ? null : bodyType.getType();
    }

    @Override
    public @Nullable Type getEntityType() {
        return entity == null ? null : bodyType.asType();
    }

    @Override
    public void setEntity(@Nullable Object entity, Annotation @Nullable [] annotations, @Nullable MediaType mediaType) {
        if (mediaType != null) {
            mutableHttpRequest.contentType(Objects.requireNonNull(JaxRsUtils.convert(mediaType)));
        }
        this.annotations = annotations;
        replaceEntity(entity, annotations == null ? AnnotationMetadata.EMPTY_METADATA : JaxRsArgumentUtil.createAnnotationMetadata(annotations));
    }

    @Override
    public Annotation[] getEntityAnnotations() {
        if (annotations != null) {
            return annotations;
        }
        return bodyType.getAnnotationMetadata().synthesizeAll();
    }

    @Override
    public OutputStream getEntityStream() {
        if (entityStream != null) {
            return entityStream;
        }
        if (entitySink == null) {
            entitySink = new ByteArrayOutputStream();
        }
        return entitySink;
    }

    @Override
    public void setEntityStream(OutputStream outputStream) {
        getEntityStream();
        this.entityStream = Objects.requireNonNull(outputStream, "outputStream");
    }

    /**
     * @return Whether a filter replaced the entity stream
     */
    boolean isEntityStreamReplaced() {
        return entityStream != null;
    }

    /**
     * Write the entity through the entity stream a filter replaced.
     *
     * @param entity The written entity
     * @return The entity as the stream wrote it, or the given one when no filter replaced it
     * @throws IOException If the stream fails
     */
    byte[] writeThroughEntityStream(byte[] entity) throws IOException {
        if (entityStream == null || entitySink == null) {
            return entity;
        }
        entityStream.write(entity);
        entityStream.flush();
        entityStream.close();
        return entitySink.toByteArray();
    }

    /**
     * Close the entity stream a filter replaced, when the entity is not written through it, e.g.
     * because its writer failed: the stream and the streams it wraps are owned by the exchange.
     *
     * @param failure The failure the closing failure is added to, {@code null} if none
     */
    void closeReplacedEntityStream(@Nullable Throwable failure) {
        OutputStream stream = entityStream;
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException | RuntimeException e) {
            if (failure != null && failure != e) {
                failure.addSuppressed(e);
            }
        }
    }

    @Override
    public Client getClient() {
        return client;
    }

    @Override
    public Configuration getConfiguration() {
        return configuration;
    }

    @Override
    public void abortWith(Response response) {
        this.response = response;
    }

    public @Nullable Response getResponse() {
        return response;
    }
}
