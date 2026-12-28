package io.micronaut.jaxrs.processor

import io.micronaut.annotation.processing.test.AbstractTypeElementSpec
import io.micronaut.inject.ast.ClassElement

/**
 * The constructor JAX-RS creates a resource with per request (JAX-RS 3.1.2).
 */
class ResourceConstructorSpec extends AbstractTypeElementSpec {

    void "a constructor with a parameter that cannot be resolved is not selected"() {
        when:
        def constructor = buildClassElement('''
package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;

@Path("/mixedctor")
class MixedResource {
    public MixedResource() {
    }

    public MixedResource(@QueryParam("x") String x) {
    }

    public MixedResource(@QueryParam("x") String x, String y, String z) {
    }

    @GET
    public String get() {
        return "";
    }
}
''') { ClassElement type -> JaxRsResources.requestConstructor(type) }

        then:
        constructor.parameters.length == 1
    }

    void "a constructor with a parameter that may be a bean is selected"() {
        when:
        def constructor = buildClassElement('''
package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;

@Path("/beanctor")
class BeanResource {
    public BeanResource(@QueryParam("x") String x) {
    }

    public BeanResource(@QueryParam("x") String x, Service service) {
    }

    @GET
    public String get() {
        return "";
    }
}

@jakarta.inject.Singleton
class Service {
}
''') { ClassElement type -> JaxRsResources.requestConstructor(type) }

        then:
        constructor.parameters.length == 2
    }

    void "a provider keeps the scope it declares"() {
        when:
        def definition = buildBeanDefinition('test.TestProvider', '''
package test;

import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;

@Provider
@io.micronaut.context.annotation.Prototype
public class TestProvider implements ContextResolver<String> {
    @Override
    public String getContext(Class<?> type) {
        return "";
    }
}
''')

        then:
        !definition.isSingleton()
        definition.getScope().get() == io.micronaut.context.annotation.Prototype
    }

    void "a provider registered by its class is introspected with its widest @Context constructor"() {
        when:
        def introspection = buildBeanIntrospection('test.TestFilter', '''
package test;

import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Configuration;

public class TestFilter implements ClientRequestFilter {
    public TestFilter() {
    }

    public TestFilter(@Context Configuration configuration) {
    }

    @Override
    public void filter(ClientRequestContext context) {
    }
}
''')

        then:
        introspection.constructorArguments.length == 1
    }
}
