package tools.jackson.module.blackbird.prebaked;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.ref.WeakReference;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ser.std.ToStringSerializer;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/** PrebakedCodecs records, per bean class and direction, whether a prebaked codec was found. */
public class PrebakedLookupsTest
{
    public static class Other {
        public int o;
    }

    abstract static class ToStringN {
        @JsonSerialize(using = ToStringSerializer.class)
        abstract int getN();
    }

    public static class Leaf {
        private int v;

        public int getV() { return v; }
        public void setV(int v) { this.v = v; }
    }

    @TempDir
    Path dir;

    // Codecs of Good, baked into dir and visible to a loader of dir.
    private ClassLoader bakedLoader() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(GenerateModels.Good.class));
        return Prebake.loader(dir);
    }

    private static boolean found(PrebakedCodecs codecs, Class<?> bean, Direction d) {
        List<Boolean> found = codecs.lookups().stream()
                .filter(l -> l.beanClassName().equals(bean.getName()) && l.direction() == d)
                .map(Lookup::found).toList();
        assertEquals(1, found.size(), bean.getName() + " " + d + ": " + codecs.lookups());
        return found.get(0);
    }

    @Test
    public void foundAndNotFound() throws Exception {
        BlackbirdModule module = Prebake.module(bakedLoader());
        PrebakedCodecs codecs = module.prebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(module).build();

        GenerateModels.Good good = mapper.readValue("{\"n\":3}", GenerateModels.Good.class);
        assertEquals("{\"n\":3}", mapper.writeValueAsString(good));
        mapper.writeValueAsString(mapper.readValue("{\"o\":1}", Other.class));
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.DESERIALIZER));
        assertFalse(found(codecs, Other.class, Direction.SERIALIZER));
        assertFalse(found(codecs, Other.class, Direction.DESERIALIZER));

        assertEquals("Blackbird prebaked codecs: 2 found, 2 not found"
                + " (distinct bean class and direction lookups)", codecs.summary());
    }

    public static class Deep {
        public List<List<List<List<List<List<List<List<Leaf>>>>>>>> getDeep() {
            return List.of(List.of(List.of(List.of(List.of(List.of(List.of(List.of(
                    new Leaf()))))))));
        }
    }

    // A bean inside a chain of containers is reached however long the chain.
    @Test
    public void beanInsideNestedContainersServedByShippedCodecs() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Deep.class));
        try (URLClassLoader loader = Prebake.loader(dir)) {
            BlackbirdModule module = Prebake.module(loader);
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            assertEquals("{\"deep\":[[[[[[[[{\"v\":0}]]]]]]]]}", mapper.writeValueAsString(new Deep()));
            assertTrue(found(module.prebakedCodecs(), Leaf.class, Direction.SERIALIZER));
        }
    }

    public static class Ref {
        public Optional<Leaf> getLeaf() {
            return Optional.of(new Leaf());
        }
    }

    // A bean inside a reference type (here Optional) is reached too.
    @Test
    public void beanInsideReferenceTypeServedByShippedCodecs() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Ref.class));
        try (URLClassLoader loader = Prebake.loader(dir)) {
            BlackbirdModule module = Prebake.module(loader);
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            assertEquals("{\"leaf\":{\"v\":0}}", mapper.writeValueAsString(new Ref()));
            assertTrue(found(module.prebakedCodecs(), Leaf.class, Direction.SERIALIZER));
        }
    }

    @Test
    public void planDiffers() throws Exception {
        BlackbirdModule module = Prebake.module(bakedLoader());
        PrebakedCodecs codecs = module.prebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder()
                .addMixIn(GenerateModels.Good.class, ToStringN.class).addModule(module).build();
        GenerateModels.Good good = new GenerateModels.Good();
        good.setN(5);
        assertEquals("{\"n\":\"5\"}", mapper.writeValueAsString(good));
        assertFalse(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
    }

    // A class of the bean's name from another class loader: the shipped
    // codec links the bean class its own loader resolves, so it is not used.
    @Test
    public void classLoaderMismatch() throws Exception {
        BlackbirdModule module = Prebake.module(bakedLoader());
        PrebakedCodecs codecs = module.prebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
        Class<?> foreign = new OwnGoodLoader().loadClass(GenerateModels.Good.class.getName());
        assertNotSame(GenerateModels.Good.class, foreign);
        Object value = mapper.readValue("{\"n\":4}", foreign);
        assertSame(foreign, value.getClass());
        assertEquals("{\"n\":4}", mapper.writeValueAsString(value));
        assertFalse(found(codecs, foreign, Direction.SERIALIZER));
        assertFalse(found(codecs, foreign, Direction.DESERIALIZER));
    }

    // Module discovery, before or after the registration, does not replace a
    // prebaked module; alone, it generates codecs at run time.
    @Test
    public void prebakedModuleWithModuleDiscovery() throws Exception {
        ClassLoader loader = bakedLoader();
        for (boolean discoverFirst : new boolean[] { false, true }) {
            BlackbirdModule module = Prebake.module(loader);
            JsonMapper.Builder b = JsonMapper.builder();
            ObjectMapper mapper = (discoverFirst ? b.findAndAddModules().addModule(module)
                    : b.addModule(module).findAndAddModules()).build();
            assertEquals("{\"n\":3}", mapper.writeValueAsString(
                    mapper.readValue("{\"n\":3}", GenerateModels.Good.class)));
            assertSame(loader, rootWriter(mapper).getClass().getClassLoader(), "discovery first: "
                    + discoverFirst);
            assertTrue(found(module.prebakedCodecs(), GenerateModels.Good.class, Direction.SERIALIZER));
            assertTrue(found(module.prebakedCodecs(), GenerateModels.Good.class, Direction.DESERIALIZER));
        }
        assertTrue(rootWriter(JsonMapper.builder().findAndAddModules().build()).getClass().isHidden());
    }

    private static Object rootWriter(ObjectMapper mapper) {
        return mapper._serializationContext().findRootValueSerializer(
                mapper.constructType(GenerateModels.Good.class));
    }

    // Kept alone, the report does not keep the class loader of the codecs.
    @Test
    public void reportDoesNotKeepTheLoader() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(GenerateModels.Good.class));
        List<WeakReference<ClassLoader>> loader = new ArrayList<>();
        PrebakedCodecs codecs = usedOnce(loader);
        for (int i = 0; i < 50 && loader.get(0).get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(loader.get(0).get(), "the class loader of the codecs is kept");
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.DESERIALIZER));
    }

    // A loader over dir, used by a mapper; only the report is returned.
    private PrebakedCodecs usedOnce(List<WeakReference<ClassLoader>> loader) throws Exception {
        URLClassLoader l = Prebake.loader(dir);
        loader.add(new WeakReference<>(l));
        BlackbirdModule module = Prebake.module(l);
        ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
        mapper.writeValueAsString(mapper.readValue("{\"n\":3}", GenerateModels.Good.class));
        return module.prebakedCodecs();
    }

    // A mapper comes back from JDK serialization with withPrebakedCodecs() of
    // the reading thread: its codecs where that thread's loader sees them,
    // else stock, as a run-time module generates its codecs where it is read.
    @Test
    public void mapperSurvivesJdkSerialization() throws Exception {
        ClassLoader loader = bakedLoader();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(JsonMapper.builder().addModule(Prebake.module(loader)).build());
        }
        for (ClassLoader reader : new ClassLoader[] { loader, getClass().getClassLoader() }) {
            Thread t = Thread.currentThread();
            ClassLoader old = t.getContextClassLoader();
            t.setContextClassLoader(reader);
            ObjectMapper mapper;
            try (ObjectInputStream in = new ObjectInputStream(
                    new ByteArrayInputStream(bytes.toByteArray()))) {
                mapper = (ObjectMapper) in.readObject();
            } finally {
                t.setContextClassLoader(old);
            }
            assertEquals("{\"n\":3}", mapper.writeValueAsString(
                    mapper.readValue("{\"n\":3}", GenerateModels.Good.class)));
            PrebakedCodecs codecs = mapper.registeredModules().stream()
                    .map(m -> ((BlackbirdModule) m).prebakedCodecs()).findFirst().orElseThrow();
            assertEquals(reader == loader, found(codecs, GenerateModels.Good.class,
                    Direction.SERIALIZER));
            assertEquals(reader == loader, found(codecs, GenerateModels.Good.class,
                    Direction.DESERIALIZER));
        }
    }

    @Test
    public void hiddenModuleHasNoPrebakedCodecs() {
        assertNull(new BlackbirdModule().prebakedCodecs());
    }

    // Defines its own GenerateModels$Good.
    static final class OwnGoodLoader extends ClassLoader
    {
        OwnGoodLoader() {
            super("own-good", PrebakedLookupsTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (!name.equals(GenerateModels.Good.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = PrebakedLookupsTest.class.getResourceAsStream(
                            "GenerateModels$Good.class")) {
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
