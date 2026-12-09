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
package io.micronaut.jaxrs.container;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.RuntimeBeanDefinition;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.context.event.BeanInitializedEventListener;
import io.micronaut.context.event.BeanInitializingEvent;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.beans.BeanIntrospection;
import io.micronaut.core.type.Argument;
import io.micronaut.core.util.SupplierUtil;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.annotation.MutableAnnotationMetadata;
import io.micronaut.jaxrs.common.JaxRsRouteInterceptors;
import io.micronaut.jaxrs.common.reflect.JaxRsReflection;
import jakarta.inject.Singleton;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.WriterInterceptor;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The provider instances of the {@link Application}, its {@code getSingletons()} (JAX-RS 2.3.2):
 * each one becomes the bean of its class, replacing the one the annotation processors generated,
 * so the filters, interceptors, exception mappers, readers, writers, parameter converter
 * providers and context resolvers of the application are its instances. The Java SE bootstrap
 * registers them before the context starts, see {@link JaxRsSeBootstrapServer}; an application
 * that is a bean registers them once it is created. The resources and features of the
 * application are its instances too, see {@link JaxRsRuntimeRoutes} and {@link JaxRsFeatures}.
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Internal
@Singleton
final class JaxRsApplicationSingletons implements BeanCreatedEventListener<Application>, BeanInitializedEventListener<Object> {

    private static final List<Class<?>> PROVIDER_CONTRACTS = List.of(
        ContainerRequestFilter.class, ContainerResponseFilter.class,
        ReaderInterceptor.class, WriterInterceptor.class,
        ExceptionMapper.class, MessageBodyReader.class, MessageBodyWriter.class,
        ParamConverterProvider.class, ContextResolver.class
    );

    private final ApplicationContext context;
    // the classes registered with a reflective definition, which does not inject their @Context members
    private final Set<Class<?>> reflective = ConcurrentHashMap.newKeySet();
    private volatile @Nullable Boolean multiple;

    JaxRsApplicationSingletons(ApplicationContext context) {
        this.context = context;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Application onCreated(BeanCreatedEvent<Application> event) {
        Application application = event.getBean();
        if (multiple == null) {
            multiple = JaxRsApplications.isMultiple(context);
        }
        if (multiple) {
            // with several applications, each one keeps its instances, see JaxRsApplicationScope
            return application;
        }
        for (Object singleton : application.getSingletons()) {
            if (isProvider(singleton) && isRegistered(singleton.getClass())) {
                // registered by the Java SE bootstrap, which does not inject it: the
                // registered instance is injected once, here
                inject(context, context.getBean(singleton.getClass()));
            } else if (isProvider(singleton)) {
                // the @Context fields of the instance, like the ones of a bean of its class, also of
                // a class the annotation processors never saw, with reflection
                Object injected = inject(context, singleton);
                register(context, (Class<Object>) injected.getClass(), () -> injected);
            }
        }
        for (Class<?> type : application.getClasses()) {
            if (isProviderClass(type) && !context.containsBean(type)) {
                registerClass(type);
            }
        }
        return application;
    }

    /**
     * The {@code @Context} members of a provider registered with a reflective definition, once it
     * is injected, before its {@code @PostConstruct} methods run.
     */
    @Override
    public Object onInitialized(BeanInitializingEvent<Object> event) {
        Object bean = event.getBean();
        if (!reflective.isEmpty() && reflective.contains(bean.getClass())) {
            JaxRsReflection.get().injectFields(bean, jakarta.ws.rs.core.Context.class, t -> context.findBean(t).orElse(null));
        }
        return bean;
    }

    /**
     * Register the reflective definition of a provider class the annotation processors never saw:
     * its {@code @Context} members are injected once it is created, see {@link #onInitialized}.
     *
     * @param context    The context
     * @param definition The definition
     */
    static void registerReflective(ApplicationContext context, RuntimeBeanDefinition<?> definition) {
        context.getBean(JaxRsApplicationSingletons.class).reflective.add(definition.getBeanType());
        context.registerBeanDefinition(definition);
    }

    /**
     * Register a provider class the application lists that is not a bean (JAX-RS 2.3, 4.1.1): a
     * class the annotation processors never saw, which needs reflection, or an introspected class
     * that is not annotated with {@code @Provider}: a singleton created from its introspection.
     */
    private void registerClass(Class<?> type) {
        RuntimeBeanDefinition<?> definition = JaxRsReflection.get().beanDefinition(type);
        if (definition == null && registerIntrospected(context, type)) {
            return;
        }
        if (definition == null) {
            throw new IllegalStateException("The provider class " + type.getName() + " the application lists is not a bean: "
                + (JaxRsReflection.get().isReflective() ? "it cannot be instantiated"
                    : "annotate it with @Provider, or add io.micronaut.jaxrs:micronaut-jaxrs-reflection, which brings io.micronaut:micronaut-reflection, to the runtime classpath"));
        }
        registerReflective(context, definition);
    }

    static boolean isProviderClass(Class<?> type) {
        for (Class<?> contract : PROVIDER_CONTRACTS) {
            if (contract.isAssignableFrom(type)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Register an instance as the bean of its class, replacing the one the annotation processors
     * generated, with the annotations and the type arguments of the provider contracts of the
     * class, which select it, e.g. the exception type of an {@code ExceptionMapper}.
     */
    private static <T> void register(ApplicationContext context, Class<T> type, Supplier<T> instance) {
        BeanDefinition<T> generated = context.findBeanDefinition(type).orElse(null);
        RuntimeBeanDefinition.Builder<T> definition = RuntimeBeanDefinition.builder(type, instance)
            .singleton(true)
            .replaces(type)
            // the annotations of the replaced bean, else of the class, which is not a bean
            .annotationMetadata(MutableAnnotationMetadata.of(generated == null
                ? JaxRsRouteInterceptors.metadata(type) : generated.getAnnotationMetadata()));
        typeArguments(generated, type, definition);
        context.registerBeanDefinition(definition.build());
    }

    /**
     * Add to the definition of a provider instance the type arguments of the provider contracts
     * of its class, which select it, e.g. the exception type of an {@code ExceptionMapper}: the
     * ones of the generated bean, else resolved from the class.
     *
     * @param generated  The definition the annotation processors generated, {@code null} if none
     * @param type       The class
     * @param definition The definition of the instance
     * @param <T>        The type
     */
    static <T> void typeArguments(@Nullable BeanDefinition<T> generated, Class<T> type, RuntimeBeanDefinition.Builder<T> definition) {
        for (Class<?> contract : PROVIDER_CONTRACTS) {
            if (!contract.isAssignableFrom(type)) {
                continue;
            }
            List<Argument<?>> arguments = generated == null ? List.of() : generated.getTypeArguments(contract);
            if (arguments.isEmpty()) {
                Argument<?> resolved = JaxRsReflection.get().resolveGeneric(type, contract);
                arguments = resolved == null ? List.of() : List.of(resolved.getTypeParameters());
            }
            if (!arguments.isEmpty()) {
                definition.typeArguments(contract, arguments.toArray(Argument[]::new));
            }
        }
    }

    /**
     * The {@code @Context} fields of an instance, like the ones of a bean of its class, also of a
     * class the annotation processors never saw, with reflection.
     */
    static <T> T inject(ApplicationContext context, T instance) {
        T injected = context.inject(instance);
        JaxRsReflection.get().injectFields(injected, jakarta.ws.rs.core.Context.class, t -> context.findBean(t).orElse(null));
        return injected;
    }

    /**
     * Register a provider class that is not a bean, e.g. one not annotated with {@code @Provider},
     * from its introspection, without reflection: a singleton created with its constructor and
     * injected with its {@code @Context} members, with the annotations of the class and the type
     * arguments of the provider contracts it implements.
     *
     * @param context The context
     * @param type The provider class
     * @param <T> The type
     * @return Whether the class is introspected, and registered
     */
    static <T> boolean registerIntrospected(ApplicationContext context, Class<T> type) {
        BeanIntrospection<T> introspection = JaxRsReflection.get().introspection(type);
        if (introspection == null) {
            return false;
        }
        // with the @Context parameters of its constructor (JAX-RS 4.1.3)
        register(context, type, SupplierUtil.memoized(() -> inject(context,
            JaxRsReflection.get().instantiate(type, t -> context.findBean(t).orElse(null)))));
        return true;
    }

    static boolean isProvider(Object singleton) {
        for (Class<?> contract : PROVIDER_CONTRACTS) {
            if (contract.isInstance(singleton)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether an instance already is the bean of a class, e.g. registered by the Java SE bootstrap.
     */
    private boolean isRegistered(Class<?> type) {
        for (BeanDefinition<?> definition : context.getBeanDefinitions(type)) {
            if (definition instanceof RuntimeBeanDefinition<?> && definition.getBeanType() == type) {
                return true;
            }
        }
        return false;
    }
}
