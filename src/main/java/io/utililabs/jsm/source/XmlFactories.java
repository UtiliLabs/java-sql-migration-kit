package io.utililabs.jsm.source;

import java.lang.reflect.InvocationTargetException;
import java.util.function.Supplier;
import javax.xml.XMLConstants;
import javax.xml.stream.FactoryConfigurationError;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;

/** Isolate StAX from framework providers visible to an embedding application. */
public final class XmlFactories {
    private XmlFactories() {}

    public static XMLInputFactory input() throws XMLStreamException {
        XMLInputFactory factory=platform(XMLInputFactory.class,XMLInputFactory::newFactory);
        // Every XML input, including configuration and custom containers, must
        // have the same policy before a reader can consume even its prolog.
        try {
            require(factory,XMLInputFactory.IS_NAMESPACE_AWARE,true);
            require(factory,XMLInputFactory.SUPPORT_DTD,false);
            require(factory,XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,"");
            factory.setXMLResolver((publicId,systemId,baseUri,namespace)->{
                throw new XMLStreamException("XML_EXTERNAL_REF");
            });
            return factory;
        } catch (IllegalArgumentException | SecurityException unavailable) {
            throw new XMLStreamException("XML_PLATFORM_POLICY_REQUIRED");
        }
    }

    private static void require(XMLInputFactory factory,String property,boolean enabled) throws XMLStreamException {
        factory.setProperty(property,enabled);
        if (!Boolean.valueOf(enabled).equals(factory.getProperty(property)))
            throw new XMLStreamException("XML_PLATFORM_POLICY_REQUIRED");
    }

    public static XMLOutputFactory output() throws XMLStreamException {
        return platform(XMLOutputFactory.class,XMLOutputFactory::newFactory);
    }

    private static <T> T platform(Class<T> type,Supplier<T> legacy) throws XMLStreamException {
        try {
            try {
                // Java 9+ bypasses both service lookup and global JAXP properties.
                return type.cast(type.getMethod("newDefaultFactory").invoke(null));
            } catch (NoSuchMethodException java8) {
                // Java 8 uses the caller context for StAX discovery. Hide application
                // services only during creation and restore the original loader.
                Thread thread=Thread.currentThread();
                ClassLoader original=thread.getContextClassLoader();
                thread.setContextClassLoader(new ClassLoader(null) {});
                try { return legacy.get(); }
                finally { thread.setContextClassLoader(original); }
            }
        } catch (InvocationTargetException failure) {
            Throwable cause=failure.getCause();
            if (cause instanceof Error && !(cause instanceof FactoryConfigurationError)) throw (Error)cause;
            if (cause instanceof RuntimeException) throw (RuntimeException)cause;
            throw new XMLStreamException("XML_PLATFORM_FACTORY_REQUIRED");
        } catch (IllegalAccessException | FactoryConfigurationError | SecurityException unavailable) {
            throw new XMLStreamException("XML_PLATFORM_FACTORY_REQUIRED");
        }
    }
}
