package tools.jackson.module.afterburner.deser;

import java.util.logging.Level;
import java.util.logging.Logger;

import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.impl.MethodProperty;
import tools.jackson.databind.introspect.AnnotatedMethod;

final class ObjectPropertySetter implements MethodProperty.ValueSetter {
    private final BeanPropertyMutator mutator;
    private final int index;
    private final boolean field;
    private final Class<?> valueType;
    private volatile boolean disabled;

    private ObjectPropertySetter(BeanPropertyMutator mutator, int index, boolean field, Class<?> valueType) {
        this.mutator = mutator;
        this.index = index;
        this.field = field;
        this.valueType = valueType;
    }

    static SettableBeanProperty bind(SettableBeanProperty src, BeanPropertyMutator mutator, int index,
            boolean field) {
        if (mutator == null || !(src instanceof MethodProperty prop) || prop.hasValueSetter()) {
            return src;
        }
        Class<?> valueType = field ? prop.getMember().getRawType()
                : ((AnnotatedMethod) prop.getMember()).getRawParameterType(0);
        return prop.withValueSetter(new ObjectPropertySetter(mutator, index, field, valueType));
    }

    @Override
    public boolean trySet(DeserializationContext ctxt, Object bean, Object value) {
        if (disabled || (value != null && !valueType.isInstance(value))) {
            return false;
        }
        try {
            if (field) {
                mutator.objectField(ctxt, bean, index, value);
            } else {
                mutator.objectSetter(ctxt, bean, index, value);
            }
            return true;
        } catch (IllegalAccessError | SecurityException e) {
            // Access errors from inside a user's setter must never retry the assignment.
            StackTraceElement[] frames = e.getStackTrace();
            if (frames.length == 0 || !frames[0].getClassName().equals(mutator.getClass().getName())) {
                throw e;
            }
            disabled = true;
            Logger.getLogger(BeanPropertyMutator.class.getName()).log(Level.WARNING,
                    "Disabling Afterburner property #" + index + " on " + bean.getClass().getName(), e);
            return false;
        }
    }
}
