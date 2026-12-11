package tools.jackson.module.blackbird.codegen;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.function.Supplier;

import tools.jackson.databind.util.NativeImageUtil;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.internal.CodecArguments;

/**
 * Where a module in STATIC linkage gets its codecs. A codec is HIDDEN, a
 * hidden class defined at run time that reaches the bean's members through
 * method handles and other values in its class data; or STATIC, an ordinary
 * class that links the bean's public members by name and takes its other
 * values from CodecArguments, so that it can be emitted at build time and
 * shipped. STATIC codecs are the classes shipped with the application at run
 * time, or classes emitted and defined on demand at build time and in tests.
 * Not API.
 */
@FunctionalInterface
public interface StaticCodecs
{
    /** The codec of the plan (an instance of its class), or null: the bean stays stock. */
    Object codec(Plan plan) throws ReflectiveOperationException;

    /**
     * A codec as Blackbird plans it: the key covers everything the class
     * bytes depend on, and the class name carries the bean name and a digest
     * of the key. linked: the classes the codec links (the bean, and the
     * declaring classes and descriptor types of its members).
     */
    record Plan(Class<?> beanClass, Direction direction, String key, String className,
            Supplier<byte[]> emitter, CodecArguments args, Class<?> base,
            Collection<Class<?>> linked)
    {
        /** The class bytes, or null when a method would be over the size limit. */
        public byte[] emitClass() {
            byte[] bytes = emitter.get();
            if (bytes != null) {
                CodegenDump.dump(className, bytes);
            }
            return bytes;
        }

        /**
         * A new codec of the given class, or null when it does not extend the
         * expected base or its class loader resolves a linked class to
         * another class than the plan's (its accesses would then fail, or
         * reach another class, after the bean's processing started). In a
         * native image every class has one definition.
         */
        public Object instantiate(Class<?> codecClass) throws ReflectiveOperationException {
            if (!base.isAssignableFrom(codecClass)) {
                return null;
            }
            if (!NativeImageUtil.isInNativeImage()) {
                for (Class<?> c : linked) {
                    while (c.isArray()) {
                        c = c.getComponentType();
                    }
                    if (!c.isPrimitive()
                            && Class.forName(c.getName(), false, codecClass.getClassLoader()) != c) {
                        String type = c.getName();
                        CodegenDebug.log(() -> direction + " prebaked codec of "
                                + beanClass.getName() + " not found: its class loader resolves "
                                + type + " to another class");
                        return null;
                    }
                }
            }
            return codecClass.getConstructor(CodecArguments.class).newInstance(args);
        }
    }

    // The classes an access to the member links: its owner and every type its
    // descriptor names (loader-constrained even where a value is only passed on).
    static void addLinked(Collection<Class<?>> linked, Member member) {
        linked.add(member.getDeclaringClass());
        if (member instanceof Executable e) {
            Collections.addAll(linked, e.getParameterTypes());
        }
        if (member instanceof Method m) {
            linked.add(m.getReturnType());
        } else if (member instanceof Field f) {
            linked.add(f.getType());
        }
    }
}
