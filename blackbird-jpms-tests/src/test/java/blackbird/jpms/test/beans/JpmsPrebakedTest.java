package blackbird.jpms.test.beans;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;

import blackbird.jpms.test.closed.Closed;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Prebaked codecs of beans in this named module, shipped in an unnamed one:
 * a bean of an exported package uses them (they need Blackbird's internal
 * package, exported to their class loader at lookup); a bean of a package that
 * is only opened to databind gives no codec that links it, and writes as plain.
 */
public class JpmsPrebakedTest
{
    public static class Open {
        public int n = 1;
    }

    private static final String INTERNAL = "tools.jackson.module.blackbird.internal";

    private static final Module BLACKBIRD = BlackbirdModule.class.getModule();

    private static void bake(Path dir, List<Class<?>> beans) throws Exception {
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                beans, (type, why) -> fail(type + ": " + why));
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            Path p = dir.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
    }

    private static boolean exported(ClassLoader loader) {
        return BLACKBIRD.isExported(INTERNAL, loader.getUnnamedModule());
    }

    private static void assertSameAsPlain(BlackbirdModule module, List<Class<?>> beans) {
        ObjectMapper prebaked = JsonMapper.builder().addModule(module).build();
        ObjectMapper plain = JsonMapper.builder().build();
        for (Class<?> bean : beans) {
            assertEquals(plain.writeValueAsString(plain.readValue("{\"n\":2}", bean)),
                    prebaked.writeValueAsString(prebaked.readValue("{\"n\":2}", bean)));
        }
    }

    // The internal package is exported to the loader a lookup goes through,
    // when it goes through it: not when the module is made, not to its parent.
    @Test
    public void prebakedCodecsOnTheModulePath(@TempDir Path dir) throws Exception {
        assertTrue(BLACKBIRD.isNamed());
        List<Class<?>> beans = List.of(Open.class, Closed.class);
        bake(dir, beans);
        try (URLClassLoader parent = new URLClassLoader(new URL[0], getClass().getClassLoader());
                URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() }, parent)) {
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs(loader);
            assertFalse(exported(loader));
            assertFalse(exported(parent));
            assertSameAsPlain(module, beans);
            assertTrue(exported(loader));
            assertFalse(exported(parent));
            String open = Open.class.getName();
            assertEquals(List.of(new Lookup(open, Direction.SERIALIZER, true),
                    new Lookup(open, Direction.DESERIALIZER, true)),
                    module.prebakedCodecs().lookups().stream()
                            .filter(l -> l.beanClassName().equals(open)).toList());
        }
    }

    // Reading a module back from a JDK stream exports nothing, to the
    // reading thread's context loader or any other, and takes no loader from
    // the thread: the codecs that only that loader sees are not used.
    @Test
    public void readBackExportsNothing(@TempDir Path dir) throws Exception {
        List<Class<?>> beans = List.of(Open.class);
        bake(dir, beans);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(BlackbirdModule.withPrebakedCodecs());
        }
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (URLClassLoader parent = new URLClassLoader(new URL[0], getClass().getClassLoader());
                URLClassLoader context = new URLClassLoader(new URL[] { dir.toUri().toURL() }, parent)) {
            t.setContextClassLoader(context);
            BlackbirdModule module;
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                module = (BlackbirdModule) in.readObject();
            }
            assertFalse(exported(context));
            assertFalse(exported(parent));
            assertSameAsPlain(module, beans);
            assertFalse(exported(context));
            assertFalse(exported(parent));
            assertTrue(module.prebakedCodecs().lookups().stream().noneMatch(Lookup::found));
        } finally {
            t.setContextClassLoader(old);
        }
    }
}
