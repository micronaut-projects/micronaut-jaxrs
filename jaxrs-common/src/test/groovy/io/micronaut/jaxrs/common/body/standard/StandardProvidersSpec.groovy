package io.micronaut.jaxrs.common.body.standard

import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.MultivaluedHashMap
import jakarta.ws.rs.core.MultivaluedMap
import jakarta.ws.rs.core.NoContentException
import spock.lang.Specification

import java.lang.annotation.Annotation

class StandardProvidersSpec extends Specification {

    static final Annotation[] NONE = new Annotation[0]

    void "a short is read as a short"() {
        expect:
        new JaxRsNumberMessageBodyReaderWriter<Short>().readFrom(Short, Short, NONE, MediaType.TEXT_PLAIN_TYPE, null,
                new ByteArrayInputStream("12".bytes)) == (short) 12
    }

    void "a character is written in the charset"() {
        given:
        def out = new ByteArrayOutputStream()

        when:
        new JaxRsCharacterMessageBodyReaderWriter().writeTo('é' as Character, Character, Character, NONE,
                MediaType.TEXT_PLAIN_TYPE.withCharset("UTF-8"), null, out)

        then:
        new String(out.toByteArray(), "UTF-8") == "é"
    }

    void "an empty boolean is no content"() {
        when:
        new JaxRsBooleanMessageBodyReaderWriter().readFrom(Boolean, Boolean, NONE, MediaType.TEXT_PLAIN_TYPE, null,
                new ByteArrayInputStream(new byte[0]))

        then:
        thrown(NoContentException)
    }

    void "a number and a boolean are written in the charset of the media type"() {
        given:
        def utf16 = MediaType.TEXT_PLAIN_TYPE.withCharset("UTF-16")
        def number = new ByteArrayOutputStream()
        def bool = new ByteArrayOutputStream()

        when:
        new JaxRsNumberMessageBodyReaderWriter<Integer>().writeTo(12, Integer, Integer, NONE, utf16, null, number)
        new JaxRsBooleanMessageBodyReaderWriter().writeTo(true, Boolean, Boolean, NONE, utf16, null, bool)

        then:
        new String(number.toByteArray(), "UTF-16") == "12"
        new String(bool.toByteArray(), "UTF-16") == "true"
    }

    void "a number is written without a media type"() {
        given:
        def out = new ByteArrayOutputStream()

        when:
        new JaxRsNumberMessageBodyReaderWriter<Long>().writeTo(5L, Long, Long, NONE, null, null, out)

        then:
        out.toString("UTF-8") == "5"
    }

    void "only the standard number types are numbers of the provider"() {
        expect:
        new JaxRsNumberMessageBodyReaderWriter<Integer>().isReadable(Integer, Integer, NONE, MediaType.TEXT_PLAIN_TYPE)
        !new JaxRsNumberMessageBodyReaderWriter<Integer>().isReadable(java.util.concurrent.atomic.AtomicInteger,
                java.util.concurrent.atomic.AtomicInteger, NONE, MediaType.TEXT_PLAIN_TYPE)
    }

    void "each form map reader reads the map of its value type"() {
        given:
        def strings = new jakarta.ws.rs.core.GenericType<MultivaluedMap<String, String>>() {}.type
        def objects = new jakarta.ws.rs.core.GenericType<MultivaluedMap<String, Object>>() {}.type
        def form = MediaType.APPLICATION_FORM_URLENCODED_TYPE
        def stringReader = new JaxRsMultivaluedStringStringMapMessageBodyReader()
        def objectReader = new JaxRsMultivaluedStringObjectMapMessageBodyReader()

        expect:
        stringReader.isReadable(MultivaluedMap, strings, NONE, form)
        !stringReader.isReadable(MultivaluedMap, objects, NONE, form)
        objectReader.isReadable(MultivaluedMap, objects, NONE, form)
        !objectReader.isReadable(MultivaluedMap, strings, NONE, form)
        !stringReader.isReadable(MultivaluedMap, new jakarta.ws.rs.core.GenericType<MultivaluedMap<Integer, String>>() {}.type, NONE, form)
        !objectReader.isReadable(MultivaluedMap, new jakarta.ws.rs.core.GenericType<MultivaluedMap<Integer, Object>>() {}.type, NONE, form)
        stringReader.isReadable(MultivaluedMap, MultivaluedMap, NONE, form)
        objectReader.isReadable(MultivaluedMap, MultivaluedMap, NONE, form)
    }

    void "the text and form readers do not close the entity stream"() {
        given:
        boolean closed = false
        def stream = { String text ->
            new ByteArrayInputStream(text.bytes) {
                @Override
                void close() {
                    closed = true
                }
            }
        }

        when:
        def number = new JaxRsNumberMessageBodyReaderWriter<Integer>().readFrom(Integer, Integer, NONE, MediaType.TEXT_PLAIN_TYPE, null, stream("12"))
        def form = new JaxRsMultivaluedStringStringMapMessageBodyReader().readFrom((Class) MultivaluedMap, MultivaluedMap, NONE,
                MediaType.APPLICATION_FORM_URLENCODED_TYPE, null, stream("a=b"))

        then:
        number == 12
        form.getFirst("a") == "b"
        !closed
    }

    void "a form of objects is written"() {
        given:
        def map = new MultivaluedHashMap<String, Object>()
        map.add("a", 1)
        map.add("b", "x y")
        def out = new ByteArrayOutputStream()

        when:
        new JaxRsMultivaluedMapMessageBodyWriter().writeTo((MultivaluedHashMap) map, MultivaluedHashMap, MultivaluedHashMap, NONE,
                MediaType.APPLICATION_FORM_URLENCODED_TYPE, null, out)

        then:
        out.toString("UTF-8") == "a=1&b=x%20y"
    }

    void "the stream of a failed write is closed"() {
        given:
        boolean closed = false
        def input = new ByteArrayInputStream("abc".bytes) {
            @Override
            void close() {
                closed = true
            }
        }
        def out = new OutputStream() {
            @Override
            void write(int b) {
                throw new IOException("broken")
            }
        }

        when:
        new JaxRsInputStreamMessageBodyWriter<InputStream>().writeTo(input, InputStream, InputStream, NONE,
                MediaType.APPLICATION_OCTET_STREAM_TYPE, null, out)

        then:
        thrown(IOException)
        closed
    }

    void "a malformed form is a bad request"() {
        when:
        reader.readFrom(MultivaluedMap, MultivaluedMap, NONE, MediaType.APPLICATION_FORM_URLENCODED_TYPE, null,
                new ByteArrayInputStream("x=%ZZ".bytes))

        then:
        thrown(jakarta.ws.rs.BadRequestException)

        where:
        reader << [new JaxRsMultivaluedStringStringMapMessageBodyReader(), new JaxRsMultivaluedStringObjectMapMessageBodyReader()]
    }

    void "a malformed number is a bad request"() {
        when:
        new JaxRsNumberMessageBodyReaderWriter<Integer>().readFrom(Integer, Integer, NONE, MediaType.TEXT_PLAIN_TYPE, null,
                new ByteArrayInputStream("abc".bytes))

        then:
        thrown(jakarta.ws.rs.BadRequestException)
    }

    void "an unsupported charset of a text entity is a bad request"() {
        when:
        reader.readFrom(type, type, NONE, MediaType.valueOf(mediaType), null, new ByteArrayInputStream("1".bytes))

        then:
        thrown(jakarta.ws.rs.BadRequestException)

        where:
        reader                                           | type           | mediaType
        new JaxRsStringMessageBodyReaderWriter()         | String         | "text/plain;charset=bogus"
        new JaxRsNumberMessageBodyReaderWriter<Integer>() | Integer        | "text/plain;charset=bogus"
        new JaxRsCharacterMessageBodyReaderWriter()      | Character      | "text/plain;charset=bogus"
        new JaxRsBooleanMessageBodyReaderWriter()        | Boolean        | "text/plain;charset=b@d"
        new JaxRsMultivaluedStringStringMapMessageBodyReader() | MultivaluedMap | "application/x-www-form-urlencoded;charset=bogus"
    }

    void "a form entity is decoded in its charset"() {
        when:
        MultivaluedMap<String, ?> map = reader.readFrom(MultivaluedMap, MultivaluedMap, NONE,
                MediaType.valueOf("application/x-www-form-urlencoded;charset=ISO-8859-1"), null,
                new ByteArrayInputStream("name=café".getBytes("ISO-8859-1")))

        then:
        map.getFirst("name") == "café"

        where:
        reader << [new JaxRsMultivaluedStringStringMapMessageBodyReader(), new JaxRsMultivaluedStringObjectMapMessageBodyReader()]
    }

    void "a Reader is written without closing the entity stream and closed when the write fails"() {
        given:
        boolean outClosed = false
        def out = new ByteArrayOutputStream() {
            @Override
            void close() {
                outClosed = true
            }
        }
        boolean readerClosed = false
        def reader = new StringReader("abc") {
            @Override
            void close() {
                readerClosed = true
            }
        }

        when:
        new JaxRsReaderMessageBodyWriter().writeTo(reader, Reader, Reader, NONE, MediaType.TEXT_PLAIN_TYPE, new MultivaluedHashMap<String, Object>(), out)

        then:
        out.toString("UTF-8") == "abc"
        !outClosed
        readerClosed

        when:
        readerClosed = false
        reader = new StringReader("abc") {
            @Override
            void close() {
                readerClosed = true
            }
        }
        def failing = new OutputStream() {
            @Override
            void write(int b) throws IOException {
                throw new IOException("broken")
            }
        }
        new JaxRsReaderMessageBodyWriter().writeTo(reader, Reader, Reader, NONE, MediaType.TEXT_PLAIN_TYPE, new MultivaluedHashMap<String, Object>(), failing)

        then:
        thrown(IOException)
        readerClosed
    }
}
