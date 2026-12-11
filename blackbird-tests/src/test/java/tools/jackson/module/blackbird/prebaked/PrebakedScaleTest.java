package tools.jackson.module.blackbird.prebaked;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.reflect.Type;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * One call generates the codecs of 10,000 beans, or of beans with many properties, or with
 * long names.
 */
public class PrebakedScaleTest
{
    // Defines classes from bytes by binary name (beans) or resource path (generated files).
    static final class BytesLoader extends ClassLoader
    {
        private final Map<String, byte[]> _classes = new HashMap<>();

        BytesLoader(String name, ClassLoader parent) {
            super(name, parent);
        }

        void add(String binaryName, byte[] bytes) {
            _classes.put(binaryName, bytes);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] b = _classes.get(name);
            if (b == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, b, 0, b.length);
        }
    }

    // A public class with a public no-argument constructor and public fields.
    static byte[] bean(String name, List<String> intFields, String stringField) {
        return ClassFile.of().build(ClassDesc.of(name), cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER);
            for (String f : intFields) {
                cb.withField(f, ConstantDescs.CD_int, ClassFile.ACC_PUBLIC);
            }
            cb.withField(stringField, ConstantDescs.CD_String, ClassFile.ACC_PUBLIC);
            cb.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC,
                    code -> code.aload(0).invokespecial(ConstantDescs.CD_Object,
                            ConstantDescs.INIT_NAME, ConstantDescs.MTD_void).return_());
        });
    }

    @Test
    public void tenThousandBeans() throws Exception {
        int n = 10_000;
        BytesLoader beans = new BytesLoader("scale-beans", PrebakedScaleTest.class.getClassLoader());
        List<String> names = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String name = "scale.gen.Bean" + i;
            names.add(name);
            beans.add(name, bean(name, List.of("a"), "s"));
        }
        List<Type> types = new ArrayList<>();
        for (String name : names) {
            types.add(Class.forName(name, false, beans));
        }
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                types, (t, reason) -> fail(t + ": " + reason));
        assertEquals(2 * n, r.classNames().size());
        assertEquals(2 * n, r.files().size());
        assertRun(beans, r, List.of(types.get(0), types.get(n / 2), types.get(n - 1)),
                "{\"a\":7,\"s\":\"x\"}");
    }

    // A method of the class would be over Blackbird's size limit: no codec,
    // and the call succeeds.
    @Test
    public void tooManyProperties() throws Exception {
        assertEquals(List.of(), wide("scale.gen.Many", 400, 20).classNames());
    }

    private static StaticCodecGenerator.Result wide(String name, int count, int nameLength)
            throws Exception {
        List<String> fields = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            fields.add(String.format("p%03d", i) + "x".repeat(nameLength - 4));
        }
        BytesLoader beans = new BytesLoader("scale-wide", PrebakedScaleTest.class.getClassLoader());
        beans.add(name, bean(name, fields, "s"));
        Class<?> wide = Class.forName(name, false, beans);
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                List.of(wide), (t, reason) -> fail(t + ": " + reason));
        StringBuilder json = new StringBuilder("{\"s\":\"x\"");
        for (int i = 0; i < fields.size(); i++) {
            json.append(",\"").append(fields.get(i)).append("\":").append(i);
        }
        assertRun(beans, r, List.of(wide), json.append('}').toString());
        return r;
    }

    // Bean names that make a file name of over 255 bytes (the usual file-system
    // limit) unless the codec class name is bounded: ASCII, characters of 3
    // and 4 bytes of UTF-8, and '_' (two in the class name).
    @Test
    public void longBeanNames(@TempDir Path dir) throws Exception {
        List<String> names = List.of("scale.gen." + "N".repeat(240),
                "scale.gen." + "\u540d".repeat(80), "scale.gen.A" + "\uD835\uDD04".repeat(60),
                "scale.gen." + "_".repeat(200) + "U");
        BytesLoader beans = new BytesLoader("scale-long", PrebakedScaleTest.class.getClassLoader());
        List<Type> types = new ArrayList<>();
        for (String name : names) {
            beans.add(name, bean(name, List.of("a"), "s"));
            types.add(Class.forName(name, false, beans));
        }
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                types, (t, reason) -> fail(t + ": " + reason));
        assertEquals(2 * names.size(), r.files().size());
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            for (String part : f.getKey().split("/")) {
                assertTrue(part.getBytes(StandardCharsets.UTF_8).length <= 255, part);
            }
            assertTrue(f.getKey().matches(".*_[0-9a-f]{32}\\.class"), f.getKey());
            Path file = dir.resolve(f.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, f.getValue());
        }
        try (URLClassLoader codecs = new URLClassLoader(new URL[] { dir.toUri().toURL() }, beans)) {
            assertRunWith(codecs, r, types, "{\"a\":7,\"s\":\"x\"}");
        }
    }

    // The generated classes behind a loader of their own; each type read and
    // written as plain Jackson does, with both codecs used.
    private static void assertRun(BytesLoader beans, StaticCodecGenerator.Result r,
            List<Type> sample, String json) {
        BytesLoader codecs = new BytesLoader("scale-codecs", beans);
        r.files().forEach((path, bytes) -> codecs.add(
                path.substring(0, path.length() - ".class".length()).replace('/', '.'), bytes));
        assertRunWith(codecs, r, sample, json);
    }

    private static void assertRunWith(ClassLoader codecs, StaticCodecGenerator.Result r,
            List<Type> sample, String json) {
        BlackbirdModule module = Prebake.module(codecs);
        ObjectMapper plain = JsonMapper.builder().build();
        ObjectMapper bb = JsonMapper.builder().addModule(module).build();
        for (Type t : sample) {
            Class<?> c = (Class<?>) t;
            assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(json, c))),
                    attempt(() -> bb.writeValueAsString(bb.readValue(json, c))));
        }
        List<Lookup> lookups = module.prebakedCodecs().lookups();
        assertEquals(2 * sample.size(), lookups.size(), lookups.toString());
        assertEquals(!r.classNames().isEmpty(), lookups.stream().allMatch(Lookup::found),
                lookups.toString());
    }
}
