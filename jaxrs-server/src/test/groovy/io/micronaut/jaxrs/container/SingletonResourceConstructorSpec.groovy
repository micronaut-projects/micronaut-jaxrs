package io.micronaut.jaxrs.container

import io.micronaut.annotation.processing.test.AbstractTypeElementSpec

/**
 * The constructor of a singleton resource: it is created once, without a request.
 */
class SingletonResourceConstructorSpec extends AbstractTypeElementSpec {

    void "a singleton resource reading the request in its constructor fails the compilation"() {
        when:
        buildBeanDefinition('test.SingletonResource', '''
package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;

@Path("/singleton")
@jakarta.inject.Singleton
class SingletonResource {
    public SingletonResource(@QueryParam("x") String x) {
    }

    @GET
    public String get() {
        return "";
    }
}
''')

        then:
        def e = thrown(RuntimeException)
        e.message.contains("A singleton resource cannot read values of the request in its constructor")
    }

    void "a singleton resource with @Context constructor parameters is a singleton bean"() {
        when:
        def definition = buildBeanDefinition('test.SingletonResource', '''
package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;

@Path("/singleton")
@jakarta.inject.Singleton
class SingletonResource {
    public SingletonResource(@Context UriInfo info) {
    }

    @GET
    public String get() {
        return "";
    }
}
''')

        then:
        definition.isSingleton()
        !definition.constructor.arguments[0].annotationMetadata.hasAnnotation(io.micronaut.context.annotation.Parameter)
    }
}
