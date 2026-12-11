package tools.jackson.module.blackbird.internal;

import tools.jackson.databind.deser.bean.BeanDeserializer;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer;
import tools.jackson.databind.ser.bean.BeanSerializerBase;

/**
 * The constructor argument of a STATIC codec: the stock (de)serializer it
 * copies, and by position the data a HIDDEN codec reads from its class data.
 * Not API.
 */
public final class CodecArguments
{
    private final Object _source;
    private final BeanPropertyMap _beanProperties;
    private final String _layout;
    private final Object[] _data;

    public CodecArguments(Object source, BeanPropertyMap beanProperties, String layout,
            Object[] data) {
        _source = source;
        _beanProperties = beanProperties;
        _layout = layout;
        _data = data;
    }

    // Called by the generated constructors.

    public BeanSerializerBase writerSource() {
        return (BeanSerializerBase) _source;
    }

    public BeanDeserializer readerSource() {
        return (BeanDeserializer) _source;
    }

    public BuilderBasedDeserializer builderSource() {
        return (BuilderBasedDeserializer) _source;
    }

    public BeanPropertyMap beanProperties() {
        return _beanProperties;
    }

    public String layout() {
        return _layout;
    }

    public Object data(int index) {
        return _data[index];
    }
}
