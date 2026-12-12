package tools.jackson.module.afterburner.ser;

import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.ser.BeanPropertyWriter;

public final class ObjectMethodPropertyWriter
    extends OptimizedBeanPropertyWriter<ObjectMethodPropertyWriter>
{
    private static final long serialVersionUID = 1L;

    public ObjectMethodPropertyWriter(BeanPropertyWriter src, BeanPropertyAccessor acc, int index,
            ValueSerializer<Object> ser) {
        super(src, acc, index, ser);
    }

    protected ObjectMethodPropertyWriter(ObjectMethodPropertyWriter base, PropertyName name) {
        super(base, name);
    }

    @Override
    protected BeanPropertyWriter _new(PropertyName newName) {
        return new ObjectMethodPropertyWriter(this, newName);
    }

    @Override
    public BeanPropertyWriter withSerializer(ValueSerializer<Object> ser) {
        return new ObjectMethodPropertyWriter(this, _propertyAccessor, _propertyIndex, ser);
    }

    @Override
    public ObjectMethodPropertyWriter withAccessor(BeanPropertyAccessor acc) {
        if (acc == null) throw new IllegalArgumentException();
        return new ObjectMethodPropertyWriter(this, acc, _propertyIndex, _serializer);
    }

    /*
    /**********************************************************************
    /* Overrides
    /**********************************************************************
     */

    @Override
    protected Object _getValue(Object bean) throws Exception {
        if (!broken) {
            try {
                return _propertyAccessor.objectGetter(bean, _propertyIndex);
            } catch (IllegalAccessError | SecurityException e) {
                // Retry a failed access instruction, never a failure thrown by the getter.
                StackTraceElement[] frames = e.getStackTrace();
                if (frames.length == 0 || !frames[0].getClassName().equals(_propertyAccessor.getClass().getName())) {
                    throw e;
                }
                _reportProblem(bean, e);
            }
        }
        return super._getValue(bean);
    }
}
