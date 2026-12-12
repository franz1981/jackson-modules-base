package tools.jackson.module.blackbird.prebaked;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;
import tools.jackson.module.blackbird.internal.WriteHelpers;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * A shipped codec is used only if its class loader resolves the classes it
 * links (the superclass declaring a linked field, the types in a linked
 * member's descriptor, the Jackson and Blackbird classes generated code names)
 * to the classes the mapper resolved; otherwise the bean stays stock.
 */
public class PrebakedLoaderTest
{
    public static class Base {
        public int x;
    }

    public static class Bean extends Base {
        private int y;

        public int getY() {
            return y;
        }

        public void setY(int y) {
            this.y = y;
        }
    }

    public static final class Kid {
        public int n = 1;
    }

    // Kid is only in the getter's descriptor (a child arm).
    public static class GetterBean {
        private final Kid kid = new Kid();

        public Kid getKid() {
            return kid;
        }
    }

    // Kid is only in the field's descriptor.
    public static class FieldBean {
        public Kid kid = new Kid();
    }

    // Built is only in the build method's descriptor (of the builder's codec).
    @JsonDeserialize(builder = BuiltBuilder.class)
    public static final class Built {
        public int a;

        @Override
        public String toString() {
            return "Built(" + a + ")";
        }
    }

    @JsonPOJOBuilder(withPrefix = "with")
    public static class BuiltBuilder {
        private int a;

        public BuiltBuilder withA(int a) {
            this.a = a;
            return this;
        }

        public Built build() {
            Built b = new Built();
            b.a = a;
            return b;
        }
    }

    public static class KidGetterBase {
        public Kid getKid() {
            return new Kid();
        }
    }

    public static class KidGetterBean extends KidGetterBase { }

    @TempDir
    Path dir;

    // The baked files plus a copy of one class, which it defines itself;
    // everything else from the parent.
    static final class OwnCopyLoader extends URLClassLoader
    {
        private final List<String> own;

        OwnCopyLoader(Path dir, Class<?>... own) throws Exception {
            super("own-copy", new URL[] { dir.toUri().toURL() },
                    PrebakedLoaderTest.class.getClassLoader());
            this.own = Arrays.stream(own).map(Class::getName).toList();
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!own.contains(name)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                return (c != null) ? c : findClass(name);
            }
        }
    }

    private void bakeWithCopy(Class<?> bake, Class<?> copy) throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(bake));
        copy(copy);
    }

    private void copy(Class<?> copy) throws Exception {
        Path file = dir.resolve(copy.getName().replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream in = copy.getResourceAsStream(
                copy.getName().substring(copy.getName().lastIndexOf('.') + 1) + ".class")) {
            Files.write(file, in.readAllBytes());
        }
    }

    // Control: the same files behind a parent-first loader are used.
    @Test
    public void sameClassesUsed() throws Exception {
        bakeWithCopy(Bean.class, Base.class);
        try (URLClassLoader loader = Prebake.loader(dir)) {
            assertTrue(run(loader).stream().allMatch(Lookup::found));
        }
    }

    @Test
    public void supertypeDefinedAgainNotUsed() throws Exception {
        bakeWithCopy(Bean.class, Base.class);
        try (OwnCopyLoader loader = new OwnCopyLoader(dir, Base.class)) {
            assertNotSame(Base.class, loader.loadClass(Base.class.getName()));
            assertSame(Bean.class, loader.loadClass(Bean.class.getName()));
            assertTrue(run(loader).stream().noneMatch(Lookup::found));
        }
    }

    // The codec's loader has its own copy (already loaded) of a class that
    // only a linked member's descriptor names: the codec is not used, and
    // nothing fails.
    @Test
    public void getterReturnTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(GetterBean.class, Kid.class, GetterBean.class,
                m -> () -> m.writeValueAsString(new GetterBean()));
    }

    @Test
    public void fieldTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(FieldBean.class, Kid.class, FieldBean.class,
                m -> () -> m.writeValueAsString(new FieldBean()));
    }

    // A writer's loader with another copy of the helpers it calls.
    @Test
    public void writeHelpersDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Bean.class, WriteHelpers.class, Bean.class,
                m -> () -> m.writeValueAsString(new Bean()));
    }

    // A reader's loader with another copy of a Jackson class that only the
    // generated code names (it reads tokens): without the check, the first
    // read threw a LinkageError.
    @Test
    public void jacksonClassDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Bean.class, JsonToken.class, Bean.class,
                m -> () -> m.writeValueAsString(m.readValue("{\"y\":5,\"x\":7}", Bean.class)));
    }

    @Test
    public void buildResultTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Built.class, Built.class, BuiltBuilder.class,
                m -> () -> String.valueOf(m.readValue("{\"a\":3}", Built.class)));
    }

    // At build time: a bean whose own loader has another copy of the type its
    // (inherited) getter returns. The build JVM does not use the writer, so
    // it is not shipped.
    @Test
    public void codecNotUsedAtBuildTimeIsNotShipped() throws Exception {
        copy(KidGetterBean.class);
        copy(Kid.class);
        try (OwnCopyLoader loader = new OwnCopyLoader(dir, KidGetterBean.class, Kid.class)) {
            Class<?> bean = loader.loadClass(KidGetterBean.class.getName());
            assertNotSame(KidGetterBean.class, bean);
            StaticCodecGenerator.Result r = StaticCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(bean), (t, why) -> fail(t + ": " + why));
            List<String> writers = r.classNames().entrySet().stream()
                    .filter(e -> e.getKey().contains(".BBWriter_")).map(Map.Entry::getValue)
                    .toList();
            assertEquals(List.of(Kid.class.getName()), writers, r.classNames().toString());
            assertEquals(r.classNames().size(), r.files().size());
        }
    }

    private void assertDescriptorTypeCopyNotUsed(Class<?> bake, Class<?> copy, Class<?> codecBean,
            Function<ObjectMapper, Callable<String>> use) throws Exception {
        bakeWithCopy(bake, copy);
        try (URLClassLoader control = Prebake.loader(dir)) {
            BlackbirdModule module = Prebake.module(control);
            assertEquals(attempt(use.apply(JsonMapper.builder().build())),
                    attempt(use.apply(JsonMapper.builder().addModule(module).build())));
            assertTrue(found(module, codecBean), module.prebakedCodecs().lookups().toString());
        }
        try (OwnCopyLoader loader = new OwnCopyLoader(dir, copy)) {
            assertNotSame(copy, loader.loadClass(copy.getName()));
            BlackbirdModule module = Prebake.module(loader);
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            String expected = attempt(use.apply(JsonMapper.builder().build()));
            assertEquals(expected, attempt(use.apply(bb)));
            assertEquals(expected, attempt(use.apply(bb)));
            assertFalse(found(module, codecBean), module.prebakedCodecs().lookups().toString());
        }
    }

    private static boolean found(BlackbirdModule module, Class<?> bean) {
        return module.prebakedCodecs().lookups().stream()
                .filter(l -> l.beanClassName().equals(bean.getName()))
                .map(Lookup::found).reduce((a, b) -> a && b).orElseThrow();
    }

    private static List<Lookup> run(ClassLoader loader) {
        BlackbirdModule module = Prebake.module(loader);
        ObjectMapper plain = JsonMapper.builder().build();
        ObjectMapper bb = JsonMapper.builder().addModule(module).build();
        Bean b = new Bean();
        b.x = 1;
        b.setY(2);
        assertEquals(attempt(() -> plain.writeValueAsString(b)),
                attempt(() -> bb.writeValueAsString(b)));
        String json = "{\"y\":5,\"x\":7}";
        assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(json, Bean.class))),
                attempt(() -> bb.writeValueAsString(bb.readValue(json, Bean.class))));
        List<Lookup> lookups = module.prebakedCodecs().lookups();
        assertEquals(2, lookups.size(), lookups.toString());
        return lookups;
    }
}
