package io.micronaut.jaxrs.container

import io.micronaut.annotation.processing.test.AbstractTypeElementSpec

/**
 * A sub-resource with only locators is a resource (JAX-RS 3.1).
 */
class ResourceClassificationSpec extends AbstractTypeElementSpec {

    void "a sub-resource with only locators is a resource bean"() {
        when:
        def definition = buildBeanDefinition('test.Locators', '''
package test;

public class Locators {

    @jakarta.ws.rs.QueryParam("q")
    String q;

    @jakarta.ws.rs.Path("next")
    public Object next() {
        return this;
    }
}
''')

        then:
        definition != null
        definition.getScope().get() == io.micronaut.context.annotation.Prototype
    }
}
