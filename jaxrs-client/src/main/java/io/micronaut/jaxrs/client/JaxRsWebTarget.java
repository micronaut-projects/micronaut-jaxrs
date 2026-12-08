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

import io.micronaut.core.annotation.Internal;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriBuilder;

import java.net.URI;
import java.util.Map;
import java.util.Objects;

/**
 * The implementation of {@link WebTarget}.
 *
 * @author Denis Stepanov
 * @since 4.6
 */
@Internal
public final class JaxRsWebTarget implements WebTarget, JaxRsConfigurable<WebTarget> {

    private final JaxRsClient client;
    private final UriBuilder uriBuilder;
    private final JaxRsConfiguration configuration;

    /**
     * @param client        The client
     * @param uriBuilder    The URI of the target
     * @param configuration The configuration, which the target owns: a derived target is given a
     *                      copy (JAX-RS, {@code WebTarget})
     */
    JaxRsWebTarget(JaxRsClient client, UriBuilder uriBuilder, JaxRsConfiguration configuration) {
        this.client = client;
        this.uriBuilder = uriBuilder;
        this.configuration = configuration;
    }

    /**
     * @return The client of the target
     */
    JaxRsClient client() {
        return client;
    }

    @Override
    public WebTarget self() {
        return this;
    }

    @Override
    public JaxRsConfiguration getConfiguration() {
        client.checkOpen();
        return configuration;
    }

    @Override
    public URI getUri() {
        client.checkOpen();
        return uriBuilder.build();
    }

    /**
     * {@inheritDoc}
     * <p>The builder is a copy: changing it doesn't change this target.</p>
     */
    @Override
    public UriBuilder getUriBuilder() {
        client.checkOpen();
        return uriBuilder.clone();
    }

    @Override
    public WebTarget path(String path) {
        client.checkOpen();
        Objects.requireNonNull(path, "Path cannot be null");
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().path(path),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplate(String name, Object value) {
        client.checkOpen();
        Objects.requireNonNull(name, "Name cannot be null");
        Objects.requireNonNull(value, "Value cannot be null");
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplate(name, value),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplate(String name, Object value, boolean encodeSlashInPath) {
        client.checkOpen();
        Objects.requireNonNull(name, "Name cannot be null");
        Objects.requireNonNull(value, "Value cannot be null");
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplate(name, value, encodeSlashInPath),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplateFromEncoded(String name, Object value) {
        client.checkOpen();
        Objects.requireNonNull(name, "Name cannot be null");
        Objects.requireNonNull(value, "Value cannot be null");
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplateFromEncoded(name, value),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplates(Map<String, Object> templateValues) {
        client.checkOpen();
        Objects.requireNonNull(templateValues, "Template values cannot be null");
        if (templateValues.isEmpty()) {
            // a new target all the same, with a copy of the configuration
            return new JaxRsWebTarget(client, uriBuilder.clone(), configuration.copy());
        }
        checkForNullKeysOrValues(templateValues);
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplates(templateValues),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplates(Map<String, Object> templateValues, boolean encodeSlashInPath) {
        client.checkOpen();
        Objects.requireNonNull(templateValues, "Template values cannot be null");
        if (templateValues.isEmpty()) {
            // a new target all the same, with a copy of the configuration
            return new JaxRsWebTarget(client, uriBuilder.clone(), configuration.copy());
        }
        checkForNullKeysOrValues(templateValues);
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplates(templateValues, encodeSlashInPath),
            configuration.copy()
        );
    }

    @Override
    public WebTarget resolveTemplatesFromEncoded(Map<String, Object> templateValues) {
        client.checkOpen();
        Objects.requireNonNull(templateValues, "Template values cannot be null");
        if (templateValues.isEmpty()) {
            // a new target all the same, with a copy of the configuration
            return new JaxRsWebTarget(client, uriBuilder.clone(), configuration.copy());
        }
        checkForNullKeysOrValues(templateValues);
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().resolveTemplatesFromEncoded(templateValues),
            configuration.copy()
        );
    }

    @Override
    public WebTarget matrixParam(String name, Object... values) {
        client.checkOpen();
        Objects.requireNonNull(name, "Name cannot be null");
        checkForNullValues(values);
        if (values == null || values.length == 1 && values[0] == null) {
            // a single null value removes the parameters of the name, like for a query parameter
            return new JaxRsWebTarget(
                client,
                uriBuilder.clone().replaceMatrixParam(name),
                configuration.copy()
            );
        }
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().matrixParam(name, values),
            configuration.copy()
        );
    }

    @Override
    public WebTarget queryParam(String name, Object... values) {
        client.checkOpen();
        Objects.requireNonNull(name, "Name cannot be null");
        checkForNullValues(values);
        if (values == null || values.length == 1 && values[0] == null) {
            // a single null value removes the parameters of the name (JAX-RS, WebTarget#queryParam)
            return new JaxRsWebTarget(
                client,
                uriBuilder.clone().replaceQueryParam(name),
                configuration.copy()
            );
        }
        return new JaxRsWebTarget(
            client,
            uriBuilder.clone().queryParam(name, values),
            configuration.copy()
        );
    }

    @Override
    public Invocation.Builder request() {
        client.checkOpen();
        return new JaxRsInvocationBuilder(client, uriBuilder.build(), configuration.copy());
    }

    @Override
    public Invocation.Builder request(String... acceptedResponseTypes) {
        client.checkOpen();
        return request().accept(acceptedResponseTypes);
    }

    @Override
    public Invocation.Builder request(MediaType... acceptedResponseTypes) {
        client.checkOpen();
        return request().accept(acceptedResponseTypes);
    }

    private void checkForNullKeysOrValues(Map<?, ?> map) {
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey() == null) {
                throw new NullPointerException("map key null");
            }
            if (e.getValue() == null) {
                throw new NullPointerException("map value null");
            }
        }
    }

    private void checkForNullValues(Object[] values) {
        if (values != null && values.length > 1) { // One null is allowed
            for (Object value : values) {
                Objects.requireNonNull(value, "Value cannot be null");
            }
        }
    }
}
