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
package io.micronaut.jaxrs.common.body.standard;

import io.micronaut.context.annotation.Prototype;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.form.FormConfiguration;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The standard reader of a form as a {@code MultivaluedMap<String, Object>} (JAX-RS 4.2.4): a JAX-RS
 * provider, so it is sorted with the ones of the application, by its media type first.
 *
 * @author Denis Stepanov
 * @since 4.9
 */
@Order(Ordered.LOWEST_PRECEDENCE)
@Consumes(MediaType.APPLICATION_FORM_URLENCODED)
@Internal
@Prototype
public final class JaxRsMultivaluedStringObjectMapMessageBodyReader implements MessageBodyReader<MultivaluedMap<String, Object>> {

    private final FormConfiguration formConfiguration;

    /**
     * A reader with the default limits of a form, for a client without a context.
     */
    public JaxRsMultivaluedStringObjectMapMessageBodyReader() {
        this(FormMaps.DEFAULT_CONFIGURATION);
    }

    /**
     * @param formConfiguration The limits of a form
     */
    @Inject
    public JaxRsMultivaluedStringObjectMapMessageBodyReader(FormConfiguration formConfiguration) {
        this.formConfiguration = formConfiguration;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        // a MultivaluedMap<String, Object>, the other reader reads the other one
        return FormMaps.isFormMap(type) && FormMaps.isForm(mediaType) && FormMaps.hasValues(genericType, Object.class);
    }

    @Override
    public MultivaluedMap<String, Object> readFrom(Class<MultivaluedMap<String, Object>> type, Type genericType, Annotation[] annotations,
                                                MediaType mediaType, MultivaluedMap<String, String> httpHeaders,
                                                InputStream entityStream) throws IOException {
        Map<String, List<String>> decoded;
        try {
            Charset charset = FormMaps.charset(mediaType);
            // the raw bytes are in the charset of the form, like its escapes
            // read, not closed: the runtime owns the entity stream (JAX-RS 4.2.1)
            decoded = FormMaps.decode(new String(entityStream.readAllBytes(), charset), charset, formConfiguration);
        } catch (IllegalArgumentException e) {
            // a malformed escape or an unsupported charset is a malformed entity, not a server failure
            throw new BadRequestException("The form entity is malformed", e);
        }
        MultivaluedHashMap<String, Object> map = new MultivaluedHashMap<>();
        // every value of a field repeated in the form
        decoded.forEach((key, values) -> map.addAll(key, new ArrayList<Object>(values)));
        return map;
    }
}
