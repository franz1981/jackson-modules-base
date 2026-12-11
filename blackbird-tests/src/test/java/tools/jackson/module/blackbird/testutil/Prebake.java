package tools.jackson.module.blackbird.testutil;

import java.lang.reflect.Type;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.StaticCodecGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The production path in a test: StaticCodecGenerator.generate, its files
 * written to a directory, a class loader over that directory, and
 * BlackbirdModule.withPrebakedCodecs() with that loader as the thread
 * context class loader.
 */
public final class Prebake
{
    private Prebake() { }

    /** Generates and writes the codecs of the types; fails if one is skipped. */
    public static StaticCodecGenerator.Result write(Path dir, ObjectMapper mapper,
            Collection<? extends Type> types) throws Exception {
        Map<Type, String> skipped = new TreeMap<>((a, b) -> a.getTypeName().compareTo(b.getTypeName()));
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(mapper, types, skipped::put);
        assertEquals(Map.of(), skipped, "skipped types");
        assertEquals(r.files().size(), r.classNames().size(), "one file per class");
        return writeFiles(dir, r);
    }

    private static StaticCodecGenerator.Result writeFiles(Path dir, StaticCodecGenerator.Result r)
            throws Exception {
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            Path p = dir.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
        return r;
    }

    /** A loader over dir, delegating to the test classes' loader. */
    public static URLClassLoader loader(Path dir) throws Exception {
        return new URLClassLoader(new URL[] { dir.toUri().toURL() }, Prebake.class.getClassLoader());
    }

    /** BlackbirdModule.withPrebakedCodecs(), made with loader as the context class loader. */
    public static BlackbirdModule module(ClassLoader loader) {
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        t.setContextClassLoader(loader);
        try {
            return BlackbirdModule.withPrebakedCodecs();
        } finally {
            t.setContextClassLoader(old);
        }
    }

    /** The bean class names of codec class names (inverse of the codec class naming). */
    public static List<String> beans(Collection<String> classNames) {
        return classNames.stream().map(Prebake::bean).toList();
    }

    private static String bean(String className) {
        String s = className.substring(className.lastIndexOf('.') + 1);
        s = s.substring(s.indexOf('_') + 1, s.length() - 33);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' && i + 1 < s.length() && s.charAt(i + 1) == '_') {
                sb.append('_');
                i++;
            } else {
                sb.append(c == '_' ? '.' : c);
            }
        }
        return sb.toString();
    }
}
