package tools.jackson.module.blackbird.prebaked;

import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.databind.type.CollectionLikeType;
import tools.jackson.databind.type.TypeBindings;
import tools.jackson.databind.type.TypeFactory;
import tools.jackson.databind.type.TypeModifier;
import tools.jackson.module.blackbird.StaticCodecGenerator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * StaticCodecGenerator.generate accepts any type: a root it cannot give a
 * codec gets none, and never fails the call. One test per category; each
 * also passes {@link GenerateModels.Good}, which must keep its two codecs.
 */
public class GenerateAnyTypeTest
{
    private static final String GOOD = GenerateModels.Good.class.getName();

    // This test's reports, of every generation; a second reason for a type
    // is appended.
    private final Map<Type, String> skipped = new LinkedHashMap<>();

    private List<String> generate(Type... roots) {
        return generate(JsonMapper.builder().build(), roots);
    }

    private List<String> generate(ObjectMapper mapper, Type... roots) {
        List<Type> types = new ArrayList<>(List.of(roots));
        types.add(GenerateModels.Good.class);
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(mapper, types,
                (type, reason) -> skipped.merge(type, reason.lines().findFirst().orElse(""),
                        (a, b) -> a + "; " + b));
        List<String> beans = List.copyOf(r.classNames().values());
        assertEquals(2, beans.stream().filter(GOOD::equals).count(), "Good: " + beans);
        return beans;
    }

    private static void assertOnlyGood(List<String> beans) {
        assertEquals(List.of(GOOD, GOOD), beans);
    }

    // As for a List<Bean> root, the element bean of an array root is reached
    // (its writer too, which the array root's serializer does not resolve).
    @Test
    public void arrayOfBeans() {
        String only = GenerateModels.ArrayOnly.class.getName();
        assertEquals(List.of(only, GOOD, only, GOOD), generate(GenerateModels.ArrayOnly[].class));
    }

    @Test
    public void typeThatFailsToIntrospect() throws Exception {
        Class<?> broken = new HidingLoader().loadClass(GenerateModels.HasMissing.class.getName());
        assertNotSame(GenerateModels.HasMissing.class, broken);
        assertOnlyGood(generate(broken));
        assertTrue(skipped.containsKey(broken), skipped.toString());
    }

    // Its name differs from one JVM to the next: no class can be shipped for it.
    @Test
    public void hiddenClass() throws Exception {
        Class<?> hidden = hiddenGood();
        assertTrue(hidden.isHidden());
        assertOnlyGood(generate(hidden));
        assertEquals(Map.of(hidden, "hidden class"), skipped);
    }

    // Nor when it is reached: here as the element type of a root collection,
    // which is reported with both codecs.
    @Test
    public void hiddenClassReached() throws Exception {
        Class<?> hidden = hiddenGood();
        JavaType list = TypeFactory.createDefaultInstance().constructCollectionType(List.class,
                hidden);
        assertOnlyGood(generate(list));
        assertEquals(Map.of(list, "no SERIALIZER codec for " + hidden.getName() + ": hidden class; "
                + "no DESERIALIZER codec for " + hidden.getName() + ": hidden class"), skipped);
    }

    // A callback that throws is called once, and its exception propagates.
    @Test
    public void throwingCallbackCalledOnce() throws Exception {
        Class<?> hidden = hiddenGood();
        List<String> reasons = new ArrayList<>();
        IllegalStateException thrown = new IllegalStateException("callback");
        assertSame(thrown, assertThrows(IllegalStateException.class,
                () -> StaticCodecGenerator.generate(JsonMapper.builder().build(), List.of(hidden),
                        (type, reason) -> {
                            reasons.add(reason);
                            throw thrown;
                        })));
        assertEquals(List.of("hidden class"), reasons);
    }

    public static class Boom {
        public int b;
    }

    // An Error whose description (user code too) throws.
    @Test
    public void errorWhoseDescriptionThrows() {
        AssertionError undescribable = new AssertionError() {
            private static final long serialVersionUID = 1L;

            @Override
            public String toString() {
                throw new IllegalStateException("no description");
            }
        };
        TypeModifier boom = new TypeModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public JavaType modifyType(JavaType type, Type jdkType, TypeBindings bindings,
                    TypeFactory f) {
                if (type.hasRawClass(Boom.class)) {
                    throw undescribable;
                }
                return type;
            }
        };
        assertOnlyGood(generate(JsonMapper.builder().addTypeModifier(boom).build(), Boom.class));
        assertEquals(Map.of(Boom.class, "failed: " + undescribable.getClass().getName()), skipped);
    }

    public static class Reached {
        public int r;
    }

    public static class HasReached {
        public Reached getReached() {
            return null;
        }
    }

    // User code that throws a checked exception (as Kotlin code can), for a
    // root (Boom) and for a type only reached from a root (Reached).
    @Test
    public void checkedExceptionFromUserCode() {
        ValueSerializerModifier throwing = new ValueSerializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public ValueSerializer<?> modifySerializer(SerializationConfig config,
                    BeanDescription.Supplier beanDesc, ValueSerializer<?> serializer) {
                Class<?> c = beanDesc.getBeanClass();
                return (c == Boom.class || c == Reached.class)
                        ? sneakyThrow(new Exception("checked " + c.getSimpleName())) : serializer;
            }
        };
        List<String> beans = generate(JsonMapper.builder()
                .addModule(new SimpleModule().setSerializerModifier(throwing)).build(),
                Boom.class, HasReached.class);
        assertEquals(Map.of(Boom.class, "failed: java.lang.Exception: checked Boom"), skipped);
        // Boom's deserializer does not fail: its reader is generated.
        assertTrue(beans.contains(Boom.class.getName()), beans.toString());
        assertTrue(beans.contains(HasReached.class.getName()), beans.toString());
        assertFalse(beans.contains(Reached.class.getName()), beans.toString());
    }

    // A root whose deserializer fails still has the property types of its
    // serializer walked: each side costs only its own codecs.
    @Test
    public void rootWhoseDeserializerFails() {
        ValueDeserializerModifier throwing = new ValueDeserializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                    BeanDescription.Supplier beanDesc, ValueDeserializer<?> deserializer) {
                if (beanDesc.getBeanClass() == HasReached.class) {
                    throw new IllegalStateException("no deserializer");
                }
                return deserializer;
            }
        };
        List<String> beans = generate(JsonMapper.builder()
                .addModule(new SimpleModule().setDeserializerModifier(throwing)).build(),
                HasReached.class);
        assertEquals(Map.of(HasReached.class, "failed: java.lang.IllegalStateException: no deserializer"),
                skipped);
        assertTrue(beans.contains(Reached.class.getName()), beans.toString());
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> ValueSerializer<?> sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    public static class Late {
        public int l;
    }

    // Keeps the build mapper's context it is contextualized with.
    public static class KeepsContext extends ValueSerializer<Object> {
        static SerializationContext kept;

        @Override
        public ValueSerializer<?> createContextual(SerializationContext ctxt, BeanProperty property) {
            kept = ctxt;
            return this;
        }

        @Override
        public void serialize(Object value, JsonGenerator g, SerializationContext ctxt) {
            g.writeNull();
        }
    }

    public static class Keeps {
        @JsonSerialize(using = KeepsContext.class)
        public Object k;
    }

    // The result does not change when user code resolves another bean on the
    // build mapper after generate returned.
    @Test
    public void resultIsASnapshot() {
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                List.of(Keeps.class), (t, why) -> fail(t + ": " + why));
        Map<String, byte[]> files = Map.copyOf(r.files());
        KeepsContext.kept.findValueSerializer(Late.class);
        assertEquals(files.keySet(), r.files().keySet());
        assertEquals(r.classNames().size(), r.files().size());
    }

    // Types whose walk recurses without end: each costs only its own codecs.
    // Growth in depth ends at the depth bound, before the count bound. The
    // deserializer of Grow overflows the stack in databind, as without
    // Blackbird.
    @Test
    public void growingGenericTypes() {
        generate(GenerateModels.Grow.class);
        generate(GenerateModels.GrowGetterOnly.class);
        assertEquals(Map.of(GenerateModels.Grow.class, "failed: java.lang.StackOverflowError"),
                skipped);
    }

    // A type whose walk grows in breadth: the walk stops after a count of
    // types, reported for that root only.
    @Test
    @Timeout(10)
    public void genericTypesGrowingInBreadth() {
        generate(GenerateModels.Wide.class);
        assertTrue(skipped.get(GenerateModels.Wide.class).startsWith("reaches more than"),
                skipped.toString());
    }

    @Test
    public void containerOfItselfAsPropertyType() {
        TypeFactory tf = TypeFactory.createDefaultInstance().withModifier(new TypeModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public JavaType modifyType(JavaType type, Type jdkType, TypeBindings bindings,
                    TypeFactory f) {
                return type.hasRawClass(GenerateModels.Marker.class)
                        ? new SelfList(f.constructType(Object.class)) : type;
            }
        });
        generate(JsonMapper.builder().typeFactory(tf).build(), GenerateModels.HasMarker.class);
        assertEquals(Map.of(), skipped);
    }

    // A collection type whose content type is itself.
    static final class SelfList extends CollectionLikeType {
        private static final long serialVersionUID = 1L;

        SelfList(JavaType elem) {
            super(ArrayList.class, TypeBindings.create(ArrayList.class, elem), null, null, elem,
                    null, null, false);
        }

        @Override
        public JavaType getContentType() {
            return this;
        }
    }

    // A hidden class with Good's bytes (and so its members).
    static Class<?> hiddenGood() throws Exception {
        try (InputStream in = GenerateAnyTypeTest.class.getResourceAsStream(
                "GenerateModels$Good.class")) {
            return MethodHandles.privateLookupIn(GenerateModels.class, MethodHandles.lookup())
                    .defineHiddenClass(in.readAllBytes(), true).lookupClass();
        }
    }

    // Defines HasMissing itself and cannot load Missing, so introspecting
    // HasMissing fails with NoClassDefFoundError.
    static final class HidingLoader extends ClassLoader
    {
        HidingLoader() {
            super("hiding", GenerateAnyTypeTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (name.equals(GenerateModels.Missing.class.getName())) {
                    throw new ClassNotFoundException(name);
                }
                if (!name.equals(GenerateModels.HasMissing.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = GenerateAnyTypeTest.class.getResourceAsStream(
                            "GenerateModels$HasMissing.class")) {
                        byte[] b = in.readAllBytes();
                        c = defineClass(name, b, 0, b.length);
                    } catch (java.io.IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return c;
            }
        }
    }
}
