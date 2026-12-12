package tools.jackson.module.blackbird;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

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
     * types must be given as types; a reached type nested more than 8 levels
     * deep is not walked). Passed to {@code skipped} with the reason, once
     * per reason: a type that is a hidden class; a type whose serializer
     * (with the walk) or deserializer fails to resolve, which costs it only
     * that side's codecs; a type whose walk reaches more than 10,000 types;
     * and the type during whose resolution Blackbird planned a codec that is
     * not generated (a hidden class, a method over the size limit, a class
     * that does not work in this JVM). The result does not depend on the
     * order of the types.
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
            Set<String> why = new LinkedHashSet<>();
            JavaType[] javaType = new JavaType[1];
            attempt(why, () -> {
                javaType[0] = copy.constructType(type);
                // Its name differs from one JVM to the next.
                return javaType[0].getRawClass().isHidden() ? "hidden class" : null;
            });
            if (why.isEmpty()) {
                // Each side alone: one that fails costs only its own codecs.
                attempt(why, () -> {
                    copy._serializationContext().findRootValueSerializer(javaType[0]);
                    return walk(copy, javaType[0]) ? null
                            : "reaches more than " + MAX_WALKED_TYPES + " types";
                });
                attempt(why, () -> {
                    copy._deserializationContext().findRootValueDeserializer(javaType[0]);
                    return null;
                });
            }
            why.addAll(definer.dropped());
            // Outside the attempts: a callback that throws is called once.
            for (String reason : why) {
                skipped.accept(type, reason);
            }
        }
        synchronized (definer) {
            return new Result(Collections.unmodifiableMap(new TreeMap<>(definer._files)),
                    Collections.unmodifiableMap(new TreeMap<>(definer._defined)));
        }
    }

    // Adds why the step failed, if it did (its reason, or the failure).
    private static void attempt(Set<String> why, Supplier<String> step) {
        try {
            String reason = step.get();
            if (reason != null) {
                why.add(reason);
            }
        } catch (Throwable e) {
            why.add(failed(e));
        }
    }

    // A failure costs only the codecs concerned; the JVM's own errors other
    // than a stack overflow, also from a codec's constructor, propagate.
    private static String failed(Throwable e) {
        Throwable t = (e instanceof InvocationTargetException && e.getCause() != null)
                ? e.getCause() : e;
        if (t instanceof VirtualMachineError vme && !(t instanceof StackOverflowError)) {
            throw vme;
        }
        try {
            return "failed: " + e;
        } catch (Throwable x) { // user code too
            return "failed: " + e.getClass().getName();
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
                // Not a root: what fails here fails the same way at run time.
                String why = failed(e);
                CodegenDebug.log(() -> "prebake: no serializer for reached type "
                        + javaType + ": " + why);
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
    // usable here. It returns no codec, so the copy keeps the stock
    // (de)serializers: a STATIC plan takes any bean (de)serializer as a
    // child's, so a plan is the same whether its children were planned first
    // or not.
    private static final class Definer implements StaticCodecs
    {
        final Map<String, String> _defined = new TreeMap<>();
        final Map<String, byte[]> _files = new TreeMap<>();
        // The planned codecs not generated since the last dropped(), and why.
        private final List<String> _dropped = new ArrayList<>();

        @Override
        public synchronized Object codec(Plan plan) {
            if (_defined.containsKey(plan.className())) {
                return null;
            }
            String why = null;
            try {
                byte[] bytes;
                if (plan.beanClass().isHidden()) {
                    // Its name differs from one JVM to the next.
                    why = "hidden class";
                } else if ((bytes = plan.emitClass()) == null) {
                    why = "a method over the size limit";
                } else if (plan.instantiate(new CodecLoader(plan.beanClass().getClassLoader())
                        .define(plan.className(), bytes)) == null) {
                    why = "its class loader resolves a class it links to another class";
                } else {
                    _defined.put(plan.className(),
                            PrebakedCodecs.lookupClass(plan.beanClass()).getName());
                    _files.put(plan.className().replace('.', '/') + ".class", bytes);
                }
            } catch (Throwable e) {
                why = failed(e);
            }
            if (why != null) {
                _dropped.add("no " + plan.direction() + " codec for " + plan.beanClass().getName()
                        + ": " + why);
            }
            return null;
        }

        synchronized List<String> dropped() {
            List<String> list = List.copyOf(_dropped);
            _dropped.clear();
            return list;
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
