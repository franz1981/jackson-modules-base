package tools.jackson.module.blackbird;

import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.module.blackbird.codegen.ClassFileEmitters;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.StaticCodecs;

/**
 * Generates, at build time, the codec classes that
 * {@link BlackbirdModule#withPrebakedCodecs()} uses at run time (Java 25 or
 * later): a class file for every codec Blackbird plans for the given types on
 * a copy of the given mapper. A run-time mapper that plans a bean differently
 * does not find its class, and the bean stays stock. Each class is also
 * defined and instantiated here, in a loader whose parent is the bean's, and
 * kept only if that works.
 *
 * @since 3.4
 */
public final class StaticCodecGenerator
{
    /**
     * The class files, by resource path, and the names of those classes
     * (which a native image must register for reflective instantiation),
     * each mapped to the class whose loader
     * {@link BlackbirdModule#withPrebakedCodecs()} loads it through: its bean
     * class (a builder-based reader's builder), or a Blackbird class for a
     * bean of the JDK. Each must be defined by that class's loader.
     */
    public record Result(Map<String, byte[]> files, Map<String, String> classNames) {}

    // A reached type (out of its containers) nested deeper than this is not
    // walked: a generic type whose property types grow (Node<T> with a
    // Node<List<T>> getter) would give the walk a new type forever.
    static final int MAX_WALK_DEPTH = 8;

    // A root whose walk reaches more types than this (property types that
    // grow in breadth) stops there and is reported.
    static final int MAX_WALKED_TYPES = 10_000;

    private StaticCodecGenerator() {}

    /**
     * Generates the codecs of the given types as a copy of {@code mapper} (with
     * Blackbird in place of any registered BlackbirdModule) resolves them, and
     * of the declared property types they reach (values of other run-time
     * types must be given as types). A type whose resolution fails, whose walk
     * reaches more than 10,000 types, or a hidden class, is passed to
     * {@code skipped} with the reason and costs only its own codecs. The
     * result does not depend on the order of the types.
     *
     * @throws IllegalStateException when this runtime cannot emit codecs (before Java 25)
     */
    public static Result generate(ObjectMapper mapper, Collection<? extends Type> types,
            BiConsumer<Type, String> skipped) {
        if (!ClassFileEmitters.available()) {
            throw new IllegalStateException("Prebaked Blackbird codecs need Java 25 or later"
                    + " at build time, and this runtime is Java " + Runtime.version(),
                    ClassFileEmitters.initFailure());
        }
        Definer definer = new Definer();
        ObjectMapper copy = mapper.rebuild()
                .addModule(new BlackbirdModule.PrebakedModule(definer)).build();
        for (Type type : types) {
            try {
                JavaType javaType = copy.constructType(type);
                if (javaType.getRawClass().isHidden()) {
                    // Its name differs from one JVM to the next.
                    skipped.accept(type, "hidden class");
                    continue;
                }
                copy._serializationContext().findRootValueSerializer(javaType);
                if (!walk(copy, javaType)) {
                    skipped.accept(type, "reaches more than " + MAX_WALKED_TYPES + " types");
                    continue;
                }
                // Last: a deserializer that fails must not keep the property
                // types from the walk.
                copy._deserializationContext().findRootValueDeserializer(javaType);
            } catch (Throwable e) {
                // A bad root costs only its own codecs; the JVM's own errors
                // other than stack overflow are rethrown.
                if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
                    throw e;
                }
                String why;
                try {
                    why = e.toString();
                } catch (Throwable t) { // user code too
                    why = e.getClass().getName();
                }
                skipped.accept(type, "failed: " + why);
            }
        }
        synchronized (definer) {
            return new Result(Collections.unmodifiableMap(new TreeMap<>(definer._files)),
                    Collections.unmodifiableMap(new TreeMap<>(definer._defined)));
        }
    }

    // A bean serializer finds the serializer of a non-final property type
    // only when it first writes a value (deserializers resolve theirs
    // eagerly), so those of the declared property types are resolved here,
    // transitively, as run time would for values of exactly those types.
    // Each root walks alone, so what it reaches does not depend on the other
    // roots. False when it reaches too many types.
    private static boolean walk(ObjectMapper copy, JavaType root) {
        Set<JavaType> seen = new HashSet<>();
        Deque<JavaType> reached = new ArrayDeque<>();
        if (root.isContainerType() || root.isReferenceType()) {
            // A container serializer has no bean properties: its content
            // (or referenced) type is reached as if it were a property's.
            enqueue(root, seen, reached);
        } else {
            seen.add(root);
            enqueuePropertyTypes(copy, root, seen, reached);
        }
        while (!reached.isEmpty()) {
            if (seen.size() > MAX_WALKED_TYPES) {
                return false;
            }
            JavaType javaType = reached.poll();
            try {
                copy._serializationContext().findValueSerializer(javaType);
                enqueuePropertyTypes(copy, javaType, seen, reached);
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError && !(e instanceof StackOverflowError)) {
                    throw e;
                }
                // Not a root: what fails here fails the same way at run time.
                CodegenDebug.log(() -> "prebake: no serializer for reached type "
                        + javaType + ": " + e);
            }
        }
        return true;
    }

    private static void enqueuePropertyTypes(ObjectMapper copy, JavaType beanType,
            Set<JavaType> seen, Deque<JavaType> reached) {
        Iterator<PropertyWriter> props =
                copy._serializationContext().findValueSerializer(beanType).properties();
        while (props.hasNext()) {
            enqueue(props.next().getType(), seen, reached);
        }
    }

    // Containers are seen too: a container that contains itself ends here.
    private static void enqueue(JavaType type, Set<JavaType> seen, Deque<JavaType> reached) {
        if (type == null || type.isPrimitive() || type.hasRawClass(Object.class)
                || !seen.add(type)) {
            return;
        }
        if (type.isContainerType()) {
            enqueue(type.getContentType(), seen, reached);
        } else if (type.isReferenceType()) {
            enqueue(type.getReferencedType(), seen, reached);
        } else if (deeperThan(type, MAX_WALK_DEPTH)) {
            CodegenDebug.log(() -> "prebake: not walking " + type + ": nested deeper than "
                    + MAX_WALK_DEPTH);
        } else {
            reached.add(type);
        }
    }

    // Whether type nests more than max levels of type arguments, content and
    // referenced types (the type itself is level 1); recursion is bounded by max.
    private static boolean deeperThan(JavaType type, int max) {
        if (max <= 0) {
            return true;
        }
        for (JavaType p : type.getBindings().getTypeParameters()) {
            if (deeperThan(p, max - 1)) {
                return true;
            }
        }
        JavaType content = type.getContentType();
        if (content != null && deeperThan(content, max - 1)) {
            return true;
        }
        JavaType referenced = type.getReferencedType();
        return referenced != null && deeperThan(referenced, max - 1);
    }

    // Emits the class of each plan once, and keeps it once it is known to be
    // usable here. The copy keeps stock codecs: a plan takes any bean
    // (de)serializer as a child's.
    private static final class Definer implements StaticCodecs
    {
        final Map<String, String> _defined = new TreeMap<>();
        final Map<String, byte[]> _files = new TreeMap<>();

        @Override
        public synchronized Object codec(Plan plan) throws ReflectiveOperationException {
            if (_defined.containsKey(plan.className())) {
                return null;
            }
            byte[] bytes = plan.emitClass();
            // Over the size limit, or a hidden bean (whose name differs from
            // one JVM to the next): stock here, and at run time.
            if (bytes != null && !plan.beanClass().isHidden()
                    && plan.instantiate(new CodecLoader(plan.beanClass().getClassLoader())
                            .define(plan.className(), bytes)) != null) {
                _defined.put(plan.className(),
                        PrebakedCodecs.lookupClass(plan.beanClass()).getName());
                _files.put(plan.className().replace('.', '/') + ".class", bytes);
            }
            return null;
        }
    }

    // Sees the bean's classes first, then Blackbird's (and so Jackson's).
    private static final class CodecLoader extends ClassLoader
    {
        CodecLoader(ClassLoader beanLoader) {
            super("blackbird-prebaked-codec", beanLoader);
            PrebakedCodecs.exportInternal(this);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            return Class.forName(name, false, BlackbirdModule.class.getClassLoader());
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
