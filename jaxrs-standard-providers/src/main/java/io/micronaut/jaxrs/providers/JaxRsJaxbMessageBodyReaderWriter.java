/*
 * Copyright 2017-2026 original authors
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
package io.micronaut.jaxrs.providers;

import io.micronaut.core.annotation.AnnotationMetadata;
import io.micronaut.core.type.Argument;
import io.micronaut.jaxrs.common.reflect.JaxRsReflection;
import io.micronaut.context.BeanProvider;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.Introspected;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NoContentException;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Providers;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;
import jakarta.xml.bind.UnmarshalException;
import jakarta.xml.bind.Unmarshaller;
import jakarta.xml.bind.annotation.XmlRootElement;
import jakarta.xml.bind.annotation.XmlType;
import org.jspecify.annotations.Nullable;

import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.beans.Introspector;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The standard provider of JAXB for the XML media types (JAX-RS 4.2.4): the classes annotated
 * with {@link XmlRootElement} or {@link XmlType}, and {@link JAXBElement}. The {@link JAXBContext}
 * of a class is the one a {@code ContextResolver<JAXBContext>} of the application gives, else one
 * created for the class.
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Order(Ordered.LOWEST_PRECEDENCE)
@Singleton
// the @Context fields the client injects, without reflection
@Introspected(accessKind = Introspected.AccessKind.FIELD, visibility = Introspected.Visibility.ANY)
@Internal
// application/* for application/*+xml, which isReadable and isWriteable check
@Consumes({MediaType.TEXT_XML, MediaType.APPLICATION_XML, "application/*"})
@Produces({MediaType.TEXT_XML, MediaType.APPLICATION_XML, "application/*"})
public final class JaxRsJaxbMessageBodyReaderWriter implements MessageBodyReader<Object>, MessageBodyWriter<Object> {

    // the providers of the client, which injects them
    @Context
    @Nullable Providers clientProviders;

    private final @Nullable BeanProvider<Providers> providers;
    private final Map<Class<?>, JAXBContext> contexts = new ConcurrentHashMap<>();

    @Inject
    JaxRsJaxbMessageBodyReaderWriter(BeanProvider<Providers> providers) {
        this.providers = providers;
    }

    /**
     * A provider of the client: the context resolvers are the ones of the configuration that
     * reads or writes the entity, which the client injects.
     */
    JaxRsJaxbMessageBodyReaderWriter() {
        this.providers = null;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return isJaxb(type) && XmlMediaTypes.isXml(mediaType);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                           MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws IOException {
        byte[] bytes = entityStream.readAllBytes();
        if (bytes.length == 0) {
            // the runtime maps it to a bad request (JAX-RS 4.2.4)
            throw new NoContentException("The XML entity is empty");
        }
        try {
            if (JAXBElement.class.equals(type)) {
                Class<?> declared = typeArgument(genericType);
                return unmarshaller(declared, mediaType).unmarshal(xmlReader(bytes), declared);
            }
            if (isRootElement(type)) {
                Object value = unmarshaller(type, mediaType).unmarshal(xmlReader(bytes));
                return value instanceof JAXBElement<?> element ? element.getValue() : value;
            }
            return unmarshaller(type, mediaType).unmarshal(xmlReader(bytes), type).getValue();
        } catch (XMLStreamException e) {
            throw new BadRequestException(e);
        } catch (UnmarshalException e) {
            throw new BadRequestException(e);
        } catch (JAXBException e) {
            throw new InternalServerErrorException(e);
        }
    }

    /**
     * A reader of an XML entity that resolves no DTD and no external entity: an entity of the
     * request cannot read local files or reach other hosts (XXE).
     */
    private static XMLStreamReader xmlReader(byte[] bytes) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return isJaxb(type) && XmlMediaTypes.isXml(mediaType);
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void writeTo(Object value, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                        MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream) throws IOException {
        try {
            Object root = value;
            Class<?> bound;
            if (value instanceof JAXBElement<?> element) {
                bound = element.getDeclaredType();
            } else {
                bound = value.getClass();
                if (!isRootElement(bound)) {
                    // an @XmlType without a root element: the element is named after the class
                    root = new JAXBElement(new QName(Introspector.decapitalize(bound.getSimpleName())), bound, value);
                }
            }
            Marshaller marshaller = context(bound, mediaType).createMarshaller();
            String charset = mediaType == null ? null : mediaType.getParameters().get(MediaType.CHARSET_PARAMETER);
            if (charset != null) {
                marshaller.setProperty(Marshaller.JAXB_ENCODING, charset);
            }
            marshaller.marshal(root, entityStream);
        } catch (JAXBException e) {
            throw new InternalServerErrorException(e);
        }
    }

    /**
     * Whether a class is bound by JAXB: its annotations come from the reflection SPI, so without
     * reflection a JAXB class must be introspected.
     */
    private static boolean isJaxb(Class<?> type) {
        if (JAXBElement.class.isAssignableFrom(type)) {
            return true;
        }
        AnnotationMetadata metadata = JaxRsReflection.get().annotationMetadata(type);
        return metadata.hasAnnotation(XmlRootElement.class) || metadata.hasAnnotation(XmlType.class);
    }

    private static boolean isRootElement(Class<?> type) {
        return JaxRsReflection.get().annotationMetadata(type).hasAnnotation(XmlRootElement.class);
    }

    private static Class<?> typeArgument(Type genericType) {
        return JaxRsReflection.get().argument(genericType).getFirstTypeVariable().<Class<?>>map(Argument::getType).orElse(Object.class);
    }

    private Unmarshaller unmarshaller(Class<?> type, @Nullable MediaType mediaType) throws JAXBException {
        return context(type, mediaType).createUnmarshaller();
    }

    /**
     * The context of a class: the one a context resolver of the application gives, else one created
     * for the class.
     */
    @SuppressWarnings("unchecked")
    private JAXBContext context(Class<?> type, @Nullable MediaType mediaType) throws JAXBException {
        // the ones of the server, else of the client configuration that reads or writes the entity
        Providers providers = clientProviders != null ? clientProviders
            : this.providers != null && this.providers.isPresent() ? this.providers.get() : null;
        ContextResolver<JAXBContext> resolver = providers == null ? null : providers.getContextResolver(JAXBContext.class, mediaType);
        if (resolver != null) {
            JAXBContext context = resolver.getContext(type);
            if (context != null) {
                return context;
            }
        }
        JAXBContext context = contexts.get(type);
        if (context == null) {
            context = JAXBContext.newInstance(type);
            contexts.put(type, context);
        }
        return context;
    }
}
