package blackbird.jpms.test.beans;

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
 * package, exported to their class loader); a bean of a package that is only
 * opened to databind gives no codec that links it, and writes as plain.
 */
public class JpmsPrebakedTest
{
    public static class Open {
        public int n = 1;
    }

    @Test
    public void prebakedCodecsOnTheModulePath(@TempDir Path dir) throws Exception {
        List<Class<?>> beans = List.of(Open.class, Closed.class);
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                beans, (type, why) -> fail(type + ": " + why));
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            Path p = dir.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() },
                getClass().getClassLoader())) {
            t.setContextClassLoader(loader);
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            t.setContextClassLoader(old);
            ObjectMapper prebaked = JsonMapper.builder().addModule(module).build();
            ObjectMapper plain = JsonMapper.builder().build();
            for (Class<?> bean : beans) {
                assertEquals(plain.writeValueAsString(plain.readValue("{\"n\":2}", bean)),
                        prebaked.writeValueAsString(prebaked.readValue("{\"n\":2}", bean)));
            }
            String open = Open.class.getName();
            assertEquals(List.of(new Lookup(open, Direction.SERIALIZER, true),
                    new Lookup(open, Direction.DESERIALIZER, true)),
                    module.prebakedCodecs().lookups().stream()
                            .filter(l -> l.beanClassName().equals(open)).toList());
        } finally {
            t.setContextClassLoader(old);
        }
    }
}
